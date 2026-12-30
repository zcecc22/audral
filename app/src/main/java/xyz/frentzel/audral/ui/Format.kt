package xyz.frentzel.audral.ui

import java.util.Locale
import xyz.frentzel.audral.playback.port.TrackInfo

/** 1.4 GB: thousands, as Android's own storage screens count. */
fun formatBytes(bytes: Long): String {
    if (bytes < 1_000) return "$bytes B"
    var value = bytes / 1_000.0
    var unit = 0
    while (value >= 999.95 && unit < 3) {
        value /= 1_000
        unit++
    }
    val digits = if (value < 10) 1 else 0
    return String.format(Locale.ROOT, "%.${digits}f %s", value, listOf("kB", "MB", "GB", "TB")[unit])
}

/** 4:31, or 1:02:03. */
fun formatTime(us: Long): String {
    val seconds = us.coerceAtLeast(0) / 1_000_000
    val rest = String.format(Locale.ROOT, "%02d", seconds % 60)
    return if (seconds < 3600) "${seconds / 60}:$rest"
    else String.format(Locale.ROOT, "%d:%02d:%s", seconds / 3600, seconds / 60 % 60, rest)
}

/** foobar2000's status line, without the times. */
fun formatInfo(info: TrackInfo): String = listOfNotNull(
    info.codec,
    info.bitrate?.let { "${(it + 500) / 1000} kbps" },
    "${info.sampleRate} Hz",
    info.bits?.let { "$it bit" },
    when (info.channels) {
        1 -> "mono"
        2 -> "stereo"
        else -> "${info.channels} channels"
    },
).joinToString(" | ")
