package xyz.frentzel.audral.feature

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.feature.browse.FolderScreen
import xyz.frentzel.audral.feature.browse.SourcesScreen
import xyz.frentzel.audral.feature.downloads.DownloadsScreen
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.feature.nav.push
import xyz.frentzel.audral.feature.player.PlayerBar
import xyz.frentzel.audral.feature.player.PlayerScreen
import xyz.frentzel.audral.feature.settings.ServerScreen
import xyz.frentzel.audral.feature.settings.SettingsScreen

/** One stack of screens over the list of sources, and the player bar under all but the player itself. */
@Composable
fun AudralApp(container: AppContainer, asked: Screen?, onShown: () -> Unit, askForNotifications: () -> Unit) {
    var stack by rememberSaveable { mutableStateOf(emptyList<Screen>()) }
    // Keeps where each folder was scrolled to while others are above it.
    val saved = rememberSaveableStateHolder()
    fun show(next: List<Screen>) {
        // What was left opens fresh the next time: a form empty, a folder at its top.
        (stack - next.toSet()).forEach(saved::removeState)
        stack = next
    }
    val open: (Screen) -> Unit = { show(stack.push(it)) }
    val back: () -> Unit = { show(stack.dropLast(1)) }
    BackHandler(enabled = stack.isNotEmpty(), onBack = back)
    LaunchedEffect(asked) {
        if (asked != null) {
            open(asked)
            onShown()
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = { if (stack.lastOrNull() != Screen.Player) PlayerBar(container.player, onOpen = { open(Screen.Player) }) },
    ) { padding ->
        AnimatedContent(
            stack.lastOrNull(),
            Modifier.fillMaxSize().padding(padding),
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "screen",
        ) { screen ->
            saved.SaveableStateProvider(screen ?: "sources") {
                Box(Modifier.fillMaxSize()) {
                    when (screen) {
                        null -> SourcesScreen(container, open)
                        is Screen.Folder -> FolderScreen(container, screen.at, open, back, askForNotifications)
                        Screen.Player -> PlayerScreen(container.player, back)
                        Screen.Downloads -> DownloadsScreen(container, back)
                        Screen.Settings -> SettingsScreen(container, open, back)
                        is Screen.Server -> ServerScreen(container, screen.id, back)
                    }
                }
            }
        }
    }
}
