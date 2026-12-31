package xyz.frentzel.audral.playback

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.frentzel.audral.playback.port.AudioOutput
import xyz.frentzel.audral.playback.port.PcmEncoding
import xyz.frentzel.audral.playback.port.PcmFormat
import xyz.frentzel.audral.playback.port.TrackDecoder
import xyz.frentzel.audral.playback.port.TrackInfo
import xyz.frentzel.audral.playback.port.UnsupportedFormat
import xyz.frentzel.audral.source.ByteSource
import xyz.frentzel.audral.source.Location
import xyz.frentzel.audral.testing.testBytes
import xyz.frentzel.audral.testing.waitFor

/**
 * The engine with a decoder that passes samples through and an output that plays only when told, so
 * every sample heard can be compared with what the tracks hold.
 */
class PlaybackEngineTest {
    private val cd = PcmFormat(44_100, 2, PcmEncoding.PCM_16)
    private val dvd = PcmFormat(48_000, 2, PcmEncoding.PCM_16)

    private class Track(val format: PcmFormat, val pcm: ByteArray) {
        /** Reads stop here until it opens. */
        @Volatile var gate = CountDownLatch(0)
        @Volatile var gateAt = 0
        @Volatile var broken = false
    }

    private val tracks = ConcurrentHashMap<Long, Track>()
    private val opened = CopyOnWriteArrayList<Long>()
    private val closed = CopyOnWriteArrayList<Long>()

    private inner class Source(val id: Long) : ByteSource {
        private val shut = AtomicBoolean()
        override val size get() = tracks[id]!!.pcm.size.toLong()
        override val isComplete = true
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            val track = tracks[id]!!
            while (position >= track.gateAt && track.gate.count > 0) {
                if (shut.get()) throw IOException("closed")
                Thread.sleep(1)
            }
            if (position >= track.pcm.size) return -1
            val count = minOf(length, track.pcm.size - position.toInt())
            track.pcm.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }

        override fun close() {
            // The engine and the decoding thread may both close it, at once.
            if (shut.compareAndSet(false, true)) closed += id
        }
    }

    private inner class Decoder(private val source: Source) : TrackDecoder {
        private val track = tracks[source.id]!!
        private var at = 0L
        override val format = track.format
        override val info = TrackInfo("TEST", format.sampleRate, 2, 16, null, track.pcm.size / 4 * 1_000_000L / format.sampleRate)
        override fun read(): ByteArray? {
            if (track.broken) throw IOException("broken")
            val buffer = ByteArray(4_000)
            val count = source.readAt(at, buffer, 0, buffer.size)
            if (count < 0) return null
            at += count
            return buffer.copyOf(count)
        }

        override fun seekTo(positionUs: Long) {
            at = positionUs * format.sampleRate / 1_000_000 * 4
        }

        override fun close() = source.close()
    }

    private inner class Output(override val format: PcmFormat) : AudioOutput {
        private val buffer = ArrayDeque<Byte>()
        @Volatile var isPlaying = false
        @Volatile var isClosed = false
        @Volatile override var playedFrames = 0L

        @Synchronized
        override fun write(samples: ByteArray, offset: Int): Int {
            if (failOutput.getAndDecrement() > 0) throw IOException("dead")
            val count = minOf(BUFFER - buffer.size, samples.size - offset)
            for (i in offset until offset + count) buffer += samples[i]
            return count
        }

        override fun play() {
            isPlaying = true
        }

        override fun pause() {
            isPlaying = false
        }

        @Synchronized
        override fun flush() {
            check(!isPlaying)
            buffer.clear()
            playedFrames = 0
        }

        override fun close() {
            isClosed = true
        }

        @Synchronized
        fun hear(frames: Int): Int {
            if (!isPlaying || isClosed) return 0
            val count = minOf(frames, buffer.size / 4)
            repeat(count * 4) { heard.write(buffer.removeFirst().toInt()) }
            playedFrames += count
            return count
        }
    }

    private val failOutput = AtomicInteger(0)
    private val heard = ByteArrayOutputStream()
    private val outputs = CopyOnWriteArrayList<Output>()
    private val engine = PlaybackEngine(
        open = { item -> Source(item.id).also { opened += item.id } },
        decoders = { Decoder(it as Source) },
        outputs = { format ->
            if (format.channels == 3) throw UnsupportedFormat("3 channels")
            Output(format).also { outputs += it }
        },
    )

    @After fun release() = engine.release()

    private fun track(id: Long, frames: Int, format: PcmFormat = cd) = Track(format, testBytes(frames * 4, id.toInt())).also { tracks[id] = it }
    private fun queue(vararg ids: Long) = PlayQueue(ids.map { QueueItem(it, Location(1, "$it.flac"), 1, 1) }, 0)
    private val current get() = engine.state.value.queue.current?.id

    /** Plays until [frames] more have been heard. */
    private fun hear(frames: Int) {
        var left = frames
        waitFor("$frames frames, $left left") {
            left -= outputs.lastOrNull()?.hear(minOf(left, 500)) ?: 0
            left == 0
        }
    }

    /** Plays until the engine stops by itself. */
    private fun hearAll() {
        waitFor("the start") { engine.state.value.playing }
        waitFor("the end") {
            outputs.lastOrNull()?.hear(1_000)
            !engine.state.value.playing
        }
    }

    private fun assertHeard(expected: ByteArray) = assertArrayEquals(expected, heard.toByteArray().copyOf(expected.size))

    @Test
    fun `joined tracks play without a sample lost or added`() {
        val pcm = listOf(track(1, 30_001), track(2, 7), track(3, 20_003)).map { it.pcm }.reduce(ByteArray::plus)
        engine.play(queue(1, 2, 3))
        hearAll()
        assertHeard(pcm)
        // Only the silence that pushes the end through comes after.
        assertTrue(heard.toByteArray().drop(pcm.size).all { it == 0.toByte() })
        assertEquals(1, outputs.size)
        assertEquals(3L, current)
        waitFor("everything to be closed") { closed.size >= 3 }
        Thread.sleep(50)
        assertEquals("opened $opened", listOf(1L, 2L, 3L), closed.sorted())
    }

    @Test
    fun `the queue moves on when the next track is heard, not when it is written`() {
        track(1, 1_000)
        track(2, 50_000)
        engine.play(queue(1, 2))
        hear(990)
        Thread.sleep(50)
        assertEquals(1L, current)
        hear(100)
        waitFor("the second track") { current == 2L }
        assertTrue(engine.state.value.positionUs < 10_000)
    }

    @Test
    fun `another format plays the first track out, then opens a new output`() {
        val pcm = track(1, 10_000).pcm + track(2, 10_000, dvd).pcm
        engine.play(queue(1, 2))
        hearAll()
        assertEquals(listOf(cd, dvd), outputs.map { it.format })
        assertTrue(outputs[0].isClosed)
        val silence = heard.toByteArray()
        // The first track whole, then maybe some silence, then the second whole.
        assertArrayEquals(pcm.copyOf(40_000), silence.copyOf(40_000))
        val second = (40_000..silence.size - 40_000 step 4).first { at -> silence[at] != 0.toByte() || silence[at + 1] != 0.toByte() }
        assertArrayEquals(tracks[2]!!.pcm, silence.copyOfRange(second, second + 40_000))
    }

    @Test
    fun `seeking plays exactly from there`() {
        val pcm = track(1, 200_000).pcm
        engine.play(queue(1))
        hear(5_000)
        engine.seekTo(2_000_000)
        waitFor("the seek") { engine.state.value.positionUs >= 2_000_000 }
        heard.reset()
        hear(10_000)
        assertHeard(pcm.copyOfRange(88_200 * 4, 98_200 * 4))
        assertEquals(1, opened.size)
    }

    @Test
    fun `seeking back while the next track is already being written`() {
        val pcm = track(1, 20_000).pcm
        track(2, 100_000)
        engine.play(queue(1, 2))
        hear(19_000)
        waitFor("the next track") { 2L in opened }
        engine.seekTo(0)
        waitFor("the seek") { engine.state.value.positionUs == 0L }
        heard.reset()
        hear(20_100)
        assertHeard(pcm + tracks[2]!!.pcm.copyOf(400))
    }

    @Test
    fun `pausing keeps the place`() {
        val pcm = track(1, 100_000).pcm
        engine.play(queue(1))
        hear(3_000)
        engine.setPlaying(false)
        waitFor("the pause") { !engine.state.value.playing }
        val at = engine.state.value.positionUs
        Thread.sleep(50)
        assertEquals(at, engine.state.value.positionUs)
        engine.setPlaying(true)
        hear(3_000)
        assertHeard(pcm.copyOf(24_000))
    }

    @Test
    fun `next, previous, and skipping to a track`() {
        for (id in 1L..3) track(id, 400_000)
        engine.play(queue(1, 2, 3))
        engine.next()
        waitFor("the second") { current == 2L }
        hear(1_000)
        engine.previous()
        waitFor("the first") { current == 1L }
        hear(4 * 44_100)
        engine.previous()
        waitFor("the start of the first") { engine.state.value.positionUs == 0L }
        assertEquals(1L, current)
        engine.skipTo(3)
        waitFor("the third") { current == 3L && engine.state.value.info != null }
        engine.next()
        hear(1_000)
        assertEquals("there is nothing after the last", 3L, current)
    }

    @Test
    fun `a track that waits for the network can be paused and skipped at once`() {
        track(1, 100_000).apply { gate = CountDownLatch(1); gateAt = 0 }
        track(2, 100_000)
        engine.play(queue(1, 2))
        waitFor("buffering") { engine.state.value.buffering }
        engine.setPlaying(false)
        waitFor("the pause") { !engine.state.value.playing }
        engine.setPlaying(true)
        engine.next()
        waitFor("the second") { current == 2L && !engine.state.value.buffering }
        waitFor("the first to be let go") { 1L in closed }
        hear(100)
        assertHeard(tracks[2]!!.pcm.copyOf(400))
    }

    @Test
    fun `running dry in the middle waits, and nothing is lost`() {
        val slow = track(1, 100_000).apply { gate = CountDownLatch(1); gateAt = 80_000 }
        engine.play(queue(1))
        hear(20_000)
        waitFor("buffering") { engine.state.value.buffering }
        assertTrue(engine.state.value.playing)
        slow.gate.countDown()
        hear(20_000)
        assertHeard(slow.pcm.copyOf(160_000))
        assertFalse(engine.state.value.buffering)
    }

    @Test
    fun `a broken track is skipped and named, after the one before it is heard`() {
        val first = track(1, 5_000).pcm
        track(2, 5_000).broken = true
        val third = track(3, 5_000).pcm
        engine.play(queue(1, 2, 3))
        waitFor("the error") {
            outputs.lastOrNull()?.hear(100)
            engine.state.value.error != null
        }
        assertEquals(2L, engine.state.value.error?.item?.id)
        hearAll()
        assertHeard(first)
        val all = heard.toByteArray()
        assertTrue((0..all.size - third.size step 4).any { at -> all[at] == third[0] && all.copyOfRange(at, at + third.size).contentEquals(third) })
    }

    @Test
    fun `gives up when nothing plays, and play tries again`() {
        for (id in 1L..9) track(id, 100).broken = true
        engine.play(PlayQueue(queue(1, 2, 3, 4, 5, 6, 7, 8, 9).items, 0))
        waitFor("the end") { !engine.state.value.playing && engine.state.value.error?.item?.id == 1L }
        tracks.values.forEach { it.broken = false }
        engine.setPlaying(true)
        waitFor("sound") { !engine.state.value.buffering && engine.state.value.playing }
        assertNull(engine.state.value.error)
        assertEquals(1L, current)
    }

    @Test
    fun `an output that dies is replaced, and playback goes on where it was`() {
        track(1, 400_000)
        engine.play(queue(1))
        hear(44_100)
        val before = engine.state.value.positionUs
        failOutput.set(1)
        waitFor("a new output") {
            outputs.last().hear(100)
            outputs.size == 2
        }
        waitFor("sound") { !engine.state.value.buffering }
        assertTrue(engine.state.value.playing)
        assertTrue(engine.state.value.positionUs >= before)
        assertTrue(outputs[0].isClosed)
    }

    @Test
    fun `editing the queue doesn't disturb what plays`() {
        val first = track(1, 60_000).pcm
        track(2, 1_000)
        val third = track(3, 1_000).pcm
        engine.play(queue(1, 2, 3))
        hear(1_000)
        engine.edit { it.minus(2) }
        waitFor("the edit") { engine.state.value.queue.items.size == 2 }
        hearAll()
        assertHeard(first + third)
    }

    @Test
    fun `adding to an empty queue plays, and to another only queues`() {
        for (id in 1L..4L) track(id, 20_000)
        fun item(id: Long) = queue(id).items
        engine.add(item(1), next = true)
        waitFor("the first") { engine.state.value.playing && current == 1L }
        engine.setPlaying(false)
        engine.add(item(2), next = false)
        engine.add(item(3), next = true)
        engine.add(item(4), next = true)
        waitFor("the queue") { engine.state.value.queue.items.map { it.id } == listOf(1L, 4L, 3L, 2L) }
        assertEquals(1L, current)
        assertEquals(false, engine.state.value.playing)
    }

    @Test
    fun `a track added while the last one ends still plays`() {
        val first = track(1, 1_000).pcm
        track(2, 1_000)
        engine.play(queue(1))
        hear(900)
        Thread.sleep(50)
        engine.edit { it.plus(queue(2).items, next = false) }
        waitFor("the edit") { engine.state.value.queue.items.size == 2 }
        hearAll()
        assertEquals(2L, current)
        assertHeard(first)
    }

    @Test
    fun `after the end, play goes on with a track added since, else starts the last one over`() {
        track(1, 1_000)
        val second = track(2, 30_000).pcm
        engine.play(queue(1))
        hearAll()
        engine.setPlaying(true)
        hearAll()
        assertEquals(1L, current)
        engine.add(queue(2).items, next = true)
        waitFor("the edit") { engine.state.value.queue.items.size == 2 }
        assertEquals(1L, current)
        heard.reset()
        engine.setPlaying(true)
        hear(1_000)
        assertEquals(2L, current)
        assertHeard(second.copyOf(4_000))
    }

    @Test
    fun `removing the current track goes on with the next, and clearing stops`() {
        track(1, 100_000)
        track(2, 100_000)
        engine.play(queue(1, 2))
        hear(1_000)
        engine.edit { it.minus(1) }
        waitFor("the second") { current == 2L && !engine.state.value.buffering }
        engine.edit { PlayQueue() }
        waitFor("the end") { !engine.state.value.playing && current == null }
    }

    @Test
    fun `repeating one track joins its end to its start`() {
        val pcm = track(1, 10_000).pcm
        engine.play(queue(1).withOrder(PlayOrder.REPEAT))
        hear(25_000)
        assertHeard(pcm + pcm + pcm.copyOf(20_000))
    }

    @Test
    fun `a restored queue shows its place and starts there`() {
        val pcm = track(1, 200_000).pcm
        engine.play(queue(1), positionUs = 1_000_000, playing = false)
        waitFor("the queue") { engine.state.value.positionUs == 1_000_000L }
        engine.setPlaying(true)
        hear(1_000)
        assertHeard(pcm.copyOfRange(44_100 * 4, 45_100 * 4))
    }

    @Test
    fun `a restored queue opens nothing until it is played`() {
        track(1, 200_000)
        engine.play(queue(1), positionUs = 1_000_000, playing = false)
        waitFor("the queue") { engine.state.value.positionUs == 1_000_000L }
        Thread.sleep(100)
        assertEquals("on a server, that would be the whole track", emptyList<Long>(), opened.toList())
    }

    @Test
    fun `when nothing plays any more, stays where the music stopped`() {
        // As when the network goes in the middle of the first track.
        val first = track(1, 100_000).apply { gate = CountDownLatch(1); gateAt = 200_000 }
        for (id in 2L..9) track(id, 100).broken = true
        engine.play(queue(1, 2, 3, 4, 5, 6, 7, 8, 9))
        hear(50_000)
        waitFor("buffering") { engine.state.value.buffering }
        first.broken = true
        first.gate.countDown()
        waitFor("the end") {
            outputs.last().hear(100)
            !engine.state.value.playing
        }
        assertEquals(1L, current)
        assertTrue("${engine.state.value.positionUs}", engine.state.value.positionUs >= 1_000_000)
        first.broken = false
        engine.setPlaying(true)
        waitFor("sound") { engine.state.value.playing && !engine.state.value.buffering }
        assertTrue(engine.state.value.positionUs >= 1_000_000)
    }

    @Test
    fun `a track the phone can't play is skipped, like a broken one`() {
        val first = track(1, 5_000)
        track(2, 300, PcmFormat(44_100, 3, PcmEncoding.PCM_16))
        val third = track(3, 5_000)
        engine.play(queue(1, 2, 3))
        hearAll()
        assertEquals(3L, current)
        assertEquals(2, outputs.size)
        assertTrue(heard.size() >= first.pcm.size + third.pcm.size)
    }

    @Test
    fun `a track picked in a shuffled queue leaves none of the others out`() {
        for (id in 1L..8) track(id, 5_000)
        val queue = queue(1, 2, 3, 4, 5, 6, 7, 8).withOrder(PlayOrder.SHUFFLE, kotlin.random.Random(1))
        engine.play(queue)
        hear(100)
        // Far down the order it plays in.
        val picked = generateSequence(queue) { q -> q.next?.let { q.at(it.id) } }.last().current!!.id
        engine.skipTo(picked)
        waitFor("the pick") { current == picked }
        hearAll()
        assertEquals((1L..8).toSet(), opened.toSet())
    }

    @Test
    fun `removing the last track while it plays stops, and doesn't play the one before`() {
        for (id in 1L..2) track(id, 100_000)
        engine.play(queue(1, 2).at(2))
        hear(100)
        engine.edit { it.minus(2) }
        waitFor("the queue") { engine.state.value.queue.items.size == 1 }
        assertFalse(engine.state.value.playing)
        assertEquals(1L, current)
        assertEquals(setOf(2L), opened.toSet())
    }

    @Test
    fun `changing a queue that isn't playing opens nothing`() {
        for (id in 1L..3) track(id, 100_000)
        engine.edit { it.plus(queue(1, 2, 3).items, next = false) }
        waitFor("the queue") { engine.state.value.queue.items.size == 3 }
        engine.edit { it.minus(1) }
        waitFor("the queue") { current == 2L }
        Thread.sleep(100)
        assertEquals(emptyList<Long>(), opened.toList())
        engine.setPlaying(true)
        hear(100)
        assertEquals(2L, opened.first())
    }

    private companion object {
        const val BUFFER = 8_000
    }
}
