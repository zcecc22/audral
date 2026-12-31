package xyz.frentzel.audral.source

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import java.io.IOException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.core.crypto.PasswordVault
import xyz.frentzel.audral.core.db.AudralDatabase
import xyz.frentzel.audral.core.net.NetworkState
import xyz.frentzel.audral.download.DownloadRow
import xyz.frentzel.audral.download.DownloadState
import xyz.frentzel.audral.download.safeName

/**
 * Every source, and which copy of a file to use: the downloaded one if there is one, online too. Keeps
 * what servers list, so their folders still open without a network.
 */
class Library(
    private val database: AudralDatabase,
    private val vault: PasswordVault,
    private val resolver: ContentResolver,
    private val cache: StreamCache,
    private val network: () -> NetworkState,
) {
    private val opened = ConcurrentHashMap<Long, MusicSource>()

    val sources: Flow<List<Source>> = database.sources.observeAll()

    /** The folder's entries, from the phone or the server. Throws a [SourceException] or other [IOException]. */
    suspend fun list(at: Location): List<Entry> {
        val (source, reader) = source(at.sourceId)
        requireNetwork(source)
        val entries = withContext(Dispatchers.IO) { reader.list(at.path) }.shown()
        if (source.kind == SourceKind.SERVER) database.listings.save(at, entries)
        return entries
    }

    /** The folder as a server last listed it, or null. */
    suspend fun remembered(at: Location): List<Entry>? = database.listings.get(at)?.shown()

    /**
     * The files in [selection] that [wanted] takes, folders opened all the way down, in the order they
     * are listed. Goes by the remembered listings where a server can't be asked.
     */
    suspend fun walk(selection: List<Pair<Location, Entry>>, wanted: (String) -> Boolean): List<Pair<Location, Entry>> = coroutineScope {
        val busy = Semaphore(LISTINGS_AT_ONCE)
        suspend fun files(at: Location, entry: Entry, depth: Int): List<Pair<Location, Entry>> {
            if (!entry.isFolder) return if (wanted(entry.name)) listOf(at to entry) else emptyList()
            // A server can list a folder inside itself for ever.
            if (depth > MAX_DEPTH) return emptyList()
            val entries = busy.withPermit {
                try {
                    list(at)
                } catch (e: SourceException) {
                    remembered(at)?.takeIf { e.isTransient } ?: throw e
                }
            }
            return entries.map { async { files(at.child(it.name), it, depth + 1) } }.awaitAll().flatten()
        }
        selection.map { (at, entry) -> async { files(at, entry, 0) } }.awaitAll().flatten()
    }

    /** The file's bytes. Blocking. */
    @Throws(IOException::class)
    fun open(at: Location, entry: Entry): ByteSource = runBlocking {
        // Before the server is thought of: this needs neither its password nor a network.
        openDownloaded(at)?.let { return@runBlocking it }
        val (source, reader) = source(at.sourceId)
        if (reader is RemoteSource) reader.kept(at.path, entry)?.let { return@runBlocking it }
        requireNetwork(source)
        reader.open(at.path, entry)
    }

    private suspend fun openDownloaded(at: Location): ByteSource? {
        val row = database.downloads.get(at)?.takeIf { it.state == DownloadState.DONE } ?: return null
        return try {
            LocalByteSource.open(resolver, checkNotNull(row.documentUri).toUri())
        } catch (_: SourceException.NotFound) {
            // Deleted with another app: it is no longer downloaded.
            database.downloads.remove(listOf(row.id))
            null
        } catch (_: SourceException) {
            null // The SD card is out, or access to the folder was withdrawn: the server still has it.
        }
    }

    /** Which of these downloads were deleted with another app. They are no longer downloaded. */
    suspend fun forgetDeleted(rows: List<DownloadRow>): Set<Long> = withContext(Dispatchers.IO) {
        val gone = rows.filter { row ->
            try {
                LocalByteSource.open(resolver, checkNotNull(row.documentUri).toUri()).close()
                false
            } catch (_: SourceException.NotFound) {
                true
            } catch (_: SourceException) {
                false
            }
        }.map { it.id }.toSet()
        if (gone.isNotEmpty()) database.downloads.remove(gone)
        gone
    }

    /** The folder a server's downloads go to. Of two servers with one name, the later has its number added. */
    suspend fun folderOf(sourceId: Long): String {
        val servers = sources.first().filter { it.kind == SourceKind.SERVER }
        val name = safeName(servers.find { it.id == sourceId }?.name ?: "Server")
        return if (servers.any { it.id < sourceId && safeName(it.name).equals(name, ignoreCase = true) }) "$name ($sourceId)" else name
    }

    private fun requireNetwork(source: Source) {
        if (source.kind == SourceKind.SERVER && network() == NetworkState.OFFLINE) throw SourceException.Offline()
    }

    /** A server's connection, for downloads. */
    suspend fun http(sourceId: Long): Http {
        val source = database.sources.get(sourceId) ?: throw SourceException.NotFound()
        return Http(URL(source.root), login(source))
    }

    private suspend fun login(source: Source): Login? {
        val username = source.username ?: return null
        val sealed = database.sources.password(source.id) ?: throw SourceException.SignInFailed()
        return Login(username, vault.open(sealed) ?: throw SourceException.SignInFailed())
    }

    private suspend fun source(id: Long): Pair<Source, MusicSource> {
        val source = database.sources.get(id) ?: throw SourceException.NotFound()
        val reader = opened[id] ?: when (source.kind) {
            SourceKind.LOCAL -> LocalSource(resolver, source.root.toUri())
            SourceKind.SERVER -> RemoteSource(http(id), cache)
        }.also { opened[id] = it }
        return source to reader
    }

    /** Adds a folder of the phone, unless it is there already. */
    suspend fun addFolder(tree: Uri, name: String) {
        if (database.sources.byRoot(tree.toString()) == null) {
            database.sources.save(Source(0, SourceKind.LOCAL, name, tree.toString()), null)
        }
    }

    /**
     * Saves a server; with [keepPassword], the login keeps the password already saved. Fails if [address] is already another
     * server's.
     */
    suspend fun saveServer(id: Long, name: String, address: String, login: Login?, keepPassword: Boolean): Long {
        val sealed = when {
            login == null -> null
            keepPassword -> database.sources.password(id)
            else -> withContext(Dispatchers.IO) { vault.seal(login.password) }
        }
        val saved = database.sources.save(Source(id, SourceKind.SERVER, name, address, login?.username), sealed)
        opened.remove(saved)
        return saved
    }

    suspend fun remove(source: Source) {
        database.sources.delete(source.id)
        opened.remove(source.id)
        if (source.kind == SourceKind.SERVER) return
        // Not if it is the download folder too: that one is also written to.
        val held = resolver.persistedUriPermissions.find { it.uri == source.root.toUri() }
        if (held != null && !held.isWritePermission) resolver.releasePersistableUriPermission(held.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Lists the root of a server not saved yet, to see that its address and login work. */
    suspend fun test(id: Long, address: String, login: Login?, keepPassword: Boolean): Int {
        if (network() == NetworkState.OFFLINE) throw SourceException.Offline()
        val used = if (login != null && keepPassword) {
            Login(login.username, database.sources.password(id)?.let(vault::open) ?: throw SourceException.SignInFailed())
        } else login
        return runInterruptible(Dispatchers.IO) { RemoteSource(Http(URL(address), used), cache).list("").size }
    }

    private companion object {
        const val LISTINGS_AT_ONCE = 4
        const val MAX_DEPTH = 32
    }
}
