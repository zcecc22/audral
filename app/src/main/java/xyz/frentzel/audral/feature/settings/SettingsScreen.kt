package xyz.frentzel.audral.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.BuildConfig
import xyz.frentzel.audral.R
import xyz.frentzel.audral.feature.folderName
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.feature.rememberFolderPicker
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.ui.design.AlertDialog
import xyz.frentzel.audral.ui.design.GroupedRow
import xyz.frentzel.audral.ui.design.GroupedSection
import xyz.frentzel.audral.ui.design.MachineText
import xyz.frentzel.audral.ui.design.ScreenScaffold
import xyz.frentzel.audral.ui.design.destructiveButtonColors

/** Where the source of every published version is, as the GPL asks. */
internal const val SOURCE_CODE = "https://github.com/zcecc22/audral"

@Composable
fun SettingsScreen(container: AppContainer, open: (Screen) -> Unit, back: () -> Unit) {
    val sources by container.library.sources.collectAsState(emptyList())
    val folder by container.prefs.downloadFolder.collectAsState()
    val resolver = LocalContext.current.contentResolver
    val downloadName by produceState<String?>(null, folder) {
        value = folder?.let { withContext(Dispatchers.IO) { folderName(resolver, it.toUri()) } }
    }
    val addFolder = rememberFolderPicker(write = false) { tree, name -> container.scope.launch { container.library.addFolder(tree, name) } }
    val pickDownloads = rememberFolderPicker(write = true) { tree, _ -> container.prefs.setDownloadFolder(tree.toString()) }
    SettingsContent(sources, downloadName, open, back, addFolder, pickDownloads, remove = { container.scope.launch { container.library.remove(it) } })
}

@Composable
internal fun SettingsContent(
    sources: List<Source>,
    downloadFolder: String?,
    open: (Screen) -> Unit,
    back: () -> Unit,
    addFolder: () -> Unit,
    pickDownloads: () -> Unit,
    remove: (Source) -> Unit,
) {
    var removing by remember { mutableStateOf<Source?>(null) }
    ScreenScaffold("Settings", back) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            Arrangement.spacedBy(20.dp),
        ) {
            GroupedSection(label = "Folders on this phone") {
                for (source in sources.filter { it.kind == SourceKind.LOCAL }) GroupedRow(source.name, trailing = {
                    IconButton({ removing = source }) { Icon(painterResource(R.drawable.ic_sym_close), "Remove ${source.name}") }
                })
                GroupedRow("Add Folder", titleColor = MaterialTheme.colorScheme.primary, onClick = addFolder)
            }
            GroupedSection(label = "Servers") {
                for (source in sources.filter { it.kind == SourceKind.SERVER }) GroupedRow(
                    source.name, supporting = source.root.removePrefix("https://").removeSuffix("/"), supportingIsMachineText = true,
                    onClick = { open(Screen.Server(source.id)) },
                    trailing = { IconButton({ removing = source }) { Icon(painterResource(R.drawable.ic_sym_close), "Remove ${source.name}") } },
                )
                GroupedRow("Add Server", titleColor = MaterialTheme.colorScheme.primary, onClick = { open(Screen.Server(null)) })
            }
            GroupedSection(label = "Downloads", footer = "What you download from now on goes here. Files already downloaded stay where they are.") {
                GroupedRow("Download folder", supporting = downloadFolder ?: "Not chosen yet", onClick = pickDownloads)
            }
            About()
        }
    }
    removing?.let { source ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${source.name}?") },
            text = {
                Text(
                    if (source.kind == SourceKind.LOCAL) "Its files stay on this phone."
                    else "Downloaded files stay in the download folder, but Audral no longer lists them. Waiting downloads are dropped.",
                )
            },
            confirmButton = {
                TextButton({
                    remove(source)
                    removing = null
                }, colors = destructiveButtonColors()) { Text("Remove") }
            },
            dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun About() {
    val links = LocalUriHandler.current
    var shown by rememberSaveable { mutableStateOf<Int?>(null) }
    fun toggle(text: Int): () -> Unit = { shown = if (shown == text) null else text }
    GroupedSection(
        label = "About",
        footer = "Audral Music Player is free software under the GNU General Public License, version 3, and comes with no warranty.",
    ) {
        GroupedRow("Version", trailing = { MachineText(BuildConfig.VERSION_NAME) })
        GroupedRow("Source code", supporting = SOURCE_CODE.removePrefix("https://"), supportingIsMachineText = true, onClick = { links.openUri(SOURCE_CODE) })
        GroupedRow("Notices", supporting = "What Audral is built with", onClick = toggle(R.raw.notice))
        if (shown == R.raw.notice) LegalText(R.raw.notice)
        GroupedRow("Licence", supporting = "GPLv3, in full", onClick = toggle(R.raw.license))
        if (shown == R.raw.license) LegalText(R.raw.license)
    }
}

@Composable
private fun LegalText(id: Int) {
    val resources = LocalResources.current
    val text = remember(id) { resources.openRawResource(id).use { it.readBytes().decodeToString() } }
    MachineText(text, Modifier.padding(16.dp), maxLines = Int.MAX_VALUE)
}
