package xyz.frentzel.audral.source

import android.net.Uri
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
import xyz.frentzel.audral.download.DownloadManager
import xyz.frentzel.audral.download.DownloadRunner
import xyz.frentzel.audral.testing.FakeVault
import xyz.frentzel.audral.testing.TestServer
import xyz.frentzel.audral.testing.testBytes
import xyz.frentzel.audral.testing.waitFor

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class LibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private val database = AudralDatabase(context, name = null)
    private val server = TestServer()
    private var network = NetworkState.UNMETERED
    private val library by lazy { Library(database, FakeVault(), context.contentResolver, StreamCache(File(folder.root, "cache")), { network }) }
    private val id = runBlocking { database.sources.save(Source(0, SourceKind.SERVER, "Home", server.base.toString()), null) }
    private val bytes = testBytes(100_000)
    private val at = Location(id, "a.flac")
    private val entry = Entry("a.flac", false, 100_000, 1)

    @After
    fun stop() {
        server.close()
        database.close()
    }

    private fun ByteSource.readAll() = use { source -> ByteArray(source.size.toInt()).also { all ->
        var done = 0
        while (done < all.size) done += source.readAt(done.toLong(), all, done, all.size - done)
    } }

    @Test
    fun `a track streamed in full plays again without a network`() {
        server.files["a.flac"] = TestServer.File(bytes)
        library.open(at, entry).use { source -> waitFor("the file") { source.isComplete } }
        waitFor("the cache") { File(folder.root, "cache").listFiles()!!.none { it.name.endsWith(".partial") } }
        network = NetworkState.OFFLINE
        assertArrayEquals(bytes, library.open(at, entry).readAll())
        assertThrows(SourceException.Offline::class.java) { library.open(Location(id, "b.flac"), entry) }
    }

    @Test
    fun `a downloaded track plays also when the password can't be read`() = runBlocking {
        val copy = folder.newFile("a.flac").apply { writeBytes(bytes) }
        database.sources.save(Source(id, SourceKind.SERVER, "Home", server.base.toString(), "ann"), null)
        database.downloads.enqueue(listOf(at to entry))
        database.downloads.setDone(database.downloads.get(at)!!.id, Uri.fromFile(copy).toString())
        assertArrayEquals(bytes, library.open(at, entry).readAll())
    }

    @Test
    fun `dotfiles are neither listed nor found in a folder, also in listings from before`() = runBlocking {
        server.pages[""] = """<a href="._a.flac">x</a><a href="a.flac">x</a><a href=".hidden/">x</a><a href="b/">x</a>"""
        server.pages["b/"] = """<a href=".c.flac">x</a><a href="c.flac">x</a>"""
        assertEquals(listOf("b", "a.flac"), library.list(Location(id, "")).map { it.name }.sortedByDescending { it == "b" })
        val found = library.walk(listOf(Location(id, "b") to Entry("b", true)), ::isAudio)
        assertEquals(listOf("b/c.flac"), found.map { it.first.path })
        database.listings.save(Location(id, "old"), listOf(Entry(".d.flac", false), Entry("d.flac", false)))
        assertEquals(listOf("d.flac"), library.remembered(Location(id, "old"))?.map { it.name })
    }

    @Test
    fun `two servers of one name don't share a folder`() = runBlocking {
        val other = database.sources.save(Source(0, SourceKind.SERVER, "home", "https://b.org/"), null)
        assertEquals("Home", library.folderOf(id))
        assertEquals("home ($other)", library.folderOf(other))
    }

    @Test
    fun `a download deleted with another app is offered again`() = runBlocking {
        val copies = listOf("a.flac", "b.flac").map { name ->
            val copy = folder.newFile(name).apply { writeBytes(bytes) }
            val file = Location(id, name) to entry.copy(name = name)
            database.downloads.enqueue(listOf(file))
            database.downloads.setDone(database.downloads.get(file.first)!!.id, Uri.fromFile(copy).toString())
            file
        }
        val runner = DownloadRunner(database.downloads, library::http, { "Home" })
        val manager = DownloadManager(context, library, database.downloads, Prefs(context), runner)
        assertEquals(2, manager.plan(copies).alreadyHere)
        File(folder.root, "a.flac").delete()
        val plan = manager.plan(copies)
        assertEquals(listOf("a.flac"), plan.files.map { it.second.name })
        assertEquals(1, plan.alreadyHere)
    }
}
