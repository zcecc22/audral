package xyz.frentzel.audral.feature.nav

import java.io.Serializable
import xyz.frentzel.audral.source.Location

/** Every screen above the list of sources, which is what an empty stack shows. */
sealed interface Screen : Serializable {
    data class Folder(val at: Location) : Screen
    data object Player : Screen
    data object Downloads : Screen
    data object Settings : Screen

    /** The editor of a server; a new one without [id]. */
    data class Server(val id: Long?) : Screen
}

/** [this] with [screen] on top. A second tap, or one that is open further down, doesn't open it twice. */
fun List<Screen>.push(screen: Screen): List<Screen> = when {
    screen !in this -> this + screen
    else -> take(indexOf(screen) + 1)
}
