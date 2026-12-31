package xyz.frentzel.audral.download

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.frentzel.audral.source.LocalSource
import xyz.frentzel.audral.source.SourceException
import xyz.frentzel.audral.testing.testBytes

/** Plain files as Android's storage provider shows them: ids are paths, and names that differ only in case are one. */
class FilesProvider : DocumentsProvider() {
    companion object {
        lateinit var root: File
    }

    /** As the phone's own provider says that it couldn't. */
    var broken = false

    /** Every write finds the phone full. */
    var full = false

    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    private fun file(id: String) = File(root, id.removePrefix("primary:")).also { if (!it.exists()) throw FileNotFoundException("Missing file for $id") }
    private fun id(file: File) = "primary:" + file.relativeTo(root).path

    override fun onCreate() = true

    override fun queryRoots(projection: Array<String>?): Cursor = MatrixCursor(arrayOf("root_id"))
    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor = list(listOf(file(documentId)))
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor =
        list(file(parentDocumentId).listFiles()!!.toList())

    private fun list(files: List<File>) = MatrixCursor(columns).apply {
        for (f in files) addRow(arrayOf(id(f), f.name, if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream", f.length(), f.lastModified()))
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(if (full) File("/dev/full") else file(documentId), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (broken) throw IllegalStateException("Failed to touch $displayName")
        val parent = file(parentDocumentId)
        val taken = parent.list()!!.map { it.lowercase() }
        val name = generateSequence(0) { it + 1 }.map { if (it == 0) displayName else "$displayName ($it)" }.first { it.lowercase() !in taken }
        val made = File(parent, name)
        check(if (mimeType == Document.MIME_TYPE_DIR) made.mkdir() else made.createNewFile())
        return id(made)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        if (broken) throw IllegalStateException("Failed to rename to $displayName")
        val to = File(file(documentId).parentFile, displayName)
        check(!to.exists() && file(documentId).renameTo(to))
        return id(to)
    }

    override fun deleteDocument(documentId: String) {
        check(file(documentId).deleteRecursively())
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) = documentId.startsWith(parentDocumentId)
}

/** Robolectric still calls the old form of a query, which the real class refuses. */
class FilesFront : ContentProvider() {
    lateinit var files: FilesProvider

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sortOrder: String?): Cursor? =
        files.query(uri, projection, null, null)
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = files.call(method, arg, extras)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = files.openFile(uri, mode)
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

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
        FilesProvider.root = folder.root
        music.mkdir()
        val info = ProviderInfo().apply {
            authority = "test.files"
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = readPermission
        }
        val files = Robolectric.buildContentProvider(FilesProvider::class.java).create(info).get()
        Robolectric.buildContentProvider(FilesFront::class.java).create("test.files").get().files = files
        provider = files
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
