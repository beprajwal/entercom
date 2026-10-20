import Foundation
import Testing
@testable import EntercomBLE

/// M4 locked spec §6 "Restoration": what a transport relaunched by
/// CoreBluetooth does with the peripherals the system kept for it.
@Suite struct BLERestorationTests {
    @Test func connectedPeripheralsAreHandshakenAgainPendingOnesAwaited() {
        let plan = BLERestoration.plan([
            (id: 1, state: .connected), (id: 2, state: .connecting),
            (id: 3, state: .disconnected), (id: 4, state: .disconnecting), (id: 5, state: .connected),
        ])
        #expect(plan.rehandshake == [1, 5])
        #expect(plan.awaitConnect == [2])
        #expect(plan.forget == [3, 4])
    }

    @Test func nothingRestoredIsAnEmptyPlan() {
        let plan = BLERestoration.plan([(id: UUID, state: BLERestoration.PeripheralState)]())
        #expect(plan == BLERestoration.CentralPlan<UUID>())
    }

    @Test func aPeripheralListedTwiceCountsOnceFirstWins() {
        let plan = BLERestoration.plan([(id: 7, state: .connecting), (id: 7, state: .connected)])
        #expect(plan.awaitConnect == [7])
        #expect(plan.rehandshake.isEmpty)
    }

    @Test func restoreIdentifiersAreStableAndDistinct() {
        // Changing them strands whatever the system preserved under the old ones.
        #expect(BLERestoration.centralIdentifier == "com.beprajwal.entercom.central")
        #expect(BLERestoration.peripheralIdentifier == "com.beprajwal.entercom.peripheral")
    }

    @Test func onlyStuckOrRestoredConnectsTimeOut() {
        typealias P = BLERestoration.PendingConnect
        let pending: [Int: P] = [
            1: P(started: 100, connected: true, restored: false),   // young
            2: P(started: 95, connected: true, restored: false),
            3: P(started: 89.9, connected: true, restored: false),  // stuck mid-GATT
            4: P(started: 50, connected: false, restored: true),    // restored, never came
            5: P(started: 0, connected: false, restored: false),    // pending, out of range: armed
        ]
        #expect(BLERestoration.staleConnects(pending, now: 100) == [3, 4])
        #expect(BLERestoration.staleConnects(pending, now: 100, timeout: 4) == [2, 3, 4])
        #expect(BLERestoration.staleConnects([Int: P](), now: 100).isEmpty)
    }
}
