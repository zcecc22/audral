package xyz.frentzel.audral.testing

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import org.robolectric.Robolectric

/** Plain files as Android's storage provider shows them: ids are paths, and names that differ only in case are one. */
class FilesProvider : DocumentsProvider() {
    companion object {
        lateinit var root: File
    }

    /** As the phone's own provider says that it couldn't. */
    var broken = false

    /** Every write finds the phone full. */
    var full = false

    /** As an SD card's file system: dots at the end of a name are ignored, and not kept. */
    var dropsDots = false

    private fun kept(path: String) = if (dropsDots) path.split('/').joinToString("/") { it.trimEnd('.') } else path

    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    private fun file(id: String) = File(root, kept(id.removePrefix("primary:"))).also { if (!it.exists()) throw FileNotFoundException("Missing file for $id") }
    private fun id(file: File) = "primary:" + file.relativeTo(root).path

    override fun onCreate() = true

    override fun queryRoots(projection: Array<String>?): Cursor = MatrixCursor(arrayOf("root_id"))
    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor = list(listOf(file(documentId)), projection)
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor =
        list(file(parentDocumentId).listFiles()!!.toList(), projection)

    private fun list(files: List<File>, projection: Array<String>?) = MatrixCursor(projection ?: columns).apply {
        for (f in files) {
            val values = arrayOf(id(f), f.name, if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream", f.length(), f.lastModified())
            addRow(columnNames.map { values[columns.indexOf(it)] })
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(if (full) File("/dev/full") else file(documentId), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (broken) throw IllegalStateException("Failed to touch $displayName")
        val parent = file(parentDocumentId)
        @Suppress("NAME_SHADOWING") val displayName = trimmed(displayName)
        val taken = parent.list()!!.map { it.lowercase() }
        val name = generateSequence(0) { it + 1 }.map { if (it == 0) displayName else "$displayName ($it)" }.first { kept(it).lowercase() !in taken }
        val made = File(parent, kept(name))
        check(if (mimeType == Document.MIME_TYPE_DIR) made.mkdir() else made.createNewFile())
        // The id has the name as it was asked for.
        return "$parentDocumentId/$name"
    }

    /** Android takes the middle out of a name of more than 255 bytes. */
    private fun trimmed(name: String): String {
        if (name.toByteArray().size <= 255) return name
        val left = StringBuilder(name)
        while (left.toString().toByteArray().size > 252) left.deleteCharAt(left.length / 2)
        return left.insert(left.length / 2, "...").toString()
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

/** Serves [root] as the storage "test.files", where a picked folder is a tree of "primary:<path>". */
fun installFiles(root: File): FilesProvider {
    FilesProvider.root = root
    val info = ProviderInfo().apply {
        authority = "test.files"
        exported = true
        grantUriPermissions = true
        readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
        writePermission = readPermission
    }
    val files = Robolectric.buildContentProvider(FilesProvider::class.java).create(info).get()
    Robolectric.buildContentProvider(FilesFront::class.java).create("test.files").get().files = files
    return files
}
