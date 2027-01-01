package xyz.frentzel.audral.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.core.db.DownloadDao
import xyz.frentzel.audral.core.prefs.Prefs
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Library
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.isAudio
import xyz.frentzel.audral.source.isCover

/** What a selection comes to, before any of it is queued. */
data class DownloadPlan(
    val files: List<Pair<Location, Entry>>,
    /** How many of the selected files are on the phone already. */
    val alreadyHere: Int,
    /** Bytes to fetch, not counting files the server gave no size for. */
    val bytes: Long,
    val unknownSizes: Int,
    /** Free space where they go, if known. */
    val free: Long?,
)

/** The download queue: plans, queues, and has Android run [DownloadJob] while anything waits. */
class DownloadManager(
    private val context: Context,
    private val library: Library,
    private val rows: DownloadDao,
    private val prefs: Prefs,
    val runner: DownloadRunner,
) {
    val all: Flow<List<DownloadRow>> = rows.observeAll()

    private val stopped = MutableStateFlow<String?>(null)
    private val choosing = Mutex()
    private var store: Pair<String, DownloadStore>? = null

    /** Why the queue paused by itself, such as a full phone. */
    val notice: StateFlow<String?> = stopped

    suspend fun plan(selection: List<Pair<Location, Entry>>): DownloadPlan {
        val files = library.walk(selection) { isAudio(it) || isCover(it) }
        val copies = library.onPhone(files)
        val known = files.mapNotNull { (at, _) -> rows.get(at) }.associateBy { it.location }
        val missing = files.filter { (at, entry) -> copies[at]?.let { isCurrent(it, entry, known[at]) } != true }
        // Deleted with another app. Left as done, they would not be fetched again.
        rows.remove(missing.mapNotNull { (at, _) -> known[at]?.takeIf { row -> row.state == DownloadState.DONE && at !in copies }?.id })
        return DownloadPlan(
            files = missing,
            alreadyHere = files.size - missing.size,
            bytes = missing.sumOf { it.second.size ?: 0 },
            unknownSizes = missing.count { it.second.size == null },
            free = library.musicFolders().firstOrNull()?.let { withContext(Dispatchers.IO) { freeSpace(it.root.toUri()) } },
        )
    }

    /**
     * Whether [copy] needs no fetching. One of the same size may be another version, which only [row] can tell.
     * One fetched in this version but of another size was edited on the phone, as its tags: that is kept.
     */
    private fun isCurrent(copy: Copy, entry: Entry, row: DownloadRow?): Boolean = when (row?.state) {
        DownloadState.DONE -> row.size == entry.size && row.modified == entry.modified
        else -> (entry.size == null || copy.size == entry.size) && row?.documentUri == null
    }

    suspend fun enqueue(plan: DownloadPlan) {
        rows.enqueue(plan.files)
        resume()
    }

    /** Tries all that failed again, or the one with [id]. */
    suspend fun retryFailed(id: Long? = null) {
        rows.retryFailed(id)
        resume()
    }

    fun pause(because: String? = null) {
        stopped.value = because
        prefs.setDownloadsPaused(true)
        scheduler().cancel(JOB)
    }

    suspend fun resume() {
        stopped.value = null
        prefs.setDownloadsPaused(false)
        schedule()
    }

    /**
     * Has the waiting downloads run as soon as the network allows. Android starts such a job only for an
     * app on screen, so this is also called whenever Audral opens: after a restart of the phone nothing
     * else brings the queue back.
     */
    suspend fun schedule() {
        val scheduler = scheduler()
        OLD_JOBS.forEach(scheduler::cancel)
        if (prefs.downloadsPaused.value || rows.waiting(limit = 1).isEmpty()) return
        // Scheduling it again would stop the one running.
        if (scheduler.getPendingJob(JOB) != null) return
        val network = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            // There unless taken away, and then nothing would run while a VPN is on.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        scheduler.schedule(
            JobInfo.Builder(JOB, ComponentName(context, DownloadJob::class.java))
                .setUserInitiated(true)
                .setRequiredNetwork(network)
                .build(),
        )
    }

    private fun scheduler() = context.getSystemService(JobScheduler::class.java)

    /** Drops [gone], which are not done, and what was fetched of them. */
    suspend fun remove(gone: List<DownloadRow>) {
        rows.remove(gone.map { it.id })
        val stores = library.stores()
        withContext(Dispatchers.IO) {
            for (row in gone) for (store in stores) {
                try {
                    // One being fetched is cleaned up by the runner, which still has it open.
                    if (!runner.isFetching(row.location)) store.deletePart(runner.pathOf(row.location))
                } catch (_: IOException) {
                    // Out of reach, like an SD card taken out.
                }
            }
        }
    }

    /** Removes [source], and what was fetched of its downloads that aren't done: later nobody would know where that is. */
    suspend fun removeSource(source: Source) {
        remove(rows.observeAll().first().filter { it.location.sourceId == source.id && it.state != DownloadState.DONE })
        library.remove(source)
    }

    /** Takes the done ones, or the one with [id], off the list. Their files stay. */
    suspend fun clearDone(id: Long? = null) = rows.clearDone(id)

    /** The music folder downloads go to. */
    suspend fun store(): DownloadStore? = choosing.withLock {
        val root = library.musicFolders().firstOrNull()?.root ?: return null
        // The same one for as long as it is the same folder: two at work in a new album would each create it.
        (store?.takeIf { it.first == root } ?: (root to DocumentStore(context.contentResolver, root.toUri()))).also { store = it }.second
    }

    /** Works for the phone's own storage and cards, whose document ids start with the volume's name. */
    private fun freeSpace(tree: Uri): Long? {
        val volume = DocumentsContract.getTreeDocumentId(tree).substringBefore(':', "")
        val directory = if (volume == "primary") Environment.getExternalStorageDirectory()
        else context.getSystemService(StorageManager::class.java).storageVolumes.find { it.uuid == volume }?.directory
        return try {
            directory?.let { StatFs(it.path).availableBytes }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val JOB = 2

        /** Those of up to 0.1.2, and of 0.1.3 for Wi-Fi only. */
        val OLD_JOBS = listOf(1, 3)
    }
}
