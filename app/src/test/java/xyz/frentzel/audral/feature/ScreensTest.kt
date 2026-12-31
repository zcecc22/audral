package xyz.frentzel.audral.feature

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.frentzel.audral.download.DownloadPlan
import xyz.frentzel.audral.feature.browse.DownloadDialog
import xyz.frentzel.audral.feature.browse.FolderContent
import xyz.frentzel.audral.feature.browse.FolderState
import xyz.frentzel.audral.feature.downloads.DownloadsContent
import xyz.frentzel.audral.feature.downloads.DownloadsState
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.feature.nav.push
import xyz.frentzel.audral.feature.player.PlayerContent
import xyz.frentzel.audral.feature.settings.ServerContent
import xyz.frentzel.audral.feature.settings.ServerForm
import xyz.frentzel.audral.feature.settings.SettingsContent
import xyz.frentzel.audral.playback.PlayQueue
import xyz.frentzel.audral.playback.PlayerState
import xyz.frentzel.audral.playback.QueueItem
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.testing.PHONE
import xyz.frentzel.audral.ui.design.AudralTheme
import xyz.frentzel.audral.ui.formatBytes
import xyz.frentzel.audral.ui.formatInfo
import xyz.frentzel.audral.ui.formatTime

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = PHONE)
class ScreensTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun `holding selects, tapping adds, and a download gets the whole selection`() {
        var downloaded: List<Pair<Location, Entry>>? = null
        var opened: Location? = null
        val tapped = ArrayList<String>()
        val added = ArrayList<Pair<List<String>, Boolean>>()
        rule.setContent {
            AudralTheme {
                FolderContent(FolderState(Samples.server, Samples.artist, Samples.albums), null, { opened = it }, {}, {}, { tapped += it.name }, {}, { files, next -> added += files.map { it.first.name } to next }, { downloaded = it })
            }
        }
        rule.onNodeWithText("2012 - Fieldwork").performTouchInput { longClick() }
        rule.onNodeWithText("Demo.mp3").performClick()
        rule.onNodeWithContentDescription("Download").performClick()
        assertEquals(listOf("Lantern Choir/2012 - Fieldwork", "Lantern Choir/Demo.mp3"), downloaded!!.map { it.first.path })
        assertNull(opened)
        for ((button, next) in listOf("Add after current track" to true, "Add to end of queue" to false)) {
            rule.onNodeWithText("Demo.mp3").performTouchInput { longClick() }
            rule.onNodeWithContentDescription(button).performClick()
            assertEquals(listOf("Demo.mp3") to next, added.last())
        }
        assertTrue(tapped.isEmpty())
        // Done selecting: a tap plays or opens again.
        rule.onNodeWithText("Demo.mp3").performClick()
        assertEquals(listOf("Demo.mp3"), tapped)
        rule.onNodeWithText("2012 - Fieldwork").performClick()
        assertEquals("Lantern Choir/2012 - Fieldwork", opened?.path)
    }

    @Test
    fun `the queue goes to the track that plays, and offers to only when it is out of sight`() {
        val items = List(200) { QueueItem(it + 1L, Location(1, "Track ${it + 1}.flac"), null, null) }
        var queue by mutableStateOf(PlayQueue(items, 150))
        rule.setContent {
            AudralTheme { PlayerContent(PlayerState(queue = queue), null, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}) }
        }
        rule.onNodeWithText("Track 151").assertDoesNotExist()
        rule.onNodeWithContentDescription("Go to current track").performClick()
        rule.onNodeWithText("Track 151").assertIsDisplayed()
        rule.onNodeWithText("Track 149").assertIsDisplayed()
        rule.onNodeWithContentDescription("Go to current track").assertDoesNotExist()
        // Back to the first: the player above it comes into sight too.
        queue = queue.at(1)
        rule.onNodeWithContentDescription("Go to current track").performClick()
        rule.onNodeWithText("Track 1").assertIsDisplayed()
        rule.onNodeWithContentDescription("Next").assertIsDisplayed()
        queue = PlayQueue()
        rule.onNodeWithContentDescription("Go to current track").assertDoesNotExist()
    }

    @Test
    fun `without a network and without a listing, says so and offers to try again`() {
        var tries = 0
        rule.setContent {
            AudralTheme { FolderContent(FolderState(Samples.server, Samples.artist, error = "No network", online = false), null, {}, {}, { tries++ }, {}, {}, { _, _ -> }, {}) }
        }
        rule.onNodeWithText("No network").assertIsDisplayed()
        rule.onNodeWithText("Try Again").performClick()
        assertEquals(1, tries)
    }

    @Test
    fun `a download that doesn't fit can't be started`() {
        var started = false
        rule.setContent {
            AudralTheme { DownloadDialog(DownloadPlan(listOf(Samples.album to Samples.tracks[0]), 0, 2_000, 0, 1_000), metered = false, {}, { started = true }) }
        }
        rule.onNodeWithText("There isn't enough space.").assertIsDisplayed()
        rule.onNodeWithText("Download").performClick()
        assertFalse(started)
    }

    @Test
    fun `the saved password isn't kept for another address`() {
        var form: ServerForm? = null
        rule.setContent { AudralTheme { ServerContent(Samples.server, null, false, {}, { form = it }, {}, {}) } }
        rule.onNodeWithText("Test Connection").performClick()
        assertNull("the saved one is kept", form!!.password)
        rule.onNodeWithText("Address").performTextReplacement("https://evil.example.org/")
        rule.onNodeWithText("Test Connection").performClick()
        assertEquals("", form!!.password)
        rule.onNodeWithText("Password").performTextInput("new")
        rule.onNodeWithText("Test Connection").performClick()
        assertEquals("new", form!!.login?.password)
        assertEquals("•••", rule.onNodeWithText("Password").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Test
    fun `each download shows how it is doing, and what can be done about it`() {
        val calls = ArrayList<String>()
        // 2 done, 1 failed, 7 waiting, one of them under way.
        var rows by mutableStateOf(Samples.rows(done = 2, failed = 1))
        rule.setContent {
            AudralTheme {
                DownloadsContent(DownloadsState(rows, mapOf(5L to 21_000_000L)), {}, {}, {}, { calls += "retry ${it?.id}" }, { calls += "remove ${it.id}" }, { calls += "clear" })
            }
        }
        rule.onNodeWithText("21 MB of 37 MB").assertIsDisplayed()
        rule.onNodeWithText("Retry All").assertDoesNotExist()
        rule.onNodeWithContentDescription("Retry").performClick()
        rule.onAllNodesWithContentDescription("Cancel").onFirst().performClick()
        rule.onNodeWithText("Clear List").performClick()
        assertEquals(listOf("retry 3", "remove 5", "clear"), calls)
        calls.clear()
        rows = Samples.rows(done = 0, failed = 2)
        rule.onNodeWithText("Clear List").assertDoesNotExist()
        rule.onNodeWithText("Retry All").performClick()
        rows = Samples.rows(done = 1).take(1)
        rule.onNodeWithText("Done, 24 MB").assertIsDisplayed()
        rule.onNodeWithContentDescription("Remove from list").performClick()
        assertEquals(listOf("retry null", "remove 1"), calls)
    }

    @Test
    fun `the folder for downloads is chosen among the music folders, if there are several`() {
        val card = Source(3, SourceKind.LOCAL, "Card", "content://card")
        var chosen: Source? = null
        var sources by mutableStateOf(Samples.sources)
        rule.setContent { AudralTheme { SettingsContent(sources, Samples.phone, {}, {}, {}, { chosen = it }, {}) } }
        rule.onNodeWithText("Download to", ignoreCase = true).assertDoesNotExist()
        sources = Samples.sources + card
        rule.onNodeWithText("Download to", ignoreCase = true).assertExists()
        rule.onAllNodesWithText(Samples.phone.name)[1].assertIsSelected()
        rule.onAllNodesWithText("Card")[1].performScrollTo().performClick()
        assertEquals(card, chosen)
    }

    @Test
    fun `a screen is only on the stack once`() {
        val folder = Screen.Folder(Samples.artist)
        val stack = emptyList<Screen>().push(folder).push(Screen.Downloads).push(Screen.Player)
        assertEquals(listOf(folder, Screen.Downloads), stack.push(Screen.Downloads))
    }

    @Test
    fun `figures read as people write them`() {
        assertEquals(listOf("999 B", "1.0 kB", "4.1 MB", "31 MB", "1.0 GB"), listOf(999L, 1_000, 4_096_000, 31_415_926, 999_990_000).map(::formatBytes))
        assertEquals(listOf("0:00", "4:31", "1:02:03"), listOf(-5L, 271_900_000, 3_723_000_000).map(::formatTime))
        assertEquals("FLAC | 912 kbps | 44100 Hz | 24 bit | stereo", formatInfo(TrackInfo("FLAC", 44_100, 2, 24, 912_345, 1)))
        assertEquals("MP3 | 48000 Hz | mono", formatInfo(TrackInfo("MP3", 48_000, 1, null, null, 1)))
    }
}
