package xyz.frentzel.audral.playback

import java.io.IOException
import java.util.ArrayDeque
import kotlin.concurrent.thread
import xyz.frentzel.audral.playback.port.DecoderFactory
import xyz.frentzel.audral.playback.port.PcmFormat
import xyz.frentzel.audral.playback.port.TrackDecoder
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.source.ByteSource

/**
 * One track being decoded ahead of playback, on its own thread: opening, reading and seeking can all
 * wait for the network, and the engine must never. No call here blocks.
 */
internal class TrackReader(
    val item: QueueItem,
    startUs: Long,
    private val open: () -> ByteSource,
    private val decoders: DecoderFactory,
    /** Called, from the reader's thread, when there is something new to look at. */
    private val onProgress: () -> Unit,
) {
    sealed interface Step {
        class Samples(val bytes: ByteArray) : Step
        data object Waiting : Step
        data object End : Step
        class Failed(val error: IOException) : Step
    }

    class Opened(val info: TrackInfo, val format: PcmFormat)

    private val lock = Object()

    // All below: under lock.
    private val ready = ArrayDeque<ByteArray>()
    private var readyBytes = 0
    private var ended = false
    private var failure: IOException? = null
    private var seekUs: Long? = startUs.takeIf { it > 0 }
    private var closed = false
    private var source: ByteSource? = null

    @Volatile
    var opened: Opened? = null
        private set

    /** The file is all on the phone: the network is free for the next track. */
    val isFetched: Boolean get() = synchronized(lock) { !closed && source?.isComplete == true }

    val hasFailed: Boolean get() = synchronized(lock) { failure != null }

    init {
        thread(name = "decode", isDaemon = true) { run() }
    }

    fun next(): Step = synchronized(lock) {
        val bytes = ready.poll()
        when {
            bytes != null -> {
                readyBytes -= bytes.size
                lock.notifyAll()
                Step.Samples(bytes)
            }
            failure != null -> Step.Failed(failure!!)
            ended -> Step.End
            else -> Step.Waiting
        }
    }

    fun seekTo(positionUs: Long) = synchronized(lock) {
        seekUs = positionUs
        drop()
        lock.notifyAll()
    }

    fun close() {
        val waiting = synchronized(lock) {
            closed = true
            drop()
            lock.notifyAll()
            source
        }
        // Wakes the thread if it waits for bytes. The decoder itself is closed by that thread.
        waiting?.close()
    }

    private fun drop() {
        ready.clear()
        readyBytes = 0
        ended = false
    }

    private fun run() {
        var decoder: TrackDecoder? = null
        try {
            val file = open()
            synchronized(lock) {
                source = file
                if (closed) return file.close()
            }
            decoder = decoders.open(file)
            opened = Opened(decoder.info, decoder.format)
            onProgress()
            decode(decoder)
        } catch (e: IOException) {
            fail(e)
        } catch (e: RuntimeException) {
            // MediaCodec and MediaExtractor report a broken file with IllegalStateException and the like.
            fail(IOException("This file can't be played", e))
        } finally {
            decoder?.close()
        }
    }

    private fun fail(e: IOException) {
        synchronized(lock) { failure = e }
        onProgress()
    }

    private fun decode(decoder: TrackDecoder) {
        while (true) {
            val seek = synchronized(lock) {
                while (!closed && seekUs == null && (ended || readyBytes >= AHEAD_BYTES)) lock.wait()
                if (closed) return
                seekUs.also { seekUs = null }
            }
            if (seek != null) decoder.seekTo(seek)
            val bytes = decoder.read()
            synchronized(lock) {
                // A seek meanwhile makes these the wrong samples.
                if (seekUs == null) {
                    if (bytes == null) ended = true
                    else {
                        ready += bytes
                        readyBytes += bytes.size
                    }
                }
            }
            onProgress()
        }
    }

    private companion object {
        /** About 6 seconds of CD audio. */
        const val AHEAD_BYTES = 1 shl 20
    }
}
