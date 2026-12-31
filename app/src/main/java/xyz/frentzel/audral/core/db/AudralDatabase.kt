package xyz.frentzel.audral.core.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.download.safeName

/**
 * Sources, remembered listings, the play queue and downloads, on the platform's SQLite, in the
 * layout [SCHEMA]. Integrity lives in the schema: everything about a source goes with it (CASCADE).
 *
 * @param name null for an in-memory database (tests).
 */
class AudralDatabase(context: Context, name: String? = DATABASE_NAME) :
    SQLiteOpenHelper(context, name, null, VERSION) {

    // Foreign keys are off by default in SQLite. WAL lets the UI's reads run beside a write.
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) = SCHEMA.forEach(db::execSQL)

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Only 0.1.3 had it, for downloads that waited for Wi-Fi.
        if (oldVersion == 2) db.execSQL("ALTER TABLE downloads DROP COLUMN on_metered")
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE downloads ADD COLUMN cleared INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sources ADD COLUMN folder TEXT")
            // The names their downloads went by until now.
            val names = db.rawQuery("SELECT id, name FROM sources WHERE kind = 'SERVER' ORDER BY id", null).all { it.getLong(0) to safeName(it.getString(1)) }
            for ((id, name) in names) {
                val folder = if (names.any { it.first < id && it.second.equals(name, ignoreCase = true) }) "$name ($id)" else name
                db.execSQL("UPDATE sources SET folder = ? WHERE id = ?", arrayOf<Any>(folder, id))
            }
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        throw IllegalStateException("Schema $oldVersion is newer than this app's $newVersion")

    val sources by lazy { SourceDao(this) }
    val listings by lazy { ListingDao(this) }
    val queue by lazy { QueueDao(this) }
    val downloads by lazy { DownloadDao(this) }

    // One counter per table, bumped after each committed write: the observe() flows re-query on it.
    private val tableVersions = TABLES.associateWith { MutableStateFlow(0L) }

    /** Emits [query]'s result now and again after every committed write to any of [tables]. */
    internal fun <T> observe(vararg tables: String, query: (SQLiteDatabase) -> T): Flow<T> =
        combine(tables.map(tableVersions::getValue)) { }.map { query(readableDatabase) }.flowOn(Dispatchers.IO)

    internal suspend fun <T> read(query: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) { query(readableDatabase) }

    /** Runs [block] in one transaction, then wakes the observers of [tables]. */
    internal suspend fun <T> write(vararg tables: String, block: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) {
            val db = writableDatabase
            db.beginTransaction()
            val result = try {
                block(db).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
            tables.forEach { table -> tableVersions.getValue(table).let { counter -> synchronized(counter) { counter.value++ } } }
            result
        }

    companion object {
        const val DATABASE_NAME = "audral.db"
        const val VERSION = 4

        internal const val SOURCES = "sources"
        internal const val LISTINGS = "listings"
        internal const val QUEUE = "queue_items"
        internal const val DOWNLOADS = "downloads"
        private val TABLES = listOf(SOURCES, LISTINGS, QUEUE, DOWNLOADS)

        internal val SCHEMA = listOf(
            """
            CREATE TABLE sources (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL CHECK (kind IN ('LOCAL', 'SERVER')),
                name TEXT NOT NULL,
                root TEXT NOT NULL UNIQUE,
                username TEXT,
                password BLOB,
                folder TEXT
            )
            """,
            """
            CREATE TABLE listings (
                source_id INTEGER NOT NULL REFERENCES sources (id) ON DELETE CASCADE,
                path TEXT NOT NULL,
                entries TEXT NOT NULL,
                PRIMARY KEY (source_id, path)
            ) WITHOUT ROWID
            """,
            """
            CREATE TABLE queue_items (
                id INTEGER PRIMARY KEY,
                position INTEGER NOT NULL,
                source_id INTEGER NOT NULL REFERENCES sources (id) ON DELETE CASCADE,
                path TEXT NOT NULL,
                size INTEGER,
                modified INTEGER
            )
            """,
            "CREATE INDEX queue_items_source_id ON queue_items (source_id)",
            """
            CREATE TABLE downloads (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id INTEGER NOT NULL REFERENCES sources (id) ON DELETE CASCADE,
                path TEXT NOT NULL,
                size INTEGER,
                modified INTEGER,
                state TEXT NOT NULL DEFAULT 'WAITING' CHECK (state IN ('WAITING', 'DONE', 'FAILED')),
                document_uri TEXT,
                error TEXT,
                cleared INTEGER NOT NULL DEFAULT 0,
                UNIQUE (source_id, path),
                CHECK (state != 'DONE' OR document_uri IS NOT NULL)
            )
            """,
            "CREATE INDEX downloads_state ON downloads (state, id)",
        ).map { it.trimIndent() }
    }
}

internal fun <T> Cursor.all(row: (Cursor) -> T): List<T> = use { buildList { while (it.moveToNext()) add(row(it)) } }
internal fun <T> Cursor.first(row: (Cursor) -> T): T? = use { if (it.moveToFirst()) row(it) else null }
internal fun Cursor.longOrNull(column: Int): Long? = if (isNull(column)) null else getLong(column)
