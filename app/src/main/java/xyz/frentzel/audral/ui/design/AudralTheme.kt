package xyz.frentzel.audral.ui.design

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable

/**
 * Selenized Dark, always: there is no light mode and no theme choice. Type and shapes are
 * [AudralTypography] and [AudralShapes].
 */
@Composable
fun AudralTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SelenizedColorScheme,
        typography = AudralTypography,
        shapes = AudralShapes,
        content = content,
    )
}
