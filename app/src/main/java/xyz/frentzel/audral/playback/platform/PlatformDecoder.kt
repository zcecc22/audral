package xyz.frentzel.audral.playback.platform

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import xyz.frentzel.audral.playback.port.DecoderFactory
import xyz.frentzel.audral.playback.port.PcmEncoding
import xyz.frentzel.audral.playback.port.PcmFormat
import xyz.frentzel.audral.playback.port.TrackDecoder
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.source.ByteSource

/** Android's MediaExtractor and MediaCodec. */
val PlatformDecoders = DecoderFactory { source ->
    try {
        PlatformDecoder(source)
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
 * Decodes the first audio track of a file. FLAC may come out of the extractor as samples already, as
 * Android's FLAC extractor decodes by itself; everything else goes through a codec. LAME's note of
 * the silence an MP3 encoder adds is passed on by the extractor and cut by the codec, so joined MP3
 * tracks stay joined (checked by GaplessDecodingTest on the emulator).
 */
private class PlatformDecoder(source: ByteSource) : TrackDecoder {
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
            val header = FlacHeader.read(source)
            format = pcmFormat(track, PcmEncoding.PCM_16)
            if (mime(track) != MediaFormat.MIMETYPE_AUDIO_RAW) {
                // 16 bits is what codecs give unless asked, and would cut a 24-bit file short.
                if ((header?.bits ?: 16) > 16) track.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                codec = MediaCodec.createDecoderByType(mime(track)).apply {
                    configure(track, null, null, 0)
                    start()
                }
                // Only the first samples settle it.
                first = readCodec(codec!!)
            }
            info = TrackInfo(
                codec = header?.let { "FLAC" } ?: codecName(mime(track), format),
                sampleRate = format.sampleRate,
                channels = format.channels,
                bits = header?.bits ?: (format.encoding.bytes * 8).takeIf { mime(track) == MediaFormat.MIMETYPE_AUDIO_RAW },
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
        const val WAIT_US = 10_000L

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

private fun MediaFormat.intOrNull(key: String) = if (containsKey(key)) getInteger(key) else null
private fun MediaFormat.longOrNull(key: String) = if (containsKey(key)) getLong(key) else null

/** The one thing Android won't say about a FLAC file: how many bits its samples have. */
internal class FlacHeader(val bits: Int) {
    companion object {
        fun read(source: ByteSource): FlacHeader? {
            val head = ByteArray(10)
            if (!fill(source, 0, head)) return null
            // Some taggers put an ID3 tag in front; its size is in 7-bit bytes.
            val start = if (head.decodeToString(0, 3) == "ID3") {
                10L + ((head[6].toInt() and 127) shl 21 or ((head[7].toInt() and 127) shl 14) or ((head[8].toInt() and 127) shl 7) or (head[9].toInt() and 127))
            } else 0L
            val info = ByteArray(26)
            if (!fill(source, start, info)) return null
            if (info.decodeToString(0, 4) != "fLaC") return null
            // STREAMINFO: after the magic, the block header and 10 bytes of sizes come 20 bits of sample
            // rate, 3 of channels and 5 of bits per sample, each of the last two less one.
            val packed = ByteBuffer.wrap(info, 18, 4).order(ByteOrder.BIG_ENDIAN).int
            return FlacHeader((packed shr 4 and 31) + 1)
        }

        private fun fill(source: ByteSource, position: Long, into: ByteArray): Boolean {
            var done = 0
            while (done < into.size) {
                val count = source.readAt(position + done, into, done, into.size - done)
                if (count <= 0) return false
                done += count
            }
            return true
        }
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
