package xyz.frentzel.audral.playback.platform

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.frentzel.audral.source.ByteSource
import xyz.frentzel.audral.testing.testBytes

/** On files written here: stereo, 24 bits, stored uncompressed, so random samples hold false starts of frames. */
class FlacFramesTest {
    private val block = 4096

    private class Bytes(val bytes: ByteArray) : ByteSource {
        var reads = 0
        override val size get() = bytes.size.toLong()
        override val isComplete = true
        override fun close() {}
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            reads++
            if (position >= bytes.size) return -1
            // Short reads, as a stream gives.
            val count = minOf(length, bytes.size - position.toInt(), 10_007)
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }
    }

    private fun number(value: Long, count: Int) = ByteArray(count) { (value ushr 8 * (count - 1 - it)).toByte() }

    private fun utf8(n: Int) = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x800 -> byteArrayOf((0xc0 or (n shr 6)).toByte(), (0x80 or (n and 63)).toByte())
        else -> byteArrayOf((0xe0 or (n shr 12)).toByte(), (0x80 or (n shr 6 and 63)).toByte(), (0x80 or (n and 63)).toByte())
    }

    private fun frame(index: Int, samples: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(-1, 0xf8.toByte(), 0x70, 0x10) + utf8(index) + number(samples - 1L, 2))
        out.write(out.toByteArray().fold(0) { crc, b -> FlacFrames.CRC8[crc xor (b.toInt() and 0xff)] })
        repeat(2) { channel ->
            out.write(2)
            out.write(testBytes(samples * 3, index * 2 + channel))
        }
        val crc = out.toByteArray().fold(0) { crc, b -> (crc shl 8 and 0xffff) xor FlacFrames.CRC16[(crc shr 8) xor (b.toInt() and 0xff)] }
        out.write(number(crc.toLong(), 2))
        return out.toByteArray()
    }

    private val frames = List(300) { frame(it, if (it == 299) 1_000 else block) }
    private val total = 299L * block + 1_000

    private fun file(frames: List<ByteArray> = this.frames, before: ByteArray = ByteArray(0), after: ByteArray = ByteArray(0), samples: Long = total, blocks: ByteArray = ByteArray(0)): Bytes {
        val info = number(block.toLong(), 2) + number(block.toLong(), 2) + ByteArray(6) +
            number((96_000L shl 44) or (1L shl 41) or (23L shl 36) or samples, 8) + ByteArray(16)
        // An empty padding block last.
        val head = "fLaC".toByteArray() + byteArrayOf(0, 0, 0, 34) + info + blocks + byteArrayOf(0x81.toByte(), 0, 0, 0)
        return Bytes(before + head + frames.fold(ByteArrayOutputStream()) { out, f -> out.apply { write(f) } }.toByteArray() + after)
    }

    @Test
    fun `checksums are FLAC's`() {
        fun check(table: IntArray, bits: Int) = "123456789".fold(0) { crc, c -> ((crc shl 8) and ((1 shl bits) - 1)) xor table[(crc shr (bits - 8)) xor c.code] }
        assertEquals(0xf4, check(FlacFrames.CRC8, 8))
        assertEquals(0xfee8, check(FlacFrames.CRC16, 16))
    }

    @Test
    fun `gives every frame, whole`() {
        val source = file()
        assertEquals(24, FlacFrames.bitsOf(source))
        val reader = FlacFrames(source)
        assertEquals(listOf<Number>(96_000, 2, 24, total), listOf<Number>(reader.sampleRate, reader.channels, reader.bits, reader.totalSamples))
        frames.forEachIndexed { i, expected ->
            val frame = reader.next()!!
            assertArrayEquals("frame $i", expected, frame.bytes)
            assertEquals(i * block.toLong(), frame.firstSample)
            assertTrue(expected.size <= reader.maxFrameBytes)
        }
        assertNull(reader.next())
    }

    @Test
    fun `tags in front and behind aren't music`() {
        val id3 = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 1, 5) + ByteArray(133)
        val source = file(before = id3, after = "TAG".toByteArray() + ByteArray(125))
        assertEquals(24, FlacFrames.bitsOf(source))
        assertEquals(300, generateSequence(FlacFrames(source)::next).count())
        assertNull(FlacFrames.bitsOf(Bytes(testBytes(100))))
    }

    @Test
    fun `seeks to the frame that holds a sample, in few reads`() {
        val table = byteArrayOf(3, 0, 0, 36) + number(100L * block, 8) + number(100L * frames[0].size, 8) + number(block.toLong(), 2) + ByteArray(18) { -1 }
        // With the length, without it, and with a table of places to seek to.
        for (source in listOf(file(), file(samples = 0), file(blocks = table))) {
            val reader = FlacFrames(source)
            for (sample in listOf(0L, 1, 4095, 4096, 500_000, total - 1, 12_345, total - 1_001)) {
                source.reads = 0
                reader.seekTo(sample)
                val frame = reader.next()!!
                assertEquals(sample / block * block, frame.firstSample)
                assertArrayEquals(frames[(sample / block).toInt()], frame.bytes)
                assertTrue("${source.reads} reads", source.reads < 80)
                assertEquals(sample / block < 299, reader.next() != null)
            }
            reader.seekTo(total)
            assertNull(reader.next())
        }
    }

    @Test
    fun `a damaged frame is left out, and a cut one at the end`() {
        val broken = frames.toMutableList()
        broken[5] = broken[5].copyOf().also { it[1_000] = (it[1_000] + 1).toByte() }
        broken[299] = broken[299].copyOf(500)
        val found = generateSequence(FlacFrames(file(broken))::next).map { (it.firstSample / block).toInt() }.toList()
        assertEquals((0..298) - 5, found)
    }
}
