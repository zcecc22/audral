package xyz.frentzel.audral.playback

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.core.db.QueueDao
import xyz.frentzel.audral.core.prefs.Prefs
import xyz.frentzel.audral.playback.platform.Tags
import xyz.frentzel.audral.playback.platform.readTags
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Library
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.source.coverOf

/** The current track in words and a picture: from its tags, or else its file and folder names. */
data class NowPlaying(
    val item: QueueItem,
    val title: String,
    val artist: String?,
    val album: String?,
    val cover: Bitmap?,
) {
    /** Something was found in the file or beside it. */
    val isTagged: Boolean get() = artist != null || cover != null
}

/** The app's side of the engine: remembers the queue, reads tags, and keeps a service up while it plays. */
class Player(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: Library,
    private val saved: QueueDao,
    private val prefs: Prefs,
    private val engine: PlaybackEngine,
) {
    val state: StateFlow<PlayerState> = engine.state

    private val playing = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = playing

    private val lastId = AtomicLong()

    init {
        scope.launch {
            val items = saved.load()
            lastId.updateAndGet { maxOf(it, items.maxOfOrNull { item -> item.id } ?: 0) }
            // Unless something was played in the meantime.
            if (items.isNotEmpty() && state.value.queue.items.isEmpty()) {
                val resume = prefs.resumeAt
                val queue = PlayQueue(items, 0).at(resume?.first ?: items.first().id).withOrder(prefs.playOrder)
                engine.play(queue, if (queue.current?.id == resume?.first) resume?.second ?: 0 else 0, playing = false)
            }
            if (items.isNotEmpty()) state.first { it.queue.items.isNotEmpty() }
            remember()
        }
        scope.launch {
            var tagging: Job? = null
            state.map { it.queue.current to it.playing }.distinctUntilChanged().collect { (item, isPlaying) ->
                val shown = playing.value
                val isNew = item != shown?.item
                // Tags that couldn't be read, as without a network, are tried again with play.
                if (!isNew && (item == null || !isPlaying || shown?.isTagged == true || tagging?.isActive == true)) return@collect
                // Not waited for: a server that keeps it hanging mustn't hold up the next title.
                tagging?.cancel()
                if (isNew) playing.value = item?.let(::untagged)
                if (item != null) tagging = launch {
                    val tagged = tagged(item)
                    if (state.value.queue.current == item) playing.value = tagged
                }
            }
        }
    }

    private fun remember() {
        scope.launch {
            state.map { it.queue.items }.distinctUntilChanged().collectLatest { saved.save(it) }
        }
        scope.launch {
            state.map { state -> state.queue.current?.let { it.id to state.positionUs / RESUME_STEP_US * RESUME_STEP_US } }
                .distinctUntilChanged().collectLatest { prefs.resumeAt = it }
        }
    }

    private fun items(files: List<Pair<Location, Entry>>) =
        files.map { (at, entry) -> QueueItem(lastId.incrementAndGet(), at, entry.size, entry.modified) }

    /** Makes [files] the queue and plays from the one at [start]. */
    fun play(files: List<Pair<Location, Entry>>, start: Int = 0) {
        if (files.isEmpty()) return
        engine.play(PlayQueue(items(files), start).withOrder(prefs.playOrder))
        startService()
    }

    /** Queues [files] after the current track if [next], else at the end. True if the queue was empty, so they play now. */
    fun add(files: List<Pair<Location, Entry>>, next: Boolean): Boolean {
        val plays = files.isNotEmpty() && state.value.queue.items.isEmpty()
        engine.add(items(files), next)
        if (plays) startService()
        return plays
    }

    fun setPlaying(value: Boolean) {
        engine.setPlaying(value)
        if (value) startService()
    }

    fun skipTo(id: Long) {
        engine.skipTo(id)
        startService()
    }

    fun next() = engine.next()
    fun previous() = engine.previous()
    fun seekTo(positionUs: Long) = engine.seekTo(positionUs)
    fun remove(id: Long) = engine.edit { it.minus(id) }
    fun move(id: Long, by: Int) = engine.edit { it.shifted(id, by) }
    fun clear() = engine.edit { PlayQueue(order = it.order) }

    fun setOrder(order: PlayOrder) {
        prefs.playOrder = order
        engine.edit { it.withOrder(order) }
    }

    private fun startService() {
        try {
            context.startForegroundService(Intent(context, PlaybackService::class.java))
        } catch (_: IllegalStateException) {
            // Not allowed from the background: a service that is still up plays on without this.
        }
    }

    private fun untagged(item: QueueItem) =
        NowPlaying(item, item.location.name.substringBeforeLast('.'), null, item.location.parent.name.ifEmpty { null }, null)

    private suspend fun tagged(item: QueueItem): NowPlaying {
        val plain = untagged(item)
        val tags = withContext(Dispatchers.IO) {
            try {
                readTags(library.open(item.location, item.entry))
            } catch (_: IOException) {
                Tags(null, null, null, null)
            }
        }
        val cover = tags.cover?.let { decode(it) } ?: folderCover(item.location.parent)
        return plain.copy(title = tags.title ?: plain.title, artist = tags.artist, album = tags.album ?: plain.album, cover = cover)
    }

    private suspend fun folderCover(folder: Location): Bitmap? = try {
        coverOf(library.remembered(folder) ?: library.list(folder))?.let { entry ->
            val bytes = withContext(Dispatchers.IO) {
                library.open(folder.child(entry.name), entry).use { source ->
                    if (source.size > MAX_COVER) return@use null
                    val bytes = ByteArray(source.size.toInt())
                    var done = 0
                    while (done < bytes.size) done += source.readAt(done.toLong(), bytes, done, bytes.size - done).also { if (it <= 0) return@use null }
                    bytes
                }
            }
            bytes?.let { decode(it) }
        }
    } catch (_: IOException) {
        null
    }

    /** At most [COVER_PIXELS] a side or a little more: a scan of a booklet can be 100 MB decoded. */
    private suspend fun decode(bytes: ByteArray): Bitmap? = withContext(Dispatchers.Default) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inSampleSize = Integer.highestOneBit((minOf(options.outWidth, options.outHeight) / COVER_PIXELS).coerceAtLeast(1))
        options.inJustDecodeBounds = false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private companion object {
        const val RESUME_STEP_US = 5_000_000L
        const val MAX_COVER = 32L * 1024 * 1024
        const val COVER_PIXELS = 720
    }
}
