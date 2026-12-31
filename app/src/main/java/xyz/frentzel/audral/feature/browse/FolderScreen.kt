package xyz.frentzel.audral.feature.browse

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.io.IOException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.R
import xyz.frentzel.audral.core.net.NetworkState
import xyz.frentzel.audral.download.DownloadPlan
import xyz.frentzel.audral.download.DownloadState
import xyz.frentzel.audral.download.OnPhone
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.feature.rememberFolderPicker
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.source.browsable
import xyz.frentzel.audral.source.isAudio
import xyz.frentzel.audral.ui.design.EmptyNote
import xyz.frentzel.audral.ui.design.MachineText
import xyz.frentzel.audral.ui.design.ScreenScaffold
import xyz.frentzel.audral.ui.formatBytes

data class FolderState(
    val source: Source?,
    val at: Location,
    /** Null until something is known. */
    val entries: List<Entry>? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val online: Boolean = true,
    val onPhone: OnPhone = OnPhone(),
    val playing: Location? = null,
)

@Composable
fun FolderScreen(container: AppContainer, at: Location, open: (Screen) -> Unit, back: () -> Unit, askForNotifications: () -> Unit) {
    val scope = rememberCoroutineScope()
    val library = container.library
    val sources by library.sources.collectAsState(null)
    val source = sources?.find { it.id == at.sourceId }
    val network by container.connectivity.state.collectAsState()
    val online = network != NetworkState.OFFLINE
    val done by remember { container.downloads.all.map { rows -> rows.count { it.state == DownloadState.DONE } }.distinctUntilChanged() }.collectAsState(0)
    val returns by container.returns.collectAsState()
    var onPhone by remember { mutableStateOf(OnPhone()) }
    // Looked up, not remembered: the files may be deleted or moved with another app.
    LaunchedEffect(at, source?.kind, done, returns) { if (source?.kind == SourceKind.SERVER) onPhone = library.onPhone(at) }
    val playing by remember { container.player.state.map { it.queue.current?.location } }.collectAsState(null)

    var entries by remember { mutableStateOf<List<Entry>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    // Again when the network comes back: what is shown may be from long ago.
    LaunchedEffect(at, attempt, online) {
        loading = true
        error = null
        if (entries == null) entries = library.remembered(at)?.browsable()
        try {
            entries = library.list(at).browsable()
        } catch (e: IOException) {
            error = e.message
        }
        loading = false
    }

    var working by remember { mutableStateOf<String?>(null) }
    var plan by remember { mutableStateOf<DownloadPlan?>(null) }
    // Names, and saved: Android may restart the app under the folder picker.
    var toDownload by rememberSaveable { mutableStateOf(emptyList<String>()) }

    /** Without a network, what isn't on the phone is left out: skipping past it would end the music early. */
    suspend fun playable(files: List<Pair<Location, Entry>>): List<Pair<Location, Entry>> {
        if (online || source?.kind != SourceKind.SERVER) return files
        val here = library.onPhone(files)
        return files.filter { (location, _) -> location in here }
    }

    // Nothing else on this screen shows that a tap did something. One at a time: they would queue up.
    val context = LocalContext.current
    var toast by remember { mutableStateOf<Toast?>(null) }
    fun say(text: String) {
        toast?.cancel()
        toast = Toast.makeText(context, text, Toast.LENGTH_SHORT).also { it.show() }
    }

    suspend fun add(files: List<Pair<Location, Entry>>, next: Boolean) {
        val found = playable(files)
        val what = found.singleOrNull()?.first?.name?.substringBeforeLast('.') ?: "${found.size} tracks"
        when {
            found.isEmpty() -> say(if (files.isEmpty()) "No music in there" else "No network, and this isn't on the phone")
            container.player.add(found, next) -> {}
            else -> say(if (next) "Next: $what" else "At the end: $what")
        }
    }

    /** Opens the selected folders all the way down, then hands over what was found. */
    fun gather(what: String, selected: List<Pair<Location, Entry>>, use: suspend (List<Pair<Location, Entry>>) -> Unit) = scope.launch {
        working = what
        try {
            use(library.walk(selected, ::isAudio))
        } catch (e: IOException) {
            error = e.message
        } finally {
            working = null
        }
    }

    fun prepare() = scope.launch {
        working = "Looking through the folders…"
        try {
            val known = entries ?: library.remembered(at) ?: library.list(at)
            plan = container.downloads.plan(known.filter { it.name in toDownload }.map { at.child(it.name) to it })
        } catch (e: IOException) {
            error = e.message
        } finally {
            working = null
        }
    }
    val pickFolder = rememberFolderPicker { tree, name ->
        scope.launch {
            library.addFolder(tree, name)
            container.prefs.setDefaultFolder(tree.toString())
            prepare()
        }
    }

    FolderContent(
        FolderState(source, at, entries, loading, error, online, onPhone, playing),
        working = working,
        open = { open(Screen.Folder(it)) },
        back = back,
        retry = { attempt++ },
        play = { entry -> scope.launch { add(listOf(at.child(entry.name) to entry), next = true) } },
        playSelected = { gather("Opening the folders…", it) { files -> container.player.play(playable(files)) } },
        addSelected = { selected, next -> gather("Opening the folders…", selected) { files -> add(files, next) } },
        downloadSelected = {
            toDownload = it.map { (_, entry) -> entry.name }
            scope.launch {
                val folder = library.musicFolders().firstOrNull()
                // Android has to be asked once more for one that could only be read so far.
                if (folder != null && library.canWrite(folder)) prepare() else pickFolder(folder?.root?.toUri())
            }
        },
    )
    plan?.let { found ->
        DownloadDialog(
            found,
            metered = network == NetworkState.METERED,
            onDismiss = { plan = null },
            onDownload = {
                plan = null
                askForNotifications()
                container.scope.launch { container.downloads.enqueue(found) }
                open(Screen.Downloads)
            },
        )
    }
}

@Composable
internal fun FolderContent(
    state: FolderState,
    working: String?,
    open: (Location) -> Unit,
    back: () -> Unit,
    retry: () -> Unit,
    play: (Entry) -> Unit,
    playSelected: (List<Pair<Location, Entry>>) -> Unit,
    addSelected: (List<Pair<Location, Entry>>, next: Boolean) -> Unit,
    downloadSelected: (List<Pair<Location, Entry>>) -> Unit,
    initialSelection: Set<String> = emptySet(),
) {
    // Names, as a listing that is refreshed brings new entries.
    var selected by rememberSaveable { mutableStateOf(initialSelection.toList()) }
    BackHandler(selected.isNotEmpty()) { selected = emptyList() }
    val isServer = state.source?.kind == SourceKind.SERVER
    fun use(action: (List<Pair<Location, Entry>>) -> Unit): () -> Unit = {
        action(state.entries.orEmpty().filter { it.name in selected }.map { state.at.child(it.name) to it })
        selected = emptyList()
    }
    ScreenScaffold(
        title = when {
            selected.isNotEmpty() -> "${selected.size} selected"
            state.at.isRoot -> state.source?.name.orEmpty()
            else -> state.at.name
        },
        onBack = if (selected.isEmpty()) back else ({ selected = emptyList() }),
        actions = {
            if (selected.isNotEmpty()) {
                TextButton({ selected = state.entries.orEmpty().map { it.name } }) { Text("All") }
                IconButton(use(playSelected)) { Icon(painterResource(R.drawable.ic_sym_play), "Play") }
                IconButton(use { addSelected(it, true) }) { Icon(painterResource(R.drawable.ic_sym_queue_next), "Add after current track") }
                IconButton(use { addSelected(it, false) }) { Icon(painterResource(R.drawable.ic_sym_queue_end), "Add to end of queue") }
                if (isServer) IconButton(use(downloadSelected), enabled = state.online) {
                    Icon(painterResource(R.drawable.ic_sym_download), "Download")
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!state.at.isRoot) MachineText(
                "${state.source?.name.orEmpty()}/${state.at.path}",
                Modifier.horizontalScroll(rememberScrollState(Int.MAX_VALUE)).padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (state.loading || working != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val note = working ?: when {
                isServer && !state.online -> "No network: only what is downloaded plays".takeIf { state.entries != null }
                else -> state.error.takeIf { state.entries != null }
            }
            if (note != null) Text(
                note, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
            )
            val entries = state.entries
            when {
                entries == null && state.error != null -> EmptyNote(state.error, action = "Try Again" to retry)
                entries?.isEmpty() == true && !state.loading -> EmptyNote("No folders or music here")
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(entries.orEmpty(), key = { it.name }) { entry ->
                        val at = state.at.child(entry.name)
                        val here = entry in state.onPhone
                        EntryRow(
                            entry,
                            selected = entry.name in selected,
                            playing = at == state.playing,
                            onPhone = isServer && here,
                            available = !isServer || state.online || here,
                            onClick = {
                                when {
                                    selected.isNotEmpty() -> selected = if (entry.name in selected) selected - entry.name else selected + entry.name
                                    entry.isFolder -> open(at)
                                    else -> play(entry)
                                }
                            },
                            onLongClick = { if (entry.name !in selected) selected = selected + entry.name },
                        )
                    }
                }
            }
        }
    }
}

/** One line per file, as in foobar2000: name, then figures. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    entry: Entry,
    selected: Boolean,
    playing: Boolean,
    onPhone: Boolean,
    available: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) colors.surfaceContainerHighest else colors.background)
            .combinedClickable(onLongClickLabel = "Select", onLongClick = onLongClick, onClick = onClick)
            .semantics { this.selected = selected }
            .height(48.dp).padding(horizontal = 16.dp)
            .alpha(if (available) 1f else 0.45f),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp)) {
            when {
                selected -> Icon(painterResource(R.drawable.ic_sym_check), null, tint = colors.primary)
                playing -> Icon(painterResource(R.drawable.ic_sym_play), "Current track", tint = colors.primary)
                entry.isFolder -> Icon(painterResource(R.drawable.ic_sym_folder), null, tint = colors.onSurfaceVariant)
            }
        }
        Text(
            entry.name, Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis,
            style = MaterialTheme.typography.bodyMedium, color = if (playing) colors.primary else colors.onSurface,
        )
        if (onPhone) Icon(painterResource(R.drawable.ic_sym_download), "On this phone", Modifier.size(16.dp), tint = colors.primary)
        entry.size?.let { MachineText(formatBytes(it), color = if (selected) colors.onSurface else colors.onSurfaceVariant) }
    }
}
