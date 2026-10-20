package com.beprajwal.entercom.core

/**
 * Values keyed by msgId, forgotten after [maxAge] seconds or once more than
 * [capacity] are held (oldest inserted first), whichever bites first. Time is
 * injected, like [DedupCache], so tests drive expiry with a manual clock.
 *
 * A value can arrive already aged ([insert]'s `age`): a carried message's
 * life counts from its origin, not from when we got it, so passing it node to
 * node never extends it.
 *
 * Values are mutable classes where the messenger changes them: [modify]'s
 * body mutates the stored object in place (Swift's `inout`).
 *
 * Not thread-safe: the messenger confines it to its dispatcher.
 */
class ExpiringStore<V>(val capacity: Int, val maxAge: Double) {
    private class Entry<V>(val value: V, val storedAt: Double)

    private val values = HashMap<ULong, Entry<V>>()
    private val order = ArrayDeque<ULong>() // insertion order, oldest first

    val count: Int get() = values.size

    /**
     * Stores [value] under [id], [age] seconds old already, unless it is
     * already held (the first copy wins and keeps its age) or already past
     * [maxAge]. Returns whether it was stored.
     */
    fun insert(id: ULong, value: V, now: Double, age: Double = 0.0): Boolean {
        evict(now)
        if (values.containsKey(id) || age > maxAge) return false
        values[id] = Entry(value, now - maxOf(age, 0.0))
        order.addLast(id)
        if (order.size > capacity) values.remove(order.removeFirst())
        return true
    }

    /** Runs [body] on the live value under [id] and returns its result, or null (without calling it) when there is none. */
    fun <R> modify(id: ULong, now: Double, body: (V) -> R): R? {
        evict(now)
        val entry = values[id] ?: return null
        return body(entry.value)
    }

    /** Whether a live value is held under [id]. */
    fun contains(id: ULong, now: Double): Boolean {
        evict(now)
        return values.containsKey(id)
    }

    /** Every live value, most recently stored first. */
    fun newestFirst(now: Double): List<V> {
        evict(now)
        return order.reversed().mapNotNull { values[it]?.value }
    }

    /** Values can arrive pre-aged, so expiry isn't in insertion order: scan them all (at most [capacity]). */
    private fun evict(now: Double) {
        val expired = values.filterValues { now - it.storedAt > maxAge }.keys
        if (expired.isEmpty()) return
        expired.forEach { values.remove(it) }
        order.removeAll { it !in values }
    }
}

/**
 * The links each recent msgId arrived on, forgotten by age and count so it
 * can't grow without bound. It only needs to outlast one relay wait, so it
 * keeps M2's 500 / 15 min rather than the sealing-sized dedup.
 */
internal class ArrivalLinks(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val maxAge: Double = DEFAULT_MAX_AGE,
) {
    private class First(val msgId: ULong, val firstSeen: Double)

    private val byMessage = HashMap<ULong, MutableSet<LinkId>>()
    private val order = ArrayDeque<First>() // oldest first

    val count: Int get() = byMessage.size

    fun record(msgId: ULong, link: LinkId, now: Double) {
        while (order.isNotEmpty() && now - order.first().firstSeen > maxAge) {
            byMessage.remove(order.removeFirst().msgId)
        }
        if (!byMessage.containsKey(msgId)) {
            order.addLast(First(msgId, now))
            if (order.size > capacity) byMessage.remove(order.removeFirst().msgId)
        }
        byMessage.getOrPut(msgId) { LinkedHashSet() }.add(link)
    }

    fun links(msgId: ULong): Set<LinkId> = byMessage[msgId]?.toSet() ?: emptySet()

    companion object {
        const val DEFAULT_CAPACITY = 500
        const val DEFAULT_MAX_AGE = 15.0 * 60
    }
}
