package xyz.frentzel.audral.source

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import xyz.frentzel.audral.testing.TestServer
import xyz.frentzel.audral.testing.testBytes
import xyz.frentzel.audral.testing.waitFor

/** Listing and streaming from a real HTTP server in this process. */
class RemoteTest {
    @get:Rule val folder = TemporaryFolder()
    private val login = Login("media", "pä:ss")
    private val server = TestServer(login)
    private val bytes = testBytes(3_000_000)
    private val entry = Entry("a b#.flac", false, bytes.size.toLong(), 1)

    @After fun stop() = server.close()

    private fun cache(max: Long = 1L shl 30) = StreamCache(folder.root, max)

    private fun ByteSource.readAll(from: Long = 0): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(10_000)
        var at = from
        while (true) {
            val count = readAt(at, buffer, 0, buffer.size)
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
            at += count
        }
    }

    @Test
    fun `lists with the login, sorted`() {
        server.pages["Al%bum/"] = """<a href="10.mp3">x</a><a href="9.mp3">x</a><a href="cd/">x</a>"""
        val source = RemoteSource(server.http(), cache())
        assertEquals(listOf("cd", "9.mp3", "10.mp3"), source.list("Al%bum").map { it.name })
        assertTrue(server.requests.single().authorized)
    }

    @Test
    fun `says what went wrong`() {
        assertThrows(SourceException.SignInFailed::class.java) { server.http(Login("media", "wrong")).get("a") }
        assertThrows(SourceException.NotFound::class.java) { server.http().get("a") }
        server.files["page/"] = TestServer.File(byteArrayOf(1))
        assertThrows(SourceException.NotAListing::class.java) { RemoteSource(server.http(), cache()).list("page") }
        server.failWith = 503
        assertTrue(assertThrows(SourceException.ServerError::class.java) { server.http().get("a") }.isTransient)
        server.close()
        assertTrue(assertThrows(SourceException.Unreachable::class.java) { server.http().get("a") }.isTransient)
    }

    @Test
    fun `a redirect to another origin never gets the password`() = TestServer(login).use { other ->
        server.redirects["a"] = other.base.toString() + "a"
        assertThrows(SourceException.Redirected::class.java) { server.http().get("a") }
        assertTrue(other.requests.isEmpty())
        // The same host under another name is another origin too.
        server.redirects["a"] = server.base.toString().replace("localhost", "127.0.0.1")
        assertThrows(SourceException.Redirected::class.java) { server.http().get("a") }
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `a redirect within the server is followed, and a loop ends`() {
        server.files["b"] = TestServer.File(byteArrayOf(7))
        server.redirects["a"] = "/music/b"
        server.http().get("a").use { assertEquals(7, it.body.read()) }
        server.redirects["loop"] = "/music/loop"
        assertThrows(SourceException.Redirected::class.java) { server.http().get("loop") }
    }

    @Test
    fun `the login isn't printed`() = assertFalse("$login".contains("ss"))

    @Test
    fun `streams a file, then serves it from the phone`() {
        server.files[entry.name] = TestServer.File(bytes)
        val cache = cache()
        cache.open(server.http(), entry.name, entry).use { source ->
            assertEquals(bytes.size.toLong(), source.size)
            assertArrayEquals(bytes, source.readAll())
            waitFor("the whole file") { source.isComplete }
        }
        assertEquals(1, server.requests.size)
        server.close()
        // Closing hands the file over; a new cache, as after a restart, has it too.
        waitFor("the file to be kept") { folder.root.listFiles()!!.none { it.name.endsWith(".partial") } }
        StreamCache(folder.root).open(server.http(), entry.name, entry).use { assertArrayEquals(bytes, it.readAll()) }
    }

    @Test
    fun `a file closed the moment it is whole is kept`() {
        val cache = cache()
        repeat(200) { i ->
            val small = Entry("$i", false, 50_000)
            server.files["$i"] = TestServer.File(testBytes(50_000, i))
            cache.open(server.http(), small.name, small).use { source -> while (!source.isComplete) Thread.onSpinWait() }
        }
        waitFor("the streams to end") { folder.root.listFiles()!!.none { it.name.endsWith(".partial") } }
        assertEquals(200, folder.root.listFiles()!!.size)
    }

    @Test
    fun `a seek ahead doesn't wait for what lies between, and the gap is filled later`() {
        server.files[entry.name] = TestServer.File(bytes)
        // The first request alone would take 9 seconds.
        server.beforeChunk = { _, _ -> if (server.requests.size == 1) Thread.sleep(50) }
        cache().open(server.http(), entry.name, entry).use { source ->
            source.readAt(0, ByteArray(10), 0, 10)
            assertArrayEquals(bytes.copyOfRange(2_500_000, bytes.size), source.readAll(2_500_000))
            assertEquals("bytes=2500000-", server.requests[1].range)
            waitFor("the gap") { source.isComplete }
            assertArrayEquals(bytes, source.readAll())
        }
    }

    @Test
    fun `goes on where a connection was cut`() {
        server.files[entry.name] = TestServer.File(bytes)
        server.cutAfter = 1_000_000
        cache().open(server.http(), entry.name, entry).use { assertArrayEquals(bytes, it.readAll()) }
        assertTrue(server.requests.drop(1).all { it.range != null })
    }

    @Test
    fun `a server without ranges still works`() {
        server.files[entry.name] = TestServer.File(bytes)
        server.ranges = false
        cache().open(server.http(), entry.name, entry).use { source ->
            assertArrayEquals(bytes.copyOfRange(2_900_000, bytes.size), source.readAll(2_900_000))
            assertArrayEquals(bytes, source.readAll())
        }
    }

    @Test
    fun `a file that changed halfway is an error, not a mix of two files`() {
        val file = TestServer.File(bytes)
        server.files[entry.name] = file
        server.cutAfter = 1_000_000
        server.beforeChunk = { _, sent ->
            if (sent > 500_000) {
                file.bytes = testBytes(bytes.size, seed = 2)
                file.modified = "Tue, 02 Jan 2024 12:00:00 GMT"
            }
        }
        cache().open(server.http(), entry.name, entry).use { source ->
            assertThrows(SourceException.Changed::class.java) { source.readAll() }
        }
    }

    @Test
    fun `a file that changed since it was listed plays as it is now`() {
        val now = testBytes(2_000_000, 7)
        server.files[entry.name] = TestServer.File(now)
        cache().open(server.http(), entry.name, entry).use { assertArrayEquals(now, it.readAll()) }
    }

    @Test
    fun `two readers share one stream, and each can close alone`() {
        server.files[entry.name] = TestServer.File(bytes)
        val cache = cache()
        val first = cache.open(server.http(), entry.name, entry)
        val second = cache.open(server.http(), entry.name, entry)
        second.readAt(0, ByteArray(10), 0, 10)
        second.close()
        assertThrows(IOException::class.java) { second.readAt(0, ByteArray(10), 0, 10) }
        assertArrayEquals(bytes, first.readAll())
        first.close()
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `two readers waiting in different places both get there`() {
        val go = CountDownLatch(1)
        server.files[entry.name] = TestServer.File(bytes)
        server.beforeChunk = { _, _ -> go.await() }
        cache().let { cache ->
            val readers = List(2) { cache.open(server.http(), entry.name, entry) }
            val results = List(2) { AtomicReference<ByteArray>() }
            val threads = readers.mapIndexed { i, reader -> thread { results[i].set(reader.readAll(1_200_000L * (i + 1))) } }
            Thread.sleep(50)
            go.countDown()
            threads.forEach { it.join(10_000) }
            results.forEachIndexed { i, result -> assertArrayEquals(bytes.copyOfRange(1_200_000 * (i + 1), bytes.size), result.get()) }
            readers.forEach { it.close() }
        }
    }

    @Test
    fun `closing wakes a read that waits`() {
        val held = CountDownLatch(1)
        server.files[entry.name] = TestServer.File(bytes)
        server.beforeChunk = { _, _ -> held.await() }
        val source = cache().open(server.http(), entry.name, entry)
        val failed = CountDownLatch(1)
        thread {
            try {
                source.readAt(0, ByteArray(10), 0, 10)
            } catch (_: IOException) {
                failed.countDown()
            }
        }
        Thread.sleep(50)
        source.close()
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        held.countDown()
    }

    @Test
    fun `gives up on a server that stays away, but not on what is here`() {
        server.files[entry.name] = TestServer.File(bytes)
        server.cutAfter = 100_000
        server.beforeChunk = { _, sent -> if (sent > 0) server.failWith = 503 }
        val stream = RemoteStream(server.http(), entry.name, entry.size, folder.newFile(), {}, {}, patienceMs = 300)
        stream.reader()!!.use { source ->
            assertThrows(SourceException.ServerError::class.java) { source.readAll() }
            assertEquals(10, source.readAt(0, ByteArray(10), 0, 10))
        }
    }

    @Test(timeout = 10_000)
    fun `a seek while the server is away gives up too, without storming it`() {
        val held = CountDownLatch(1)
        server.files[entry.name] = TestServer.File(bytes)
        server.beforeChunk = { _, sent -> if (sent > 100_000) held.await() }
        val stream = RemoteStream(server.http(), entry.name, entry.size, folder.newFile(), {}, {}, patienceMs = 300)
        stream.reader()!!.use { source ->
            source.readAt(0, ByteArray(10), 0, 10)
            server.failWith = 503
            // Lets the JVM's read return; Android's returns by itself when the connection is cut.
            thread { Thread.sleep(50); held.countDown() }
            assertThrows(SourceException.ServerError::class.java) { source.readAt(2_500_000, ByteArray(10), 0, 10) }
        }
        assertTrue("${server.requests.size} requests", server.requests.size < 10)
    }

    @Test(timeout = 20_000)
    fun `cuts far apart, with music in between, don't add up to a server that is away`() {
        server.files[entry.name] = TestServer.File(bytes)
        server.cutAfter = 700_000
        server.beforeChunk = { _, _ -> Thread.sleep(10) } // Some 400 ms from cut to cut.
        val stream = RemoteStream(server.http(), entry.name, entry.size, folder.newFile(), {}, {}, patienceMs = 300)
        stream.reader()!!.use { assertArrayEquals(bytes, it.readAll()) }
    }

    @Test(timeout = 10_000)
    fun `a stream that failed isn't handed to the next who asks`() {
        val cache = cache()
        cache.open(server.http(), entry.name, entry).use { failed ->
            assertThrows(SourceException.NotFound::class.java) { failed.readAll() }
            server.files[entry.name] = TestServer.File(bytes)
            cache.open(server.http(), entry.name, entry).use { assertArrayEquals(bytes, it.readAll()) }
        }
    }

    @Test(timeout = 10_000)
    fun `a full phone is named, not blamed on the server`() {
        server.files[entry.name] = TestServer.File(bytes)
        val stream = RemoteStream(server.http(), entry.name, entry.size, java.io.File("/dev/full"), {}, {}, patienceMs = 1_000)
        stream.reader()!!.use { source ->
            val error = assertThrows(SourceException::class.java) { source.readAt(0, ByteArray(10), 0, 10) }
            assertTrue(error.message!!, "space" in error.message!!)
        }
    }

    @Test
    fun `streams on after Android cleared the cache`() {
        server.files[entry.name] = TestServer.File(bytes)
        val dir = java.io.File(folder.root, "streams")
        val cache = StreamCache(dir)
        dir.deleteRecursively()
        cache.open(server.http(), entry.name, entry).use { assertArrayEquals(bytes, it.readAll()) }
    }

    @Test
    fun `drops the least recently played files beyond the limit`() {
        val cache = cache(max = 5_000_000)
        for (name in listOf("1", "2", "3")) {
            server.files[name] = TestServer.File(testBytes(2_000_000, name.toInt()))
            cache.open(server.http(), name, Entry(name, false, 2_000_000)).use { source -> waitFor("the file") { source.isComplete } }
            waitFor("the stream to end") { folder.root.listFiles()!!.none { it.name.endsWith(".partial") } }
            folder.root.listFiles()!!.forEach { it.setLastModified(it.lastModified() - 10_000) }
        }
        waitFor("the limit") { folder.root.listFiles()!!.sumOf { it.length() } <= 5_000_000 }
        assertEquals(2, folder.root.listFiles()!!.size)
        server.requests.clear()
        cache.open(server.http(), "3", Entry("3", false, 2_000_000)).close()
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `ranges merge and find gaps`() {
        val ranges = Ranges()
        ranges.add(10, 20)
        ranges.add(30, 40)
        assertEquals(0L, ranges.firstGap(0, 50))
        assertEquals(20L, ranges.firstGap(10, 50))
        ranges.add(20, 30)
        assertEquals(40L, ranges.endOf(10))
        assertFalse(ranges.covers(0, 40))
        ranges.add(0, 10)
        assertTrue(ranges.covers(0, 40))
    }
}
