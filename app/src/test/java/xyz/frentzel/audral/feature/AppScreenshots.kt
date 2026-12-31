package xyz.frentzel.audral.feature

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.frentzel.audral.download.DownloadPlan
import xyz.frentzel.audral.download.DownloadRow
import xyz.frentzel.audral.feature.browse.DownloadDialog
import xyz.frentzel.audral.feature.browse.FolderContent
import xyz.frentzel.audral.feature.browse.FolderState
import xyz.frentzel.audral.feature.browse.OnPhone
import xyz.frentzel.audral.feature.browse.SourcesContent
import xyz.frentzel.audral.feature.downloads.DownloadsContent
import xyz.frentzel.audral.feature.downloads.DownloadsState
import xyz.frentzel.audral.feature.player.PlayerBarContent
import xyz.frentzel.audral.feature.player.PlayerContent
import xyz.frentzel.audral.feature.settings.ServerContent
import xyz.frentzel.audral.feature.settings.ServerNote
import xyz.frentzel.audral.feature.settings.SettingsContent
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.testing.PHONE
import xyz.frentzel.audral.testing.assumeScreenshots
import xyz.frentzel.audral.testing.dialogScreenshot
import xyz.frentzel.audral.testing.screenshot

/** Every screen, for looking at: tools/screenshots.sh. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = PHONE)
class AppScreenshots {
    @get:Rule val rule = createComposeRule()

    @Composable
    private fun WithBar(content: @Composable () -> Unit) = Column {
        Box(Modifier.weight(1f)) { content() }
        PlayerBarContent(Samples.playing, Samples.now, {}, {}, {})
    }

    @Composable
    private fun Folder(at: Location, entries: List<xyz.frentzel.audral.source.Entry>, rows: List<DownloadRow>, online: Boolean, selected: Set<String> = emptySet()) =
        FolderContent(
            FolderState(Samples.server, at, entries, online = online, onPhone = OnPhone(rows, 2), playing = Samples.queue.current?.location),
            null, {}, {}, {}, {}, {}, { _, _ -> }, {}, initialSelection = selected,
        )

    @Test
    fun sources() = rule.screenshot("browse-sources") { WithBar { SourcesContent(Samples.sources, {}, {}) } }

    @Test
    fun empty() = rule.screenshot("browse-empty") { SourcesContent(emptyList(), {}, {}) }

    @Test
    fun folder() = rule.screenshot("browse-folder") { WithBar { Folder(Samples.album, Samples.albumEntries, Samples.rows(done = 6), online = false) } }

    @Test
    fun selection() = rule.screenshot("browse-selection") {
        WithBar { Folder(Samples.artist, Samples.albums, Samples.rows(done = 6), online = true, setOf("2015 - Glass Hours", "2024 - Small Weather")) }
    }

    @Test
    fun downloadConfirm() = rule.dialogScreenshot("download-confirm") {
        DownloadDialog(DownloadPlan(Samples.tracks.map { Samples.album.child(it.name) to it }, 12, 1_834_000_000, 0, 48_200_000_000), metered = true, {}, {})
    }

    @Test
    fun downloads() = rule.screenshot("downloads") {
        val rows = Samples.rows(done = 4, failed = 1)
        DownloadsContent(DownloadsState(rows, mapOf(6L to 21_000_000L, 7L to 4_000_000L)), {}, {}, {}, {}, {})
    }

    @Test
    fun player() = rule.screenshot("player") { PlayerContent(Samples.playing, Samples.now, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}) }

    @Test
    fun settings() = rule.screenshot("settings") { SettingsContent(Samples.sources, "Audral", {}, {}, {}, {}, {}) }

    @Test
    fun serverEditor() = rule.screenshot("server-editor") {
        ServerContent(Samples.server, ServerNote("It works: 214 entries", isError = false), false, {}, {}, {}, {})
    }

    companion object {
        @JvmStatic @BeforeClass fun onlyWhenAsked() = assumeScreenshots()
    }
}
