package xyz.frentzel.audral.playback.platform

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.IOException
import java.nio.ByteBuffer
import xyz.frentzel.audral.playback.port.AudioOutput
import xyz.frentzel.audral.playback.port.OutputFactory
import xyz.frentzel.audral.playback.port.PcmEncoding
import xyz.frentzel.audral.playback.port.PcmFormat
import xyz.frentzel.audral.playback.port.UnsupportedFormat

/** What Audral plays, to Android: music. */
val MusicAttributes: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
    .build()

/** Android's AudioTrack. */
val PlatformOutputs = OutputFactory { format -> PlatformOutput(format) }

private class PlatformOutput(override val format: PcmFormat) : AudioOutput {
    private val track: AudioTrack

    // The track counts frames in 32 bits, which wrap after a day or so.
    private var lastHead = 0
    private var wraps = 0L

    init {
        val channels = when (format.channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> throw UnsupportedFormat("Audio with ${format.channels} channels isn't supported")
        }
        val encoding = when (format.encoding) {
            PcmEncoding.PCM_16 -> AudioFormat.ENCODING_PCM_16BIT
            PcmEncoding.PCM_24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            PcmEncoding.PCM_32 -> AudioFormat.ENCODING_PCM_32BIT
            PcmEncoding.FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
        }
        // Half a second: long enough to sleep through, short enough for pause and seek to feel immediate.
        val bytes = maxOf(format.sampleRate / 2 * format.frameBytes, AudioTrack.getMinBufferSize(format.sampleRate, channels, encoding) * 2)
        track = try {
            AudioTrack.Builder()
                .setAudioAttributes(MusicAttributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(format.sampleRate).setChannelMask(channels).setEncoding(encoding).build())
                .setBufferSizeInBytes(bytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: IllegalArgumentException) {
            throw UnsupportedFormat("The phone can't play this format", e)
        } catch (e: UnsupportedOperationException) {
            // Android couldn't make one, whatever the reason: worth another try.
            throw IOException("The phone's sound output failed", e)
        }
    }

    override val playedFrames: Long
        get() {
            val head = track.playbackHeadPosition
            if (Integer.compareUnsigned(head, lastHead) < 0) wraps++
            lastHead = head
            return (wraps shl 32) + Integer.toUnsignedLong(head)
        }

    override fun write(samples: ByteArray, offset: Int): Int {
        val count = track.write(ByteBuffer.wrap(samples, offset, samples.size - offset), samples.size - offset, AudioTrack.WRITE_NON_BLOCKING)
        if (count < 0) throw IOException("The phone's sound output failed ($count)")
        return count
    }

    override fun play() {
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
    }

    override fun pause() {
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
    }

    override fun flush() {
        track.flush()
        lastHead = 0
        wraps = 0
    }

    override fun close() = track.release()
}
