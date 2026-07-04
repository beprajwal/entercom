import Testing
import Foundation
@testable import BLEKit

@Suite struct RunConfigTests {
    @Test func roundTrip() {
        let c = RunConfig(chunkSize: 180, count: 500, gapMillis: 5)
        let d = c.encoded()
        #expect(d.count == RunConfig.encodedSize)
        let r = RunConfig.decode(d)
        #expect(r?.chunkSize == 180)
        #expect(r?.count == 500)
        #expect(r?.gapMillis == 5)
    }
    @Test func rejectsShort() {
        #expect(RunConfig.decode(Data([1, 2])) == nil)
    }
    @Test func uuidsAreDistinct() {
        let ids = [GATT.service, GATT.tx, GATT.rx, GATT.ctrl]
        #expect(Set(ids.map(\.uuidString)).count == 4)
    }
}
