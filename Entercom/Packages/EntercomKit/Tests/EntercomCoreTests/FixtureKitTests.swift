import FixtureKit
import Foundation
import Testing

/// The write-or-check helper behind every golden vector (android spec §3).
/// These tests pass the directory and mode explicitly: setting the
/// environment variables here would redirect the fixture tests running in
/// parallel.
@Suite struct FixtureKitTests {
    static func tempDir() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("fixturekit-\(UUID().uuidString)")
    }

    static let selftest = Fixture(name: "selftest", cases: [
        ["id": "a", "bytes": Fixture.hex(Data([1, 2])), "expect": ["n": 3]],
    ])

    @Test func writesThenChecksTheCanonicalJSON() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        try Self.selftest.check(directory: dir, write: true)
        let text = try String(contentsOf: dir.appendingPathComponent("selftest.json"), encoding: .utf8)
        #expect(text.contains("\"generatedBy\" : \"swift\""))
        #expect(text.contains("\"bytes\" : \"0102\""))
        #expect(text.hasSuffix("\n"))
        try Self.selftest.check(directory: dir, write: false)
    }

    @Test func aMissingFileIsAnError() {
        let dir = Self.tempDir()
        #expect(throws: FixtureError.missing(dir.appendingPathComponent("selftest.json").path)) {
            try Self.selftest.check(directory: dir, write: false)
        }
    }

    @Test func driftIsAnError() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        try Self.selftest.check(directory: dir, write: true)
        let moved = Fixture(name: "selftest", cases: [["id": "a", "bytes": "0103", "expect": ["n": 3]]])
        #expect(throws: FixtureError.drift(dir.appendingPathComponent("selftest.json").path)) {
            try moved.check(directory: dir, write: false)
        }
    }

    @Test func keyOrderAndWhitespaceDoNotCount() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let compact = #"{"cases":[{"expect":{"n":3},"bytes":"0102","id":"a"}],"name":"selftest","generatedBy":"swift"}"#
        try Data(compact.utf8).write(to: dir.appendingPathComponent("selftest.json"))
        try Self.selftest.check(directory: dir, write: false)
    }

    @Test func hexIsLowerCaseAndRoundTrips() {
        #expect(Fixture.hex(Data([0x00, 0xAB, 0xFF])) == "00abff")
        #expect(Fixture.data(hex: "00abff") == Data([0x00, 0xAB, 0xFF]))
        #expect(Fixture.data(hex: "00ABFF") == Data([0x00, 0xAB, 0xFF]))
        #expect(Fixture.data(hex: "abc") == nil)
        #expect(Fixture.data(hex: "zz") == nil)
        #expect(Fixture.hex64(0x0102_0304_0506_0708) == "0102030405060708")
    }

    @Test func seededBytesAreStable() {
        #expect(Fixture.seededBytes(seed: 1, count: 10) == Fixture.seededBytes(seed: 1, count: 10))
        #expect(Fixture.seededBytes(seed: 1, count: 10) != Fixture.seededBytes(seed: 2, count: 10))
        #expect(Fixture.seededBytes(seed: 1, count: 3) == Fixture.seededBytes(seed: 1, count: 10).prefix(3))
        #expect(Fixture.seededBytes(seed: 7, count: 0).isEmpty)
    }

    @Test func theRepositoryRootHoldsTheEntercomPackage() {
        let root = Fixture.repositoryRoot
        #expect(FileManager.default.fileExists(atPath: root.appendingPathComponent("Entercom/Packages/EntercomKit/Package.swift").path))
        #expect(Fixture.defaultDirectory.lastPathComponent == "fixtures")
    }
}
