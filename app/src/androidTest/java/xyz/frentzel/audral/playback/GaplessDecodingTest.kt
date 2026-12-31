package xyz.frentzel.audral.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.frentzel.audral.playback.TestAudio.CUT
import xyz.frentzel.audral.playback.TestAudio.TOTAL
import xyz.frentzel.audral.playback.platform.PlatformDecoders
import xyz.frentzel.audral.playback.platform.PlatformOutputs
import xyz.frentzel.audral.playback.port.AudioOutput
import xyz.frentzel.audral.playback.port.PcmEncoding

/** Android's decoders give every sample of a file and no other, so albums play without gaps. */
@RunWith(AndroidJUnit4::class)
class GaplessDecodingTest {
    private fun decode(name: String): DoubleArray = PlatformDecoders.open(TestAudio.source(name)).use {
        val pcm = TestAudio.readAll(it)
        TestAudio.left(pcm, it.format.encoding)
    }

    /** [samples] are the tone from frame [first] on, each within [tolerance]. */
    private fun assertTone(samples: DoubleArray, first: Int, tolerance: Double) = samples.forEachIndexed { i, sample ->
        val expected = TestAudio.tone(first + i)
        assertTrue("frame $i is $sample, not $expected", abs(sample - expected) <= tolerance)
    }

    @Test
    fun flac16() {
        val a = decode("a16.flac")
        val b = decode("b16.flac")
        assertEquals(CUT, a.size)
        assertEquals(TOTAL - CUT, b.size)
        assertTone(a, 0, 1.01 / 32_768)
        assertTone(b, CUT, 1.01 / 32_768)
    }

    /** Cut to 16 bits it would be off by up to 128 steps of 24. */
    @Test
    fun flac24() = deep("a24.flac")

    /** Frames of 98 kB, three times what the codec has room for unless asked. */
    @Test
    fun flac24InBigFrames() = deep("a24-big.flac")

    private fun deep(name: String) = PlatformDecoders.open(TestAudio.source(name)).use { decoder ->
        assertEquals(24, decoder.info.bits)
        assertTrue(decoder.format.encoding != PcmEncoding.PCM_16)
        val samples = TestAudio.left(TestAudio.readAll(decoder), decoder.format.encoding)
        assertEquals(CUT, samples.size)
        assertTone(samples, 0, 2.0 / 8_388_608)
        for (us in listOf(1_000_000L, 0L, 2_000_000L)) {
            decoder.seekTo(us)
            val from = (us * TestAudio.RATE / 1_000_000).toInt()
            val rest = TestAudio.left(TestAudio.readAll(decoder), decoder.format.encoding)
            assertEquals(CUT - from, rest.size)
            assertTone(rest, from, 2.0 / 8_388_608)
        }
    }

    /**
     * The encoder's delay and padding are cut once, not twice and not never. One frame off is an error of up to
     * 0.03 in this tone; MP3's own error is largest at the file's ends, so only the middle is compared.
     */
    @Test
    fun mp3() {
        val a = decode("a16.mp3")
        val b = decode("b16.mp3")
        assertEquals(CUT, a.size)
        assertEquals(TOTAL - CUT, b.size)
        assertTone(a.copyOfRange(5_000, 90_000), 5_000, 0.015)
        assertTone(b.copyOfRange(5_000, 90_000), CUT + 5_000, 0.015)
    }

    @Test
    fun seeking() = PlatformDecoders.open(TestAudio.source("a16.flac")).use { decoder ->
        decoder.read()
        for (us in listOf(1_000_000L, 0L, 2_000_000L)) {
            decoder.seekTo(us)
            val samples = TestAudio.left(TestAudio.readAll(decoder), decoder.format.encoding)
            val from = (us * TestAudio.RATE / 1_000_000).toInt()
            // Times are whole microseconds, so a frame of rounding is allowed.
            assertTrue("${samples.size} frames from $from", abs(samples.size - (CUT - from)) <= 1)
            assertTone(samples, CUT - samples.size, 1.01 / 32_768)
        }
    }

    @Test
    fun notAudio() {
        val text = object : xyz.frentzel.audral.source.ByteSource {
            override val size = 1_000L
            override val isComplete = true
            override fun close() {}
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= size) return -1
                val count = minOf(length, (size - position).toInt())
                buffer.fill('x'.code.toByte(), offset, offset + count)
                return count
            }
        }
        assertThrows(IOException::class.java) { PlatformDecoders.open(text) }
    }

    /** The whole engine on a real AudioTrack: two files, one output, not a sample between them. */
    @Test
    fun joined() {
        val written = ByteArrayOutputStream()
        val opened = AtomicInteger()
        val engine = PlaybackEngine({ TestAudio.source(it.location.name) }, PlatformDecoders, { format ->
            opened.incrementAndGet()
            val real = PlatformOutputs.open(format)
            object : AudioOutput by real {
                override fun write(samples: ByteArray, offset: Int) = real.write(samples, offset).also { written.write(samples, offset, it) }
            }
        })
        try {
            engine.play(TestAudio.queue("a16.flac", "b16.flac"))
            TestAudio.waitFor("the second track") { engine.state.value.queue.index == 1 }
            TestAudio.waitFor("the end") { !engine.state.value.playing }
        } finally {
            engine.release()
        }
        assertEquals(null, engine.state.value.error)
        assertEquals(1, opened.get())
        // Behind it comes only silence. The emulator's decoder gives 16-bit samples for a 16-bit file.
        assertTone(TestAudio.left(written.toByteArray(), PcmEncoding.PCM_16).copyOf(TOTAL), 0, 1.01 / 32_768)
    }
}
