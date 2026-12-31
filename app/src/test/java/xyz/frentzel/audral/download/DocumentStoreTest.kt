package xyz.frentzel.audral.download

import android.app.Application
import android.provider.DocumentsContract
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.LocalSource
import xyz.frentzel.audral.source.SourceException
import xyz.frentzel.audral.testing.FilesProvider
import xyz.frentzel.audral.testing.installFiles
import xyz.frentzel.audral.testing.testBytes

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DocumentStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val resolver = RuntimeEnvironment.getApplication().contentResolver
    private val tree = DocumentsContract.buildTreeDocumentUri("test.files", "primary:Music")
    private val music by lazy { File(folder.root, "Music") }
    private val store get() = DocumentStore(resolver, tree)
    private val bytes = testBytes(300_000)
    private lateinit var provider: FilesProvider
    private companion object {
        const val V = "0123abcd"
    }

    @Before
    fun provider() {
        provider = installFiles(folder.root)
        music.mkdir()
    }

    private fun DownloadStore.write(path: String, bytes: ByteArray) = part(path, V).use { part ->
        part.append(bytes, bytes.size)
        part.finish()
    }

    @Test
    fun `writes, finds and deletes a file in folders it makes`() {
        assertNull(store.find("Home/A: B/1.flac", 300_000))
        val uri = store.write("Home/A: B/1.flac", bytes)
        val file = File(music, "Home/A_ B/1.flac")
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(listOf("1.flac"), file.parentFile!!.list()!!.toList())
        assertEquals(uri, store.find("Home/A: B/1.flac", 300_000))
        assertNull(store.find("Home/A: B/1.flac", 1))
        store.delete(uri)
        assertFalse(file.exists())
        store.delete(uri)
    }

    @Test
    fun `goes on with a part, starts one over, and replaces an old file`() {
        store.part("a/1.flac", V).use { it.append(bytes, 100_000) }
        store.part("a/1.flac", V).use { part ->
            assertEquals(100_000, part.length)
            part.append(bytes.copyOfRange(100_000, 300_000), 200_000)
            part.finish()
        }
        assertArrayEquals(bytes, File(music, "a/1.flac").readBytes())
        val newer = testBytes(5_000, 2)
        store.part("a/1.flac", V).use { part ->
            part.append(bytes, 9_000)
            part.clear()
            assertEquals(0, part.length)
            part.append(newer, newer.size)
            part.finish()
        }
        assertArrayEquals(newer, File(music, "a/1.flac").readBytes())
        assertEquals(1, File(music, "a").list()!!.size)
    }

    @Test
    fun `a part that is no longer wanted goes, also twice`() {
        val part = store.part("a/1.flac", V)
        part.append(bytes, 1_000)
        store.deletePart("a/1.flac")
        part.discard()
        store.deletePart("a/1.flac")
        store.deletePart("never/there.flac")
        assertEquals(0, File(music, "a").list()!!.size)
        assertFalse(File(music, "never").exists())
    }

    @Test
    fun `a part of another version goes, a file of a similar name stays`() {
        store.part("a/1.flac", V).use { it.append(bytes, 1_000) }
        File(music, "a/1.flac.part").writeBytes(bytes) // As 0.1.2 named it.
        File(music, "a/1.flac.bak.part").writeBytes(bytes)
        store.part("a/1.flac", "ffff0000").use { assertEquals(0, it.length) }
        assertEquals(setOf("1.flac.ffff0000.part", "1.flac.bak.part"), File(music, "a").list()!!.toSet())
    }

    @Test
    fun `folders that differ only in case are one, every time`() {
        store.write("Live/1.flac", bytes)
        store.write("LIVE/2.flac", bytes)
        store.write("LIVE/3.flac", bytes)
        assertEquals(listOf("Live"), music.list()!!.toList())
        assertNotNull(store.find("live/3.flac", 300_000))
    }

    @Test
    fun `a file Android refuses to make or rename is an error, not a crash`() {
        val part = store.part("a/1.flac", V)
        provider.broken = true
        assertThrows(java.io.IOException::class.java) { part.finish() }
        assertThrows(java.io.IOException::class.java) { store.part("a/2.flac", V) }
        assertThrows(java.io.IOException::class.java) { store.part("b/1.flac", V) }
    }

    @Test
    fun `a full phone is told from other failures`() {
        provider.full = true
        store.part("a/1.flac", V).use { part -> assertThrows(NoSpace::class.java) { part.append(bytes, 1_000) } }
    }

    @Test
    fun `a folder with a file's name is never deleted for it`() {
        val kept = File(music, "a/1.flac/kept.txt")
        kept.parentFile!!.mkdirs()
        kept.writeText("mine")
        assertThrows(java.io.IOException::class.java) { store.write("a/1.flac", bytes) }
        assertTrue(kept.exists())
    }

    @Test
    fun `a folder deleted with another app is made again, and not listed`() {
        store.write("Home/a/1.flac", bytes)
        val same = store
        same.write("Home/a/2.flac", bytes)
        assertEquals(setOf("1.flac", "2.flac"), same.list("Home/a").copies.keys)
        File(music, "Home").deleteRecursively()
        assertTrue(same.list("Home/a").copies.isEmpty())
        assertNull(same.find("Home/a/1.flac", 300_000))
        same.write("Home/a/1.flac", bytes)
        assertArrayEquals(bytes, File(music, "Home/a/1.flac").readBytes())
    }

    @Test
    fun `a folder deleted while a file is fetched into it costs that file one more try, no more`() {
        val same = store
        val part = same.part("Home/a/1.flac", V)
        part.append(bytes, bytes.size)
        File(music, "Home").deleteRecursively()
        val thrown = assertThrows(java.io.IOException::class.java) { part.finish() }
        assertFalse("$thrown would pause the whole queue", thrown is NoFolder)
        same.deletePart("Home/a/1.flac")
        same.write("Home/a/1.flac", bytes)
        assertArrayEquals(bytes, File(music, "Home/a/1.flac").readBytes())
    }

    @Test
    fun `a part with a very long name is found again`() {
        val name = "n".repeat(246) + ".flac" // 251 bytes: with the part's own ending, too many.
        store.part("a/$name", V).use { it.append(bytes, 1_000) }
        store.part("a/$name", V).use { part ->
            assertEquals(1_000, part.length)
            part.clear()
            part.append(bytes, bytes.size)
            part.finish()
        }
        assertEquals(listOf(name), File(music, "a").list()!!.toList())
        store.part("a/$name", V).close()
        store.deletePart("a/$name")
        assertEquals(listOf(name), File(music, "a").list()!!.toList())
    }

    @Test
    fun `a folder whose last dot an SD card drops is found again`() {
        provider.dropsDots = true
        val uri = store.write("Home/R.E.M./1.flac", bytes)
        store.write("Home/R.E.M./2.flac", bytes)
        assertEquals(listOf("R.E.M"), File(music, "Home").list()!!.toList())
        assertNotNull(store.find("Home/R.E.M./1.flac", 300_000))
        assertTrue(Entry("R.E.M.", true) in store.list("Home"))
        assertTrue(Entry("1.flac", false) in store.list("Home/R.E.M."))
        store.delete(uri)
        assertNull(store.find("Home/R.E.M./1.flac", 300_000))
    }

    @Test
    fun `where both names can be, a last dot tells them apart`() {
        store.write("a/Vol/1.flac", testBytes(10, 1))
        store.write("a/Vol./1.flac", bytes)
        store.write("a/Vol./2.flac", bytes)
        assertEquals(setOf("Vol", "Vol."), File(music, "a").list()!!.toSet())
        assertEquals(2, File(music, "a/Vol.").list()!!.size)
    }

    @Test
    fun `a download folder that is gone says so`() {
        music.delete()
        assertThrows(NoFolder::class.java) { store.write("a/1.flac", bytes) }
    }

    @Test
    fun `the same folder as a source lists and opens, also after a move`() {
        store.write("b/10.flac", bytes)
        store.write("b/9.flac", bytes)
        val source = LocalSource(resolver, tree)
        assertEquals(listOf("9.flac", "10.flac"), source.list("b").map { it.name })
        val entry = source.list("b").first()
        assertEquals(300_000L, entry.size)
        source.open("b/9.flac", entry).use { opened ->
            val read = ByteArray(1_000)
            assertEquals(1_000, opened.readAt(299_000, read, 0, 1_000))
            assertArrayEquals(bytes.copyOfRange(299_000, 300_000), read)
        }
        File(music, "b/9.flac").delete()
        assertThrows(SourceException.NotFound::class.java) { source.open("b/9.flac", entry) }
        assertTrue(source.list("").single().isFolder)
    }
}
