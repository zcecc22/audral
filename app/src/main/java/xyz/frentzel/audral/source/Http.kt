package xyz.frentzel.audral.source

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.URL
import java.security.cert.CertificateException
import java.util.Base64
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.concurrent.thread

/** A server login. Never printed. */
class Login(val username: String, val password: String) {
    internal val header: String
        get() = "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())

    override fun toString() = "Login($username, …)"
}

/** An answer being read. [offset] is where [body] starts in the file, [total] the whole file's size if known. */
class Download internal constructor(
    private val connection: HttpURLConnection,
    val body: InputStream,
    val offset: Long,
    val total: Long?,
    /** Names this version of the file, for [Http.get]'s `ifRange`. */
    val validator: String?,
    val contentType: String?,
    val url: URL,
) : Closeable {
    // Not body.close(): that reads the rest of the answer first, to use the connection again.
    override fun close() = connection.disconnect()

    /**
     * Cuts the connection under a thread that is reading [body], which then fails. Returns at once:
     * closing can itself wait, for that read or for the network.
     */
    fun abort() {
        thread(name = "hang up", isDaemon = true) { connection.disconnect() }
    }
}

/**
 * GET requests below one address. The login goes to that address's own origin only: a redirect to
 * another host, port or scheme is refused rather than followed.
 */
class Http(val base: URL, private val login: Login?) {

    /**
     * Opens [path] (see [Location.path]; a folder needs [isFolder], as indexes end in a slash). With
     * [offset], asks for the rest from there, if the file is still the one [ifRange] names: check the
     * result's [Download.offset], as a server may answer with the whole file.
     */
    @Throws(IOException::class)
    fun get(path: String, isFolder: Boolean = false, offset: Long = 0, ifRange: String? = null): Download {
        val slash = if (isFolder && path.isNotEmpty()) "/" else ""
        var url = URL(base.toString() + encodePath(path) + slash)
        repeat(MAX_REDIRECTS + 1) {
            val connection = connect(url, offset, ifRange)
            var kept = false
            try {
                val code = connection.status()
                when {
                    code in REDIRECTS -> {
                        val target = connection.getHeaderField("Location")?.let { resolve(url, it) }
                        if (target == null || !sameOrigin(target, base)) throw SourceException.Redirected()
                        url = target
                    }
                    code == 200 || code == 206 -> return open(connection, url, offset, code).also { kept = true }
                    code == 401 || code == 403 -> throw SourceException.SignInFailed()
                    code == 404 || code == 410 -> throw SourceException.NotFound()
                    else -> throw SourceException.ServerError(code)
                }
            } catch (e: SourceException) {
                throw e
            } catch (e: SSLException) {
                // A connection cut mid-handshake is an SSLException too: only these two are about the certificate.
                throw if (e.cause is CertificateException || e is SSLPeerUnverifiedException) SourceException.Insecure(e) else SourceException.Unreachable(e)
            } catch (e: IOException) {
                throw SourceException.Unreachable(e)
            } finally {
                if (!kept) connection.disconnect()
            }
        }
        throw SourceException.Redirected()
    }

    private fun connect(url: URL, offset: Long, ifRange: String?) = (url.openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        useCaches = false
        // Android asks for gzip by itself otherwise, and then hides the length.
        setRequestProperty("Accept-Encoding", "identity")
        login?.let { setRequestProperty("Authorization", it.header) }
        if (offset > 0) {
            setRequestProperty("Range", "bytes=$offset-")
            ifRange?.let { setRequestProperty("If-Range", it) }
        }
    }

    private fun open(connection: HttpURLConnection, url: URL, asked: Long, code: Int): Download {
        val range = if (code == 206) CONTENT_RANGE.find(connection.getHeaderField("Content-Range").orEmpty()) else null
        if (code == 206 && range?.groupValues?.get(1)?.toLongOrNull() != asked) throw SourceException.ServerError(code)
        // A weak ETag can't vouch for a part of a file.
        val validator = connection.getHeaderField("ETag")?.takeUnless { it.startsWith("W/") }
            ?: connection.getHeaderField("Last-Modified")
        return Download(
            connection,
            connection.inputStream,
            offset = if (code == 206) asked else 0,
            total = if (code == 206) range?.groupValues?.get(2)?.toLongOrNull() else connection.contentLengthLong.takeIf { it >= 0 },
            validator = validator,
            contentType = connection.contentType,
            url = url,
        )
    }

    private fun resolve(from: URL, location: String): URL? = try {
        URL(from, location)
    } catch (_: MalformedURLException) {
        null
    }

    private fun sameOrigin(a: URL, b: URL) =
        a.protocol == b.protocol && a.host.equals(b.host, ignoreCase = true) && port(a) == port(b)

    private fun port(url: URL) = if (url.port == -1) url.defaultPort else url.port

    private companion object {
        const val MAX_REDIRECTS = 5
        const val CONNECT_TIMEOUT_MS = 15_000

        // Long: a server may first fetch the file from somewhere slower.
        const val READ_TIMEOUT_MS = 45_000
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        val CONTENT_RANGE = Regex("""^bytes (\d+)-\d+/(\d+|\*)$""")
    }
}

/**
 * The answer's code. Android takes a 407 for a proxy's and, without a proxy, fails over it: with a
 * NullPointerException, seen on Android 15, or a ProtocolException. The rest of such an answer can't be read.
 */
@Throws(IOException::class)
internal fun HttpURLConnection.status(): Int = try {
    responseCode
} catch (_: NullPointerException) {
    PROXY_LOGIN
} catch (e: ProtocolException) {
    if ("$PROXY_LOGIN" in e.message.orEmpty()) PROXY_LOGIN else throw e
}

private const val PROXY_LOGIN = 407

/**
 * The address a user typed as a server's root, or null if it isn't one. HTTPS only: the password is
 * in every request. A missing scheme is taken as https, and a login in the address is refused.
 */
fun serverAddress(typed: String): String? {
    val text = typed.trim().let { if ("://" in it) it else "https://$it" }
    val url = try {
        URL(text)
    } catch (_: MalformedURLException) {
        return null
    }
    if (url.protocol != "https" || url.host.isNullOrBlank() || url.host.any { it.isWhitespace() }) return null
    if (url.port != -1 && url.port !in 1..65_535) return null
    if (url.userInfo != null || url.query != null || url.ref != null) return null
    val path = encodePath(decode(url.path)).trim('/')
    val port = if (url.port == -1 || url.port == url.defaultPort) "" else ":${url.port}"
    return "https://${url.host.lowercase()}$port/" + if (path.isEmpty()) "" else "$path/"
}
