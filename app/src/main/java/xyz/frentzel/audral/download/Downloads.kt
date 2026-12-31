package xyz.frentzel.audral.download

import java.io.Closeable
import java.io.IOException
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location

enum class DownloadState { WAITING, DONE, FAILED }

/**
 * One file to take offline, or taken. [documentUri] is where it was written once DONE: the user may have
 * deleted it since. What is on the phone, only the music folders tell (see [OnPhone]).
 */
data class DownloadRow(
    val id: Long,
    val location: Location,
    val size: Long?,
    val modified: Long?,
    val state: DownloadState,
    val documentUri: String?,
    val error: String?,
)

/** A file or folder in a music folder. */
class Copy(val uri: String, val isFolder: Boolean, val size: Long)

/** What a music folder has of one folder of a server, as it is there now, by [key] of the name. */
class OnPhone(internal val copies: Map<String, Copy> = emptyMap()) {
    fun find(entry: Entry): Copy? = key(safeName(entry.name)).let { copies[it] ?: copies[withoutDots(it)] }?.takeIf { it.isFolder == entry.isFolder }
    operator fun contains(entry: Entry): Boolean = find(entry) != null
}

/** Android's storage doesn't tell upper case from lower: "Live" is there if "live" is. */
internal fun key(name: String) = name.lowercase()

/** A name as an SD card's file system keeps it. */
internal fun withoutDots(name: String) = name.trimEnd('.')

/** Where downloaded files go. Blocking. */
interface DownloadStore {
    /** The URI of a whole file already at [path], if its size is [size]. */
    @Throws(IOException::class)
    fun find(path: String, size: Long): String?

    /**
     * The unfinished file for [version] of [path], as an earlier attempt left it or empty. One of another
     * version is deleted: going on with it would make a mix of two files.
     */
    @Throws(IOException::class)
    fun part(path: String, version: String): Part

    @Throws(IOException::class)
    fun delete(uri: String)

    /** Deletes the unfinished file for [path], of any version, if there is one. */
    @Throws(IOException::class)
    fun deletePart(path: String)

    interface Part : Closeable {
        val length: Long

        /** Starts over. */
        fun clear()
        fun append(bytes: ByteArray, count: Int)

        /** Closes and deletes it. */
        fun discard()

        /** Makes it the whole file, replacing an older one, and returns its URI. Closes it. */
        fun finish(): String
    }
}

/** The phone is out of space. */
class NoSpace(cause: Throwable?) : IOException("There is no space left in the music folder", cause)

/** The music folder is gone, or Android withdrew access to it. */
class NoFolder : IOException("Audral can't write to the music folder. Add it again in Settings")
