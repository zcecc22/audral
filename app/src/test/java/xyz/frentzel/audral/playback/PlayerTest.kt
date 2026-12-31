package xyz.frentzel.audral.playback

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.frentzel.audral.core.db.AudralDatabase
import xyz.frentzel.audral.core.net.NetworkState
import xyz.frentzel.audral.core.prefs.Prefs
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Library
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.source.StreamCache
import xyz.frentzel.audral.testing.FakeVault
import xyz.frentzel.audral.testing.TestServer
import xyz.frentzel.audral.testing.testBytes
import xyz.frentzel.audral.testing.waitFor

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class PlayerTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private val database = AudralDatabase(context, name = null)
    private val server = TestServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun stop() {
        scope.cancel()
        server.close()
        database.close()
    }

    @Test
    fun `the title changes with the track, also while the server keeps the last cover waiting`() {
        val id = runBlocking { database.sources.save(Source(0, SourceKind.SERVER, "Home", server.base.toString()), null) }
        val held = CountDownLatch(1)
        for (name in listOf("a/1.flac", "b/2.flac")) server.files[name] = TestServer.File(testBytes(1_000))
        server.pages["a/"] = ""
        server.beforeChunk = { path, _ -> if (path == "a/") held.await() }
        server.pages["b/"] = ""
        val library = Library(database, FakeVault(), context.contentResolver, StreamCache(File(folder.root, "cache")), { NetworkState.UNMETERED }, Prefs(context))
        // Nothing here plays: every track waits to be opened.
        val engine = PlaybackEngine({ held.await(); throw IOException("over") }, { throw IOException() }, { throw IOException() })
        val player = Player(context, scope, library, database.queue, Prefs(context), engine)
        player.play(listOf("a/1.flac", "b/2.flac").map { Location(id, it) to Entry(it.substringAfter('/'), false, 1_000, 1) })
        waitFor("the first folder to be asked for") { server.requests.any { it.path == "a/" } }
        player.next()
        waitFor("the second title", timeoutMs = 3_000) { player.nowPlaying.value?.title == "2" }
        held.countDown()
    }
}
