package xyz.frentzel.audral.feature.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import xyz.frentzel.audral.download.DownloadPlan
import xyz.frentzel.audral.ui.design.AlertDialog
import xyz.frentzel.audral.ui.formatBytes

/** What a download will take, before it is queued. On a metered network, also when. */
@Composable
internal fun DownloadDialog(plan: DownloadPlan, metered: Boolean, onDismiss: () -> Unit, onDownload: (onMetered: Boolean) -> Unit) {
    val tooBig = plan.free != null && plan.bytes > plan.free
    val nothing = plan.files.isEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (nothing) "Nothing to download" else "Download ${count(plan.files.size)}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!nothing) Text(size(plan))
                if (plan.alreadyHere > 0) Text("${count(plan.alreadyHere)} already on this phone")
                if (tooBig) Text("There isn't enough space.", color = MaterialTheme.colorScheme.error)
                if (metered && !nothing) Text("You are on a metered network, such as mobile data.")
            }
        },
        confirmButton = {
            when {
                nothing -> TextButton(onDismiss) { Text("OK") }
                metered -> TextButton({ onDownload(false) }, enabled = !tooBig) { Text("Wait for Wi-Fi") }
                else -> TextButton({ onDownload(false) }, enabled = !tooBig) { Text("Download") }
            }
        },
        dismissButton = {
            if (metered && !nothing) TextButton({ onDownload(true) }, enabled = !tooBig) { Text("Download Now") }
            if (!nothing) TextButton(onDismiss) { Text("Cancel") }
        },
    )
}

private fun count(files: Int) = if (files == 1) "1 file" else "$files files"

private fun size(plan: DownloadPlan): String {
    val free = plan.free?.let { ", ${formatBytes(it)} free" }.orEmpty()
    return when (plan.unknownSizes) {
        0 -> formatBytes(plan.bytes) + free
        plan.files.size -> "The server doesn't say how big they are$free"
        else -> "At least ${formatBytes(plan.bytes)}$free"
    }
}
