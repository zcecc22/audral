package xyz.frentzel.audral.download

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/**
 * Files and their folder pages over HTTPS on this device, with the certificate of
 * tools/device-tests.sh. While it is open, this process trusts that certificate and no other; the
 * app itself has no way to.
 */
class HttpsServer(private val files: Map<String, ByteArray>) : Closeable {
    class Request(val path: String, val offset: Int)

    val requests = CopyOnWriteArrayList<Request>()

    /** Files whose first answer breaks off half way. */
    val cutOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What to answer instead, by path: a status such as "500 Error". */
    val statuses = ConcurrentHashMap<String, String>()

    /** Called half way through each file: block here to hold it. */
    @Volatile var halfWay: (path: String) -> Unit = {}

    private val before: SSLSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val socket = tls().let { tls ->
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
        tls.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("localhost"))
    }
    val address = "https://localhost:${socket.localPort}/"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    try {
                        client.use(::answer)
                    } catch (_: IOException) {
                        // The client hung up.
                    }
                }
            }
        }
    }

    private fun tls(): SSLContext {
        val password = "audral".toCharArray()
        val keys = KeyStore.getInstance("PKCS12")
        InstrumentationRegistry.getInstrumentation().context.assets.open("server.p12").use { keys.load(it, password) }
        val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("server", keys.getCertificate("server"))
        }
        val own = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        return SSLContext.getInstance("TLS").apply { init(own.keyManagers, trust.trustManagers, null) }
    }

    private fun answer(client: Socket) {
        val lines = client.getInputStream().bufferedReader(Charsets.ISO_8859_1).let { reader ->
            generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        }
        val path = Uri.decode(lines.firstOrNull()?.split(' ')?.getOrNull(1) ?: return).removePrefix("/")
        val out = client.getOutputStream()
        fun head(status: String, vararg headers: String) =
            out.write((listOf("HTTP/1.1 $status", "Connection: close", *headers).joinToString("\r\n") + "\r\n\r\n").toByteArray())

        statuses[path]?.let { return head(it, "Content-Length: 0") }
        if (path.isEmpty() || path.endsWith("/")) {
            val page = page(path).toByteArray()
            head("200 OK", "Content-Type: text/html; charset=utf-8", "Content-Length: ${page.size}")
            out.write(page)
            return out.flush()
        }
        val bytes = files[path] ?: return head("404 Not Found", "Content-Length: 0")
        val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val asked = headers["range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
        val offset = if (headers["if-range"].let { it == null || it == MODIFIED }) asked else 0
        requests += Request(path, offset)
        val length = "Content-Length: ${bytes.size - offset}"
        if (offset > 0) head("206 Partial Content", length, "Last-Modified: $MODIFIED", "Content-Range: bytes $offset-${bytes.size - 1}/${bytes.size}")
        else head("200 OK", length, "Last-Modified: $MODIFIED")
        val half = maxOf(offset, bytes.size / 2)
        out.write(bytes, offset, half - offset)
        out.flush()
        halfWay(path)
        if (cutOnce.remove(path)) return
        out.write(bytes, half, bytes.size - half)
        out.flush()
    }

    /** The folder's children, with what rclone says about each. */
    private fun page(folder: String): String {
        val below = files.keys.filter { it.startsWith(folder) }.map { it.removePrefix(folder) }
        val folders = below.filter { '/' in it }.map { it.substringBefore('/') }.distinct().joinToString("") { """<a href="${Uri.encode(it)}/">x</a>""" }
        return folders + below.filter { '/' !in it }.joinToString("") {
            """<a href="${Uri.encode(it)}">x</a><size>${files.getValue(folder + it).size}</size><time datetime="2024-01-01 12:00:00 +0000 UTC">"""
        }
    }

    override fun close() {
        socket.close()
        HttpsURLConnection.setDefaultSSLSocketFactory(before)
    }

    private companion object {
        const val MODIFIED = "Mon, 01 Jan 2024 12:00:00 GMT"
    }
}
