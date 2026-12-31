package xyz.frentzel.audral.feature.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import xyz.frentzel.audral.R
import xyz.frentzel.audral.playback.NowPlaying
import xyz.frentzel.audral.playback.PlayOrder
import xyz.frentzel.audral.playback.Player
import xyz.frentzel.audral.playback.PlayerState
import xyz.frentzel.audral.playback.QueueItem
import xyz.frentzel.audral.ui.design.EmptyNote
import xyz.frentzel.audral.ui.design.ScreenScaffold
import xyz.frentzel.audral.ui.formatTime

@Composable
fun PlayerScreen(player: Player, back: () -> Unit) {
    val state by player.state.collectAsState()
    val now by player.nowPlaying.collectAsState()
    PlayerContent(
        state, now, back,
        playPause = { player.setPlaying(!state.playing) },
        next = player::next, previous = player::previous, seek = player::seekTo, skipTo = player::skipTo,
        remove = player::remove, move = player::move, clear = player::clear, setOrder = player::setOrder,
    )
}

private val QueueRowHeight = 44.dp

@Composable
internal fun PlayerContent(
    state: PlayerState,
    now: NowPlaying?,
    back: () -> Unit,
    playPause: () -> Unit,
    next: () -> Unit,
    previous: () -> Unit,
    seek: (Long) -> Unit,
    skipTo: (Long) -> Unit,
    remove: (Long) -> Unit,
    move: (id: Long, by: Int) -> Unit,
    clear: () -> Unit,
    setOrder: (PlayOrder) -> Unit,
) {
    val queue = state.queue
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val currentId = queue.current?.id
    val isAway by remember(currentId) {
        derivedStateOf { list.layoutInfo.visibleItemsInfo.let { shown -> currentId != null && shown.isNotEmpty() && shown.none { it.key == currentId } } }
    }
    ScreenScaffold("Queue", back, actions = {
        if (isAway) {
            // The list has the player above its rows, so this leaves two tracks in sight before the current one.
            IconButton({ scope.launch { list.animateScrollToItem((queue.index - 1).coerceAtLeast(0)) } }) {
                Icon(painterResource(R.drawable.ic_sym_target), "Go to current track", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val order = queue.order
        IconButton({ setOrder(PlayOrder.entries[(order.ordinal + 1) % PlayOrder.entries.size]) }) {
            val (icon, label) = when (order) {
                PlayOrder.DEFAULT -> R.drawable.ic_sym_straight to "Order: play once"
                PlayOrder.REPEAT -> R.drawable.ic_sym_repeat to "Order: repeat"
                PlayOrder.SHUFFLE -> R.drawable.ic_sym_shuffle to "Order: shuffle"
            }
            Icon(painterResource(icon), label, tint = if (order == PlayOrder.DEFAULT) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
        }
        if (queue.items.isNotEmpty()) TextButton(clear) { Text("Clear") }
    }) { padding ->
        if (queue.items.isEmpty()) return@ScreenScaffold EmptyNote("Nothing in the queue. Tap a track in a folder to play it, or hold to select several.", Modifier.padding(padding))
        LazyColumn(Modifier.fillMaxSize().padding(padding), list, contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "current") { Current(state, now, playPause, next, previous, seek) }
            itemsIndexed(queue.items, key = { _, item -> item.id }) { index, item ->
                QueueRow(
                    item, isCurrent = index == queue.index,
                    onClick = { skipTo(item.id) }, onRemove = { remove(item.id) },
                    onMove = { by -> move(item.id, by) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

@Composable
private fun Current(state: PlayerState, now: NowPlaying?, playPause: () -> Unit, next: () -> Unit, previous: () -> Unit, seek: (Long) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp), Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Box(Modifier.size(112.dp).clip(MaterialTheme.shapes.small).background(colors.surfaceContainer), Alignment.Center) {
                val cover = now?.cover
                if (cover != null) Image(cover.asImageBitmap(), "Cover", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(painterResource(R.drawable.ic_stat_audral), null, Modifier.size(40.dp), tint = colors.onSurfaceVariant)
            }
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                Text(now?.title.orEmpty(), style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                now?.artist?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                now?.album?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        val duration = state.info?.durationUs ?: 0
        var dragged by remember { mutableStateOf<Float?>(null) }
        Slider(
            value = dragged ?: progress(state),
            onValueChange = { dragged = it },
            onValueChangeFinished = {
                dragged?.let { seek((it * duration).toLong()) }
                dragged = null
            },
            enabled = duration > 0,
            modifier = Modifier.semantics { contentDescription = "Position, ${formatTime(state.positionUs)}" },
        )
        StatusLine(state.copy(positionUs = dragged?.let { (it * duration).toLong() } ?: state.positionUs), maxLines = 2)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
            IconButton(previous) { Icon(painterResource(R.drawable.ic_sym_previous), "Previous") }
            FilledIconButton(playPause, Modifier.size(56.dp)) { PlayPauseIcon(state.playing) }
            IconButton(next, enabled = state.queue.next != null) { Icon(painterResource(R.drawable.ic_sym_next), "Next") }
        }
    }
}

@Composable
private fun QueueRow(item: QueueItem, isCurrent: Boolean, onClick: () -> Unit, onRemove: () -> Unit, onMove: (by: Int) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val moveBy by rememberUpdatedState(onMove)
    var dragged by remember { mutableFloatStateOf(0f) }
    Row(
        modifier.fillMaxWidth().background(if (isCurrent) colors.surfaceContainer else colors.background)
            .clickable(onClick = onClick).height(QueueRowHeight).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            item.location.name.substringBeforeLast('.'), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium, color = if (isCurrent) colors.primary else colors.onSurface,
        )
        IconButton(onRemove) { Icon(painterResource(R.drawable.ic_sym_close), "Remove from queue", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
        // Every row crossed is one step, so the list shows where it would land all along.
        Box(
            Modifier.size(QueueRowHeight).pointerInput(item.id) {
                val step = QueueRowHeight.toPx()
                detectVerticalDragGestures(onDragStart = { dragged = 0f }) { change, amount ->
                    change.consume()
                    dragged += amount
                    if (dragged > step) {
                        dragged -= step
                        moveBy(1)
                    } else if (dragged < -step) {
                        dragged += step
                        moveBy(-1)
                    }
                }
            },
            Alignment.Center,
        ) { Icon(painterResource(R.drawable.ic_sym_drag), "Drag to move", Modifier.size(20.dp), tint = colors.onSurfaceVariant) }
    }
}
