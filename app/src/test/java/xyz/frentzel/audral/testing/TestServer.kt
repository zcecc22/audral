package xyz.frentzel.audral.testing

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import xyz.frentzel.audral.source.Http
import xyz.frentzel.audral.source.Login

/** Polls, so no test sleeps longer than it has to. */
fun waitFor(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { "timed out waiting for $what" }
        Thread.sleep(5)
    }
}

/** A web server with files and pages, ranges and a login, that can also misbehave. */
class TestServer(private val login: Login? = null) : Closeable {
    class File(var bytes: ByteArray, var modified: String = "Mon, 01 Jan 2024 12:00:00 GMT")
    class Request(val path: String, val range: String?, val authorized: Boolean)

    val files = HashMap<String, File>()
    val pages = HashMap<String, String>()
    val redirects = HashMap<String, String>()
    val requests = CopyOnWriteArrayList<Request>()

    /** Cuts each answer off after this many bytes. */
    @Volatile var cutAfter = Int.MAX_VALUE
    @Volatile var ranges = true

    /** Answers with this code instead, while it is set. */
    @Volatile var failWith: Int? = null

    /** Called with the bytes sent so far, before each 16 kB: block here to hold an answer. */
    @Volatile var beforeChunk: (path: String, sent: Int) -> Unit = { _, _ -> }

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange -> exchange.use(::answer) }
        start()
    }
    val base get() = URL("http://localhost:${server.address.port}/music/")
    fun http(login: Login? = this.login) = Http(base, login)

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path.removePrefix("/music/")
        val range = exchange.requestHeaders.getFirst("Range")
        val expected = login?.let { "Basic " + Base64.getEncoder().encodeToString("${it.username}:${it.password}".toByteArray()) }
        val authorized = expected != null && exchange.requestHeaders.getFirst("Authorization") == expected
        requests += Request(path, range, authorized)
        fun plain(code: Int) = exchange.sendResponseHeaders(code, -1)
        failWith?.let { return plain(it) }
        if (expected != null && !authorized) return plain(401)
        redirects[path]?.let {
            exchange.responseHeaders.add("Location", it)
            return plain(302)
        }
        pages[path]?.let {
            val bytes = it.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            beforeChunk(path, 0)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            return exchange.responseBody.write(bytes)
        }
        val file = files[path] ?: return plain(404)
        val bytes = file.bytes
        exchange.responseHeaders.add("Last-Modified", file.modified)
        val current = exchange.requestHeaders.getFirst("If-Range").let { it == null || it == file.modified }
        val start = if (range != null && ranges && current) range.removePrefix("bytes=").removeSuffix("-").toInt() else 0
        if (start > 0 && start >= bytes.size) return plain(416)
        if (start > 0) {
            exchange.responseHeaders.add("Content-Range", "bytes $start-${bytes.size - 1}/${bytes.size}")
            exchange.sendResponseHeaders(206, (bytes.size - start).toLong())
        } else exchange.sendResponseHeaders(200, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        var at = start
        while (at < bytes.size) {
            beforeChunk(path, at - start)
            val count = minOf(16 * 1024, bytes.size - at, cutAfter - (at - start))
            if (count <= 0) return
            exchange.responseBody.write(bytes, at, count)
            exchange.responseBody.flush()
            at += count
        }
    }

    override fun close() = server.stop(0)
}

/** [exchange]'s own close would hide what went wrong first: a client that hung up is normal here. */
private fun HttpExchange.use(block: (HttpExchange) -> Unit) = try {
    block(this)
} catch (_: java.io.IOException) {
} finally {
    close()
}

/** Different at every place, so bytes from the wrong place never pass for the right ones. */
fun testBytes(size: Int, seed: Int = 1): ByteArray = java.util.Random(seed.toLong()).let { random -> ByteArray(size).also(random::nextBytes) }
