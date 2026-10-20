package com.beprajwal.entercom.ble

import java.util.UUID

enum class BleServiceOwner { LOOP, PAIRING }
data class BleServiceLease(val owner: BleServiceOwner, val generation: Long)
data class ServicePublication(val lease: BleServiceLease, val revision: Long)
data class AdvertisementPlan(val primaryService: UUID?, val scanResponseService: UUID?)

class HubNotification internal constructor(
    val lease: BleServiceLease,
    val address: String,
    val characteristic: UUID,
    bytes: ByteArray,
) {
    val bytes = bytes.copyOf()
    internal var cancelled = false
}

/** Thread-confined ownership policy; no Android classes, transport decisions or physical resources. */
class BleServiceRegistry {
    private class State(val lease: BleServiceLease) {
        var publication: ServicePublication? = null
        var published = false
        var advertising = false
        var lowLatency = true
        val subscriptions = mutableSetOf<Pair<String, UUID>>()
        val authorized = mutableSetOf<String>()
    }
    private var revision = 0L
    private val states = linkedMapOf<BleServiceOwner, State>()
    private val additions = ArrayDeque<ServicePublication>()
    var adding: ServicePublication? = null
        private set
    private val queued = mutableMapOf<String, ArrayDeque<HubNotification>>()
    private val flying = mutableMapOf<String, HubNotification>()
    val isEmpty: Boolean get() = states.isEmpty()
    val hasPublications: Boolean get() = states.values.any { it.publication != null }
    val leases: List<BleServiceLease> get() = states.values.map { it.lease }
    val notificationAddresses: Set<String> get() = queued.keys + flying.keys

    fun acquire(owner: BleServiceOwner): BleServiceLease {
        states[owner]?.let { release(it.lease) }
        return BleServiceLease(owner, ++revision).also { states[owner] = State(it) }
    }
    fun current(lease: BleServiceLease): Boolean = states[lease.owner]?.lease == lease
    private fun state(lease: BleServiceLease) = states[lease.owner]?.takeIf { it.lease == lease }

    fun publish(lease: BleServiceLease): ServicePublication? {
        val state = state(lease) ?: return null
        state.published = false
        return ServicePublication(lease, ++revision).also { state.publication = it; additions += it }
    }
    fun nextAddition(): ServicePublication? {
        if (adding != null) return null
        while (additions.isNotEmpty()) {
            val next = additions.removeFirst()
            if (state(next.lease)?.publication == next) { adding = next; return next }
        }
        return null
    }
    fun completeAddition(publication: ServicePublication, ok: Boolean): Boolean {
        if (adding != publication) return false
        adding = null
        val state = state(publication.lease) ?: return false
        if (state.publication != publication) return false
        state.published = ok
        return true
    }
    fun published(lease: BleServiceLease): Boolean = state(lease)?.published == true
    fun unpublish(lease: BleServiceLease): List<HubNotification> {
        val state = state(lease) ?: return emptyList()
        state.publication = null
        state.published = false
        state.subscriptions.clear()
        state.authorized.clear()
        return cancelNotifications(lease)
    }
    fun release(lease: BleServiceLease): List<HubNotification> {
        if (!current(lease)) return emptyList()
        val cancelled = unpublish(lease)
        states.remove(lease.owner)
        return cancelled
    }
    fun advertise(lease: BleServiceLease, enabled: Boolean, lowLatency: Boolean = true) {
        state(lease)?.let { it.advertising = enabled; it.lowLatency = lowLatency }
    }
    val advertisementPlan: AdvertisementPlan get() {
        fun on(owner: BleServiceOwner) = states[owner]?.let { it.advertising && it.published } == true
        return when {
            on(BleServiceOwner.LOOP) -> AdvertisementPlan(EntercomGatt.SERVICE, if (on(BleServiceOwner.PAIRING)) PAIRING_SERVICE else null)
            on(BleServiceOwner.PAIRING) -> AdvertisementPlan(PAIRING_SERVICE, null)
            else -> AdvertisementPlan(null, null)
        }
    }
    val lowLatencyAdvertising: Boolean get() = states.values.any { it.advertising && it.published && it.lowLatency }

    fun subscribe(lease: BleServiceLease, address: String, characteristic: UUID, enabled: Boolean) {
        state(lease)?.let { if (enabled) it.subscriptions += address to characteristic else it.subscriptions.remove(address to characteristic) }
    }
    fun subscribed(lease: BleServiceLease, address: String, characteristic: UUID): Boolean =
        state(lease)?.subscriptions?.contains(address to characteristic) == true
    fun authorize(lease: BleServiceLease, address: String) { state(lease)?.authorized?.add(address) }
    fun authorized(lease: BleServiceLease, address: String): Boolean = state(lease)?.authorized?.contains(address) == true
    fun cancelPeer(lease: BleServiceLease, address: String): List<HubNotification> {
        state(lease)?.let { it.subscriptions.removeAll { item -> item.first == address }; it.authorized.remove(address) }
        return cancelNotifications(lease, address)
    }

    fun enqueue(lease: BleServiceLease, address: String, characteristic: UUID, bytes: ByteArray): Int {
        if (!published(lease) || !subscribed(lease, address, characteristic)) return BleRadio.STATUS_FAILED
        if (flying[address]?.let { it.lease == lease && !it.cancelled } == true ||
            queued[address]?.any { it.lease == lease && !it.cancelled } == true) return BleRadio.STATUS_BUSY
        queued.getOrPut(address) { ArrayDeque() } += HubNotification(lease, address, characteristic, bytes)
        return BleRadio.STATUS_OK
    }
    fun nextNotification(address: String): HubNotification? {
        if (address in flying) return null
        val queue = queued[address] ?: return null
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (current(next.lease) && subscribed(next.lease, address, next.characteristic) && !next.cancelled) {
                flying[address] = next
                if (queue.isEmpty()) queued.remove(address)
                return next
            }
        }
        queued.remove(address)
        return null
    }
    fun completeNotification(address: String): HubNotification? = flying.remove(address)?.takeIf { !it.cancelled && current(it.lease) }

    private fun cancelNotifications(lease: BleServiceLease, address: String? = null): List<HubNotification> {
        val cancelled = mutableListOf<HubNotification>()
        for ((peer, queue) in queued.toMap()) {
            if (address != null && peer != address) continue
            val removed = queue.filter { it.lease == lease }
            queue.removeAll(removed.toSet())
            cancelled += removed
            if (queue.isEmpty()) queued.remove(peer)
        }
        for ((peer, notification) in flying) {
            if (notification.lease == lease && (address == null || peer == address) && !notification.cancelled) {
                notification.cancelled = true
                cancelled += notification
            }
        }
        return cancelled
    }

    /** A new physical server invalidates its callbacks/operations, never the endpoint leases. */
    fun invalidateServer(): List<HubNotification> {
        val cancelled = leases.flatMap { cancelNotifications(it) }
        flying.clear()
        queued.clear()
        adding = null
        additions.clear()
        for (state in states.values) {
            state.published = false
            state.subscriptions.clear()
            state.authorized.clear()
            if (state.publication != null) {
                ServicePublication(state.lease, ++revision).also { state.publication = it; additions += it }
            }
        }
        return cancelled
    }

    companion object {
        val PAIRING_SERVICE: UUID = UUID.fromString("E5C0DE02-0101-4B45-9E10-EA75C0DE0002")
    }
}
