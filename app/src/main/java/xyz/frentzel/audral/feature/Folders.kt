package xyz.frentzel.audral.feature

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import xyz.frentzel.audral.source.folderName

/** Opens Android's folder picker, at a folder if given one. [onPicked] gets the folder, with access to it kept for good, and its name. */
@Composable
fun rememberFolderPicker(onPicked: (tree: Uri, name: String) -> Unit): (at: Uri?) -> Unit {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            try {
                try {
                    // To write as well: downloads go to a music folder.
                    resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // Some apps' folders can only be read.
                    resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                onPicked(tree, folderName(resolver, tree))
            } catch (_: SecurityException) {
                // Or only for now.
                Toast.makeText(context, "Android gives no lasting access to this folder. Choose another", Toast.LENGTH_LONG).show()
            }
        }
    }
    return { at ->
        try {
            launcher.launch(at?.let { DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it)) })
        } catch (_: ActivityNotFoundException) {
            // A phone without a file manager: there is nothing to pick from.
        }
    }
}
