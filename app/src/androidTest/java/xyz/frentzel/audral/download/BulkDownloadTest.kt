package xyz.frentzel.audral.download

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.frentzel.audral.MainActivity
import xyz.frentzel.audral.appContainer
import xyz.frentzel.audral.core.net.NetworkState
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location

/**
 * Before going offline: Android's own folder picker, storage and job scheduler, with only the server
 * made up.
 */
@RunWith(AndroidJUnit4::class)
class BulkDownloadTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = context.appContainer
    private val power = context.getSystemService(PowerManager::class.java)

    private val files = listOf("Album/01 Café #1 & 50%.mp3", "Album/02 What?.flac", "Album/Three.mp3", "Album/CD 2/01 Cut.flac", "Album/CD 2/02 Two.flac")
        .withIndex().associate { (i, path) -> path to ByteArray(3_000_001).also(Random(i.toLong())::nextBytes) }
    private val server = HttpsServer(files)
    private var source = 0L

    @Before
    fun open() {
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        shell("rm -rf $FOLDER")
        shell("mkdir -p $FOLDER")
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        val folder = pickFolder(activity)
        runBlocking { container.library.addFolder(folder, "AudralTest") }
        container.prefs.setDefaultFolder(folder.toString())
        // Android starts such a job only for an app on screen.
        waitFor("Audral on screen") { activity.hasWindowFocus() }
        source = runBlocking { container.library.saveServer(0, "Test", server.address, null, keepPassword = false) }
    }

    @After
    fun restore() {
        shell("cmd connectivity airplane-mode disable")
        shell("input keyevent KEYCODE_WAKEUP")
        container.downloads.pause()
        server.close()
        runBlocking {
            container.database.sources.delete(source)
            container.library.musicFolders().find { it.name == "AudralTest" }?.let { container.library.remove(it) }
            container.downloads.resume()
        }
        shell("rm -rf $FOLDER")
    }

    @Test
    fun screenOffThenOffline() {
        val downloads = container.downloads
        val dark = CountDownLatch(1)
        server.halfWay = { dark.await(40, TimeUnit.SECONDS) }
        server.cutOnce += "Album/CD 2/01 Cut.flac"
        runBlocking { downloads.enqueue(plan().also { assertEquals(files.size, it.files.size) }) }
        waitFor("the first files under way") { server.requests.size >= 2 }
        shell("input keyevent KEYCODE_SLEEP")
        waitFor("the screen to go off") { !power.isInteractive }
        dark.countDown()
        waitFor("the downloads", 120_000, { files.keys.joinToString { "$it ${row(it)?.state} ${row(it)?.error}" } }) {
            files.keys.all { row(it)?.state == DownloadState.DONE }
        }
        assertFalse("the screen came on", power.isInteractive)
        assertTrue("the cut file didn't go on from where it was", server.requests.any { it.path == "Album/CD 2/01 Cut.flac" && it.offset > 0 })

        val again = runBlocking { plan() }
        assertEquals(emptyList<Any>(), again.files)
        assertEquals(files.size, again.alreadyHere)
        // Under their own names, and nothing unfinished left.
        assertEquals(
            files.keys.map { "$FOLDER/Test/" + it.replace('?', '_') }.sorted(),
            shell("find $FOLDER -type f").lines().filter { it.isNotEmpty() }.sorted(),
        )

        // Deleted behind Audral's back: only that one would be fetched again.
        shell("rm $FOLDER/Test/Album/Three.mp3")
        assertEquals(listOf("Album/Three.mp3"), runBlocking { plan() }.files.map { it.first.path })

        server.close()
        shell("cmd connectivity airplane-mode enable")
        waitFor("airplane mode", 60_000) { container.connectivity.state.value == NetworkState.OFFLINE }
        for ((path, bytes) in files - "Album/Three.mp3") {
            val read = container.library.open(Location(source, path), Entry(path.substringAfterLast('/'), false, bytes.size.toLong(), null)).use {
                val read = ByteArray(it.size.toInt())
                var done = 0
                while (done < read.size) done += it.readAt(done.toLong(), read, done, read.size - done).also { count -> check(count > 0) }
                read
            }
            assertArrayEquals(path, bytes, read)
        }
    }

    private suspend fun plan() = container.downloads.plan(listOf(Location(source, "Album") to Entry("Album", true, null, null)))

    private fun row(path: String): DownloadRow? = runBlocking { container.database.downloads.get(Location(source, path)) }

    /** As the user would: Audral asks for a folder, and "Use this folder" and "Allow" are tapped in Android's picker. */
    private fun pickFolder(activity: ComponentActivity): Uri {
        val picked = AtomicReference<Uri?>()
        instrumentation.runOnMainSync {
            activity.activityResultRegistry.register("folder", OpenDocumentTree()) { picked.set(it) }
                .launch(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music/AudralTest"))
        }
        waitFor("the folder picker", 60_000, { "it shows " + nodes().mapNotNull { it.text }.toString() }) {
            if (picked.get() == null && !tap("Allow")) tap("Use this folder")
            // Time for the tap to take effect, or the next would land on the same button.
            SystemClock.sleep(500)
            picked.get() != null
        }
        val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(picked.get()!!, access)
        assertTrue(picked.get().toString().toUri().path!!.endsWith("AudralTest"))
        return picked.get()!!
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val all = ArrayList<AccessibilityNodeInfo>()
        fun add(node: AccessibilityNodeInfo?) {
            all += node ?: return
            for (i in 0 until node.childCount) add(node.getChild(i))
        }
        add(instrumentation.uiAutomation.rootInActiveWindow)
        return all
    }

    private fun tap(label: String): Boolean =
        nodes().find { it.isClickable && it.isEnabled && it.text?.toString().equals(label, ignoreCase = true) }
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true

    /** No shell parses [command]: it is split at spaces. */
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun waitFor(what: String, timeoutMs: Long = 30_000, state: () -> String = { "" }, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "timed out waiting for $what: ${state()}" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val FOLDER = "/sdcard/Music/AudralTest"
    }
}
