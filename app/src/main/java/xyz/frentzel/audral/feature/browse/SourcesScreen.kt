package xyz.frentzel.audral.feature.browse

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.R
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.feature.rememberFolderPicker
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.ui.design.EmptyNote
import xyz.frentzel.audral.ui.design.LargeTitleBar
import xyz.frentzel.audral.ui.design.MachineText

/** The root: the phone's folders, then the servers. */
@Composable
fun SourcesScreen(container: AppContainer, open: (Screen) -> Unit) {
    val sources by container.library.sources.collectAsState(null)
    val scope = rememberCoroutineScope()
    val pick = rememberFolderPicker(write = false) { tree, name -> scope.launch { container.library.addFolder(tree, name) } }
    SourcesContent(sources, open, addFolder = pick)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SourcesContent(sources: List<Source>?, open: (Screen) -> Unit, addFolder: () -> Unit) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            LargeTitleBar("Audral", scroll, actions = {
                IconButton({ open(Screen.Downloads) }) { Icon(painterResource(R.drawable.ic_sym_download), "Downloads") }
                IconButton({ open(Screen.Settings) }) { Icon(painterResource(R.drawable.ic_sym_settings), "Settings") }
            })
        },
    ) { padding ->
        // Null is still loading: no empty note that flashes by.
        if (sources?.isEmpty() == true) {
            Column(Modifier.fillMaxSize().padding(padding), Arrangement.Center, Alignment.CenterHorizontally) {
                EmptyNote("Choose a folder with music on this phone, or add a server that lists its folders.", action = "Add Folder" to addFolder)
                TextButton({ open(Screen.Server(null)) }) { Text("Add Server") }
            }
        } else LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(sources.orEmpty(), key = { it.id }) { source ->
                SourceRow(source) { open(Screen.Folder(Location(source.id, ""))) }
            }
        }
    }
}

@Composable
private fun SourceRow(source: Source, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterVertically,
) {
    val isServer = source.kind == SourceKind.SERVER
    Icon(
        painterResource(if (isServer) R.drawable.ic_sym_server else R.drawable.ic_sym_folder), null,
        Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary,
    )
    Column(Modifier.weight(1f)) {
        Text(source.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
        if (isServer) MachineText(source.root.removePrefix("https://").removeSuffix("/"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else Text("On this phone", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
