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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.BuildConfig
import xyz.frentzel.audral.R
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.feature.rememberFolderPicker
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.source.musicFolders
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
    val default by container.prefs.defaultFolder.collectAsState()
    val addFolder = rememberFolderPicker { tree, name -> container.scope.launch { container.library.addFolder(tree, name) } }
    SettingsContent(
        sources, musicFolders(sources, default).firstOrNull(), open, back,
        addFolder = { addFolder(null) },
        downloadTo = { container.prefs.setDefaultFolder(it.root) },
        remove = { container.scope.launch { container.downloads.removeSource(it) } },
    )
}

@Composable
internal fun SettingsContent(
    sources: List<Source>,
    downloadFolder: Source?,
    open: (Screen) -> Unit,
    back: () -> Unit,
    addFolder: () -> Unit,
    downloadTo: (Source) -> Unit,
    remove: (Source) -> Unit,
) {
    var removing by remember { mutableStateOf<Source?>(null) }
    ScreenScaffold("Settings", back) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            Arrangement.spacedBy(20.dp),
        ) {
            val folders = sources.filter { it.kind == SourceKind.LOCAL }
            GroupedSection(label = "Music folders") {
                for (source in folders) GroupedRow(
                    source.name,
                    trailing = { IconButton({ removing = source }) { Icon(painterResource(R.drawable.ic_sym_close), "Remove ${source.name}") } },
                )
                GroupedRow("Add Folder", titleColor = MaterialTheme.colorScheme.primary, onClick = addFolder)
            }
            // With one folder there is nothing to choose.
            if (folders.size > 1) GroupedSection(label = "Download to") {
                for (source in folders) GroupedRow(
                    source.name,
                    Modifier.semantics { selected = source == downloadFolder },
                    onClick = { downloadTo(source) },
                    trailing = if (source == downloadFolder) ({ Icon(painterResource(R.drawable.ic_sym_check), null, tint = MaterialTheme.colorScheme.primary) }) else null,
                )
            }
            GroupedSection(label = "Servers") {
                for (source in sources.filter { it.kind == SourceKind.SERVER }) GroupedRow(
                    source.name, supporting = source.root.removePrefix("https://").removeSuffix("/"), supportingIsMachineText = true,
                    onClick = { open(Screen.Server(source.id)) },
                    trailing = { IconButton({ removing = source }) { Icon(painterResource(R.drawable.ic_sym_close), "Remove ${source.name}") } },
                )
                GroupedRow("Add Server", titleColor = MaterialTheme.colorScheme.primary, onClick = { open(Screen.Server(null)) })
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
                    else "Downloaded files stay in your music folder. Waiting downloads are dropped.",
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
