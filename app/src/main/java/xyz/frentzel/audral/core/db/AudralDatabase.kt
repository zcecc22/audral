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
        // What was waiting then waits for Wi-Fi: the answer that costs nothing.
        if (oldVersion < 2) db.execSQL("ALTER TABLE downloads ADD COLUMN on_metered INTEGER NOT NULL DEFAULT 0")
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
        const val VERSION = 2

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
                password BLOB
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
                on_metered INTEGER NOT NULL DEFAULT 0,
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
