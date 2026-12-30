package xyz.frentzel.audral.playback

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import xyz.frentzel.audral.playback.port.PcmEncoding
import xyz.frentzel.audral.playback.port.TrackDecoder
import xyz.frentzel.audral.source.ByteSource
import xyz.frentzel.audral.source.Location

/** The files of tools/make-test-audio.sh: one tone cut in two after [CUT] of [TOTAL] frames. */
object TestAudio {
    const val RATE = 44_100
    const val CUT = 100_001
    const val TOTAL = 200_003

    fun bytes(name: String): ByteArray = InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }

    fun source(name: String): ByteSource = object : ByteSource {
        private val bytes = bytes(name)
        override val size = bytes.size.toLong()
        override val isComplete = true
        override fun close() {}
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }
    }

    fun queue(vararg names: String) = PlayQueue(names.mapIndexed { i, name -> QueueItem(i + 1L, Location(1, name), null, null) }, 0)

    /** The tone at frame [n], between -1 and 1. */
    fun tone(n: Int): Double = 0.5 * sin(2 * PI * 441 * n / RATE)

    /** The left channel, between -1 and 1. */
    fun left(pcm: ByteArray, encoding: PcmEncoding): DoubleArray {
        val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val frame = 2 * encoding.bytes
        return DoubleArray(pcm.size / frame) { n ->
            val at = n * frame
            when (encoding) {
                PcmEncoding.PCM_16 -> buffer.getShort(at) / 32_768.0
                PcmEncoding.PCM_24 -> ((buffer.get(at + 2).toInt() shl 16) or (buffer.getShort(at).toInt() and 0xffff)) / 8_388_608.0
                PcmEncoding.PCM_32 -> buffer.getInt(at) / 2_147_483_648.0
                PcmEncoding.FLOAT -> buffer.getFloat(at).toDouble()
            }
        }
    }

    fun readAll(decoder: TrackDecoder): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) out.write(decoder.read() ?: return out.toByteArray())
    }

    fun waitFor(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "timed out waiting for $what" }
            Thread.sleep(20)
        }
    }
}
