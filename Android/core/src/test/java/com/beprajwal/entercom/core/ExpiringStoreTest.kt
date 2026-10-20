package com.beprajwal.entercom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpiringStoreTest {
    private class Box(var value: Int)

    @Test
    fun theFirstCopyWinsAndKeepsItsAge() {
        val store = ExpiringStore<String>(capacity = 10, maxAge = 100.0)
        assertTrue(store.insert(1u, "first", now = 0.0, age = 50.0))
        assertFalse(store.insert(1u, "second", now = 10.0))
        assertEquals(listOf("first"), store.newestFirst(now = 49.0))
        // 50 s old at insertion: gone 50 s later, not 100.
        assertTrue(store.contains(1u, now = 50.0))
        assertFalse(store.contains(1u, now = 50.5))
        assertEquals(0, store.count)
    }

    @Test
    fun aValuePastMaxAgeIsNotStored() {
        val store = ExpiringStore<String>(capacity = 10, maxAge = 100.0)
        assertFalse(store.insert(1u, "old", now = 0.0, age = 100.5))
        assertTrue(store.insert(2u, "edge", now = 0.0, age = 100.0))
        assertFalse(store.contains(1u, now = 0.0))
        assertTrue(store.contains(2u, now = 0.0))
    }

    @Test
    fun valuesExpireByAgeAfterInsertion() {
        val store = ExpiringStore<String>(capacity = 10, maxAge = 100.0)
        store.insert(1u, "a", now = 0.0)
        store.insert(2u, "b", now = 60.0)
        assertTrue(store.contains(1u, now = 100.0))
        assertFalse(store.contains(1u, now = 100.1))
        assertTrue(store.contains(2u, now = 160.0))
    }

    @Test
    fun capacityEvictsTheOldestInserted() {
        val store = ExpiringStore<String>(capacity = 3, maxAge = 1000.0)
        // Inserted pre-aged, the newest by insertion is the oldest by age: capacity still goes by insertion.
        store.insert(1u, "a", now = 0.0)
        store.insert(2u, "b", now = 0.0)
        store.insert(3u, "c", now = 0.0, age = 500.0)
        store.insert(4u, "d", now = 0.0)
        assertFalse(store.contains(1u, now = 0.0))
        assertEquals(listOf("d", "c", "b"), store.newestFirst(now = 0.0))
        assertEquals(3, store.count)
    }

    @Test
    fun modifyChangesTheStoredValueAndReturnsTheBodysResult() {
        val store = ExpiringStore<Box>(capacity = 10, maxAge = 100.0)
        var called = false
        assertNull(store.modify(9u, now = 0.0) { called = true })
        assertFalse(called)
        store.insert(1u, Box(1), now = 0.0)
        assertEquals("was 1", store.modify(1u, now = 1.0) { box -> "was ${box.value}".also { box.value = 7 } })
        assertEquals(7, store.modify(1u, now = 2.0) { it.value })
        assertNull(store.modify(1u, now = 101.0) { it.value })
    }

    @Test
    fun newestFirstSkipsAMiddleEviction() {
        val store = ExpiringStore<String>(capacity = 10, maxAge = 100.0)
        store.insert(1u, "a", now = 0.0)
        store.insert(2u, "b", now = 0.0, age = 90.0)
        store.insert(3u, "c", now = 0.0)
        assertEquals(listOf("a", "c").reversed(), store.newestFirst(now = 20.0))
        assertEquals(2, store.count)
        store.insert(4u, "d", now = 20.0)
        assertEquals(listOf("d", "c", "a"), store.newestFirst(now = 20.0))
    }

    @Test
    fun arrivalLinksAccumulatePerMessage() {
        val arrivals = ArrivalLinks()
        arrivals.record(1u, LinkId("a"), now = 0.0)
        arrivals.record(1u, LinkId("b"), now = 1.0)
        arrivals.record(1u, LinkId("a"), now = 2.0)
        arrivals.record(2u, LinkId("c"), now = 2.0)
        assertEquals(setOf(LinkId("a"), LinkId("b")), arrivals.links(1u))
        assertEquals(setOf(LinkId("c")), arrivals.links(2u))
        assertEquals(emptySet<LinkId>(), arrivals.links(3u))
        assertEquals(2, arrivals.count)
    }

    @Test
    fun arrivalLinksForgetByAge() {
        val arrivals = ArrivalLinks()
        arrivals.record(1u, LinkId("a"), now = 0.0)
        arrivals.record(2u, LinkId("a"), now = 100.0)
        arrivals.record(3u, LinkId("a"), now = 15 * 60.0)
        assertEquals(setOf(LinkId("a")), arrivals.links(1u))
        // Aged by first sight: a copy past it starts afresh, without the old links.
        arrivals.record(1u, LinkId("b"), now = 15 * 60.0 + 0.5)
        assertEquals(setOf(LinkId("b")), arrivals.links(1u))
        arrivals.record(4u, LinkId("a"), now = 15 * 60.0 + 101)
        assertEquals(emptySet<LinkId>(), arrivals.links(2u))
        assertEquals(setOf(LinkId("a")), arrivals.links(3u))
    }

    @Test
    fun arrivalLinksForgetTheOldestBeyondCapacity() {
        val arrivals = ArrivalLinks()
        for (id in 1uL..501uL) arrivals.record(id, LinkId("a"), now = 0.0)
        assertEquals(500, arrivals.count)
        assertEquals(emptySet<LinkId>(), arrivals.links(1u))
        assertEquals(setOf(LinkId("a")), arrivals.links(2u))
        assertEquals(setOf(LinkId("a")), arrivals.links(501u))
    }
}
