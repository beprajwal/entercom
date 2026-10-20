package com.beprajwal.entercom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from DedupCacheTests.swift. */
class DedupCacheTest {
    @Test
    fun firstSeenThenDuplicate() {
        val cache = DedupCache()
        assertTrue(cache.insertIfNew(42u, 0.0))
        assertFalse(cache.insertIfNew(42u, 1.0))
        assertTrue(cache.insertIfNew(43u, 1.0))
    }

    @Test
    fun evictsOldestPastCapacity() {
        val cache = DedupCache(capacity = 3, maxAge = 1_000.0)
        assertEquals(listOf(true, true, true, true), (1..4).map { cache.insertIfNew(it.toULong(), 0.0) })
        assertEquals(3, cache.count)
        assertTrue(cache.insertIfNew(1u, 0.0)) // 1 was evicted
        assertFalse(cache.insertIfNew(4u, 0.0)) // 4 is still there
    }

    @Test
    fun evictsByAge() {
        val cache = DedupCache(capacity = 500, maxAge = 900.0)
        assertTrue(cache.insertIfNew(7u, 0.0))
        assertFalse(cache.insertIfNew(7u, 900.0)) // exactly maxAge: still a duplicate
        assertTrue(cache.insertIfNew(7u, 900.5)) // older than maxAge: forgotten
    }

    @Test
    fun compactsAfterManyForgets() {
        val cache = DedupCache(capacity = 10, maxAge = 1e9)
        for (i in 0 until 1_000) assertTrue(cache.insertIfNew(i.toULong(), 0.0))
        assertEquals(10, cache.count)
        // The FIFO is compacted once 256 slots are forgotten and they are half of it.
        assertTrue(cache.storedSlots < 300)
        for (i in 990 until 1_000) assertFalse(cache.insertIfNew(i.toULong(), 0.0))
        assertTrue(cache.insertIfNew(989u, 0.0))
    }

    @Test
    fun defaultsAreFiveHundredAndFifteenMinutes() {
        val cache = DedupCache()
        assertEquals(500, cache.capacity)
        assertEquals(900.0, cache.maxAge, 0.0)
    }
}
