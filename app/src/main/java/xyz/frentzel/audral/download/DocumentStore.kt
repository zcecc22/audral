package xyz.frentzel.audral.download

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.net.toUri
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/** Downloads in a music folder, picked with Android's folder picker. */
class DocumentStore(private val resolver: ContentResolver, private val tree: Uri) : DownloadStore {
    private class Child(val id: String, val isFolder: Boolean, val size: Long)

    private val root = DocumentsContract.getTreeDocumentId(tree)
    private val folders = HashMap<String, String>()

    /** What is in the folder [path] now; nothing if there is none. */
    fun list(path: String): OnPhone = reaching {
        val folder = folder(path, create = false) ?: return@reaching OnPhone()
        OnPhone(children(folder).mapValues { (_, child) -> Copy(uri(child.id).toString(), child.isFolder, child.size) })
    }

    /** Runs [block] again without the remembered folders: one may have been deleted with another app. */
    private fun <T> reaching(block: () -> T): T = try {
        writing(block)
    } catch (_: NoFolder) {
        forget()
        writing(block)
    }

    @Synchronized
    private fun forget() = folders.clear()

    override fun find(path: String, size: Long): String? = reaching {
        val folder = folder(path.substringBeforeLast('/', ""), create = false) ?: return@reaching null
        val child = children(folder)[key(safeName(path.substringAfterLast('/')))]
        child?.takeIf { !it.isFolder && it.size == size }?.let { uri(it.id).toString() }
    }

    override fun part(path: String, version: String): DownloadStore.Part = reaching {
        val folder = folder(path.substringBeforeLast('/', ""), create = true)!!
        val name = safeName(path.substringAfterLast('/'))
        val wanted = "${stem(name)}.$version$PART"
        val (same, others) = parts(folder, name).partition { it.first == key(wanted) }
        others.forEach { delete(uri(it.second.id)) }
        val id = same.firstOrNull()?.second?.id ?: create(folder, "application/octet-stream", wanted)
        DocumentPart(folder, name, uri(id))
    }

    override fun delete(uri: String): Unit = writing { delete(uri.toUri()) }

    override fun deletePart(path: String): Unit = reaching {
        val folder = folder(path.substringBeforeLast('/', ""), create = false) ?: return@reaching
        parts(folder, safeName(path.substringAfterLast('/'))).forEach { delete(uri(it.second.id)) }
    }

    /** The unfinished files for [name], with their names. Audral 0.1.2 and before put no version in them. */
    private fun parts(folder: String, name: String): List<Pair<String, Child>> {
        val pattern = Regex(Regex.escape(key(stem(name))) + """(\.[0-9a-f]{8})?""" + Regex.escape(PART))
        return children(folder).toList().filter { (key, child) -> !child.isFolder && pattern.matches(key) }
    }

    private fun delete(document: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, document)
        } catch (_: FileNotFoundException) {
            // Gone already.
        } catch (_: IllegalArgumentException) {
            // The same, as the phone's own provider says it.
        }
    }

    // One at a time: two downloads into a new folder would each create it.
    @Synchronized
    private fun folder(path: String, create: Boolean): String? {
        if (path.isEmpty()) return root
        folders[path]?.let { return it }
        val parent = folder(path.substringBeforeLast('/', ""), create) ?: return null
        val name = safeName(path.substringAfterLast('/'))
        val id = child(parent, name)?.takeIf { it.isFolder }?.id
            ?: if (create) create(parent, Document.MIME_TYPE_DIR, name) else return null
        folders[path] = id
        return id
    }

    private fun child(parent: String, name: String): Child? {
        val children = children(parent)
        // An SD card's file system drops the dots at a name's end, as in "R.E.M.", but still finds it with them.
        return children[key(name)] ?: children[withoutDots(key(name))]?.takeIf { exists(if (parent.endsWith(':')) parent + name else "$parent/$name") }
    }

    private fun exists(id: String): Boolean = try {
        resolver.query(uri(id), arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
    } catch (_: FileNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        false // An id this storage never gave.
    }

    private fun children(id: String): Map<String, Child> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val cursor = resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null) ?: throw NoFolder()
        return cursor.use {
            buildMap {
                while (it.moveToNext()) put(key(it.getString(1).orEmpty()), Child(it.getString(0), it.getString(2) == Document.MIME_TYPE_DIR, it.getLong(3)))
            }
        }
    }

    private fun create(folder: String, type: String, name: String): String =
        DocumentsContract.createDocument(resolver, uri(folder), type, name)?.let(DocumentsContract::getDocumentId) ?: throw NoFolder()

    private fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private inner class DocumentPart(private val folder: String, private val name: String, private val uri: Uri) : DownloadStore.Part {
        private val file: ParcelFileDescriptor = resolver.openFileDescriptor(uri, "rw") ?: throw NoFolder()
        private val channel = FileOutputStream(file.fileDescriptor).channel
        override var length: Long = file.statSize
            private set

        init {
            channel.position(length)
        }

        override fun clear() {
            channel.truncate(0)
            channel.position(0)
            length = 0
        }

        override fun append(bytes: ByteArray, count: Int) = writing {
            val buffer = java.nio.ByteBuffer.wrap(bytes, 0, count)
            while (buffer.hasRemaining()) channel.write(buffer)
            length += count
        }

        override fun discard() {
            try {
                writing {
                    close()
                    delete(uri)
                }
            } catch (_: NoFolder) {
                // Gone along with its folder.
            }
        }

        override fun finish(): String = try {
            writing {
                channel.force(false)
                close()
                children(folder)[key(name)]?.takeIf { !it.isFolder }?.let { DocumentsContract.deleteDocument(resolver, uri(it.id)) }
                (DocumentsContract.renameDocument(resolver, uri, name) ?: uri).toString()
            }
        } catch (e: NoFolder) {
            // Only this file's folder, for all that is known: the next attempt finds out if it is more.
            throw IOException("Its folder was deleted during the download", e)
        }

        override fun close() {
            channel.close()
            file.close()
        }
    }

    private companion object {
        const val PART = ".part"

        /** What a part's name begins with. Android shortens a name of more than 255 bytes, and it wouldn't be found again. */
        fun stem(name: String): String {
            if (name.toByteArray().size <= MAX_STEM) return name
            var end = name.length
            while (name.substring(0, end).toByteArray().size > MAX_STEM - 9) end = name.offsetByCodePoints(end, -1)
            return name.substring(0, end) + "~%08x".format(Locale.ROOT, key(name).hashCode())
        }

        /** Leaves room for the version and [PART]. */
        const val MAX_STEM = 240

        /** A channel's write, unlike a stream's, brings only the system's words for it. */
        fun isFull(e: IOException) = (e.cause as? ErrnoException)?.errno == OsConstants.ENOSPC ||
            e.message.orEmpty().let { "ENOSPC" in it || "No space left" in it }

        fun <T> writing(block: () -> T): T = try {
            block()
        } catch (_: SecurityException) {
            throw NoFolder()
        } catch (_: FileNotFoundException) {
            throw NoFolder()
        } catch (_: IllegalArgumentException) {
            throw NoFolder()
        } catch (e: IllegalStateException) {
            // How the phone's own provider says that it couldn't make or rename a file.
            throw IOException("Android couldn't write the file", e)
        } catch (e: UnsupportedOperationException) {
            throw IOException("Files can't be written to this music folder. Choose another in Settings", e)
        } catch (e: IOException) {
            throw if (isFull(e)) NoSpace(e) else e
        }
    }
}

/**
 * [name] as Android's own storage would write it: these characters become "_" there. Doing the same
 * first means the file is found again under the name it was given.
 */
internal fun safeName(name: String): String {
    val safe = name.map { if (it in "\"*/:<>?\\|" || it.code < 0x20 || it.code == 0x7f) '_' else it }.joinToString("")
    return if (safe.isEmpty() || safe == "." || safe == "..") "_" else safe
}
