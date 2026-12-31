package xyz.frentzel.audral.playback

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.frentzel.audral.source.Location

class PlayQueueTest {
    private fun item(id: Long) = QueueItem(id, Location(1, "$id.flac"), 1, 1)
    private fun queue(size: Int, index: Int = 0) = PlayQueue((1L..size).map(::item), index)
    private val PlayQueue.ids get() = items.map { it.id }

    /** The ids from the current item on, up to [limit]. */
    private fun PlayQueue.played(limit: Int = 100): List<Long> =
        generateSequence(this) { queue -> queue.next?.let { queue.at(it.id) } }.take(limit).map { it.current!!.id }.toList()

    @Test
    fun `plays once through`() {
        assertEquals(listOf(2L, 3L), queue(3, 1).played())
        assertNull(queue(3, 0).previous)
        assertNull(PlayQueue().next)
    }

    @Test
    fun `repeats, also a single track`() {
        assertEquals(listOf(2L, 3L, 1L, 2L), queue(3, 1).withOrder(PlayOrder.REPEAT).played(4))
        assertEquals(1L, queue(1).withOrder(PlayOrder.REPEAT).next?.id)
        assertEquals(3L, queue(3).withOrder(PlayOrder.REPEAT).previous?.id)
    }

    @Test
    fun `shuffle plays everything once, starting with the current track`() {
        val shuffled = queue(20, 7).withOrder(PlayOrder.SHUFFLE, Random(1))
        val played = shuffled.played()
        assertEquals(8L, played.first())
        assertEquals((1L..20).toSet(), played.toSet())
        assertEquals(20, played.size)
        assertEquals(shuffled.current, shuffled.at(played[1]).previous)
        assertEquals((1L..20).toList(), shuffled.ids)
    }

    @Test
    fun `adding next plays it next, in every order`() {
        for (order in PlayOrder.entries) {
            val added = queue(5, 2).withOrder(order).plus(listOf(item(10), item(11)), next = true)
            assertEquals("$order", listOf(3L, 10L, 11L), added.played(3))
            assertEquals("$order", if (order == PlayOrder.DEFAULT) 5 else 7, added.played(7).toSet().size)
        }
    }

    @Test
    fun `adding at the end, and to nothing`() {
        assertEquals(listOf(1L, 2L, 9L), queue(2).plus(listOf(item(9)), next = false).played())
        assertEquals(9L, PlayQueue().plus(listOf(item(9)), next = true).current?.id)
        assertNull(PlayQueue().plus(emptyList(), next = false).current)
        val shuffled = PlayQueue(order = PlayOrder.SHUFFLE).plus((1L..5).map(::item), next = false)
        assertEquals(5, shuffled.played().size)
    }

    @Test
    fun `removing keeps the current track, or goes on to the one after it`() {
        assertEquals(3L, queue(5, 2).minus(1).current?.id)
        assertEquals(4L, queue(5, 2).minus(3).current?.id)
        assertEquals(4L, queue(5, 4).minus(5).current?.id)
        assertEquals(-1, queue(1).minus(1).index)
        assertEquals(-1, queue(1).withOrder(PlayOrder.REPEAT).minus(1).index)
        val shuffled = queue(5).withOrder(PlayOrder.SHUFFLE, Random(1))
        assertEquals(4, shuffled.minus(shuffled.next!!.id).played().size)
    }

    @Test
    fun `moving keeps the current track`() {
        val moved = queue(4, 1).moved(1, 3)
        assertEquals(listOf(1L, 3L, 4L, 2L), moved.ids)
        assertEquals(2L, moved.current?.id)
        assertEquals(queue(4), queue(4).moved(0, 4))
        // Two steps of one drag, the second before the screen has seen the first.
        assertEquals(listOf(2L, 3L, 1L, 4L), queue(4).shifted(1, 1).shifted(1, 1).ids)
    }
}
