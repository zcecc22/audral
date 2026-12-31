package xyz.frentzel.audral.feature.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.R
import xyz.frentzel.audral.core.net.NetworkState
import xyz.frentzel.audral.download.DownloadRow
import xyz.frentzel.audral.download.DownloadState
import xyz.frentzel.audral.ui.design.EmptyNote
import xyz.frentzel.audral.ui.design.ScreenScaffold
import xyz.frentzel.audral.ui.formatBytes

data class DownloadsState(
    val rows: List<DownloadRow>?,
    val fetched: Map<Long, Long> = emptyMap(),
    val paused: Boolean = false,
    val notice: String? = null,
    val isOffline: Boolean = false,
)

@Composable
fun DownloadsScreen(container: AppContainer, back: () -> Unit) {
    val downloads = container.downloads
    val rows by downloads.all.collectAsState(null)
    val fetched by downloads.runner.progress.collectAsState()
    val paused by container.prefs.downloadsPaused.collectAsState()
    val notice by downloads.notice.collectAsState()
    val network by container.connectivity.state.collectAsState()
    // The app's scope: what was started goes on when the screen is left.
    val scope = container.scope
    DownloadsContent(
        DownloadsState(
            rows, fetched, paused, notice,
            isOffline = network == NetworkState.OFFLINE,
        ),
        back,
        pause = { downloads.pause() },
        resume = { scope.launch { downloads.resume() } },
        retry = { scope.launch { downloads.retryFailed(it?.id) } },
        remove = { scope.launch { if (it.state == DownloadState.DONE) downloads.clearDone(it.id) else downloads.remove(listOf(it)) } },
        clear = { scope.launch { downloads.clearDone() } },
    )
}

/** One list, as in a web browser: every file says how it is doing, and leaves the list when told to. */
@Composable
internal fun DownloadsContent(
    state: DownloadsState,
    back: () -> Unit,
    pause: () -> Unit,
    resume: () -> Unit,
    /** The one, or all that failed. */
    retry: (DownloadRow?) -> Unit,
    remove: (DownloadRow) -> Unit,
    clear: () -> Unit,
) {
    val rows = remember(state.rows, state.fetched.keys) {
        state.rows.orEmpty().sortedWith(
            compareBy<DownloadRow> {
                when (it.state) {
                    DownloadState.WAITING -> if (it.id in state.fetched) 0 else 2
                    DownloadState.FAILED -> 1
                    DownloadState.DONE -> 3
                }
            }.thenBy { if (it.state == DownloadState.DONE) -it.id else it.id },
        )
    }
    val waiting = rows.filter { it.state == DownloadState.WAITING }
    val failed = rows.count { it.state == DownloadState.FAILED }
    ScreenScaffold("Downloads", back, actions = {
        if (rows.any { it.state == DownloadState.DONE }) TextButton(clear) { Text("Clear List") }
    }) { padding ->
        if (state.rows?.isEmpty() == true) return@ScreenScaffold EmptyNote(
            "Hold a folder on a server to select it, then download it to play without a network.", Modifier.padding(padding),
        )
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (waiting.isNotEmpty()) item(key = "waiting") {
                val left = waiting.sumOf { ((it.size ?: 0) - (state.fetched[it.id] ?: 0)).coerceAtLeast(0) }
                val note = when {
                    state.paused -> state.notice ?: "Paused"
                    state.isOffline -> "Waiting for a network"
                    else -> null
                }
                Summary("${waiting.size} left, ${formatBytes(left)}", note, if (state.paused) "Resume" else "Pause", if (state.paused) resume else pause)
            }
            if (failed > 1) item(key = "failed") { Summary("$failed failed", null, "Retry All") { retry(null) } }
            items(rows, key = { it.id }) { row -> FileRow(row, state.fetched[row.id], state.paused, { retry(row) }, { remove(row) }) }
        }
    }
}

@Composable
private fun Summary(title: String, note: String?, action: String, onAction: () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onAction) { Text(action) }
    }

@Composable
private fun FileRow(row: DownloadRow, fetched: Long?, paused: Boolean, onRetry: () -> Unit, onRemove: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val size = row.size
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 6.dp), Arrangement.spacedBy(2.dp)) {
            Text(row.location.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodyMedium)
            val status = when {
                row.state == DownloadState.FAILED -> row.error ?: "The download failed"
                row.state == DownloadState.DONE -> listOfNotNull("Done", size?.let(::formatBytes)).joinToString(", ")
                fetched != null -> formatBytes(fetched) + size?.let { " of ${formatBytes(it)}" }.orEmpty()
                else -> listOfNotNull(if (paused) "Paused" else "Waiting", size?.let(::formatBytes)).joinToString(", ")
            }
            Text(
                status, maxLines = if (row.state == DownloadState.FAILED) 3 else 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                color = when (row.state) {
                    DownloadState.FAILED -> colors.error
                    DownloadState.DONE -> colors.primary
                    DownloadState.WAITING -> colors.onSurfaceVariant
                },
            )
            if (fetched != null && size != null && size > 0) LinearProgressIndicator({ fetched.toFloat() / size }, Modifier.fillMaxWidth().padding(vertical = 2.dp))
        }
        if (row.state == DownloadState.FAILED) IconButton(onRetry) { Icon(painterResource(R.drawable.ic_sym_retry), "Retry", Modifier.size(20.dp), tint = colors.onSurface) }
        IconButton(onRemove) {
            val what = if (row.state == DownloadState.WAITING) "Cancel" else "Remove from list"
            Icon(painterResource(R.drawable.ic_sym_close), what, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
    }
}
