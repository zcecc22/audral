package xyz.frentzel.audral.playback

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import xyz.frentzel.audral.playback.port.AudioOutput
import xyz.frentzel.audral.playback.port.DecoderFactory
import xyz.frentzel.audral.playback.port.OutputFactory
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.playback.port.UnsupportedFormat
import xyz.frentzel.audral.source.ByteSource

/** Why an item didn't play. */
data class PlaybackError(val item: QueueItem, val message: String)

data class PlayerState(
    val queue: PlayQueue = PlayQueue(),
    /** Playing, or about to once there is something to play. */
    val playing: Boolean = false,
    /** Playing is wanted but waits for the file. */
    val buffering: Boolean = false,
    /** About the current item, once it is open. */
    val info: TrackInfo? = null,
    val positionUs: Long = 0,
    val error: PlaybackError? = null,
)

/**
 * Plays a [PlayQueue]. One thread owns everything and takes one command at a time; what it shows is
 * one immutable [state].
 *
 * Gapless: the next track's samples are written right behind the current one's, into the same output,
 * whenever both have the same format. What is heard then lags behind what is written, so [segments]
 * remembers which frames belong to which track, and the queue moves on when the frames are heard.
 */
class PlaybackEngine(
    private val open: (QueueItem) -> ByteSource,
    private val decoders: DecoderFactory,
    private val outputs: OutputFactory,
) {
    private val current = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = current

    private val commands = LinkedBlockingQueue<() -> Unit>()
    private var released = false

    /** Frames from [startFrame] on are [reader]'s track, from [startUs]. */
    private class Segment(val reader: TrackReader, val startFrame: Long, val startUs: Long)

    // All below: the engine's thread only.
    private var queue = PlayQueue()
    private var playing = false
    private var output: AudioOutput? = null
    private val segments = ArrayDeque<Segment>()
    private var writtenFrames = 0L

    /** Samples not yet taken by the output. While [output] has another format, they wait for it to play out. */
    private var chunk: ByteArray? = null
    private var chunkOffset = 0

    /** The track being written: the current one, or already the next. */
    private var writer: TrackReader? = null
    private var writerStartUs = 0L

    /** The writer's first samples have reached [segments]. */
    private var writerBegun = false

    /** The track after the writer, decoding ahead. */
    private var upcoming: TrackReader? = null

    /** The last track is written, and playing out. */
    private var draining = false
    private var failures = 0

    /** The queue has played to its end, and nothing since. */
    private var ended = false

    /** The first of the tracks that have failed one after the other, and how far it had been heard. */
    private class Stall(val error: PlaybackError, val positionUs: Long)

    private var stall: Stall? = null
    private var error: PlaybackError? = null

    /** The position to show until something is heard again. */
    private var seekShownUs = 0L

    init {
        thread(name = "playback", isDaemon = true) { run() }
    }

    // Commands, from any thread.

    /** Replaces the queue and starts at its current item. Not [playing], nothing is opened: from a server that is a download. */
    fun play(queue: PlayQueue, positionUs: Long = 0, playing: Boolean = true) = post {
        this.queue = queue
        this.playing = playing
        error = null
        failures = 0
        if (playing) return@post start(positionUs)
        stop()
        seekShownUs = positionUs
    }

    fun setPlaying(value: Boolean) = post {
        if (value && queue.current != null && writer == null) {
            error = null
            failures = 0
            // Added since the end, it hasn't been heard yet.
            queue.next?.takeIf { ended }?.let { queue = queue.at(it.id) }
            start(seekShownUs)
        }
        playing = value && queue.current != null
    }

    fun skipTo(id: Long) = post {
        queue = queue.picked(id)
        error = null
        failures = 0
        playing = true
        start(0)
    }

    fun next() = post { queue.next?.let { go(it) } }

    /** Back to the start of the track; to the previous one within its first seconds. */
    fun previous() = post {
        val back = if (position() < RESTART_AFTER_US) queue.previous else null
        go(back ?: queue.current ?: return@post)
    }

    private fun go(item: QueueItem) {
        queue = queue.at(item.id)
        error = null
        failures = 0
        start(0)
    }

    fun seekTo(positionUs: Long) = post {
        val item = queue.current ?: return@post
        val reader = writer
        if (reader != null && reader.item.id == item.id && error == null) {
            flush()
            reader.seekTo(positionUs)
            writerStartUs = positionUs
            seekShownUs = positionUs
        } else start(positionUs)
    }

    /** Queues [added] after the current track if [next], else at the end. An empty queue starts to play. */
    fun add(added: List<QueueItem>, next: Boolean) = post {
        if (added.isEmpty()) return@post
        if (queue.items.isNotEmpty()) return@post change { it.plus(added, next) }
        queue = queue.plus(added, next)
        error = null
        failures = 0
        playing = true
        start(0)
    }

    /** Edits the queue. What plays goes on, unless it was taken out. */
    fun edit(change: (PlayQueue) -> PlayQueue) = post { change(change) }

    private fun change(change: (PlayQueue) -> PlayQueue) {
        val before = queue.current
        val wasLast = queue.next == null
        queue = change(queue)
        val item = queue.current
        when {
            item == null -> {
                playing = false
                stop()
            }
            before?.id != item.id -> if (playing && !wasLast) start(0) else {
                // Paused, nothing is opened; and what comes before the last track was heard already.
                playing = false
                stop()
                seekShownUs = 0
            }
            // The track being written behind the current one is no longer the next.
            writer.let { it != null && it.item.id != item.id && it.item.id != queue.next?.id } -> start(position())
        }
    }

    /** Stops for good. */
    fun release() = post {
        stop()
        closeOutput()
        released = true
    }

    private fun post(command: () -> Unit) {
        commands.put(command)
    }

    // The engine's thread.

    private fun run() {
        while (!released) {
            val busy = try {
                step()
            } catch (e: UnsupportedFormat) {
                writer?.let { itemFailed(it.item, e) }
                false
            } catch (e: IOException) {
                outputFailed(e)
                false
            }
            publish()
            val command = when {
                busy -> commands.poll()
                writer == null -> commands.take()
                else -> commands.poll(if (playing) TICK_MS else IDLE_MS, TimeUnit.MILLISECONDS)
            }
            command?.invoke()
        }
    }

    /** Moves samples along. True if there is more to do at once. */
    private fun step(): Boolean {
        hear()
        val reader = writer ?: return false
        prepareUpcoming(reader)
        if (chunk == null && !draining) {
            when (val step = reader.next()) {
                is TrackReader.Step.Samples -> {
                    chunk = step.bytes
                    chunkOffset = 0
                }
                TrackReader.Step.Waiting -> return false
                TrackReader.Step.End -> return trackWritten(reader)
                is TrackReader.Step.Failed -> {
                    // What was written of the track before it is still to be heard.
                    if (current()?.let { it !== reader } == true && !drained()) return false
                    itemFailed(reader.item, step.error)
                    return false
                }
            }
        }
        if (draining) {
            if (drained()) finished()
            return false
        }
        val samples = chunk ?: return false
        if (!writerBegun && !begin(reader)) return false
        val out = output ?: return false
        val taken = out.write(samples, chunkOffset)
        writtenFrames += taken / out.format.frameBytes
        chunkOffset += taken
        failures = 0
        stall = null
        if (chunkOffset < samples.size) return false
        chunk = null
        return true
    }

    /** Puts [reader]'s track on the output's timeline; false while an output of another format plays out. */
    private fun begin(reader: TrackReader): Boolean {
        val format = reader.opened?.format ?: return false
        if (output != null && output?.format != format) {
            if (segments.isNotEmpty() && !drained()) return false
            closeOutput()
        }
        if (output == null) {
            output = outputs.open(format)
            // The queue had already moved on when the old output fell silent.
            segments.clear()
        }
        segments += Segment(reader, writtenFrames, writerStartUs)
        writerBegun = true
        return true
    }

    /** All of [reader] is written: go on with the next track, or let the output play out. */
    private fun trackWritten(reader: TrackReader): Boolean {
        // An empty track never reached the output.
        if (!writerBegun && !begin(reader)) return false
        // The queue as it will be once this track is the current one.
        val next = queue.at(reader.item.id).next
        if (next == null) {
            draining = true
            return true
        }
        val ready = upcoming?.takeIf { it.item.id == next.id && !it.hasFailed } ?: reader(next, 0).also { closeUpcoming() }
        upcoming = null
        writer = ready
        writerStartUs = 0
        writerBegun = false
        return true
    }

    /** Whether everything written has been heard. Silence behind it gets it through outputs that wait for a full buffer. */
    private fun drained(): Boolean {
        val out = output ?: return true
        if (out.playedFrames >= writtenFrames) return true
        out.write(ByteArray(out.format.frameBytes * 1024), 0)
        return false
    }

    private fun finished() {
        hear() // The queue may be a track behind, if this thread was held up.
        // One may have been added since the last track was written.
        val next = queue.next
        if (next != null) {
            queue = queue.at(next.id)
            return start(0)
        }
        playing = false
        stop()
        closeOutput()
        seekShownUs = 0 // Play starts the last track over, unless one was added.
        ended = true
    }

    /** Opens the next track early: at once if this one no longer needs the network, else near its end. */
    private fun prepareUpcoming(reader: TrackReader) {
        val wanted = queue.at(reader.item.id).next
        if (upcoming?.item?.id != wanted?.id) closeUpcoming()
        if (upcoming != null || wanted == null || failures > 0) return
        val left = (reader.opened?.info?.durationUs ?: return) - position()
        if (reader.isFetched || left < PREPARE_US) upcoming = reader(wanted, 0)
    }

    /** The track heard now, by what the output has played. */
    private fun current(): TrackReader? = segments.firstOrNull()?.reader

    /** Drops the segments that have been heard, and moves the queue along with them. */
    private fun hear() {
        val played = output?.playedFrames ?: return
        while (segments.size > 1 && segments[1].startFrame <= played) {
            val done = segments.removeFirst()
            if (done.reader !== segments.first().reader) done.reader.close()
            queue = queue.at(segments.first().reader.item.id)
            error = null
        }
    }

    private fun position(): Long {
        val segment = segments.firstOrNull() ?: return seekShownUs
        val out = output ?: return seekShownUs
        val heard = (out.playedFrames - segment.startFrame).coerceIn(0, writtenFrames - segment.startFrame)
        val position = segment.startUs + heard * 1_000_000 / out.format.sampleRate
        val duration = segment.reader.opened?.info?.durationUs ?: return position
        return if (duration > 0) position.coerceAtMost(duration) else position
    }

    /** Opens the current item at [positionUs], dropping whatever was playing. */
    private fun start(positionUs: Long) {
        stop()
        val item = queue.current ?: return
        writer = reader(item, positionUs)
        writerStartUs = positionUs
        seekShownUs = positionUs
    }

    private fun reader(item: QueueItem, positionUs: Long) =
        TrackReader(item, positionUs, { open(item) }, decoders, onProgress = { if (commands.isEmpty()) commands.offer {} })

    private fun stop() {
        ended = false
        flush()
        writer?.close()
        writer = null
    }

    /** Forgets everything written but not heard. The writer stays, to be told where to go on. */
    private fun flush() {
        output?.pause()
        output?.flush()
        segments.forEach { if (it.reader !== writer) it.reader.close() }
        segments.clear()
        closeUpcoming()
        writtenFrames = 0
        chunk = null
        writerBegun = false
        draining = false
    }

    private fun closeUpcoming() {
        upcoming?.close()
        upcoming = null
    }

    private fun closeOutput() {
        output?.close()
        output = null
        writtenFrames = 0
    }

    /** Goes on with the next track, as foobar2000 does, unless nothing seems to work. */
    private fun itemFailed(item: QueueItem, cause: IOException) {
        val heard = if (segments.isEmpty() || current()?.item?.id == item.id) position() else 0
        queue = queue.at(item.id)
        val failed = PlaybackError(item, cause.message ?: "This file can't be played")
        if (failures++ == 0) stall = Stall(failed, heard)
        val next = queue.next?.takeIf { it.id != item.id && failures < MAX_FAILURES }
        error = failed
        if (next != null && playing) {
            queue = queue.at(next.id)
            start(0)
        } else {
            // More likely the network than all of the files: play goes on from where the music stopped.
            val back = stall ?: Stall(failed, heard)
            queue = queue.at(back.error.item.id)
            error = back.error
            playing = false
            stop()
            seekShownUs = back.positionUs
        }
    }

    /** The output died, as when a USB device is unplugged: a new one goes where sound goes now. */
    private fun outputFailed(cause: IOException) {
        val at = position()
        val item = queue.current
        failures++
        closeOutput()
        start(at)
        if (failures >= MAX_FAILURES && item != null) {
            error = PlaybackError(item, cause.message ?: "The phone's sound output failed")
            playing = false
            stop()
        }
    }

    private fun publish() {
        val out = output
        if (playing) out?.play() else out?.pause()
        val heard = current()
        val starved = heard == null || (out != null && !draining && out.playedFrames >= writtenFrames)
        val before = current.value
        val now = PlayerState(
            queue = queue,
            playing = playing,
            buffering = playing && starved,
            info = (heard ?: writer?.takeIf { it.item.id == queue.current?.id })?.opened?.info,
            positionUs = position(),
            error = error,
        )
        // Not 50 times a second: whoever shows the position redraws on every change.
        val moved = kotlin.math.abs(now.positionUs - before.positionUs)
        if (moved >= SHOWN_STEP_US || now.copy(positionUs = before.positionUs) != before) current.value = now
    }

    private companion object {
        const val TICK_MS = 20L
        const val IDLE_MS = 1_000L
        const val RESTART_AFTER_US = 3_000_000L
        const val PREPARE_US = 20_000_000L
        const val SHOWN_STEP_US = 250_000L
        const val MAX_FAILURES = 5
    }
}
