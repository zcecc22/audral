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

    // By place, not id: one removed and queued again is a new download of the same file.
    private val taken = Collections.newSetFromMap(ConcurrentHashMap<Location, Boolean>())

    /** Whether the file at [at] is being fetched right now. */
    fun isFetching(at: Location): Boolean = at in taken

    /** Where a download goes, under the download folder. */
    suspend fun pathOf(at: Location): String = safeName(folderOf(at.sourceId)) + "/" + at.path

    /**
     * Runs until none waits, asking for each where it goes: the user may choose another music folder
     * meanwhile. Throws [NoSpace] or [NoFolder] when no download can go on.
     */
    suspend fun run(store: suspend () -> DownloadStore) = coroutineScope {
        repeat(AT_ONCE) {
            launch {
                while (true) {
                    val waiting = downloads.waiting(limit = AT_ONCE * 2)
                    if (waiting.isEmpty()) break
                    val row = waiting.firstOrNull { taken.add(it.location) }
                    if (row == null) {
                        // Others are at work on all of them. More may be queued before they are done.
                        delay(IDLE_MS)
                        continue
                    }
                    try {
                        download(row, store())
                    } finally {
                        // Failed ones are no longer waiting. If the user retries one, it is new.
                        taken.remove(row.location)
                        fetched.update { it - row.id }
                    }
                }
            }
        }
    }

    private suspend fun download(row: DownloadRow, store: DownloadStore) {
        var attempt = 0
        val version = Version()
        // Now: with its server removed, nothing would tell any more where its part is.
        val path = pathOf(row.location)
        while (true) {
            if (!isWanted(row)) {
                // Removed between two attempts: whoever removed it left the part to this one.
                if (downloads.get(row.location) == null) withContext(Dispatchers.IO) { store.deletePart(path) }
                return
            }
            val before = fetched.value[row.id] ?: 0
            try {
                val file = fetch(row, path, store, version)
                // Removed while it was being fetched, or queued in another version: nothing should be left of it,
                // but what was on the phone before is the user's.
                if (isWanted(row)) downloads.setDone(row.id, file.uri)
                else if (file.isNew) withContext(Dispatchers.IO) { store.delete(file.uri) }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSpace) {
                throw e
            } catch (e: NoFolder) {
                throw e
            } catch (_: Removed) {
                return
            } catch (e: IOException) {
                // As long as it gets further each time, it isn't failing.
                if ((fetched.value[row.id] ?: 0) > before) attempt = 0
                val lasting = e is SourceException && !e.isTransient
                attempt++
                // Not the file's fault, and the same for the whole queue: wait for the server instead.
                val away = e is SourceException.Unreachable
                if (!isWanted(row)) continue
                if (lasting || (attempt >= ATTEMPTS && !away)) {
                    return downloads.setFailed(row.id, e.message ?: "The download failed")
                }
                delay(retryPauseMs shl minOf(attempt - 1, ATTEMPTS))
            }
        }
    }

    /** Whether [row] is still what the queue asks for: not removed, nor queued again in another version. */
    private suspend fun isWanted(row: DownloadRow): Boolean =
        downloads.get(row.location).let { it != null && it.id == row.id && it.size == row.size && it.modified == row.modified }

    /** What the server calls the version of the file being fetched. Surer than a listing's date, which nginx rounds to minutes. */
    private class Version(var validator: String? = null)

    private class Removed : IOException()

    /** A whole file; [isNew] if the phone had none before. */
    private class Fetched(val uri: String, val isNew: Boolean)

    private suspend fun fetch(row: DownloadRow, path: String, store: DownloadStore, version: Version): Fetched = withContext(Dispatchers.IO) {
        // Not for a changed file: the row still has the old one's address.
        if (row.size != null && row.documentUri == null) store.find(path, row.size)?.let { return@withContext Fetched(it, isNew = false) }
        val http = http(row.location.sourceId)
        store.part(path, "%08x".format(Locale.ROOT, "${row.size} ${row.modified}".hashCode())).use { part ->
            // More than there should be is another version's.
            if (row.size != null && part.length > row.size) part.clear()
            val ifRange = version.validator ?: row.modified?.let(::httpDate)
            // Without either there is no telling whose part it is.
            if (ifRange == null) part.clear()
            if (row.size == null || part.length < row.size || part.length == 0L) {
                // This says whose part this is: if it is another file by now, the whole of it comes.
                val answer = try {
                    http.get(row.location.path, offset = part.length, ifRange = ifRange)
                } catch (e: SourceException.ServerError) {
                    if (e.code != RANGE_REFUSED || part.length == 0L) throw e
                    // It has nothing from there on: all of it may be here, but only the server can tell.
                    part.clear()
                    http.get(row.location.path)
                }
                answer.use {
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
            Fetched(part.finish(), isNew = row.documentUri == null)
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
                if (!isWanted(row)) {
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
        const val IDLE_MS = 250L
        const val RANGE_REFUSED = 416
        const val CHECK_NS = 1_000_000_000L
    }
}

private val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)

/** A Last-Modified date as servers write it. */
internal fun httpDate(epochMs: Long): String = HTTP_DATE.format(Instant.ofEpochMilli(epochMs))
