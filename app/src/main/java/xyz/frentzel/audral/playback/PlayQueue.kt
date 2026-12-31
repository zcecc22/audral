package xyz.frentzel.audral.playback

import kotlin.random.Random
import xyz.frentzel.audral.source.Entry
import xyz.frentzel.audral.source.Location

/** One track in the queue. [id] tells apart the same file queued twice. */
data class QueueItem(val id: Long, val location: Location, val size: Long?, val modified: Long?) {
    val entry: Entry get() = Entry(location.name, false, size, modified)
}

enum class PlayOrder { DEFAULT, REPEAT, SHUFFLE }

/**
 * What plays, and in which order. Immutable: every change is a new queue. [index] is the current
 * item, -1 only when the queue is empty.
 */
data class PlayQueue(
    val items: List<QueueItem> = emptyList(),
    val index: Int = -1,
    val order: PlayOrder = PlayOrder.DEFAULT,
    /** Item ids in shuffled order; empty unless [order] is SHUFFLE. */
    private val shuffled: List<Long> = emptyList(),
) {
    val current: QueueItem? get() = items.getOrNull(index)

    /** What plays after the current item, or null if it is the last. */
    val next: QueueItem? get() = step(1)
    val previous: QueueItem? get() = step(-1)

    private fun step(by: Int): QueueItem? {
        val current = current ?: return null
        return when (order) {
            PlayOrder.DEFAULT -> items.getOrNull(index + by)
            PlayOrder.REPEAT -> items[(index + by).mod(items.size)]
            PlayOrder.SHUFFLE -> shuffled.getOrNull(shuffled.indexOf(current.id) + by)?.let { id -> items.find { it.id == id } }
        }
    }

    fun at(id: Long): PlayQueue = items.indexOfFirst { it.id == id }.let { if (it < 0) this else copy(index = it) }

    /** The item [id], picked by hand. Shuffled, it moves up to now, so what it would have skipped still comes. */
    fun picked(id: Long): PlayQueue {
        val current = current?.id
        if (order != PlayOrder.SHUFFLE || id == current || id !in shuffled) return at(id)
        val rest = shuffled - id
        val here = rest.indexOf(current) + 1
        return copy(shuffled = rest.take(here) + id + rest.drop(here)).at(id)
    }

    fun withOrder(order: PlayOrder, random: Random = Random): PlayQueue = copy(
        order = order,
        shuffled = if (order == PlayOrder.SHUFFLE) shuffle(items, random) else emptyList(),
    )

    /** The current item first, so a whole round is still to come. */
    private fun shuffle(items: List<QueueItem>, random: Random): List<Long> {
        val current = current?.id
        return listOfNotNull(current) + items.map { it.id }.filter { it != current }.shuffled(random)
    }

    /** [added] after the current item if [next], else at the end. */
    fun plus(added: List<QueueItem>, next: Boolean): PlayQueue {
        if (items.isEmpty()) return copy(items = added, index = if (added.isEmpty()) -1 else 0).withOrder(order)
        val at = if (next) index + 1 else items.size
        val ids = added.map { it.id }
        val shuffledAt = if (next) shuffled.indexOf(items[index].id) + 1 else shuffled.size
        return copy(
            items = items.subList(0, at) + added + items.subList(at, items.size),
            shuffled = if (order == PlayOrder.SHUFFLE) shuffled.take(shuffledAt) + ids + shuffled.drop(shuffledAt) else shuffled,
        )
    }

    /** Without the item [id]. If it was the current one, what followed it becomes current. */
    fun minus(id: Long): PlayQueue {
        val at = items.indexOfFirst { it.id == id }
        if (at < 0) return this
        val following = if (at == index) (next ?: previous)?.takeIf { it.id != id } else current
        val left = items.filter { it.id != id }
        return copy(items = left, index = left.indexOfFirst { it.id == following?.id }, shuffled = shuffled - id)
    }

    /** The item [id], [by] places down. By id, as the caller's idea of the order can be a moment old. */
    fun shifted(id: Long, by: Int): PlayQueue = items.indexOfFirst { it.id == id }.let { if (it < 0) this else moved(it, it + by) }

    fun moved(from: Int, to: Int): PlayQueue {
        if (from !in items.indices || to !in items.indices || from == to) return this
        val current = current?.id
        val reordered = items.toMutableList().apply { add(to, removeAt(from)) }
        return copy(items = reordered, index = reordered.indexOfFirst { it.id == current })
    }
}
