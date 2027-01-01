package xyz.frentzel.audral.source

import android.provider.DocumentsContract
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
import xyz.frentzel.audral.testing.installFiles
import xyz.frentzel.audral.testing.testBytes
import xyz.frentzel.audral.testing.waitFor

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class LibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private val database = AudralDatabase(context, name = null)
    private val server = TestServer()
    private val prefs = Prefs(context)
    private var network = NetworkState.UNMETERED
    private val library by lazy { Library(database, FakeVault(), context.contentResolver, StreamCache(File(folder.root, "cache")), { network }, prefs) }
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

    /** A music folder on the phone, as the picker gives it. */
    private fun musicFolder(name: String): File {
        installFiles(folder.root)
        runBlocking { library.addFolder(tree(name), name) }
        return folder.newFolder(name)
    }

    private fun tree(name: String) = DocumentsContract.buildTreeDocumentUri("test.files", "primary:$name")
    private fun File.with(path: String, bytes: ByteArray) = File(this, path).apply { parentFile!!.mkdirs() }.also { it.writeBytes(bytes) }

    @Test
    fun `a downloaded track plays also when the password can't be read`() = runBlocking {
        musicFolder("Music").with("Home/a.flac", bytes)
        database.sources.save(Source(id, SourceKind.SERVER, "Home", server.base.toString(), "ann"), null)
        assertArrayEquals(bytes, library.open(at, entry).readAll())
    }

    @Test
    fun `what is on the phone is what the music folders have now`() = runBlocking {
        val music = musicFolder("Music")
        val card = musicFolder("Card")
        val copy = music.with("Home/Live_ One/a.flac", bytes)
        card.with("Home/b.flac", bytes)
        val folder = Entry("Live: One", true)
        assertTrue(folder in library.onPhone(Location(id, "")))
        assertTrue(entry.copy(name = "b.flac") in library.onPhone(Location(id, "")))
        assertTrue(entry in library.onPhone(Location(id, "Live: One")))
        copy.parentFile!!.deleteRecursively()
        assertFalse(folder in library.onPhone(Location(id, "")))
        assertFalse(entry in library.onPhone(Location(id, "Live: One")))
    }

    @Test
    fun `downloads go to the default music folder, or else the first`() = runBlocking {
        assertNull(library.musicFolders().firstOrNull())
        musicFolder("Card")
        musicFolder("Music")
        assertEquals("Card", library.musicFolders().first().name)
        prefs.setDefaultFolder(tree("Music").toString())
        assertEquals("Music", library.musicFolders().first().name)
        library.remove(library.musicFolders().first())
        assertEquals(listOf("Card"), library.musicFolders().map { it.name })
    }

    @Test
    fun `the download folder of before is the default only if it is a music folder`() = runBlocking {
        musicFolder("Card")
        musicFolder("Music")
        folder.newFolder("Old")
        prefs.oldDownloadFolder = tree("Old").toString()
        assertEquals(listOf("Card", "Music"), library.musicFolders().map { it.name })
        assertNull(prefs.oldDownloadFolder)
        prefs.oldDownloadFolder = tree("Music").toString()
        assertEquals(listOf("Music", "Card"), library.musicFolders().map { it.name })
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
    fun `a name that begins with an ellipsis isn't hidden`() = runBlocking {
        server.pages[""] = """<a href="...And%20Justice%20for%20All/">x</a><a href=".Trash/">x</a><a href="...Baby.mp3">x</a>"""
        assertEquals(listOf("...And Justice for All", "...Baby.mp3"), library.list(Location(id, "")).map { it.name })
    }

    @Test
    fun `with a server goes what was fetched of its waiting downloads, and nothing else`() = runBlocking {
        val music = musicFolder("Music")
        val done = music.with("Home/b.flac", bytes)
        server.files["a.flac"] = TestServer.File(bytes)
        server.cutAfter = 50_000
        val runner = DownloadRunner(database.downloads, library::http, library::folderOf, retryPauseMs = 60_000)
        val manager = DownloadManager(context, library, database.downloads, prefs, runner)
        database.downloads.enqueue(listOf(at to entry))
        val running = launch(Dispatchers.Default) { runner.run { manager.store()!! } }
        waitFor("a part") { File(music, "Home").list()!!.any { it.endsWith(".part") } && server.requests.isNotEmpty() && runner.progress.value.values.any { it > 0 } }
        running.cancelAndJoin()
        assertTrue(File(music, "Home").list()!!.any { it.endsWith(".part") })
        manager.removeSource(database.sources.get(id)!!)
        assertEquals(listOf("b.flac"), File(music, "Home").list()!!.toList())
        assertTrue(done.exists())
        assertNull(database.sources.get(id))
    }

    @Test
    fun `two servers of one name don't share a folder, and a new name changes nothing`() = runBlocking {
        val other = database.sources.save(Source(0, SourceKind.SERVER, "home", "https://b.org/"), null)
        assertEquals("Home", library.folderOf(id))
        assertEquals("home (2)", library.folderOf(other))
        library.saveServer(id, "A new name", server.base.toString(), null, keepPassword = false)
        assertEquals("Home", library.folderOf(id))
    }

    @Test
    fun `a download deleted with another app is fetched again, whether the list was cleared or not`() = runBlocking {
        val music = musicFolder("Music")
        val files = listOf("a.flac", "b.flac").map { Location(id, it) to entry.copy(name = it) }
        val runner = DownloadRunner(database.downloads, library::http, library::folderOf)
        val manager = DownloadManager(context, library, database.downloads, prefs, runner)
        for (cleared in listOf(false, true)) {
            for ((at, _) in files) server.files[at.path] = TestServer.File(bytes)
            database.downloads.enqueue(manager.plan(files).files)
            runner.run { manager.store()!! }
            if (cleared) manager.clearDone()
            assertEquals(if (cleared) 0 else 2, manager.all.first().size)
            assertEquals(2, manager.plan(files).alreadyHere)
            assertTrue(File(music, "Home/a.flac").delete())
            val plan = manager.plan(files)
            assertEquals(listOf("a.flac"), plan.files.map { it.second.name })
            assertEquals(1, plan.alreadyHere)
            database.downloads.enqueue(plan.files)
            runner.run { manager.store()!! }
            assertArrayEquals(bytes, File(music, "Home/a.flac").readBytes())
        }
        // Its tags edited on the phone: fetching it again would undo that.
        val edited = File(music, "Home/b.flac").apply { appendBytes(byteArrayOf(1)) }
        assertEquals(2, manager.plan(files).alreadyHere)
        edited.writeBytes(bytes)
        // Another version of the same size: that the first was fetched is known although the list is cleared.
        manager.clearDone()
        val changed = files.map { (at, entry) -> at to entry.copy(modified = 2) }
        assertEquals(2, manager.plan(changed).files.size)
        // Put there by the user, and never downloaded.
        music.with("Home/c.flac", bytes)
        assertEquals(1, manager.plan(listOf(Location(id, "c.flac") to entry.copy(name = "c.flac"))).alreadyHere)
    }
}
