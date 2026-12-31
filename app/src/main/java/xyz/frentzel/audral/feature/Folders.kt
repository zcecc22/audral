package xyz.frentzel.audral.feature

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/** Opens Android's folder picker. [onPicked] gets the folder, with access to it kept for good, and its name. */
@Composable
fun rememberFolderPicker(write: Boolean, onPicked: (tree: Uri, name: String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
            try {
                resolver.takePersistableUriPermission(tree, access)
                onPicked(tree, folderName(resolver, tree))
            } catch (_: SecurityException) {
                // Some apps' folders can only be read, or only for now.
                Toast.makeText(context, "Android gives no lasting access to this folder. Choose another", Toast.LENGTH_LONG).show()
            }
        }
    }
    return {
        try {
            launcher.launch(null)
        } catch (_: ActivityNotFoundException) {
            // A phone without a file manager: there is nothing to pick from.
        }
    }
}

fun folderName(resolver: ContentResolver, tree: Uri): String {
    val id = DocumentsContract.getTreeDocumentId(tree)
    val name = try {
        resolver.query(
            DocumentsContract.buildDocumentUriUsingTree(tree, id),
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: RuntimeException) {
        null // Withdrawn access, or a provider that is gone.
    }
    return name ?: id.substringAfterLast('/').substringAfterLast(':').ifEmpty { "Folder" }
}
