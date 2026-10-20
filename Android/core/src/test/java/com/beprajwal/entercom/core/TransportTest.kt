package com.beprajwal.entercom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TransportTest {
    @Test
    fun linkIdsCompareByRawValue() {
        assertEquals(LinkId("a"), LinkId("a"))
        assertNotEquals(LinkId("a"), LinkId("b"))
        assertEquals("node-3", LinkId("node-3").toString())
    }

    @Test
    fun framesAreEqualByContent() {
        val a = TransportEvent.Frame(LinkId("l"), byteArrayOf(1, 2, 3))
        assertEquals(a, TransportEvent.Frame(LinkId("l"), byteArrayOf(1, 2, 3)))
        assertEquals(a.hashCode(), TransportEvent.Frame(LinkId("l"), byteArrayOf(1, 2, 3)).hashCode())
        assertNotEquals(a, TransportEvent.Frame(LinkId("l"), byteArrayOf(1, 2)))
        assertNotEquals(a, TransportEvent.Frame(LinkId("m"), byteArrayOf(1, 2, 3)))
    }

    @Test
    fun linkInfoNamesNoPeerByDefault() {
        val caps = LinkCapabilities(512, 100, true)
        assertEquals(null, LinkInfo(LinkId("l"), caps).peer)
        assertEquals(TransportEvent.LinkUp(LinkInfo(LinkId("l"), caps)), TransportEvent.LinkUp(LinkInfo(LinkId("l"), caps)))
    }

    @Test
    fun transportExceptionCarriesItsError() {
        val e = TransportException(TransportError.STOPPED)
        assertEquals(TransportError.STOPPED, e.error)
        assertEquals("STOPPED", e.message)
    }

    @Test
    fun logIsSilentUntilASinkIsInstalled() {
        val lines = mutableListOf<String>()
        val previous = EntercomLog.sink
        EntercomLog.messenger.notice("dropped")
        EntercomLog.sink = LogSink { category, message -> lines += "$category: $message" }
        try {
            EntercomLog.messenger.notice("linkUp node-2")
        } finally {
            EntercomLog.sink = previous
        }
        assertEquals(listOf("messenger: linkUp node-2"), lines)
    }
}
