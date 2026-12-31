package xyz.frentzel.audral.download

import android.app.Application
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.testing.FileStore
import xyz.frentzel.audral.testing.TestServer
import xyz.frentzel.audral.testing.testBytes
import xyz.frentzel.audral.testing.waitFor

/** Downloads from a real HTTP server in this process into real files. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DownloadRunnerTest {
    @get:Rule val folder = TemporaryFolder()
    private val database = AudralDatabase(RuntimeEnvironment.getApplication(), name = null)
    private val downloads = database.downloads
    private val server = TestServer()
    private val store by lazy { FileStore(folder.root) }
    private val source = runBlocking { database.sources.save(Source(0, SourceKind.SERVER, "My: Server", "https://a.org/"), null) }
    private val runner = DownloadRunner(downloads, { server.http() }, { "My: Server" }, retryPauseMs = 1)

    /** Mon, 01 Jan 2024 12:00:00 GMT, as [TestServer.File] says. */
    private val modified = 1_704_110_400_000

    @After
    fun stop() {
        server.close()
        database.close()
    }

    private fun serve(path: String, size: Int = 300_000, seed: Int = path.hashCode()): ByteArray =
        testBytes(size, seed).also { server.files[path] = TestServer.File(it) }

    private fun entry(path: String, size: Int) = Location(source, path) to Entry(path.substringAfterLast('/'), false, size.toLong(), modified)
    private fun enqueue(path: String, size: Int = 300_000) = runBlocking { downloads.enqueue(listOf(entry(path, size))) }
    private fun run() = runBlocking { withTimeout(20_000) { runner.run { store } } }
    private fun row(path: String) = runBlocking { downloads.get(Location(source, path)) }
    private fun file(path: String) = File(folder.root, "My_ Server/$path")

    @Test
    fun `downloads into the same folders, two at a time`() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        server.beforeChunk = { _, sent ->
            if (sent == 0) most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            Thread.sleep(2)
            if (sent >= 280_000) now.decrementAndGet()
        }
        val files = (1..7).associate { i -> "Artist/Album $i/$i.flac".let { it to serve(it) } }
        files.keys.forEach { enqueue(it) }
        run()
        for ((path, bytes) in files) {
            assertArrayEquals(bytes, file(path).readBytes())
            assertEquals(DownloadState.DONE, row(path)?.state)
            assertEquals(file(path).path, row(path)?.documentUri)
        }
        assertEquals(2, most.get())
        assertTrue(runner.progress.value.isEmpty())
    }

    @Test
    fun `goes on where a cut connection left off, as long as it gets further`() {
        val bytes = serve("a.flac", 2_000_000)
        enqueue("a.flac", 2_000_000)
        server.cutAfter = 200_000
        run()
        assertArrayEquals(bytes, file("a.flac").readBytes())
        assertTrue(server.requests.drop(1).all { it.range != null })
    }

    @Test
    fun `those still waiting go to the music folder chosen meanwhile`() {
        val files = (1..4).map { "$it.flac" }.associateWith { serve(it) }
        files.keys.forEach { enqueue(it) }
        val other = FileStore(folder.newFolder("Card"))
        runBlocking { withTimeout(20_000) { runner.run { if (row("1.flac")?.state == DownloadState.DONE) other else store } } }
        assertTrue(file("1.flac").exists())
        assertArrayEquals(files["4.flac"], File(folder.root, "Card/My_ Server/4.flac").readBytes())
    }

    @Test
    fun `resumes also when the listing's date isn't the server's to the second`() {
        // nginx lists minutes.
        val bytes = serve("a.flac", 2_000_000)
        server.files["a.flac"]!!.modified = "Mon, 01 Jan 2024 12:00:42 GMT"
        enqueue("a.flac", 2_000_000)
        runBlocking { downloads.enqueue(listOf(Location(source, "b.flac") to Entry("b.flac", false))) }
        val undated = serve("b.flac", 2_000_000)
        server.cutAfter = 300_000
        run()
        assertArrayEquals(bytes, file("a.flac").readBytes())
        assertArrayEquals(undated, file("b.flac").readBytes())
    }

    @Test
    fun `stopping keeps the part, and the next run finishes it`() {
        val bytes = serve("a.flac", 1_000_000)
        enqueue("a.flac", 1_000_000)
        val held = CountDownLatch(1)
        server.beforeChunk = { _, sent -> if (sent > 500_000) held.await() }
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            waitFor("half of it") { (runner.progress.value.values.firstOrNull() ?: 0) > 400_000 }
            // Lets the JVM's read return; Android's returns by itself when the connection is cut.
            launch(Dispatchers.Default) { kotlinx.coroutines.delay(50); held.countDown() }
            job.cancelAndJoin()
        }
        assertEquals(DownloadState.WAITING, row("a.flac")?.state)
        assertTrue(store.parts("My_ Server/a.flac").single().length() > 400_000)
        server.beforeChunk = { _, _ -> }
        run()
        assertArrayEquals(bytes, file("a.flac").readBytes())
        assertTrue(store.parts("My_ Server/a.flac").isEmpty())
        assertTrue(server.requests.last().range != null)
    }

    @Test
    fun `a part of an older version isn't continued`() {
        file("a.flac.part").apply { parentFile!!.mkdirs() }.writeBytes(testBytes(100_000, 99))
        val bytes = serve("a.flac")
        server.files["a.flac"]!!.modified = "Tue, 02 Jan 2024 12:00:00 GMT"
        enqueue("a.flac")
        run()
        assertArrayEquals(bytes, file("a.flac").readBytes())
    }

    /** Stops a run once some of "a.flac" is here. */
    private fun fetchSome() {
        server.cutAfter = 100_000
        server.beforeChunk = { _, sent -> if (sent > 80_000) server.failWith = 503 }
        val slow = DownloadRunner(downloads, { server.http() }, { "My: Server" }, retryPauseMs = 5_000)
        runBlocking {
            val job = launch(Dispatchers.Default) { slow.run { store } }
            waitFor("some of it") { server.failWith != null && (slow.progress.value.values.firstOrNull() ?: 0) > 0 }
            kotlinx.coroutines.delay(100)
            job.cancelAndJoin()
        }
        server.cutAfter = Int.MAX_VALUE
        server.beforeChunk = { _, _ -> }
        server.failWith = null
    }

    @Test
    fun `a file replaced on the server between two runs isn't a mix of both`() {
        serve("a.flac")
        enqueue("a.flac")
        fetchSome()
        val replaced = serve("a.flac", 400_000, seed = 9)
        server.files["a.flac"]!!.modified = "Tue, 02 Jan 2024 12:00:00 GMT"
        runBlocking { downloads.enqueue(listOf(Location(source, "a.flac") to Entry("a.flac", false, 400_000, modified + 86_400_000))) }
        run()
        assertEquals(DownloadState.DONE, row("a.flac")?.state)
        assertArrayEquals(replaced, file("a.flac").readBytes())
        assertEquals(listOf("a.flac"), file("a.flac").parentFile!!.list()!!.toList())
    }

    @Test
    fun `removed and queued again while it is fetched, it still comes out right`() {
        val bytes = serve("a.flac", 2_000_000)
        enqueue("a.flac", 2_000_000)
        val go = CountDownLatch(1)
        server.beforeChunk = { _, sent -> if (sent > 100_000 && server.requests.size == 1) go.await() else Thread.sleep(1) }
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            waitFor("some of it") { runner.progress.value.isNotEmpty() }
            downloads.remove(listOf(row("a.flac")!!.id))
            enqueue("a.flac", 2_000_000)
            enqueue("b.flac")
            serve("b.flac")
            kotlinx.coroutines.delay(300)
            go.countDown()
            withTimeout(15_000) { job.join() }
        }
        assertEquals(null, row("a.flac")?.error)
        assertEquals(DownloadState.DONE, row("a.flac")?.state)
        assertArrayEquals(bytes, file("a.flac").readBytes())
        assertEquals(DownloadState.DONE, row("b.flac")?.state)
    }

    @Test
    fun `queued in a new version while the old one is fetched, the new one is what stays`() {
        serve("a.flac")
        enqueue("a.flac")
        val go = CountDownLatch(1)
        server.beforeChunk = { _, sent -> if (sent > 100_000) go.await() }
        val replaced = testBytes(300_000, 9)
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            waitFor("some of it") { runner.progress.value.isNotEmpty() }
            server.files["a.flac"] = TestServer.File(replaced, "Tue, 02 Jan 2024 12:00:00 GMT")
            downloads.enqueue(listOf(Location(source, "a.flac") to Entry("a.flac", false, 300_000, modified + 86_400_000)))
            go.countDown()
            withTimeout(15_000) { job.join() }
        }
        assertEquals(DownloadState.DONE, row("a.flac")?.state)
        assertArrayEquals(replaced, file("a.flac").readBytes())
    }

    @Test
    fun `a whole part of unknown size that couldn't be put in place`() {
        val bytes = serve("a.flac")
        runBlocking { downloads.enqueue(listOf(Location(source, "a.flac") to Entry("a.flac", false, null, modified))) }
        store.failFinish = true
        run()
        assertEquals(null, row("a.flac")?.error)
        assertArrayEquals(bytes, file("a.flac").readBytes())
    }

    @Test
    fun `files queued during the last one still go two at a time`() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        val go = CountDownLatch(1)
        server.beforeChunk = { path, sent ->
            if (path == "a.flac") go.await()
            else {
                if (sent == 0) most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                Thread.sleep(10)
                if (sent >= 280_000) now.decrementAndGet()
            }
        }
        serve("a.flac")
        enqueue("a.flac")
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            waitFor("the first") { server.requests.isNotEmpty() }
            kotlinx.coroutines.delay(200)
            for (i in 1..4) serve("$i.flac").also { enqueue("$i.flac") }
            go.countDown()
            withTimeout(15_000) { job.join() }
        }
        assertEquals(2, most.get())
    }

    @Test
    fun `a file that is there already isn't fetched, but a changed one is`() {
        val bytes = serve("a.flac")
        file("a.flac").apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        enqueue("a.flac")
        run()
        assertEquals(DownloadState.DONE, row("a.flac")?.state)
        assertTrue(server.requests.isEmpty())
        // The same size with a new date: only the date tells.
        val changed = serve("a.flac", seed = 5)
        runBlocking { downloads.enqueue(listOf(entry("a.flac", 300_000).let { (at, entry) -> at to entry.copy(modified = modified + 1_000) })) }
        run()
        assertArrayEquals(changed, file("a.flac").readBytes())
    }

    @Test
    fun `a failure is told, and doesn't stop the others`() {
        serve("size.flac", 200_000)
        serve("b.flac")
        listOf("gone.flac", "size.flac", "b.flac").forEach { enqueue(it) }
        run()
        assertEquals("Not found: it may have been moved or deleted", row("gone.flac")?.error)
        assertEquals("The file changed on the server", row("size.flac")?.error)
        assertEquals(DownloadState.DONE, row("b.flac")?.state)
        // Nothing half done passes for the file.
        assertFalse(file("size.flac").exists())
    }

    @Test
    fun `a server that is down fails the file after a few tries, and trying again works`() {
        val bytes = serve("a.flac")
        enqueue("a.flac")
        server.failWith = 503
        run()
        assertEquals(DownloadState.FAILED, row("a.flac")?.state)
        assertEquals(5, server.requests.size)
        server.failWith = null
        runBlocking { downloads.retryFailed() }
        run()
        assertArrayEquals(bytes, file("a.flac").readBytes())
    }

    @Test
    fun `a server that can't be reached is waited for, however long`() {
        enqueue("a.flac")
        server.close()
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            kotlinx.coroutines.delay(500)
            assertTrue(job.isActive)
            job.cancelAndJoin()
        }
        assertEquals(DownloadState.WAITING, row("a.flac")?.state)
    }

    @Test
    fun `a part of a file without a date is started over`() {
        file("a.flac.part").apply { parentFile!!.mkdirs() }.writeBytes(testBytes(100_000, 99))
        val bytes = serve("a.flac")
        runBlocking { downloads.enqueue(listOf(Location(source, "a.flac") to Entry("a.flac", false, 300_000))) }
        run()
        assertArrayEquals(bytes, file("a.flac").readBytes())
    }

    @Test
    fun `a full phone stops the run, and nothing is marked as failed`() {
        serve("a.flac")
        serve("b.flac")
        enqueue("a.flac")
        enqueue("b.flac")
        store.capacity = 100_000
        assertThrows(NoSpace::class.java) { run() }
        assertEquals(DownloadState.WAITING, row("a.flac")?.state)
        assertEquals(DownloadState.WAITING, row("b.flac")?.state)
    }

    @Test
    fun `one removed while it is fetched leaves nothing behind`() {
        serve("a.flac")
        enqueue("a.flac")
        val gone = CountDownLatch(1)
        server.beforeChunk = { _, sent -> if (sent > 100_000) gone.await() }
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            waitFor("some of it") { runner.progress.value.isNotEmpty() }
            downloads.remove(listOf(row("a.flac")!!.id))
            gone.countDown()
            withTimeout(10_000) { job.join() }
        }
        assertNull(row("a.flac"))
        assertFalse(file("a.flac").exists())
    }

    @Test
    fun `one that was on the phone all along stays, also if it is removed that moment`() {
        val bytes = serve("a.flac")
        file("a.flac").apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        enqueue("a.flac")
        val removing = object : DownloadStore by store {
            override fun find(path: String, size: Long) = store.find(path, size).also { runBlocking { downloads.remove(listOf(row("a.flac")!!.id)) } }
        }
        runBlocking { withTimeout(20_000) { runner.run { removing } } }
        assertArrayEquals(bytes, file("a.flac").readBytes())
    }

    @Test
    fun `one removed while the server is away leaves nothing behind`() {
        serve("a.flac")
        enqueue("a.flac")
        fetchSome()
        assertEquals(1, store.parts("My_ Server/a.flac").size)
        server.close()
        runBlocking {
            val job = launch(Dispatchers.Default) { runner.run { store } }
            kotlinx.coroutines.delay(100)
            downloads.remove(listOf(row("a.flac")!!.id))
            withTimeout(10_000) { job.join() }
        }
        assertTrue(store.parts("My_ Server/a.flac").isEmpty())
    }

    @Test
    fun `an empty file and one of unknown size`() {
        serve("empty.flac", 0)
        val bytes = serve("b.flac")
        enqueue("empty.flac", 0)
        runBlocking { downloads.enqueue(listOf(Location(source, "b.flac") to Entry("b.flac", false))) }
        run()
        assertEquals(0, file("empty.flac").length())
        assertArrayEquals(bytes, file("b.flac").readBytes())
    }

    @Test
    fun `names as Android's storage writes them`() {
        assertEquals("AC_DC_ _Live_", safeName("AC/DC: \"Live\""))
        assertEquals("Björk 音楽 #1 & 'q'.flac", safeName("Björk 音楽 #1 & 'q'.flac"))
        assertEquals("_", safeName(".."))
        assertEquals("Mon, 01 Jan 2024 12:00:00 GMT", httpDate(modified))
        assertEquals("Fri, 05 Jan 2024 01:02:03 GMT", httpDate(1_704_416_523_000))
    }
}
