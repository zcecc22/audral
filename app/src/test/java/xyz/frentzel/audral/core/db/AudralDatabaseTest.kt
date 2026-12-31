package xyz.frentzel.audral.core.db

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.frentzel.audral.download.DownloadState
import xyz.frentzel.audral.playback.QueueItem
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.SourceKind
import xyz.frentzel.audral.testing.FakeVault

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AudralDatabaseTest {
    private val database = AudralDatabase(RuntimeEnvironment.getApplication(), name = null)
    private val vault = FakeVault()

    @After fun close() = database.close()

    private fun server(name: String = "Server", root: String = "https://a.org/") = Source(0, SourceKind.SERVER, name, root, "me")
    private suspend fun add(source: Source = server()) = database.sources.save(source, vault.seal("secret"))
    private val file = Entry("a.flac", false, 10, 20)

    @Test
    fun `a source and its password`() = runBlocking {
        val id = add()
        assertEquals(server().copy(id = id), database.sources.get(id))
        assertEquals("secret", vault.open(database.sources.password(id)!!))
        database.sources.save(server("Renamed").copy(id = id), null)
        assertEquals("Renamed", database.sources.observeAll().first().single().name)
        assertNull(database.sources.password(id))
    }

    @Test
    fun `renaming a server keeps its folders for offline, another address doesn't`() = runBlocking {
        val id = add()
        database.listings.save(Location(id, ""), listOf(file))
        database.sources.save(server("Renamed").copy(id = id), null)
        assertEquals(listOf(file), database.listings.get(Location(id, "")))
        database.sources.save(server("Renamed", "https://b.org/").copy(id = id), null)
        assertNull(database.listings.get(Location(id, "")))
    }

    @Test
    fun `an address is only there once`() = runBlocking<Unit> {
        add()
        val other = add(server("Other", "https://b.org/"))
        assertThrows(SQLiteConstraintException::class.java) { runBlocking { add() } }
        assertThrows(SQLiteConstraintException::class.java) { runBlocking { database.sources.save(server().copy(id = other), null) } }
    }

    @Test
    fun `listings come back as they were`() = runBlocking {
        val at = Location(add(), "Björk/\"Live\"")
        val entries = listOf(Entry("cd 1", true), file, Entry("unknown.mp3", false))
        assertNull(database.listings.get(at))
        database.listings.save(at, listOf(file))
        database.listings.save(at, entries)
        assertEquals(entries, database.listings.get(at))
        // Of a source removed while it was being listed.
        database.listings.save(Location(99, ""), entries)
        assertNull(database.listings.get(Location(99, "")))
    }

    @Test
    fun `a huge folder that doesn't fit is left out, not a crash`() = runBlocking {
        val at = Location(add(), "all")
        database.listings.save(at, listOf(file))
        database.listings.save(at, List(40_000) { Entry("A rather long name of a song, as they are, number $it.flac", false, 30_000_000, 1_704_110_400_000) })
        assertNull(database.listings.get(at))
    }

    @Test
    fun `databases of every version before keep everything`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        for (version in 1..3) {
            context.deleteDatabase("old.db")
            context.openOrCreateDatabase("old.db", 0, null).use { old ->
                AudralDatabase.SCHEMA.forEach(old::execSQL)
                old.execSQL("ALTER TABLE downloads DROP COLUMN cleared")
                old.execSQL("ALTER TABLE sources DROP COLUMN folder")
                if (version == 2) old.execSQL("ALTER TABLE downloads ADD COLUMN on_metered INTEGER NOT NULL DEFAULT 0")
                old.execSQL("INSERT INTO sources (id, kind, name, root) VALUES (1, 'SERVER', 'Ho:me', 'https://a.org/'), (4, 'SERVER', 'ho:me', 'https://b.org/'), (5, 'LOCAL', 'Music', 'content://m')")
                old.execSQL("INSERT INTO downloads (source_id, path, size) VALUES (1, 'a.flac', 10)")
                old.version = version
            }
            val upgraded = AudralDatabase(context, "old.db")
            assertEquals(listOf("Ho_me", "ho_me (4)", null), listOf(1L, 4L, 5L).map { upgraded.sources.folder(it) })
            val row = upgraded.downloads.waiting(9).single()
            assertEquals(10L, row.size)
            upgraded.downloads.setDone(row.id, "content://a")
            upgraded.downloads.enqueue(listOf(Location(1, "b.flac") to file))
            assertEquals(listOf("a.flac", "b.flac"), upgraded.downloads.observeAll().first().map { it.location.path })
            val columns = upgraded.readableDatabase.rawQuery("SELECT * FROM downloads", null).use { it.columnNames.toList() }
            assertFalse("on_metered" in columns)
            upgraded.close()
        }
    }

    @Test
    fun `one download can be cleared or retried without the others`() = runBlocking {
        val id = add()
        val downloads = database.downloads
        downloads.enqueue(listOf("a", "b", "c", "d").map { Location(id, it) to file })
        val (a, b, c, d) = downloads.waiting(9)
        for (row in listOf(a, b)) downloads.setDone(row.id, "uri")
        for (row in listOf(c, d)) downloads.setFailed(row.id, "no")
        // Only a done one leaves the list this way.
        for (row in listOf(a, c)) downloads.clearDone(row.id)
        assertEquals(listOf("b", "c", "d"), downloads.observeAll().first().map { it.location.path })
        downloads.retryFailed(d.id)
        assertEquals(listOf("d"), downloads.waiting(9).map { it.location.path })
        // Queued again, a cleared one is back.
        downloads.enqueue(listOf(a.location to file.copy(modified = 99)))
        assertEquals(listOf("a", "b", "c", "d"), downloads.observeAll().first().map { it.location.path })
    }

    @Test
    fun `the queue keeps its order, and duplicates`() = runBlocking {
        val at = Location(add(), "a.flac")
        val items = listOf(QueueItem(5, at, 10, 20), QueueItem(2, at, null, null))
        database.queue.save(items)
        assertEquals(items, database.queue.load())
        database.queue.save(items.reversed() + QueueItem(7, Location(99, "gone"), 1, 1))
        assertEquals(items.reversed(), database.queue.load())
    }

    @Test
    fun `queuing downloads again changes only what is new, changed or failed`() = runBlocking {
        val source = add()
        fun at(name: String) = Location(source, name)
        val downloads = database.downloads
        downloads.enqueue(listOf("same", "changed", "failed").map { at(it) to file })
        val (same, changed, failed) = downloads.waiting(9)
        downloads.setDone(same.id, "uri1")
        downloads.setDone(changed.id, "uri2")
        downloads.setFailed(failed.id, "why")
        downloads.enqueue(listOf(at("same") to file, at("changed") to file.copy(modified = 21), at("failed") to file, at("new") to file, Location(99, "x") to file))
        val rows = downloads.observeAll().first().associateBy { it.location.path }
        assertEquals(setOf("same", "changed", "failed", "new"), rows.keys)
        assertEquals(DownloadState.DONE, rows["same"]!!.state)
        assertEquals(DownloadState.WAITING, rows["changed"]!!.state)
        assertEquals("uri2", rows["changed"]!!.documentUri)
        assertEquals(DownloadState.WAITING, rows["failed"]!!.state)
        assertNull(rows["failed"]!!.error)
        assertEquals(1, downloads.waiting(1).size)
    }

    @Test
    fun `everything about a source goes with it`() = runBlocking {
        val id = add()
        val at = Location(id, "a.flac")
        database.listings.save(at, listOf(file))
        database.queue.save(listOf(QueueItem(1, at, 1, 1)))
        database.downloads.enqueue(listOf(at to file))
        database.sources.delete(id)
        assertNull(database.listings.get(at))
        assertEquals(0, database.queue.load().size)
        assertNull(database.downloads.get(at))
    }
}
