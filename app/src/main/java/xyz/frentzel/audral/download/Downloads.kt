package xyz.frentzel.audral.download

import java.io.Closeable
import java.io.IOException
import xyz.frentzel.audral.source.Location

enum class DownloadState { WAITING, DONE, FAILED }

/** One file to take offline, or taken. [documentUri] is where it is once DONE. */
data class DownloadRow(
    val id: Long,
    val location: Location,
    val size: Long?,
    val modified: Long?,
    val state: DownloadState,
    val documentUri: String?,
    val error: String?,
    /** Whether it may use a metered network, or waits for one that isn't. */
    val onMetered: Boolean = false,
)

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
class NoSpace(cause: Throwable?) : IOException("There is no space left in the download folder", cause)

/** The download folder is gone, or Android withdrew access to it. */
class NoFolder : IOException("Audral can't write to the download folder. Choose it again in Settings")
