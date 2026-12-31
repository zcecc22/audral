package xyz.frentzel.audral.playback.platform

import java.io.IOException
import xyz.frentzel.audral.source.ByteSource

/**
 * Splits a FLAC file into its frames, for the codec to decode. Frames don't say how long they are: one
 * ends where its checksum comes out right and the next one's header (or the file's end) follows.
 */
internal class FlacFrames(private val source: ByteSource) {
    /** One frame: [samples] per channel, the first of them [firstSample] of the file. */
    class Frame(val bytes: ByteArray, val firstSample: Long, val samples: Int)

    private class Header(val length: Int, val firstSample: Long, val samples: Int)
    private class Point(val sample: Long, val offset: Long)

    /** The start of the file as the codec wants it: the magic and STREAMINFO alone. */
    val config: ByteArray
    val sampleRate: Int
    val channels: Int
    val bits: Int

    /** Per channel; 0 if the file doesn't say. */
    val totalSamples: Long

    /** No frame is longer: a longer one would have been stored uncompressed. */
    val maxFrameBytes: Int
    private val blockSize: Int
    private val firstFrame: Long
    private val seekPoints: List<Point>

    /** Where the next frame starts. */
    private var at: Long
    private var held: Frame? = null

    // Part of the file, from [windowStart].
    private var window = ByteArray(0)
    private var windowStart = 0L
    private var windowSize = 0

    init {
        val start = startOf(source)
        var offset = start + 4
        var streamInfo: ByteArray? = null
        val points = ArrayList<Point>()
        while (true) {
            val head = bytes(offset, 4)
            val length = head.number(1, 3).toInt()
            when (head[0].toInt() and 127) {
                0 -> streamInfo = bytes(offset + 4, 34)
                3 -> {
                    val table = bytes(offset + 4, length)
                    // A placeholder's sample number is all ones, -1 here.
                    for (i in 0 until length / 18) points += Point(table.number(i * 18, 8), table.number(i * 18 + 8, 8))
                }
            }
            offset += 4 + length
            if (head[0] < 0) break // The top bit: the last block.
        }
        val info = streamInfo ?: throw IOException("This FLAC file is damaged")
        val packed = info.number(10, 8)
        blockSize = info.number(2, 2).toInt()
        sampleRate = (packed ushr 44).toInt()
        channels = (packed ushr 41 and 7).toInt() + 1
        bits = (packed ushr 36 and 31).toInt() + 1
        totalSamples = packed and 0xfffffffffL
        if (blockSize < 16 || sampleRate == 0) throw IOException("This FLAC file is damaged")
        // 16 bytes of header at most, a subframe header per channel, a bit more per sample for a side channel.
        maxFrameBytes = 32 + channels * 8 + ((blockSize.toLong() * channels * (bits + 1)) / 8).toInt()
        config = "fLaC".toByteArray() + byteArrayOf(-128, 0, 0, 34) + info
        firstFrame = offset
        at = offset
        seekPoints = points.filter { it.sample >= 0 && it.offset >= 0 }.map { Point(it.sample, firstFrame + it.offset) }
    }

    /** The next frame, or null at the end. A damaged one is left out. */
    fun next(): Frame? {
        held?.let { frame ->
            held = null
            return frame
        }
        while (true) {
            val start = findHeader(at, Long.MAX_VALUE) ?: return null
            val header = headerAt(start)!!
            val end = endOf(start, header)
            if (end != null) {
                at = end
                return Frame(bytes(start, (end - start).toInt()), header.firstSample, header.samples)
            }
            at = start + 1
        }
    }

    /** Where the frame at [start] ends; null if it is damaged. */
    private fun endOf(start: Long, header: Header): Long? {
        var crc = 0
        var position = start
        val limit = start + maxFrameBytes
        while (position <= limit) {
            // A checksum over its own bytes too comes out as 0.
            if (crc == 0 && position > start + header.length && (isEnd(position) || headerAt(position) != null)) return position
            val byte = byteAt(position) ?: return null
            crc = (crc shl 8 and 0xffff) xor CRC16[(crc shr 8) xor byte]
            position++
        }
        return null
    }

    /** The end of the file, or an old MP3-style tag some programs put there. */
    private fun isEnd(position: Long): Boolean = byteAt(position) == null ||
        (position == source.size - 128 && byteAt(position) == 'T'.code && byteAt(position + 1) == 'A'.code && byteAt(position + 2) == 'G'.code)

    /** Goes to the frame that holds [sample], or to the end if there is none. Few reads: each can be a request to a server. */
    fun seekTo(sample: Long) {
        held = null
        var low = Point(0, firstFrame)
        var high = Point(if (totalSamples > 0) totalSamples else Long.MAX_VALUE, source.size)
        for (point in seekPoints) {
            if (point.offset !in firstFrame until source.size) continue
            if (point.sample in low.sample..sample) low = point
            if (point.sample > sample && point.sample < high.sample) high = point
        }
        var guesses = 0
        while (high.offset - low.offset > NEAR && guesses < MAX_GUESSES) {
            val span = high.offset - low.offset
            // By proportion, which lands close; every other time in the middle, which always gets there.
            val into = if (high.sample == Long.MAX_VALUE || guesses % 2 == 1) span / 2
            else ((sample - low.sample).toDouble() / (high.sample - low.sample) * span).toLong() - NEAR / 2
            val guess = low.offset + into.coerceIn(1, span - 1)
            val found = findHeader(guess, high.offset)
            val at = found?.let { headerAt(it)!!.firstSample }
            when {
                at == null || at > sample -> high = Point(at?.coerceAtMost(high.sample) ?: high.sample, guess)
                else -> low = Point(at, found)
            }
            guesses++
        }
        at = low.offset
        while (true) {
            val frame = next() ?: return
            if (frame.firstSample + frame.samples > sample) {
                held = frame
                return
            }
        }
    }

    private fun findHeader(from: Long, before: Long): Long? {
        var position = from
        while (position < before) {
            val byte = byteAt(position) ?: return null
            if (byte == 0xff && headerAt(position) != null) return position
            position++
        }
        return null
    }

    /** The frame header at [start], if there is one: its fixed bits, what it shares with the file, and its own checksum. */
    private fun headerAt(start: Long): Header? {
        fun byte(i: Int) = byteAt(start + i) ?: -1
        if (byte(0) != 0xff) return null
        val second = byte(1)
        if (second and 0xfe != 0xf8) return null
        val sizeCode = byte(2) shr 4
        val rateCode = byte(2) and 15
        val assignment = byte(3) shr 4
        if (byte(3) < 0 || byte(3) and 1 != 0 || sizeCode == 0 || rateCode == 15) return null
        if ((if (assignment < 8) assignment + 1 else if (assignment <= 10) 2 else 0) != channels) return null

        // A number as UTF-8 writes characters, but up to 7 bytes long.
        val lead = byte(4)
        if (lead < 0) return null
        val length = Integer.numberOfLeadingZeros(lead.inv() and 0xff) - 24
        if (length == 1 || length > 7) return null
        var number = if (length == 0) lead.toLong() else (lead and (0x7f shr length)).toLong()
        for (i in 1 until length) {
            val more = byte(4 + i)
            if (more and 0xc0 != 0x80) return null
            number = number shl 6 or (more and 0x3f).toLong()
        }
        var next = 4 + maxOf(length, 1)
        val samples = when (sizeCode) {
            1 -> 192
            in 2..5 -> 576 shl (sizeCode - 2)
            6 -> byte(next++) + 1
            7 -> (byte(next++) shl 8 or byte(next++)) + 1
            else -> 256 shl (sizeCode - 8)
        }
        next += when (rateCode) {
            12 -> 1
            13, 14 -> 2
            else -> 0
        }
        var crc = 0
        for (i in 0 until next) crc = CRC8[crc xor (byte(i) and 0xff)]
        if (byte(next) != crc || samples > blockSize) return null
        // The second byte's last bit: whether frames are counted, all being the same size, or samples.
        return Header(next + 1, if (second and 1 == 0) number * blockSize else number, samples)
    }

    private fun byteAt(position: Long): Int? {
        val index = position - windowStart
        if (index in 0 until windowSize) return window[index.toInt()].toInt() and 0xff
        // Keeps what is before: the frame being measured is copied from it.
        val keep = if (index in windowSize..windowSize + KEEP_SLACK) minOf(windowSize, maxFrameBytes + CHUNK) else 0
        if (keep == 0) windowStart = position else windowStart += windowSize - keep
        if (window.size < keep + CHUNK) window = window.copyOfRange(windowSize - keep, windowSize).copyOf(keep + CHUNK)
        else window.copyInto(window, 0, windowSize - keep, windowSize)
        windowSize = keep
        val count = source.readAt(windowStart + keep, window, keep, CHUNK)
        if (count <= 0) return null
        windowSize += count
        return byteAt(position)
    }

    private fun bytes(start: Long, count: Int) = ByteArray(count) { (byteAt(start + it) ?: throw IOException("This FLAC file is cut short")).toByte() }

    companion object {
        private const val CHUNK = 32 * 1024
        private const val KEEP_SLACK = 16
        private const val NEAR = 128L * 1024
        private const val MAX_GUESSES = 24

        private fun table(bits: Int, polynomial: Int) = IntArray(256) { value ->
            var crc = value shl (bits - 8)
            repeat(8) { crc = if (crc shr (bits - 1) and 1 == 1) crc shl 1 xor polynomial else crc shl 1 }
            crc and ((1 shl bits) - 1)
        }

        internal val CRC8 = table(8, 0x07)
        internal val CRC16 = table(16, 0x8005)

        private fun ByteArray.number(from: Int, count: Int): Long {
            var value = 0L
            for (i in from until from + count) value = value shl 8 or (this[i].toLong() and 0xff)
            return value
        }

        /** Where the file's own start is: some taggers put an ID3 tag in front. */
        fun startOf(source: ByteSource): Long {
            val head = ByteArray(10)
            if (!fill(source, 0, head) || head.decodeToString(0, 3) != "ID3") return 0
            // Its size is in 7-bit bytes.
            return 10L + ((head[6].toInt() and 127) shl 21 or ((head[7].toInt() and 127) shl 14) or ((head[8].toInt() and 127) shl 7) or (head[9].toInt() and 127))
        }

        /** How many bits a FLAC file's samples have, which Android won't say; null if it isn't one. */
        fun bitsOf(source: ByteSource): Int? {
            val info = ByteArray(26)
            if (!fill(source, startOf(source), info) || info.decodeToString(0, 4) != "fLaC") return null
            // STREAMINFO: after the magic, the block header and 10 bytes of sizes come 20 bits of sample
            // rate, 3 of channels and 5 of bits per sample, each of the last two less one.
            return (info.number(18, 4) shr 4 and 31).toInt() + 1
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
