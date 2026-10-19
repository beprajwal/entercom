import Testing
@testable import EntercomCore

@Suite struct DedupCacheTests {
    // `#expect` can't wrap a mutating call, so each insert result is bound first.

    @Test func firstSeenThenDuplicate() {
        var cache = DedupCache()
        let first = cache.insertIfNew(42, now: 0)
        let again = cache.insertIfNew(42, now: 1)
        let other = cache.insertIfNew(43, now: 1)
        #expect(first)
        #expect(!again)
        #expect(other)
    }

    @Test func evictsOldestPastCapacity() {
        var cache = DedupCache(capacity: 3, maxAge: 1_000)
        let inserted = (1...4).map { cache.insertIfNew(UInt64($0), now: 0) }
        #expect(inserted == [true, true, true, true])
        #expect(cache.count == 3)
        let oneIsNewAgain = cache.insertIfNew(1, now: 0)    // 1 was evicted
        let fourRemembered = !cache.insertIfNew(4, now: 0)  // 4 is still there
        #expect(oneIsNewAgain)
        #expect(fourRemembered)
    }

    @Test func evictsByAge() {
        var cache = DedupCache(capacity: 500, maxAge: 900)
        let first = cache.insertIfNew(7, now: 0)
        let atMaxAge = cache.insertIfNew(7, now: 900)     // exactly maxAge: still a duplicate
        let pastMaxAge = cache.insertIfNew(7, now: 900.5) // older than maxAge: forgotten
        #expect(first)
        #expect(!atMaxAge)
        #expect(pastMaxAge)
    }

    @Test func arrivalLinksExpireWithTheDedupWindow() {
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        var arrivals = ArrivalLinks(capacity: 2, maxAge: 900)
        arrivals.record(7, on: l1, now: 0)
        arrivals.record(7, on: l2, now: 10) // duplicates add links
        #expect(arrivals.links(for: 7) == [l1, l2])

        arrivals.record(8, on: l1, now: 900) // 7 is exactly maxAge old: kept
        #expect(arrivals.links(for: 7) == [l1, l2])
        arrivals.record(8, on: l2, now: 900.5) // 7 now past maxAge: forgotten
        #expect(arrivals.links(for: 7).isEmpty)

        arrivals.record(9, on: l1, now: 901)
        arrivals.record(10, on: l1, now: 902) // over capacity: oldest (8) goes
        #expect(arrivals.links(for: 8).isEmpty)
        #expect(arrivals.count == 2)
    }
}
