package xyz.frentzel.audral.feature

import xyz.frentzel.audral.download.Copy
import xyz.frentzel.audral.download.DownloadRow
import xyz.frentzel.audral.download.DownloadState
import xyz.frentzel.audral.download.OnPhone
import xyz.frentzel.audral.download.key
import xyz.frentzel.audral.playback.NowPlaying
import xyz.frentzel.audral.playback.PlayQueue
import xyz.frentzel.audral.playback.PlayerState
import xyz.frentzel.audral.playback.QueueItem
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind

/** Invented music for the screens' tests and pictures. */
object Samples {
    val phone = Source(1, SourceKind.LOCAL, "Music", "content://tree")
    val server = Source(2, SourceKind.SERVER, "Home", "https://music.example.org/", "me")
    val sources = listOf(phone, server)
    val album = Location(2, "Lantern Choir/2019 - Harbour Lights")

    private val titles = listOf(
        "Low Tide", "Harbour Lights", "The Ferryman's Second Daughter and Other Stories", "Salt", "Northern Line",
        "Interlude", "Paper Boats", "A Room Above the Sea", "Undertow", "Home by Morning",
    )
    val tracks = titles.mapIndexed { i, title -> Entry("%02d %s.flac".format(i + 1, title), false, 24_000_000L + i * 3_170_000, 1) }
    val albumEntries = listOf(Entry("Booklet", true)) + tracks
    val artist = Location(2, "Lantern Choir")
    val albums = listOf("2012 - Fieldwork", "2015 - Glass Hours", "2019 - Harbour Lights", "2024 - Small Weather").map { Entry(it, true) } +
        Entry("Demo.mp3", false, 7_340_000, 1)

    val queue = PlayQueue(tracks.mapIndexed { i, entry -> QueueItem(i + 1L, album.child(entry.name), entry.size, 1) }, 1)
    val playing = PlayerState(
        queue, playing = true, positionUs = 62_000_000,
        info = TrackInfo("FLAC", 44_100, 2, 16, 912_000, 271_000_000),
    )
    val now = NowPlaying(queue.current!!, "Harbour Lights", "Lantern Choir", "Harbour Lights", null)

    fun rows(done: Int, failed: Int = 0): List<DownloadRow> = tracks.mapIndexed { i, entry ->
        val state = if (i < done) DownloadState.DONE else if (i < done + failed) DownloadState.FAILED else DownloadState.WAITING
        DownloadRow(
            i + 1L, album.child(entry.name), entry.size, 1, state, "uri".takeIf { state == DownloadState.DONE },
            "Not found: it may have been moved or deleted".takeIf { state == DownloadState.FAILED },
        )
    }

    /** As if these were in the music folder. */
    fun onPhone(entries: List<Entry>) = OnPhone(entries.associate { key(it.name) to Copy("uri", it.isFolder, it.size ?: 0) })
}
