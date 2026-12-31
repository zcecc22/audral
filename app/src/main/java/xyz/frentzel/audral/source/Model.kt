package xyz.frentzel.audral.source

import java.io.Closeable
import java.io.IOException

enum class SourceKind { LOCAL, SERVER }

/**
 * A place music comes from: a folder picked on the phone ([root] is its document tree URI) or an
 * HTTPS folder index ([root] is its address, ending in a slash). A server's password is not here:
 * only [xyz.frentzel.audral.core.db.SourceDao] and what signs a request ever hold it.
 */
data class Source(
    val id: Long,
    val kind: SourceKind,
    val name: String,
    val root: String,
    val username: String? = null,
)

/** A file or folder as its parent lists it. [size] and [modified] (epoch milliseconds) can be unknown. */
data class Entry(
    val name: String,
    val isFolder: Boolean,
    val size: Long? = null,
    val modified: Long? = null,
)

/**
 * One file or folder of a source. [path] is the names from the source's root joined by slashes, not
 * escaped, with no slash at either end; the root itself is "".
 */
data class Location(val sourceId: Long, val path: String) : java.io.Serializable {
    val name: String get() = path.substringAfterLast('/')
    val parent: Location get() = Location(sourceId, path.substringBeforeLast('/', ""))
    val isRoot: Boolean get() = path.isEmpty()
    fun child(name: String) = Location(sourceId, if (isRoot) name else "$path/$name")
}

/** Lists folders and opens files. Blocking: call it off the main thread. */
interface MusicSource {
    @Throws(IOException::class)
    fun list(path: String): List<Entry>

    @Throws(IOException::class)
    fun open(path: String, entry: Entry): ByteSource
}

/** Random access to one file's bytes, from one reading thread. */
interface ByteSource : Closeable {
    val size: Long

    /** Whether everything is on the phone, so nothing more will be fetched. */
    val isComplete: Boolean

    /** Reads up to [length] bytes at [position], waiting for them if need be; -1 past the end. */
    @Throws(IOException::class)
    fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int

    /** From any thread. A read that is waiting fails. */
    override fun close()
}

/** Why a source couldn't be read, in words for the screen. */
sealed class SourceException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class Offline : SourceException("No network, and this isn't on the phone")
    class SignInFailed : SourceException("The server refused the Username or Password")
    class NotFound : SourceException("Not found: it may have been moved or deleted")
    class NoAccess : SourceException("Audral no longer has access to this folder. Add it again in Settings")
    class Insecure(cause: Throwable) : SourceException("The server's certificate isn't trusted", cause)
    class Redirected : SourceException("The server sent Audral to another address")
    class NotAListing : SourceException("The server didn't answer with a folder listing")
    class Changed : SourceException("The file changed on the server")
    class PhoneFull(cause: Throwable?) : SourceException("There is no space left on the phone", cause)
    class ServerError(val code: Int) : SourceException("The server answered with an error ($code)")
    class Unreachable(cause: Throwable) : SourceException("The server can't be reached", cause)

    /** Trying again later may work. */
    val isTransient: Boolean get() = this is Unreachable || this is Offline || (this is ServerError && (code >= 500 || code == 429))
}
