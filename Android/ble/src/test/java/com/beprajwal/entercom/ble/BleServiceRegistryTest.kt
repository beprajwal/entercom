package com.beprajwal.entercom.ble

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class BleServiceRegistryTest {
    private val registry = BleServiceRegistry()
    private val loop = registry.acquire(BleServiceOwner.LOOP)
    private val pairing = registry.acquire(BleServiceOwner.PAIRING)
    private fun published(lease: BleServiceLease) {
        registry.publish(lease)
        assertEquals(lease, registry.nextAddition()!!.lease)
        assertTrue(registry.completeAddition(requireNotNull(registry.adding), true))
        registry.advertise(lease, true)
    }

    @Test fun loopAndPairingCoexistAndAdvertisingFitsSeparatePackets() {
        published(loop); published(pairing)
        assertEquals(AdvertisementPlan(EntercomGatt.SERVICE, BleServiceRegistry.PAIRING_SERVICE), registry.advertisementPlan)
        registry.release(pairing)
        assertEquals(AdvertisementPlan(EntercomGatt.SERVICE, null), registry.advertisementPlan)
        assertTrue(registry.current(loop))
        registry.release(loop)
        assertTrue(registry.isEmpty)
    }

    @Test fun pairingAloneUsesPrimaryAndRemovingLoopRetainsPairing() {
        published(loop); published(pairing)
        registry.unpublish(loop)
        assertEquals(AdvertisementPlan(BleServiceRegistry.PAIRING_SERVICE, null), registry.advertisementPlan)
        assertTrue(registry.current(pairing))
        assertFalse(registry.isEmpty) // unpublication is not final lease release
    }

    @Test fun serviceAddsAreSerializedAndReleasedOwnerCallbackCannotPublishOrAdvertise() {
        registry.publish(loop); registry.publish(pairing)
        val first = registry.nextAddition()!!
        assertNull(registry.nextAddition())
        registry.advertise(loop, true)
        registry.release(loop)
        assertNull(registry.nextAddition()) // retain the outstanding platform-add tombstone
        assertFalse(registry.completeAddition(first, true))
        val second = registry.nextAddition()!!
        assertEquals(pairing, second.lease)
        assertTrue(registry.completeAddition(second, true))
        registry.advertise(pairing, true)
        assertEquals(AdvertisementPlan(BleServiceRegistry.PAIRING_SERVICE, null), registry.advertisementPlan)
    }

    @Test fun republishRejectsOldPublicationAndReplacementLeaseRejectsOldOwnerCalls() {
        registry.publish(loop)
        val old = registry.nextAddition()!!
        registry.unpublish(loop); registry.publish(loop)
        assertFalse(registry.completeAddition(old, true))
        val fresh = registry.nextAddition()!!
        assertTrue(registry.completeAddition(fresh, true))
        val replacement = registry.acquire(BleServiceOwner.LOOP)
        registry.release(loop)
        assertTrue(registry.current(replacement))
        assertFalse(registry.current(loop))
    }

    @Test fun sameAddressHasIndependentServiceSubscriptionAndAuthorization() {
        published(loop); published(pairing)
        registry.subscribe(loop, "A", EntercomGatt.RX, true)
        registry.authorize(loop, "A")
        assertTrue(registry.subscribed(loop, "A", EntercomGatt.RX))
        assertTrue(registry.authorized(loop, "A"))
        assertFalse(registry.subscribed(pairing, "A", EntercomGatt.RX))
        assertFalse(registry.authorized(pairing, "A"))
        val pairRx = UUID.fromString("E5C0DE02-0104-4B45-9E10-EA75C0DE0002")
        registry.subscribe(pairing, "A", pairRx, true)
        registry.cancelPeer(loop, "A")
        assertFalse(registry.authorized(loop, "A"))
        assertTrue(registry.subscribed(pairing, "A", pairRx))
    }

    @Test fun notificationsSerializePerCentralAndRouteCompletionsToTheirOwners() {
        published(loop); published(pairing)
        registry.subscribe(loop, "A", EntercomGatt.RX, true)
        val pairRx = UUID.randomUUID()
        registry.subscribe(pairing, "A", pairRx, true)
        val data = byteArrayOf(1)
        assertEquals(BleRadio.STATUS_OK, registry.enqueue(loop, "A", EntercomGatt.RX, data))
        data[0] = 9
        assertEquals(BleRadio.STATUS_OK, registry.enqueue(pairing, "A", pairRx, byteArrayOf(2)))
        val first = registry.nextNotification("A")!!
        assertArrayEquals(byteArrayOf(1), first.bytes)
        assertNull(registry.nextNotification("A"))
        assertEquals(loop, registry.completeNotification("A")!!.lease)
        assertEquals(pairing, registry.nextNotification("A")!!.lease)
        assertEquals(pairing, registry.completeNotification("A")!!.lease)
    }

    @Test fun cancelledInflightNotificationStaysAsTombstoneUntilItsPhysicalCallback() {
        published(loop); published(pairing)
        val pairRx = UUID.randomUUID()
        registry.subscribe(loop, "A", EntercomGatt.RX, true)
        registry.subscribe(pairing, "A", pairRx, true)
        registry.enqueue(loop, "A", EntercomGatt.RX, byteArrayOf(1))
        registry.nextNotification("A")
        registry.enqueue(pairing, "A", pairRx, byteArrayOf(2))
        registry.release(loop)
        assertNull(registry.nextNotification("A"))
        assertNull(registry.completeNotification("A"))
        assertEquals(pairing, registry.nextNotification("A")!!.lease)
        assertEquals(pairing, registry.completeNotification("A")!!.lease)
    }

    @Test fun serverInvalidationPreservesLeasesButInvalidatesPublishedServicesAndCallbacks() {
        published(loop); published(pairing)
        registry.invalidateServer()
        assertTrue(registry.current(loop)); assertTrue(registry.current(pairing))
        assertEquals(AdvertisementPlan(null, null), registry.advertisementPlan)
        assertNotNull(registry.nextAddition())
    }
}
