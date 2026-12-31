package xyz.frentzel.audral.playback.port

import java.io.Closeable
import java.io.IOException
import xyz.frentzel.audral.source.ByteSource

/*
 * What the engine needs from an audio library. playback/platform is Android's own; the unit tests
 * bring fakes, and another library would be another folder beside it.
 */

enum class PcmEncoding(val bytes: Int) { PCM_16(2), PCM_24(3), PCM_32(4), FLOAT(4) }

data class PcmFormat(val sampleRate: Int, val channels: Int, val encoding: PcmEncoding) {
    val frameBytes: Int get() = channels * encoding.bytes
}

/** What the status line says about a track. [bits] is the file's, not the decoder's. */
data class TrackInfo(
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val bits: Int?,
    val bitrate: Int?,
    val durationUs: Long,
)

/** One track's samples. Used from one thread. */
interface TrackDecoder : Closeable {
    val info: TrackInfo
    val format: PcmFormat

    /** The next samples, whole frames, or null at the end. Waits for the file's bytes. */
    @Throws(IOException::class)
    fun read(): ByteArray?

    /** Continues exactly at [positionUs], or at the end if that is past it. */
    @Throws(IOException::class)
    fun seekTo(positionUs: Long)
}

fun interface DecoderFactory {
    /** Takes over [source], and closes it if this fails. */
    @Throws(IOException::class)
    fun open(source: ByteSource): TrackDecoder
}

/** Where samples are played. Starts paused. Used from one thread, and no call blocks. */
interface AudioOutput : Closeable {
    val format: PcmFormat

    /** Frames played since it was opened or flushed. */
    val playedFrames: Long

    /** Takes what fits, from [offset], and says how many bytes that was. */
    @Throws(IOException::class)
    fun write(samples: ByteArray, offset: Int): Int
    fun play()
    fun pause()

    /** Drops what hasn't been played. */
    fun flush()
}

/** The phone can't play samples like these: another track may do better. */
class UnsupportedFormat(message: String, cause: Throwable? = null) : IOException(message, cause)

fun interface OutputFactory {
    /** Throws [UnsupportedFormat] if it is the format's fault. */
    @Throws(IOException::class)
    fun open(format: PcmFormat): AudioOutput
}
