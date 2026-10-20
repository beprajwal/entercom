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

    @Test func connectsOlderThanTheTimeoutAreStale() {
        let started: [Int: TimeInterval] = [1: 100, 2: 95, 3: 89.9, 4: 50]
        #expect(BLERestoration.staleConnects(started, now: 100) == [3, 4])
        #expect(BLERestoration.staleConnects(started, now: 100, timeout: 4) == [2, 3, 4])
        #expect(BLERestoration.staleConnects([Int: TimeInterval](), now: 100).isEmpty)
    }
}
