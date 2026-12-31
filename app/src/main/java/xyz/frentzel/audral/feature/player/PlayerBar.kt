package xyz.frentzel.audral.feature.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import xyz.frentzel.audral.R
import xyz.frentzel.audral.playback.NowPlaying
import xyz.frentzel.audral.playback.Player
import xyz.frentzel.audral.playback.PlayerState
import xyz.frentzel.audral.ui.design.MachineText
import xyz.frentzel.audral.ui.formatInfo
import xyz.frentzel.audral.ui.formatTime

/** foobar2000's status line, with a title and buttons. Absent while there is nothing to play. */
@Composable
fun PlayerBar(player: Player, onOpen: () -> Unit) {
    val state by player.state.collectAsState()
    val now by player.nowPlaying.collectAsState()
    if (state.queue.current != null) PlayerBarContent(state, now, onOpen, { player.setPlaying(!state.playing) }, player::next)
}

@Composable
internal fun PlayerBarContent(state: PlayerState, now: NowPlaying?, onOpen: () -> Unit, onPlayPause: () -> Unit, onNext: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainer, contentColor = colors.onSurface) {
        Column(Modifier.navigationBarsPadding()) {
            LinearProgressIndicator({ progress(state) }, Modifier.fillMaxWidth().height(2.dp), drawStopIndicator = {})
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Show the player", onClick = onOpen).padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                    Text(
                        listOfNotNull(now?.artist, now?.title ?: state.queue.current?.location?.name).joinToString(" - "),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall,
                    )
                    StatusLine(state)
                }
                IconButton(onPlayPause) { PlayPauseIcon(state.playing) }
                IconButton(onNext, enabled = state.queue.next != null) { Icon(painterResource(R.drawable.ic_sym_next), "Next") }
            }
        }
    }
}

internal fun progress(state: PlayerState): Float {
    val duration = state.info?.durationUs ?: return 0f
    return if (duration > 0) (state.positionUs.toFloat() / duration).coerceIn(0f, 1f) else 0f
}

@Composable
internal fun PlayPauseIcon(playing: Boolean) =
    if (playing) Icon(painterResource(R.drawable.ic_sym_pause), "Pause") else Icon(painterResource(R.drawable.ic_sym_play), "Play")

/** `FLAC | 912 kbps | 44100 Hz | 16 bit | stereo | 1:02 / 4:31`, or what went wrong. */
@Composable
internal fun StatusLine(state: PlayerState, modifier: Modifier = Modifier, maxLines: Int = 1) {
    val colors = MaterialTheme.colorScheme
    val error = state.error
    val info = state.info
    val text = when {
        error != null && error.item.id != state.queue.current?.id -> "Skipped ${error.item.location.name}: ${error.message}"
        error != null -> error.message
        info == null && state.playing -> "Opening…"
        info == null -> if (state.positionUs > 0) "Paused at ${formatTime(state.positionUs)}" else "Stopped"
        state.buffering && state.positionUs > 0 -> "Waiting for the server… ${formatTime(state.positionUs)}"
        else -> "${formatTime(state.positionUs)} / ${formatTime(info.durationUs)} | ${formatInfo(info)}"
    }
    // Not the error red: its contrast on this ground is under 4.5:1.
    MachineText(text, modifier, maxLines = maxLines, color = if (error != null) colors.onSurface else colors.onSurface.copy(alpha = 0.8f))
}
