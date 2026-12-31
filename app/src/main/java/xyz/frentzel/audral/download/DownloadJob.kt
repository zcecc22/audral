package xyz.frentzel.audral.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import xyz.frentzel.audral.MainActivity
import xyz.frentzel.audral.R
import xyz.frentzel.audral.appContainer
import xyz.frentzel.audral.ui.formatBytes

/** Runs the download queue as a transfer the user asked for: Android lets it go on with the screen off, for as long as it takes. */
class DownloadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = HashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val downloads = appContainer.downloads
        // Android ends a job of this kind that doesn't show itself at once.
        show(params, notification("Starting", null))
        val onMetered = DownloadManager.JOBS[params.jobId] ?: false
        val before = running[params.jobId]
        running[params.jobId] = scope.launch {
            before?.cancelAndJoin()
            val shown = launch {
                while (true) {
                    show(params, describe(downloads.all.first().filter { it.onMetered == onMetered }, downloads.runner.progress.value))
                    delay(1_000)
                }
            }
            try {
                downloads.runner.run(downloads.store() ?: throw NoFolder(), onMetered)
            } catch (e: IOException) {
                downloads.pause(e.message)
            }
            shown.cancel()
            jobFinished(params, false)
            // One queued in the last moment found this job still there, and counted on it.
            appContainer.scope.launch {
                delay(1_000)
                downloads.schedule()
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running[params.jobId]?.cancel()
        if (params.stopReason == JobParameters.STOP_REASON_USER) {
            appContainer.downloads.pause()
            return false
        }
        // Cancelled by the app itself, or the network went: then it goes on when there is one again.
        return params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show(params: JobParameters, notification: Notification) =
        setNotification(params, NOTIFICATIONS + params.jobId, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)

    private fun describe(rows: List<DownloadRow>, fetched: Map<Long, Long>): Notification {
        val waiting = rows.filter { it.state == DownloadState.WAITING }
        val left = waiting.sumOf { ((it.size ?: 0) - (fetched[it.id] ?: 0)).coerceAtLeast(0) }
        val files = if (waiting.size == 1) "1 file" else "${waiting.size} files"
        return notification("$files left, ${formatBytes(left)}", waiting.firstOrNull { it.id in fetched }?.location?.name)
    }

    private fun notification(title: String, text: String?): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_audral)
        .setContentTitle(title)
        .setContentText(text)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 1,
                Intent(this, MainActivity::class.java).setAction(MainActivity.SHOW_DOWNLOADS),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private companion object {
        const val CHANNEL = "downloads"
        const val NOTIFICATIONS = 100
    }
}
