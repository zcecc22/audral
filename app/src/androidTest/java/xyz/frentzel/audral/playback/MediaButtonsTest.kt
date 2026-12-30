package xyz.frentzel.audral.playback

import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.frentzel.audral.MainActivity
import xyz.frentzel.audral.appContainer
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind

/** The real app and its service, with the buttons a headset sends. The tracks count as downloaded, so no server is needed. */
@RunWith(AndroidJUnit4::class)
class MediaButtonsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = context.appContainer
    private var source = 0L

    @Before
    fun open() {
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @After
    fun remove() = runBlocking {
        container.player.clear()
        container.database.sources.delete(source)
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
    }

    @Test
    fun buttons() {
        val files = runBlocking {
            source = container.database.sources.save(Source(0, SourceKind.SERVER, "Test", "https://test.invalid/", null), null)
            listOf("a16.flac", "b16.flac", "a16.mp3").map { name ->
                val copy = File(context.cacheDir, name).apply { writeBytes(TestAudio.bytes(name)) }
                val at = Location(source, name)
                val entry = Entry(name, false, copy.length(), 1)
                container.database.downloads.enqueue(listOf(at to entry))
                container.database.downloads.setDone(container.database.downloads.get(at)!!.id, Uri.fromFile(copy).toString())
                at to entry
            }
        }
        val player = container.player
        // Repeating, so the short tracks don't end under the test.
        player.setOrder(PlayOrder.REPEAT)
        instrumentation.runOnMainSync { player.play(files) }
        TestAudio.waitFor("sound") { player.state.value.positionUs > 0 }
        val notifications = context.getSystemService(NotificationManager::class.java)
        TestAudio.waitFor("the notification") { notifications.activeNotifications.isNotEmpty() }
        shell("input keyevent KEYCODE_MEDIA_PAUSE")
        TestAudio.waitFor("the pause") { !player.state.value.playing }
        val before = player.state.value.queue.index
        shell("input keyevent KEYCODE_MEDIA_NEXT")
        TestAudio.waitFor("the next track") { player.state.value.queue.index != before }
        shell("input keyevent KEYCODE_MEDIA_PLAY")
        TestAudio.waitFor("sound again") { player.state.value.playing && !player.state.value.buffering }
        player.setOrder(PlayOrder.DEFAULT)
    }
}
