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
import androidx.compose.foundation.lazy.LazyListScope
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import xyz.frentzel.audral.ui.design.AlertDialog
import xyz.frentzel.audral.ui.design.EmptyNote
import xyz.frentzel.audral.ui.design.MachineText
import xyz.frentzel.audral.ui.design.ScreenScaffold
import xyz.frentzel.audral.ui.design.destructiveButtonColors
import xyz.frentzel.audral.ui.formatBytes

data class DownloadsState(
    val rows: List<DownloadRow>?,
    val fetched: Map<Long, Long> = emptyMap(),
    val paused: Boolean = false,
    val notice: String? = null,
    val waitsForNetwork: String? = null,
)

@Composable
fun DownloadsScreen(container: AppContainer, back: () -> Unit) {
    val downloads = container.downloads
    val rows by downloads.all.collectAsState(null)
    val fetched by downloads.runner.progress.collectAsState()
    val paused by container.prefs.downloadsPaused.collectAsState()
    val notice by downloads.notice.collectAsState()
    val network by container.connectivity.state.collectAsState()
    // The app's scope: deleting a hundred files should go on when the screen is left.
    val scope = container.scope
    DownloadsContent(
        DownloadsState(
            rows, fetched, paused, notice,
            waitsForNetwork = when {
                network == NetworkState.OFFLINE -> "Waiting for a network"
                network == NetworkState.METERED && rows.orEmpty().none { it.state == DownloadState.WAITING && it.onMetered } -> "Waiting for Wi-Fi"
                else -> null
            },
        ),
        back,
        pause = { downloads.pause() },
        resume = { scope.launch { downloads.resume() } },
        retry = { scope.launch { downloads.retryFailed() } },
        remove = { scope.launch { downloads.remove(it) } },
    )
}

@Composable
internal fun DownloadsContent(
    state: DownloadsState,
    back: () -> Unit,
    pause: () -> Unit,
    resume: () -> Unit,
    retry: () -> Unit,
    remove: (List<DownloadRow>) -> Unit,
) {
    var deleting by remember { mutableStateOf<List<DownloadRow>?>(null) }
    val rows = state.rows.orEmpty()
    val waiting = rows.filter { it.state == DownloadState.WAITING }
    val failed = rows.filter { it.state == DownloadState.FAILED }
    val done = rows.filter { it.state == DownloadState.DONE }
    ScreenScaffold("Downloads", back) { padding ->
        if (state.rows?.isEmpty() == true) return@ScreenScaffold EmptyNote(
            "Hold a folder on a server to select it, then download it to play without a network.", Modifier.padding(padding),
        )
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (waiting.isNotEmpty()) {
                val left = waiting.sumOf { ((it.size ?: 0) - (state.fetched[it.id] ?: 0)).coerceAtLeast(0) }
                section(
                    "${waiting.size} left, ${formatBytes(left)}",
                    note = if (state.paused) state.notice ?: "Paused" else state.waitsForNetwork,
                    action = if (state.paused) "Resume" to resume else "Pause" to pause,
                )
                files(waiting.sortedByDescending { it.id in state.fetched }, state.fetched) { remove(listOf(it)) }
            }
            if (failed.isNotEmpty()) {
                section("${failed.size} failed", null, "Try Again" to retry)
                files(failed, emptyMap()) { remove(listOf(it)) }
            }
            if (done.isNotEmpty()) {
                section("${done.size} on this phone, ${formatBytes(done.sumOf { it.size ?: 0 })}", null, "Delete All" to { deleting = done })
                files(done, emptyMap()) { deleting = listOf(it) }
            }
        }
    }
    deleting?.let { gone ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (gone.size == 1) "Delete from this phone?" else "Delete ${gone.size} files from this phone?") },
            text = { Text(if (gone.size == 1) gone.first().location.name else "They stay on the server.") },
            confirmButton = {
                TextButton({
                    remove(gone)
                    deleting = null
                }, colors = destructiveButtonColors()) { Text("Delete") }
            },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
        )
    }
}

private fun LazyListScope.section(title: String, note: String?, action: Pair<String, () -> Unit>) = item {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
        }
        TextButton(action.second) { Text(action.first) }
    }
}

private fun LazyListScope.files(rows: List<DownloadRow>, fetched: Map<Long, Long>, onRemove: (DownloadRow) -> Unit) = items(rows, key = { it.id }) { row ->
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp), Arrangement.spacedBy(2.dp)) {
            Text(row.location.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodyMedium)
            val folder = row.location.parent.path
            if (folder.isNotEmpty()) Text(folder, maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            row.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
            val size = row.size
            val bytes = fetched[row.id]
            if (bytes != null && size != null && size > 0) LinearProgressIndicator({ bytes.toFloat() / size }, Modifier.fillMaxWidth().padding(vertical = 2.dp))
        }
        row.size?.let { MachineText(formatBytes(it), color = colors.onSurfaceVariant) }
        IconButton({ onRemove(row) }) {
            if (row.state == DownloadState.DONE) Icon(painterResource(R.drawable.ic_sym_delete), "Delete", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            else Icon(painterResource(R.drawable.ic_sym_close), "Remove", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
    }
}
