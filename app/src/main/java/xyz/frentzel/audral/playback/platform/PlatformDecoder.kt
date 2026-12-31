package xyz.frentzel.audral.playback.platform

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.IOException
import java.nio.ByteBuffer
import xyz.frentzel.audral.playback.port.DecoderFactory
import xyz.frentzel.audral.playback.port.PcmEncoding
import xyz.frentzel.audral.playback.port.PcmFormat
import xyz.frentzel.audral.playback.port.TrackDecoder
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.source.ByteSource

/** Android's MediaExtractor and MediaCodec. */
val PlatformDecoders = DecoderFactory { source ->
    try {
        val bits = FlacFrames.bitsOf(source)
        if (bits != null && bits > 16) DeepFlacDecoder(source) else PlatformDecoder(source, isFlac = bits != null)
    } catch (e: Throwable) {
        source.close()
        throw e
    }
}

private class Unplayable(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class SourceAdapter(private val source: ByteSource) : MediaDataSource() {
    /** What went wrong, as Android's reader only knows "error". */
    @Volatile
    var failure: IOException? = null

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = try {
        source.readAt(position, buffer, offset, size)
    } catch (e: IOException) {
        failure = e
        throw e
    }

    override fun getSize(): Long = source.size
    override fun close() = source.close()
}

/**
 * Decodes the first audio track of a file. FLAC of up to 16 bits comes out of the extractor as samples already, as
 * Android's FLAC extractor decodes by itself; everything else goes through a codec. LAME's note of
 * the silence an MP3 encoder adds is passed on by the extractor and cut by the codec, so joined MP3
 * tracks stay joined (checked by GaplessDecodingTest on the emulator).
 */
private class PlatformDecoder(source: ByteSource, isFlac: Boolean) : TrackDecoder {
    private val adapter = SourceAdapter(source)
    private val extractor = MediaExtractor()
    private var codec: MediaCodec? = null
    override val info: TrackInfo
    override var format: PcmFormat
        private set

    private val bufferInfo = MediaCodec.BufferInfo()
    private var inputEnded = false
    private var outputEnded = false

    /** Decoded while finding out the format. */
    private var first: ByteArray? = null

    /** Samples before this are only there to get the decoder going after a seek. */
    private var skipBeforeUs = 0L

    init {
        try {
            extractor.setDataSource(adapter)
            val index = (0 until extractor.trackCount).firstOrNull { mime(extractor.getTrackFormat(it)).startsWith("audio/") }
                ?: throw Unplayable("There is no audio in this file")
            extractor.selectTrack(index)
            val track = extractor.getTrackFormat(index)
            format = pcmFormat(track, PcmEncoding.PCM_16)
            if (mime(track) != MediaFormat.MIMETYPE_AUDIO_RAW) {
                codec = MediaCodec.createDecoderByType(mime(track)).apply {
                    configure(track, null, null, 0)
                    start()
                }
                // Only the first samples settle it.
                first = readCodec(codec!!)
            }
            info = TrackInfo(
                codec = if (isFlac) "FLAC" else codecName(mime(track), format),
                sampleRate = format.sampleRate,
                channels = format.channels,
                bits = (format.encoding.bytes * 8).takeIf { mime(track) == MediaFormat.MIMETYPE_AUDIO_RAW },
                bitrate = track.intOrNull(MediaFormat.KEY_BIT_RATE) ?: averageBitrate(source.size, track),
                durationUs = track.longOrNull(MediaFormat.KEY_DURATION) ?: 0,
            )
        } catch (e: Throwable) {
            codec?.release()
            extractor.release()
            throw reported(e)
        }
    }

    override fun read(): ByteArray? = try {
        first?.also { first = null } ?: codec.let { if (it == null) readRaw() else readCodec(it) }
    } catch (e: IllegalStateException) {
        throw reported(e)
    }

    /** The source's own error if there was one: a lost connection, not a broken file. */
    private fun reported(e: Throwable): Throwable = adapter.failure ?: when (e) {
        is Unplayable -> e
        is IOException, is RuntimeException -> Unplayable("This file can't be played", e)
        else -> e
    }

    private var rawBuffer = ByteBuffer.allocateDirect(64 * 1024)

    private fun readRaw(): ByteArray? {
        while (true) {
            val size = extractor.sampleSize
            if (size > rawBuffer.capacity()) rawBuffer = ByteBuffer.allocateDirect(size.toInt())
            rawBuffer.clear()
            val count = extractor.readSampleData(rawBuffer, 0)
            // A failed read looks like the end of the file.
            if (count < 0) return adapter.failure?.let { throw it }
            val time = extractor.sampleTime
            extractor.advance()
            val bytes = ByteArray(count)
            rawBuffer.position(0)
            rawBuffer.get(bytes)
            trimmed(bytes, time)?.let { return it }
        }
    }

    private fun readCodec(codec: MediaCodec): ByteArray? {
        while (!outputEnded) {
            if (!inputEnded) feed(codec)
            val index = codec.dequeueOutputBuffer(bufferInfo, WAIT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                format = pcmFormat(codec.outputFormat, format.encoding)
            }
            if (index < 0) continue
            val buffer = codec.getOutputBuffer(index)!!
            val bytes = ByteArray(bufferInfo.size)
            buffer.position(bufferInfo.offset)
            buffer.get(bytes)
            val time = bufferInfo.presentationTimeUs
            outputEnded = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(index, false)
            if (bytes.isNotEmpty()) trimmed(bytes, time)?.let { return it }
        }
        return null
    }

    private fun feed(codec: MediaCodec) {
        val index = codec.dequeueInputBuffer(WAIT_US)
        if (index < 0) return
        val count = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
        if (count < 0) {
            adapter.failure?.let { throw it }
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEnded = true
        } else {
            codec.queueInputBuffer(index, 0, count, extractor.sampleTime, 0)
            extractor.advance()
        }
    }

    override fun seekTo(positionUs: Long) {
        first = null
        // Seeking to 0 must give the very first sample.
        extractor.seekTo(positionUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec?.flush()
        inputEnded = false
        outputEnded = false
        skipBeforeUs = positionUs
    }

    /** [bytes] without what lies before the place seeked to; null if nothing is left. */
    private fun trimmed(bytes: ByteArray, timeUs: Long): ByteArray? {
        val skip = (skipBeforeUs - timeUs) * format.sampleRate / 1_000_000
        if (skip <= 0) return bytes
        val offset = skip * format.frameBytes
        if (offset >= bytes.size) return null
        return bytes.copyOfRange(offset.toInt(), bytes.size)
    }

    override fun close() {
        codec?.release()
        extractor.release()
        adapter.close()
    }

    private companion object {
        fun mime(format: MediaFormat) = format.getString(MediaFormat.KEY_MIME).orEmpty()

        fun pcmFormat(format: MediaFormat, default: PcmEncoding) = PcmFormat(
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
            when (format.intOrNull(MediaFormat.KEY_PCM_ENCODING)) {
                null -> default
                AudioFormat.ENCODING_PCM_16BIT -> PcmEncoding.PCM_16
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> PcmEncoding.PCM_24
                AudioFormat.ENCODING_PCM_32BIT -> PcmEncoding.PCM_32
                AudioFormat.ENCODING_PCM_FLOAT -> PcmEncoding.FLOAT
                else -> throw Unplayable("This file's sample format isn't supported")
            },
        )

        fun codecName(mime: String, format: PcmFormat) = when (mime) {
            MediaFormat.MIMETYPE_AUDIO_MPEG -> "MP3"
            MediaFormat.MIMETYPE_AUDIO_AAC -> "AAC"
            MediaFormat.MIMETYPE_AUDIO_VORBIS -> "Vorbis"
            MediaFormat.MIMETYPE_AUDIO_OPUS -> "Opus"
            MediaFormat.MIMETYPE_AUDIO_RAW -> if (format.encoding == PcmEncoding.FLOAT) "PCM float" else "PCM"
            else -> mime.removePrefix("audio/").uppercase()
        }

        fun averageBitrate(size: Long, format: MediaFormat): Int? {
            val duration = format.longOrNull(MediaFormat.KEY_DURATION)?.takeIf { it > 0 } ?: return null
            return (size * 8 * 1_000_000 / duration).toInt()
        }
    }
}

private const val WAIT_US = 10_000L

private fun MediaFormat.intOrNull(key: String) = if (containsKey(key)) getInteger(key) else null
private fun MediaFormat.longOrNull(key: String) = if (containsKey(key)) getLong(key) else null

/**
 * FLAC of more than 16 bits. Android's extractor decodes FLAC itself, and cuts it to 16 bits for every
 * app; its codec gives all of them, but has to be handed the frames one by one.
 */
private class DeepFlacDecoder(private val source: ByteSource) : TrackDecoder {
    private val frames = FlacFrames(source)
    private var codec = start()
    private val bufferInfo = MediaCodec.BufferInfo()
    private var inputEnded = false
    private var outputEnded = false

    /** A frame the codec had no room for yet. */
    private var pending: FlacFrames.Frame? = null

    /** The place seeked to, until the frame that holds it is known. */
    private var target: Long? = null

    /** Bytes to leave out: what the frame holds before the place seeked to. */
    private var skip = 0L

    override val format = PcmFormat(frames.sampleRate, frames.channels, PcmEncoding.FLOAT)
    override val info = TrackInfo(
        "FLAC", frames.sampleRate, frames.channels, frames.bits,
        bitrate = if (frames.totalSamples > 0) (source.size * 8.0 * frames.sampleRate / frames.totalSamples).toInt() else null,
        durationUs = frames.totalSamples * 1_000_000 / frames.sampleRate,
    )

    private fun start(): MediaCodec {
        val wanted = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, frames.sampleRate, frames.channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(frames.config))
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frames.maxFrameBytes)
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
        try {
            codec.configure(wanted, null, null, 0)
            codec.start()
        } catch (e: RuntimeException) {
            codec.release()
            throw Unplayable("This file can't be played", e)
        }
        return codec
    }

    override fun read(): ByteArray? {
        while (!outputEnded) {
            if (!inputEnded) feed()
            val index = codec.dequeueOutputBuffer(bufferInfo, WAIT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && codec.outputFormat.intOrNull(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_FLOAT) {
                throw Unplayable("The phone can't decode ${frames.bits}-bit FLAC")
            }
            if (index < 0) continue
            val left = minOf(skip, bufferInfo.size.toLong()).toInt()
            skip -= left
            val bytes = ByteArray(bufferInfo.size - left)
            val buffer = codec.getOutputBuffer(index)!!
            buffer.position(bufferInfo.offset + left)
            buffer.get(bytes)
            outputEnded = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(index, false)
            if (bytes.isNotEmpty()) return bytes
        }
        return null
    }

    private fun feed() {
        val frame = pending ?: frames.next()
        pending = frame
        val index = codec.dequeueInputBuffer(WAIT_US)
        if (index < 0) return
        if (frame == null) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEnded = true
            return
        }
        target?.let { skip = (it - frame.firstSample).coerceAtLeast(0) * format.frameBytes }
        target = null
        val buffer = codec.getInputBuffer(index)!!
        if (buffer.capacity() < frame.bytes.size) throw Unplayable("The phone can't decode this FLAC file: its frames are too big")
        buffer.clear()
        buffer.put(frame.bytes)
        codec.queueInputBuffer(index, 0, frame.bytes.size, frame.firstSample * 1_000_000 / frames.sampleRate, 0)
        pending = null
    }

    override fun seekTo(positionUs: Long) {
        val sample = positionUs * frames.sampleRate / 1_000_000
        frames.seekTo(sample)
        target = sample
        skip = 0
        pending = null
        // A new one rather than a flush, after which this codec has forgotten what it is decoding.
        codec.release()
        codec = start()
        inputEnded = false
        outputEnded = false
    }

    override fun close() {
        codec.release()
        source.close()
    }
}

/** What a file says about itself. [cover] is the embedded picture's file, not decoded. */
class Tags(val title: String?, val artist: String?, val album: String?, val cover: ByteArray?)

/** Reads tags. Blocking; closes [source]. A file that can't be read has none. */
fun readTags(source: ByteSource): Tags {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(SourceAdapter(source))
        fun text(key: Int) = retriever.extractMetadata(key)?.trim()?.ifEmpty { null }
        Tags(
            text(MediaMetadataRetriever.METADATA_KEY_TITLE),
            text(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: text(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
            text(MediaMetadataRetriever.METADATA_KEY_ALBUM),
            retriever.embeddedPicture,
        )
    } catch (_: RuntimeException) {
        Tags(null, null, null, null)
    } finally {
        retriever.release()
        source.close()
    }
}
