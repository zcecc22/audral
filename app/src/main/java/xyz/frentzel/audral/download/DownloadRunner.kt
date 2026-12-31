package xyz.frentzel.audral.download

import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.core.db.DownloadDao
import xyz.frentzel.audral.source.Download
import xyz.frentzel.audral.source.Http
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.SourceException

/**
 * Works through the waiting downloads, two at a time. Cancelling it is how it stops: what was fetched
 * so far stays in the part file, and the next run goes on from there.
 */
class DownloadRunner(
    private val downloads: DownloadDao,
    private val http: suspend (sourceId: Long) -> Http,
    /** The folder a server's files go to, under the download folder. */
    private val folderOf: suspend (sourceId: Long) -> String,
    private val retryPauseMs: Long = 2_000,
) {
    private val fetched = MutableStateFlow<Map<Long, Long>>(emptyMap())

    /** Bytes so far of the downloads under way, by [DownloadRow.id]. */
    val progress: StateFlow<Map<Long, Long>> = fetched

    private val taken = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    /** Whether the download [id] is being fetched right now. */
    fun isFetching(id: Long): Boolean = id in taken

    /** Where a download goes, under the download folder. */
    suspend fun pathOf(at: Location): String = safeName(folderOf(at.sourceId)) + "/" + at.path

    /** Runs until nothing waits. Throws [NoSpace] or [NoFolder] when no download can go on. */
    suspend fun run(store: DownloadStore) = one.withLock { fetchAll(store) }

    /** Android can start a new job before the old one has let go: never two on the same files. */
    private val one = Mutex()

    private suspend fun fetchAll(store: DownloadStore) = coroutineScope {
        repeat(AT_ONCE) {
            launch {
                while (true) {
                    val row = downloads.waiting(limit = AT_ONCE).firstOrNull { taken.add(it.id) } ?: break
                    try {
                        download(row, store)
                    } finally {
                        // Failed ones are no longer waiting. If the user retries one, it is new.
                        taken.remove(row.id)
                        fetched.update { it - row.id }
                    }
                }
            }
        }
    }

    private suspend fun download(row: DownloadRow, store: DownloadStore) {
        var attempt = 0
        val version = Version()
        while (true) {
            val before = fetched.value[row.id] ?: 0
            try {
                val uri = fetch(row, store, version)
                // Removed while it was being fetched: then nothing should be left of it.
                if (downloads.get(row.location)?.id == row.id) downloads.setDone(row.id, uri)
                else withContext(Dispatchers.IO) { store.delete(uri) }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSpace) {
                throw e
            } catch (e: NoFolder) {
                throw e
            } catch (e: Removed) {
                return
            } catch (e: IOException) {
                // As long as it gets further each time, it isn't failing.
                if ((fetched.value[row.id] ?: 0) > before) attempt = 0
                val lasting = e is SourceException && !e.isTransient
                attempt++
                // Not the file's fault, and the same for the whole queue: wait for the server instead.
                val away = e is SourceException.Unreachable
                if (lasting || (attempt >= ATTEMPTS && !away)) {
                    return downloads.setFailed(row.id, e.message ?: "The download failed")
                }
                delay(retryPauseMs shl minOf(attempt - 1, ATTEMPTS))
            }
        }
    }

    /** What the server calls the version of the file being fetched. Surer than a listing's date, which nginx rounds to minutes. */
    private class Version(var validator: String? = null)

    private class Removed : IOException()

    private suspend fun fetch(row: DownloadRow, store: DownloadStore, version: Version): String = withContext(Dispatchers.IO) {
        val path = pathOf(row.location)
        // Not for a changed file: the row still has the old one's address.
        if (row.size != null && row.documentUri == null) store.find(path, row.size)?.let { return@withContext it }
        val http = http(row.location.sourceId)
        store.part(path).use { part ->
            // More than there should be is another version's.
            if (row.size != null && part.length > row.size) part.clear()
            val ifRange = version.validator ?: row.modified?.let(::httpDate)
            // Without either there is no telling whose part it is.
            if (ifRange == null) part.clear()
            if (row.size == null || part.length < row.size || part.length == 0L) {
                // This says whose part this is: if it is another file by now, the whole of it comes.
                http.get(row.location.path, offset = part.length, ifRange = ifRange).use { answer ->
                    version.validator = answer.validator
                    // Reading blocks: closing the connection is what makes a cancelled read return.
                    val watcher = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            answer.abort()
                        }
                    }
                    copy(row, answer, part)
                    watcher.cancel()
                }
            }
            part.finish()
        }
    }

    private suspend fun copy(row: DownloadRow, answer: Download, part: DownloadStore.Part) {
        val total = answer.total ?: row.size
        if (row.size != null && total != row.size) {
            part.clear()
            throw SourceException.Changed()
        }
        if (answer.offset != part.length) part.clear()
        val buffer = ByteArray(128 * 1024)
        var checked = System.nanoTime()
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = answer.body.read(buffer)
            if (count < 0) break
            part.append(buffer, count)
            fetched.update { it + (row.id to part.length) }
            val now = System.nanoTime()
            if (now - checked > CHECK_NS) {
                checked = now
                if (downloads.get(row.location)?.id != row.id) {
                    part.discard()
                    throw Removed()
                }
            }
        }
        if (total != null && part.length != total) throw IOException("The connection was cut")
    }

    private companion object {
        const val AT_ONCE = 2
        const val ATTEMPTS = 5
        const val CHECK_NS = 1_000_000_000L
    }
}

private val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)

/** A Last-Modified date as servers write it. */
internal fun httpDate(epochMs: Long): String = HTTP_DATE.format(Instant.ofEpochMilli(epochMs))
