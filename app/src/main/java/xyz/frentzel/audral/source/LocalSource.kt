package xyz.frentzel.audral.source

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * A folder picked with Android's folder picker. Lists a folder with one query: DocumentFile, the
 * usual wrapper, makes several for every file in it.
 */
class LocalSource(private val resolver: ContentResolver, private val tree: Uri) : MusicSource {
    // Document ids by path. The picker's providers don't promise that an id can be made from a name.
    private val ids = ConcurrentHashMap<String, String>()

    override fun list(path: String): List<Entry> = retryingMoved { children(path, documentId(path)) }

    override fun open(path: String, entry: Entry): ByteSource =
        retryingMoved { LocalByteSource.open(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, documentId(path))) }

    /** Runs [block] again without the remembered ids if one of them no longer names anything. */
    private fun <T> retryingMoved(block: () -> T): T = try {
        block()
    } catch (_: SourceException.NotFound) {
        ids.clear()
        block()
    }

    private fun documentId(path: String): String {
        if (path.isEmpty()) return DocumentsContract.getTreeDocumentId(tree)
        ids[path]?.let { return it }
        val parent = path.substringBeforeLast('/', "")
        children(parent, documentId(parent))
        return ids[path] ?: throw SourceException.NotFound()
    }

    private fun children(path: String, id: String): List<Entry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val cursor = reading { resolver.query(children, COLUMNS, null, null, null) } ?: throw SourceException.NoAccess()
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    ids[if (path.isEmpty()) name else "$path/$name"] = it.getString(0)
                    val isFolder = it.getString(2) == Document.MIME_TYPE_DIR
                    add(
                        Entry(
                            name, isFolder,
                            size = if (isFolder || it.isNull(3)) null else it.getLong(3),
                            modified = if (it.isNull(4)) null else it.getLong(4),
                        ),
                    )
                }
            // Some apps' storage allows two of one name. A path can only mean one of them.
            }.distinctBy { entry -> entry.name }.sortedWith(EntryOrder)
        }
    }

    private companion object {
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
    }
}

/** Turns what a documents provider throws into a [SourceException]. */
internal fun <T> reading(block: () -> T): T = try {
    block()
} catch (_: SecurityException) {
    throw SourceException.NoAccess()
} catch (_: FileNotFoundException) {
    throw SourceException.NotFound()
} catch (_: IllegalArgumentException) {
    // What the phone's own provider throws for an id that names nothing any more.
    throw SourceException.NotFound()
}

/** A document's bytes. */
class LocalByteSource private constructor(private val file: ParcelFileDescriptor) : ByteSource {
    private val channel = FileInputStream(file.fileDescriptor).channel
    override val size: Long = file.statSize
    override val isComplete get() = true

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        channel.read(ByteBuffer.wrap(buffer, offset, length), position)

    override fun close() {
        channel.close()
        file.close()
    }

    companion object {
        @Throws(IOException::class)
        fun open(resolver: ContentResolver, uri: Uri): ByteSource =
            LocalByteSource(reading { resolver.openFileDescriptor(uri, "r") } ?: throw SourceException.NotFound())
    }
}

/** The name of a picked folder. */
fun folderName(resolver: ContentResolver, tree: Uri): String {
    val id = DocumentsContract.getTreeDocumentId(tree)
    val name = try {
        resolver.query(
            DocumentsContract.buildDocumentUriUsingTree(tree, id),
            arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: RuntimeException) {
        null // Withdrawn access, or a provider that is gone.
    }
    return name ?: id.substringAfterLast('/').substringAfterLast(':').ifEmpty { "Folder" }
}
