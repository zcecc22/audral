package xyz.frentzel.audral.source

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Files being streamed, on disk. A stream fetches its whole file as fast as the server gives it, so
 * a track in play soon no longer needs the network, and a long pause holds no connection open. Whole
 * files stay for next time, the least recently played going first once there are more than [maxBytes].
 */
class StreamCache(private val dir: File, private val maxBytes: Long = 1L shl 30) {
    private val inUse = HashSet<File>()
    private val streams = HashMap<File, RemoteStream>()

    init {
        dir.mkdirs()
        // Left by a process that ended mid-stream.
        dir.listFiles { file -> file.name.endsWith(PARTIAL) }?.forEach(File::delete)
    }

    /** Whoever opens a file that is being streamed already shares that stream. */
    @Throws(IOException::class)
    fun open(http: Http, path: String, entry: Entry): ByteSource {
        val file = File(dir, name(http, path, entry))
        synchronized(this) {
            streams[file]?.reader()?.let { return it }
            if (file.exists()) return whole(file)
            // Android's "Clear cache" takes the folder too.
            dir.mkdirs()
            val partial = try {
                File.createTempFile("stream", PARTIAL, dir)
            } catch (e: IOException) {
                throw SourceException.PhoneFull(e)
            }
            val stream = RemoteStream(http, path, entry.size, partial, { keep(partial, file) }, { release(it, partial, file) })
            streams[file] = stream
            return stream.reader()!!
        }
    }

    /** The file, if all of it is here already. */
    @Synchronized
    fun kept(http: Http, path: String, entry: Entry): ByteSource? {
        val file = File(dir, name(http, path, entry))
        streams[file]?.reader()?.let { if (it.isComplete) return it else it.close() }
        return if (file.exists()) whole(file) else null
    }

    private fun whole(file: File): ByteSource {
        file.setLastModified(System.currentTimeMillis())
        inUse += file
        return WholeFile(file)
    }

    // The file stays open across this: a new name on disk doesn't disturb whoever is reading it.
    @Synchronized
    private fun keep(partial: File, file: File) {
        if (partial.renameTo(file)) inUse += file
        trim()
    }

    @Synchronized
    private fun release(stream: RemoteStream, partial: File, file: File) {
        partial.delete()
        if (streams.remove(file, stream)) inUse -= file
        trim()
    }

    private fun trim() {
        val files = dir.listFiles { file -> !file.name.endsWith(PARTIAL) }.orEmpty().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) return
            if (file in inUse) continue
            total -= file.length()
            file.delete()
        }
    }

    /** Size and date are part of the name: a file that changed on the server is another file here. */
    private fun name(http: Http, path: String, entry: Entry): String =
        MessageDigest.getInstance("SHA-256")
            .digest("${http.base}\n$path\n${entry.size}\n${entry.modified}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    private inner class WholeFile(private val file: File) : ByteSource {
        private val access = RandomAccessFile(file, "r")
        override val size = access.length()
        override val isComplete get() = true
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
            access.channel.read(ByteBuffer.wrap(buffer, offset, length), position)

        override fun close() {
            access.close()
            synchronized(this@StreamCache) { inUse -= file }
        }
    }

    private companion object {
        const val PARTIAL = ".partial"
    }
}

/**
 * One file on its way from the server into [file]. A thread fetches from where it is read to the end,
 * then what was skipped. A read of something not there yet waits, moving the fetch there unless it is
 * about to arrive anyway. The stream ends when its last [reader] is closed.
 */
internal class RemoteStream(
    private val http: Http,
    private val path: String,
    knownSize: Long?,
    file: File,
    private val onComplete: () -> Unit,
    private val onClose: (RemoteStream) -> Unit,
    /** How long to go on trying a server that stopped answering. */
    private val patienceMs: Long = 60_000,
) {
    private val access = RandomAccessFile(file, "rw")
    private val lock = Object()

    // All below: under lock.
    private val filled = Ranges()
    private var total: Long? = knownSize
    private var validator: String? = null
    private var wholeFileOnly = false
    private var fetchAt = 0L
    private val waiting = ArrayDeque<Long>()
    private var readers = 0
    private var failure: IOException? = null
    private var closed = false

    /** Something came since the last failure. */
    private var gotFurther = false
    private var connection: Download? = null

    /** The connection was closed on purpose, to fetch from elsewhere. */
    private var moved = false

    init {
        thread(name = "stream", isDaemon = true) { run() }
    }

    /** Another reader of the same bytes, or null if the stream has ended or given up. */
    fun reader(): ByteSource? = synchronized(lock) {
        if (closed || failure != null) return null
        readers++
        Reader()
    }

    private inner class Reader : ByteSource {
        private var done = false // under lock

        /** Waits for the server's first answer, if its index didn't give the size. */
        override val size: Long
            get() = synchronized(lock) {
                while (total == null) await()
                total!!
            }

        override val isComplete: Boolean
            get() = synchronized(lock) { total?.let { filled.covers(0, it) } == true }

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val end = synchronized(lock) { waitFor(position) } ?: return -1
            return access.channel.read(ByteBuffer.wrap(buffer, offset, minOf(length.toLong(), end - position).toInt()), position)
        }

        /** Where the bytes from [position] on end for now; null past the file's end. */
        private fun waitFor(position: Long): Long? {
            var queued = false
            try {
                while (true) {
                    if (done) throw IOException("closed")
                    total?.let { if (position >= it) return null }
                    filled.endOf(position)?.let { return it }
                    if (!queued) {
                        queued = true
                        waiting += position
                        // Soon there anyway, or nowhere else to go: let the fetch run on.
                        val arriving = position in fetchAt..fetchAt + NEAR
                        if (waiting.size == 1 && !arriving && !wholeFileOnly) connection?.let {
                            moved = true
                            it.abort()
                        }
                        lock.notifyAll()
                    }
                    await()
                }
            } finally {
                if (queued) waiting.remove(position)
            }
        }

        private fun await() {
            if (done) throw IOException("closed")
            failure?.let { throw it }
            lock.wait()
        }

        override fun close(): Unit = synchronized(lock) {
            if (done) return
            done = true
            if (--readers == 0) {
                closed = true
                connection?.abort()
            }
            lock.notifyAll()
        }
    }

    private fun run() {
        var firstFailure = 0L
        var pause = 500L
        try {
            while (true) {
                val start = synchronized(lock) {
                    // Closed or not, a whole file is kept.
                    next().also { if (closed && it != null) return }
                }
                if (start == null) return onComplete()
                try {
                    fetch(start)
                } catch (e: IOException) {
                    synchronized(lock) {
                        connection = null
                        if (closed) return@synchronized
                        // Once: it says nothing about how the next request goes.
                        if (moved) return@synchronized run { moved = false }
                        // Patience is for a server that gives nothing, not for one that cuts now and then.
                        if (gotFurther) {
                            gotFurther = false
                            firstFailure = 0L
                            pause = 500L
                        }
                        val now = System.nanoTime() / 1_000_000
                        if (firstFailure == 0L) firstFailure = now
                        val lasting = e is SourceException && !e.isTransient
                        if (lasting || now - firstFailure > patienceMs) {
                            failure = e as? SourceException ?: SourceException.Unreachable(e)
                            lock.notifyAll()
                            return
                        }
                        lock.wait(pause)
                        pause = (pause * 2).coerceAtMost(8_000)
                    }
                }
            }
        } finally {
            synchronized(lock) {
                while (!closed) lock.wait()
            }
            access.close()
            onClose(this)
        }
    }

    /** Where to fetch next: what the reader waits for, then onwards from there, then what was skipped. */
    private fun next(): Long? {
        val size = total ?: return 0L
        val from = waiting.firstOrNull() ?: fetchAt
        val gap = filled.firstGap(from, size) ?: filled.firstGap(0, size)
        return if (wholeFileOnly && gap != null) 0L else gap
    }

    /** Fetches from [start] until the end, or something already here, or the reader needs another place. */
    private fun fetch(start: Long) {
        val answer = http.get(path, offset = start, ifRange = synchronized(lock) { validator })
        synchronized(lock) {
            if (closed) return answer.close()
            // Nothing read yet: the listing was old, and this is how big the file is now.
            if (validator == null && filled.isEmpty && answer.total != null) total = answer.total
            // The size decides too: a server without either header can still be caught changing it.
            val changed = (validator != null && answer.validator != validator) ||
                (total != null && answer.total != null && answer.total != total)
            if (changed) {
                answer.close()
                throw SourceException.Changed()
            }
            if (start > 0 && answer.offset == 0L) wholeFileOnly = true
            validator = answer.validator
            if (total == null) total = answer.total ?: throw SourceException.ServerError(200)
            connection = answer
            moved = false
            fetchAt = answer.offset
            lock.notifyAll()
        }
        answer.use {
            val buffer = ByteArray(64 * 1024)
            var position = answer.offset
            while (true) {
                val count = answer.body.read(buffer)
                synchronized(lock) {
                    if (closed) return
                    if (count > 0) {
                        try {
                            access.seek(position)
                            access.write(buffer, 0, count)
                        } catch (e: IOException) {
                            throw SourceException.PhoneFull(e)
                        }
                        filled.add(position, position + count)
                        position += count
                        fetchAt = position
                        gotFurther = true
                        lock.notifyAll()
                    }
                    val size = total!!
                    val done = count < 0 || position >= size
                    if (done) {
                        connection = null
                        moved = false
                        if (count < 0 && position < size) throw IOException("cut off at $position of $size")
                        return
                    }
                    val wanted = waiting.firstOrNull { filled.endOf(it) == null }
                    val elsewhere = wanted != null && wanted !in position..position + NEAR
                    if (!wholeFileOnly && (elsewhere || filled.endOf(position) != null)) {
                        connection = null
                        moved = false
                        return
                    }
                }
            }
        }
    }

    private companion object {
        /** Reading on this far beats a new request. */
        const val NEAR = 512 * 1024L
    }
}

/** Which bytes of a file are there: separate, sorted `[start, end)` ranges. */
internal class Ranges {
    private val list = ArrayList<LongRange>() // last is inclusive

    val isEmpty: Boolean get() = list.isEmpty()

    fun add(start: Long, end: Long) {
        var from = start
        var to = end - 1
        list.removeAll { range ->
            val touches = range.first <= to + 1 && range.last >= from - 1
            if (touches) {
                from = minOf(from, range.first)
                to = maxOf(to, range.last)
            }
            touches
        }
        list += from..to
        list.sortBy { it.first }
    }

    /** The end of the filled stretch [position] is in, or null. */
    fun endOf(position: Long): Long? = list.firstOrNull { position in it }?.let { it.last + 1 }

    fun firstGap(from: Long, end: Long): Long? = (endOf(from) ?: from).takeIf { it < end }

    fun covers(start: Long, end: Long): Boolean = firstGap(start, end) == null
}
