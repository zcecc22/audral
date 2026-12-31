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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.core.crypto.PasswordVault
import xyz.frentzel.audral.core.db.AudralDatabase
import xyz.frentzel.audral.core.net.NetworkState
import xyz.frentzel.audral.core.prefs.Prefs
import xyz.frentzel.audral.download.Copy
import xyz.frentzel.audral.download.DocumentStore
import xyz.frentzel.audral.download.OnPhone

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
    private val prefs: Prefs,
) {
    private val opened = ConcurrentHashMap<Long, MusicSource>()
    private val adopting = Mutex()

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
        openDownloaded(at, entry)?.let { return@runBlocking it }
        val (source, reader) = source(at.sourceId)
        if (reader is RemoteSource) reader.kept(at.path, entry)?.let { return@runBlocking it }
        requireNetwork(source)
        reader.open(at.path, entry)
    }

    private suspend fun openDownloaded(at: Location, entry: Entry): ByteSource? {
        if (database.sources.get(at.sourceId)?.kind != SourceKind.SERVER) return null
        val copy = onPhone(at.parent).find(entry) ?: return null
        return try {
            LocalByteSource.open(resolver, copy.uri.toUri())
        } catch (_: SourceException) {
            null // Deleted this very moment, or the SD card is out: the server still has it.
        }
    }

    /** The phone's music folders, the one downloads go to first. */
    suspend fun musicFolders(): List<Source> {
        adopting.withLock {
            prefs.oldDownloadFolder?.let { old ->
                // Only a music folder can take downloads, and only the user adds those.
                if (sources.first().any { it.kind == SourceKind.LOCAL && it.root == old }) prefs.setDefaultFolder(old)
                prefs.oldDownloadFolder = null
            }
        }
        return musicFolders(sources.first(), prefs.defaultFolder.value)
    }

    /** Whether Android lets Audral write to [folder]. Those added up to 0.1.5 can only be read. */
    fun canWrite(folder: Source): Boolean = resolver.persistedUriPermissions.any { it.isWritePermission && it.uri == folder.root.toUri() }

    /** The music folders as places for downloads, the default first. New ones each time: they remember folders. */
    suspend fun stores(): List<DocumentStore> = musicFolders().map { DocumentStore(resolver, it.root.toUri()) }

    /** What is on the phone of a server's folder [at], whichever music folder has it. */
    suspend fun onPhone(at: Location): OnPhone = onPhone(stores(), folderOf(at.sourceId), at)

    /** Those of a server's [files] that are on the phone. */
    suspend fun onPhone(files: List<Pair<Location, Entry>>): Map<Location, Copy> {
        val stores = stores()
        return buildMap {
            for ((parent, children) in files.groupBy { it.first.parent }) {
                val here = onPhone(stores, folderOf(parent.sourceId), parent)
                for ((at, entry) in children) here.find(entry)?.let { put(at, it) }
            }
        }
    }

    private suspend fun onPhone(stores: List<DocumentStore>, folder: String, at: Location): OnPhone = withContext(Dispatchers.IO) {
        val path = if (at.isRoot) folder else "$folder/${at.path}"
        val found = stores.map { store ->
            try {
                store.list(path).copies
            } catch (_: IOException) {
                emptyMap() // Out of reach, like an SD card taken out.
            }
        }
        OnPhone(buildMap { found.asReversed().forEach(::putAll) })
    }

    /** The folder a server's downloads go to, inside a music folder. */
    suspend fun folderOf(sourceId: Long): String = database.sources.folder(sourceId) ?: "Server"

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
        val held = resolver.persistedUriPermissions.find { it.uri == source.root.toUri() } ?: return
        val access = if (held.isWritePermission) Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION else Intent.FLAG_GRANT_READ_URI_PERMISSION
        resolver.releasePersistableUriPermission(held.uri, access)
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

/** The music folders among [sources]: first the one downloads go to, which is [default] or else the first. */
fun musicFolders(sources: List<Source>, default: String?): List<Source> =
    sources.filter { it.kind == SourceKind.LOCAL }.sortedByDescending { it.root == default }
