package xyz.frentzel.audral.core.db

import android.content.ContentValues
import android.database.Cursor
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import xyz.frentzel.audral.core.crypto.SealedPassword
import xyz.frentzel.audral.core.db.AudralDatabase.Companion.DOWNLOADS
import xyz.frentzel.audral.core.db.AudralDatabase.Companion.LISTINGS
import xyz.frentzel.audral.core.db.AudralDatabase.Companion.QUEUE
import xyz.frentzel.audral.core.db.AudralDatabase.Companion.SOURCES
import xyz.frentzel.audral.download.DownloadRow
import xyz.frentzel.audral.download.DownloadState
import xyz.frentzel.audral.download.safeName
import xyz.frentzel.audral.playback.QueueItem
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind

private fun args(vararg values: Any) = Array(values.size) { values[it].toString() }

class SourceDao(private val db: AudralDatabase) {
    private fun source(c: Cursor) =
        Source(c.getLong(0), SourceKind.valueOf(c.getString(1)), c.getString(2), c.getString(3), c.getString(4))

    fun observeAll(): Flow<List<Source>> = db.observe(SOURCES) { d ->
        d.rawQuery("SELECT id, kind, name, root, username FROM sources ORDER BY kind, name COLLATE NOCASE", null).all(::source)
    }

    suspend fun get(id: Long): Source? = db.read { d ->
        d.rawQuery("SELECT id, kind, name, root, username FROM sources WHERE id = ?", args(id)).first(::source)
    }

    suspend fun byRoot(root: String): Source? = db.read { d ->
        d.rawQuery("SELECT id, kind, name, root, username FROM sources WHERE root = ?", args(root)).first(::source)
    }

    suspend fun password(id: Long): SealedPassword? = db.read { d ->
        d.rawQuery("SELECT password FROM sources WHERE id = ? AND password IS NOT NULL", args(id)).first { SealedPassword(it.getBlob(0)) }
    }

    /** The folder a server's downloads go to, inside a music folder. It outlasts a new name for the server. */
    suspend fun folder(id: Long): String? = db.read { d ->
        d.rawQuery("SELECT folder FROM sources WHERE id = ?", args(id)).first { it.getString(0) }
    }

    private fun freeFolder(d: android.database.sqlite.SQLiteDatabase, name: String): String {
        val taken = d.rawQuery("SELECT folder FROM sources WHERE folder IS NOT NULL", null).all { it.getString(0).lowercase() }
        return generateSequence(1) { it + 1 }.map { if (it == 1) safeName(name) else "${safeName(name)} ($it)" }.first { it.lowercase() !in taken }
    }

    /** Adds [source] (its id is ignored) or, if it has one already, updates it. Returns the id. */
    suspend fun save(source: Source, password: SealedPassword?): Long = db.write(SOURCES, LISTINGS) { d ->
        val values = ContentValues().apply {
            put("kind", source.kind.name)
            put("name", source.name)
            put("root", source.root)
            put("username", source.username)
            put("password", password?.bytes)
        }
        if (source.id == 0L) {
            if (source.kind == SourceKind.SERVER) values.put("folder", freeFolder(d, source.name))
            d.insertOrThrow(SOURCES, null, values)
        }
        else source.id.also { id ->
            // Another address is another tree; a new name or password isn't.
            d.delete(LISTINGS, "source_id = ? AND NOT EXISTS (SELECT 1 FROM sources WHERE id = ? AND root = ?)", args(id, id, source.root))
            d.updateWithOnConflict(SOURCES, values, "id = ?", args(id), android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT)
        }
    }

    suspend fun delete(id: Long) = db.write(SOURCES, LISTINGS, QUEUE, DOWNLOADS) { d ->
        d.delete(SOURCES, "id = ?", args(id))
        Unit
    }
}

/** Folders as they were last listed, for browsing a server without a network. */
class ListingDao(private val db: AudralDatabase) {
    suspend fun get(at: Location): List<Entry>? = db.read { d ->
        d.rawQuery("SELECT entries FROM listings WHERE source_id = ? AND path = ?", args(at.sourceId, at.path))
            .first { decodeEntries(it.getString(0)) }
    }

    suspend fun save(at: Location, entries: List<Entry>) = db.write(LISTINGS) { d ->
        val text = encodeEntries(entries)
        // Android reads rows of at most 2 MB back. Some 15,000 entries in one folder are more.
        if (text.length > MAX_CHARS || text.toByteArray().size > MAX_CHARS) {
            d.delete(LISTINGS, "source_id = ? AND path = ?", args(at.sourceId, at.path))
            return@write
        }
        d.execSQL(
            // Nothing to do if the source was removed while its folder was being listed.
            "INSERT OR REPLACE INTO listings (source_id, path, entries) SELECT id, ?, ? FROM sources WHERE id = ?",
            arrayOf<Any>(at.path, text, at.sourceId),
        )
    }

    private companion object {
        const val MAX_CHARS = 1_500_000
    }

    private fun encodeEntries(entries: List<Entry>) = JSONArray().apply {
        for (entry in entries) put(
            JSONObject().put("n", entry.name).put("s", entry.size).put("m", entry.modified).apply { if (entry.isFolder) put("d", 1) },
        )
    }.toString()

    private fun decodeEntries(text: String): List<Entry> = JSONArray(text).let { array ->
        List(array.length()) {
            val entry = array.getJSONObject(it)
            Entry(
                entry.getString("n"), entry.has("d"),
                if (entry.has("s")) entry.getLong("s") else null,
                if (entry.has("m")) entry.getLong("m") else null,
            )
        }
    }
}

/** The play queue, saved whole: it changes seldom, and an order is easier to keep than to patch. */
class QueueDao(private val db: AudralDatabase) {
    suspend fun load(): List<QueueItem> = db.read { d ->
        d.rawQuery("SELECT id, source_id, path, size, modified FROM queue_items ORDER BY position", null)
            .all { QueueItem(it.getLong(0), Location(it.getLong(1), it.getString(2)), it.longOrNull(3), it.longOrNull(4)) }
    }

    suspend fun save(items: List<QueueItem>) = db.write(QUEUE) { d ->
        d.delete(QUEUE, null, null)
        d.compileStatement(
            "INSERT INTO queue_items (id, position, source_id, path, size, modified) SELECT ?, ?, id, ?, ?, ? FROM sources WHERE id = ?",
        ).use { insert ->
            items.forEachIndexed { position, item ->
                insert.clearBindings()
                insert.bindLong(1, item.id)
                insert.bindLong(2, position.toLong())
                insert.bindString(3, item.location.path)
                item.size?.let { insert.bindLong(4, it) }
                item.modified?.let { insert.bindLong(5, it) }
                insert.bindLong(6, item.location.sourceId)
                insert.executeInsert()
            }
        }
    }
}

class DownloadDao(private val db: AudralDatabase) {
    private fun row(c: Cursor) = DownloadRow(
        c.getLong(0), Location(c.getLong(1), c.getString(2)), c.longOrNull(3), c.longOrNull(4),
        DownloadState.valueOf(c.getString(5)), c.getString(6), c.getString(7),
    )

    private val select = "SELECT id, source_id, path, size, modified, state, document_uri, error FROM downloads"

    /** What the list shows: all but the done ones cleared from it. */
    fun observeAll(): Flow<List<DownloadRow>> = db.observe(DOWNLOADS) { d -> d.rawQuery("$select WHERE cleared = 0 ORDER BY id", null).all(::row) }

    /** The first to go. */
    suspend fun waiting(limit: Int): List<DownloadRow> = db.read { d ->
        d.rawQuery("$select WHERE state = 'WAITING' ORDER BY id LIMIT ?", args(limit)).all(::row)
    }

    suspend fun get(at: Location): DownloadRow? = db.read { d ->
        d.rawQuery("$select WHERE source_id = ? AND path = ?", args(at.sourceId, at.path)).first(::row)
    }

    /**
     * Queues [files]. One already queued, failed or of another version waits (again); one already here
     * in the same version stays as it is.
     */
    suspend fun enqueue(files: List<Pair<Location, Entry>>) = db.write(DOWNLOADS) { d ->
        d.compileStatement(
            """
            INSERT INTO downloads (source_id, path, size, modified) SELECT id, ?, ?, ? FROM sources WHERE id = ?
            ON CONFLICT (source_id, path) DO UPDATE SET
                size = excluded.size, modified = excluded.modified, state = 'WAITING', error = NULL, cleared = 0
            WHERE state != 'DONE' OR size IS NOT excluded.size OR modified IS NOT excluded.modified
            """.trimIndent(),
        ).use { insert ->
            for ((location, entry) in files) {
                insert.clearBindings()
                insert.bindString(1, location.path)
                entry.size?.let { insert.bindLong(2, it) }
                entry.modified?.let { insert.bindLong(3, it) }
                insert.bindLong(4, location.sourceId)
                insert.executeUpdateDelete()
            }
        }
    }

    suspend fun setDone(id: Long, uri: String) = update("id = ?", args(id), DownloadState.DONE, uri = uri)

    suspend fun setFailed(id: Long, error: String) = update("id = ?", args(id), DownloadState.FAILED, error = error)

    /** Takes the done ones, or the one with [id], off the list. Which version of a file was fetched is still known: its size alone may not tell. */
    suspend fun clearDone(id: Long? = null) = db.write(DOWNLOADS) { d ->
        d.execSQL("UPDATE downloads SET cleared = 1 WHERE state = 'DONE'" + only(id))
    }

    suspend fun retryFailed(id: Long? = null) = update("state = 'FAILED'" + only(id), emptyArray(), DownloadState.WAITING)

    private fun only(id: Long?) = if (id == null) "" else " AND id = $id"

    private suspend fun update(where: String, args: Array<String>, state: DownloadState, uri: String? = null, error: String? = null) =
        db.write(DOWNLOADS) { d ->
            val values = ContentValues().apply {
                put("state", state.name)
                put("error", error)
                if (uri != null) put("document_uri", uri)
            }
            d.update(DOWNLOADS, values, where, args)
            Unit
        }

    suspend fun remove(ids: Collection<Long>) = db.write(DOWNLOADS) { d ->
        ids.forEach { d.delete(DOWNLOADS, "id = ?", args(it)) }
    }
}
