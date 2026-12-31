package xyz.frentzel.audral.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.core.db.DownloadDao
import xyz.frentzel.audral.core.prefs.Prefs
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Library
import xyz.frentzel.audral.source.Location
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

    /** Why the queue paused by itself, such as a full phone. */
    val notice: StateFlow<String?> = stopped

    suspend fun plan(selection: List<Pair<Location, Entry>>): DownloadPlan {
        val files = library.walk(selection) { isAudio(it) || isCover(it) }
        val here = files.mapNotNull { (at, entry) ->
            rows.get(at)?.takeIf { it.state == DownloadState.DONE && it.size == entry.size && it.modified == entry.modified }
        }
        val deleted = library.forgetDeleted(here)
        val kept = here.filter { it.id !in deleted }.map { it.location }.toSet()
        val missing = files.filter { (at, _) -> at !in kept }
        return DownloadPlan(
            files = missing,
            alreadyHere = files.size - missing.size,
            bytes = missing.sumOf { it.second.size ?: 0 },
            unknownSizes = missing.count { it.second.size == null },
            free = withContext(Dispatchers.IO) { freeSpace() },
        )
    }

    suspend fun enqueue(plan: DownloadPlan, onMetered: Boolean) {
        rows.enqueue(plan.files, onMetered)
        resume()
    }

    suspend fun retryFailed() {
        rows.retryFailed()
        resume()
    }

    fun pause(because: String? = null) {
        stopped.value = because
        prefs.setDownloadsPaused(true)
        JOBS.keys.forEach(scheduler()::cancel)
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
        scheduler().cancel(OLD_JOB)
        if (prefs.downloadsPaused.value) return
        for ((job, onMetered) in JOBS) if (rows.waiting(limit = 1, onMetered).isNotEmpty()) schedule(job, onMetered)
    }

    private fun schedule(job: Int, onMetered: Boolean) {
        val network = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .apply { if (!onMetered) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            .build()
        val scheduler = scheduler()
        // Scheduling it again would stop the one running.
        if (scheduler.getPendingJob(job) != null) return
        scheduler.schedule(
            JobInfo.Builder(job, ComponentName(context, DownloadJob::class.java))
                .setUserInitiated(true)
                .setRequiredNetwork(network)
                .build(),
        )
    }

    private fun scheduler() = context.getSystemService(JobScheduler::class.java)

    /** Forgets [gone], and deletes those that were downloaded from the phone. */
    suspend fun remove(gone: List<DownloadRow>) {
        rows.remove(gone.map { it.id })
        val store = store() ?: return
        withContext(Dispatchers.IO) {
            for (row in gone) {
                try {
                    row.documentUri?.let(store::delete)
                    // One being fetched is cleaned up by the runner, which still has it open.
                    if (row.state != DownloadState.DONE && !runner.isFetching(row.location)) store.deletePart(runner.pathOf(row.location))
                } catch (_: IOException) {
                    // Out of reach, like an SD card taken out. It is no longer Audral's.
                }
            }
        }
    }

    fun store(): DownloadStore? = prefs.downloadFolder.value?.let { DocumentStore(context.contentResolver, it.toUri()) }

    /** Works for the phone's own storage and cards, whose document ids start with the volume's name. */
    private fun freeSpace(): Long? {
        val tree = prefs.downloadFolder.value?.toUri() ?: return null
        val volume = DocumentsContract.getTreeDocumentId(tree).substringBefore(':', "")
        val directory = if (volume == "primary") Environment.getExternalStorageDirectory()
        else context.getSystemService(StorageManager::class.java).storageVolumes.find { it.uuid == volume }?.directory
        return try {
            directory?.let { StatFs(it.path).availableBytes }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        /**
         * Two jobs, by whether they may use a metered network: Android starts and stops each with the
         * network it needs, so a file that waits for Wi-Fi isn't taken along by one that doesn't.
         */
        val JOBS = mapOf(2 to true, 3 to false)

        /** The only one, for both, up to 0.1.2. */
        private const val OLD_JOB = 1
    }
}
