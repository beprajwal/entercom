package com.beprajwal.entercom.loop

import java.io.IOException
import java.nio.file.Files
import com.beprajwal.entercom.core.NodeId
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class LoopStoreTest {
    @Test fun noIndexMeansEmptyAndSavedLoopSurvivesRelaunch() {
        val files = RecordingLoopFiles()
        val keys = RecordingLoopKeys()
        val store = FileLoopStore(files, keys)
        assertEquals(LoopLibrary(), store.load())
        val library = LoopLibrary().add(LoopFixtures.starterLoop, 1_760_000_000_123L)
        store.save(library)
        assertEquals(library, FileLoopStore(files, keys).load())
    }
    @Test fun inMemoryStoreRoundTrips() {
        val store = InMemoryLoopStore()
        assertEquals(LoopLibrary(), store.load())
        val library = storeLibrary()
        store.save(library)
        assertEquals(library, store.load())
        assertEquals(library, store.peek())
    }

    @Test fun severalLoopsRoundTripWithTheirKeysSigningKeysAndPast() {
        val env = Env(); val library = storeLibrary()
        env.store.save(library)
        val loaded = FileLoopStore(env.files, env.keys).load()
        assertEquals(library, loaded)
        assertEquals(storeLoop(32, "TREK DAY", 3u).loopId, loaded.activeId)
        assertTrue(loaded.active!!.loop.isStarter)
        assertFalse(loaded.saved(LoopFixtures.loopId)!!.loop.isStarter)
        assertEquals(listOf("OLD"), loaded.past.map { it.name })
        assertEquals(5, env.keys.accounts().size)
        assertEquals(KeyAccessibility.AFTER_FIRST_UNLOCK, env.keys.accessibility[loaded.activeId!!.hex])
        assertEquals(KeyAccessibility.WHEN_UNLOCKED, env.keys.accessibility[loaded.activeId!!.hex + ".starter"])
    }

    @Test fun retiringALoopDeletesOnlyItsKeyAfterIndexCommit() {
        val env = Env(); val library = storeLibrary(); env.store.save(library); env.calls.clear()
        val next = library.retire(LoopFixtures.loopId, PastReason.Left, BASE + 600_000)
        env.store.save(next)
        assertEquals(listOf("index", "delete ${LoopFixtures.loopId.hex}"), env.calls)
        assertEquals(4, env.keys.accounts().size)
        assertEquals(next, env.store.load())
    }

    @Test fun addingALoopWritesSigningAndLoopKeyBeforeIndexWithoutDeletingAnything() {
        val env = Env(); val first = LoopLibrary().add(LoopFixtures.memberLoop, BASE)
        env.store.save(first); env.calls.clear()
        val trek = storeLoop(32, "TREK DAY", 3u)
        env.store.save(first.add(trek, BASE + 1000))
        assertEquals(listOf("write ${trek.loopId.hex}.starter", "write ${trek.loopId.hex}", "index"), env.calls)
    }

    @Test fun failedKeyWriteLeavesIndexAndReferencedSecretsRecoverable() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        val before = env.files.bytes!!.copyOf(); val accounts = env.keys.accounts()
        env.keys.failWrites = true
        assertThrows(LoopKeyUnavailableException::class.java) { env.store.save(library.add(storeLoop(128, "NEW", 8u), BASE + 900_000)) }
        assertArrayEquals(before, env.files.bytes)
        assertEquals(accounts, env.keys.accounts())
        assertEquals(library, env.store.load())
    }

    @Test fun failedIndexReplacementKeepsOldIndexAndAllOldSecretsAndDeletesNothing() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        val before = env.files.bytes!!.copyOf(); val oldKeys = env.keys.items.mapValues { it.value.copyOf() }
        env.calls.clear(); env.files.failReplace = true
        val next = library.retire(LoopFixtures.loopId, PastReason.Left, BASE + 1000)
            .add(storeLoop(128, "NEW", 8u), BASE + 2000)
        assertThrows(IOException::class.java) { env.store.save(next) }
        assertArrayEquals(before, env.files.bytes)
        for ((account, key) in oldKeys) assertArrayEquals(key, env.keys.items[account])
        assertTrue(env.calls.none { it.startsWith("delete") })
        assertEquals(library, env.store.peek())
    }

    @Test fun failedDeleteLeavesOrphanThatNextSaveCleans() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        env.keys.failDeletes = true
        val next = library.retire(LoopFixtures.loopId, PastReason.Left, BASE + 600_000)
        env.store.save(next)
        assertEquals(next, env.store.load())
        assertTrue(LoopFixtures.loopId.hex in env.keys.accounts())
        env.keys.failDeletes = false; env.store.save(next)
        assertFalse(LoopFixtures.loopId.hex in env.keys.accounts())
    }

    @Test fun savingUnchangedSecretsOnlyReplacesIndex() {
        val env = Env(); val library = storeLibrary(); env.store.save(library); env.calls.clear()
        env.keys.failWrites = true
        val edited = library.active!!.loop.also { it.config = it.config.edited(NodeId(9u), name = "EDITED") }
        val next = library.update(edited).noteMembers(listOf("EVE"), edited.loopId)
        env.store.save(next)
        assertEquals(listOf("index"), env.calls)
        assertEquals(next, env.store.load())
    }

    @Test fun definitelyMissingKeyDropsOnlyItsLoopAndRepairsInvalidActiveId() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        env.keys.items.remove(library.activeId!!.hex)
        val loaded = env.store.load()
        assertEquals(listOf(LoopFixtures.loopId, storeLoop(64, "HOME", 4u).loopId), loaded.saved.map { it.loop.loopId })
        assertNull(loaded.activeId)
        assertEquals(library.past, loaded.past)
        assertEquals(loaded, env.store.load())
    }

    @Test fun transientRootReadAndUnreadableIndexAreErrorsWithoutRepairOrDeletes() {
        val env = Env(); val library = storeLibrary(); env.store.save(library); env.calls.clear()
        env.keys.failRead = true
        assertThrows(IOException::class.java) { env.store.load() }
        assertTrue(env.calls.isEmpty())
        env.keys.failRead = false; env.files.failRead = true
        assertThrows(IOException::class.java) { env.store.load() }
        assertTrue(env.calls.isEmpty())
        env.files.failRead = false
        assertEquals(library, env.store.load())
    }

    @Test fun peekNeverRepairsButLoadRepairsOnlyAfterAllReadsSucceed() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        val before = env.files.bytes!!.copyOf(); env.keys.items.remove(library.activeId!!.hex)
        val peeked = env.store.peek()
        assertNull(peeked.activeId)
        assertArrayEquals(before, env.files.bytes)
        assertEquals(peeked, env.store.load())
        assertFalse(before.contentEquals(env.files.bytes))
    }

    @Test fun missingKeyFollowedByTransientFailureCannotCommitPartialRepair() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        val before = env.files.bytes!!.copyOf()
        env.keys.items.remove(LoopFixtures.loopId.hex)
        env.keys.unavailable += library.activeId!!.hex
        assertThrows(LoopKeyUnavailableException::class.java) { env.store.load() }
        assertArrayEquals(before, env.files.bytes)
    }

    @Test fun endedTombstonesSurviveHistoryRemovalAndRelaunchAndOldIndexes() {
        val env = Env(); val library = storeLibrary(); val ended = library.past.single().loopId
        env.store.save(library.removePast(ended))
        assertTrue(env.store.load().hasEnded(ended))
        assertTrue(env.store.load().past.isEmpty())
        env.store.save(library)
        val json = JsonParser.parseString(env.files.bytes!!.decodeToString()).asJsonObject
        json.remove("endedLoopIds"); env.files.bytes = json.toString().encodeToByteArray()
        assertTrue(env.store.load().hasEnded(ended))
    }

    @Test fun combinedLegacyRecordSplitsOnlyAfterSigningSeedIsStored() {
        val env = Env(); val loop = storeLoop(32, "TREK DAY", 3u)
        val library = LoopLibrary().add(loop, BASE); env.store.save(library)
        env.keys.items.remove(loop.loopId.hex + ".starter")
        env.keys.items[loop.loopId.hex] = loop.keyData + loop.signingKey!!
        val loaded = env.store.load(); assertTrue(loaded.active!!.loop.isStarter)
        env.calls.clear(); env.store.save(loaded)
        assertEquals(listOf("write ${loop.loopId.hex}.starter", "write ${loop.loopId.hex}", "index"), env.calls)
        assertArrayEquals(loop.keyData, env.keys.items[loop.loopId.hex])
        assertArrayEquals(loop.signingKey, env.keys.items[loop.loopId.hex + ".starter"])
        assertEquals(library, env.store.load())
    }

    @Test fun lockedSigningMigrationKeepsExistingCombinedRecordUntilUnlocked() {
        val env = Env(); val loop = storeLoop(32, "TREK DAY", 3u)
        env.store.save(LoopLibrary().add(loop, BASE))
        env.keys.items.remove(loop.loopId.hex + ".starter")
        val combined = loop.keyData + loop.signingKey!!; env.keys.items[loop.loopId.hex] = combined
        env.keys.unavailable += loop.loopId.hex + ".starter"
        val loaded = env.store.load(); assertTrue(loaded.active!!.loop.isStarter)
        env.store.save(loaded)
        assertArrayEquals(combined, env.keys.items[loop.loopId.hex])
        env.keys.unavailable.clear(); env.store.save(loaded)
        assertArrayEquals(loop.keyData, env.keys.items[loop.loopId.hex])
        assertArrayEquals(loop.signingKey, env.keys.items[loop.loopId.hex + ".starter"])
    }

    @Test fun unavailableSigningSeedKeepsLoopAndItsAccountAcrossLockedSave() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        val signing = library.activeId!!.hex + ".starter"; env.keys.unavailable += signing
        val loaded = env.store.load()
        assertEquals(library.saved.size, loaded.saved.size)
        assertFalse(loaded.active!!.loop.isStarter)
        env.calls.clear(); env.store.save(loaded)
        assertTrue(env.calls.none { it.startsWith("delete") || it.startsWith("write") })
        env.keys.unavailable.clear(); assertEquals(library, env.store.load())
    }

    @Test fun saveLoadedUnlockedThenLockedDoesNotRewriteEitherSecretOrCreateCombinedBlob() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        env.keys.unavailable += library.saved.filter { it.loop.isStarter }.map { it.loop.loopId.hex + ".starter" }
        env.calls.clear(); env.store.save(library.noteMembers(listOf("EVE"), library.activeId!!))
        assertEquals(listOf("index"), env.calls)
        assertEquals(32, env.keys.items[library.activeId!!.hex]!!.size)
    }

    @Test fun freshSigningWriteFailureNeverCreatesCombinedAndroidRecordOrCommitsIndex() {
        val env = Env(); val loop = storeLoop(32, "TREK DAY", 3u)
        env.keys.unavailable += loop.loopId.hex + ".starter"
        assertThrows(LoopKeyUnavailableException::class.java) { env.store.save(LoopLibrary().add(loop, BASE)) }
        assertNull(env.files.bytes)
        assertTrue(env.keys.items.isEmpty())
    }

    @Test fun corruptRootOrEncryptedBlobThrowsWithoutDroppingLibrary() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        val before = env.files.bytes!!.copyOf(); val account = library.activeId!!.hex
        env.keys.items[account] = ByteArray(31)
        assertThrows(LoopKeyCorruptException::class.java) { env.store.load() }
        assertArrayEquals(before, env.files.bytes)
        env.keys.items[account] = library.active!!.loop.keyData; env.keys.corrupt += account
        assertThrows(LoopKeyCorruptException::class.java) { env.store.load() }
        assertArrayEquals(before, env.files.bytes)
        env.keys.corrupt.clear(); env.keys.corrupt += account + ".starter"
        assertThrows(LoopKeyCorruptException::class.java) { env.store.load() }
    }

    @Test fun wrongOrMalformedSigningSeedIsNeverInstalled() {
        val env = Env(); val loop = storeLoop(32, "TREK DAY", 3u); env.store.save(LoopLibrary().add(loop, BASE))
        for (seed in listOf(ByteArray(32) { 7 }, ByteArray(31))) {
            env.keys.items[loop.loopId.hex + ".starter"] = seed
            assertFalse(env.store.load().active!!.loop.isStarter)
        }
    }

    @Test fun failedAccountListingOnlyDefersOrphanCleanupAfterCommittedIndex() {
        val env = Env(); val library = storeLibrary(); env.store.save(library)
        env.keys.failAccounts = true
        val next = library.retire(LoopFixtures.loopId, PastReason.Left, BASE)
        env.store.save(next)
        assertEquals(next, env.store.load())
        env.keys.failAccounts = false; env.store.save(next)
        assertFalse(LoopFixtures.loopId.hex in env.keys.accounts())
    }

    @Test fun sameIdRootOrSigningIdentityReplacementIsRejectedBeforeAnyWrite() {
        val env = Env(); val loop = storeLoop(32, "TREK DAY", 3u)
        val library = LoopLibrary().add(loop, BASE); env.store.save(library); env.calls.clear()
        val changed = Loop(loop.loopId, ByteArray(32) { 3 }, loop.config, loop.starter, loop.signingKey)
        assertThrows(LoopKeyCorruptException::class.java) { env.store.save(library.update(changed)) }
        val other = storeLoop(64, "OTHER", 8u)
        val changedStarter = Loop(loop.loopId, loop.keyData, loop.config, other.starter, other.signingKey)
        assertThrows(LoopKeyCorruptException::class.java) { env.store.save(library.update(changedStarter)) }
        assertTrue(env.calls.isEmpty()); assertEquals(library, env.store.load())
    }

    @Test fun nioAdapterAtomicallyReplacesIndexAndOnlyMissingFileMeansNoIndex() {
        val directory = Files.createTempDirectory("entercom-loop-store")
        try {
            val path = directory.resolve("nested/loops.json"); val files = NioLoopFiles(path)
            assertNull(files.readIndex())
            files.replaceIndex(byteArrayOf(1, 2)); assertArrayEquals(byteArrayOf(1, 2), files.readIndex())
            files.replaceIndex(byteArrayOf(3)); assertArrayEquals(byteArrayOf(3), files.readIndex())
            Files.list(path.parent).use { assertEquals(listOf(path), it.toList()) }
            assertThrows(IOException::class.java) { NioLoopFiles(path.parent).readIndex() }
        } finally { directory.toFile().deleteRecursively() }
    }

    private class Env {
        val calls = mutableListOf<String>()
        val files = RecordingLoopFiles(calls)
        val keys = RecordingLoopKeys(calls)
        val store: FileLoopStore get() = FileLoopStore(files, keys)
    }

}

internal class RecordingLoopFiles(val calls: MutableList<String> = mutableListOf()) : LoopFiles {
    var bytes: ByteArray? = null
    var failRead = false
    var failReplace = false
    override fun readIndex(): ByteArray? {
        if (failRead) throw IOException("index read failed")
        return bytes?.copyOf()
    }
    override fun replaceIndex(bytes: ByteArray) {
        if (failReplace) throw IOException("index replace failed")
        calls += "index"
        this.bytes = bytes.copyOf()
    }
}

internal class RecordingLoopKeys(val calls: MutableList<String> = mutableListOf()) : LoopKeyStorage {
    val items = linkedMapOf<String, ByteArray>()
    val accessibility = mutableMapOf<String, KeyAccessibility>()
    val unavailable = mutableSetOf<String>()
    val corrupt = mutableSetOf<String>()
    var failRead = false
    var failWrites = false
    var failDeletes = false
    var failAccounts = false
    override fun read(account: String): ByteArray? {
        if (account in corrupt) throw LoopKeyCorruptException("bad authenticated blob")
        if (account in unavailable) throw LoopKeyUnavailableException("locked")
        if (failRead) throw IOException("key read failed")
        return items[account]?.copyOf()
    }
    override fun write(account: String, bytes: ByteArray, accessibility: KeyAccessibility) {
        if (failWrites || account in unavailable) throw LoopKeyUnavailableException("write unavailable")
        calls += "write $account"
        items[account] = bytes.copyOf()
        this.accessibility[account] = accessibility
    }
    override fun delete(account: String) {
        if (failDeletes) throw IOException("delete failed")
        calls += "delete $account"
        items.remove(account)
    }
    override fun accounts(): Set<String> {
        if (failAccounts) throw IOException("listing failed")
        return items.keys.toSet()
    }
}

internal const val BASE = 1_760_000_000_123L
internal fun storeLoop(offset: Int, name: String, node: ULong): Loop {
    val seed = ByteArray(32) { (offset + it).toByte() }
    return Loop(LoopId.of(ByteArray(16) { (offset + it).toByte() })!!, ByteArray(32) { (offset + 0x80 + it).toByte() },
        LoopConfig(name, when (node) { 3uL -> LoopTemplate.TREK; 4uL -> LoopTemplate.HOME; else -> LoopTemplate.RIDE }, 1u, NodeId(node)),
        LoopStarter(Loop.publicKeyFor(seed), NodeId(node), when (node) { 3uL -> "BO"; 5uL -> "DI"; else -> "CY" }, BASE.toULong()), seed)
}
internal fun storeLibrary(): LoopLibrary {
    val trek = storeLoop(32, "TREK DAY", 3u); val home = storeLoop(64, "HOME", 4u); val old = storeLoop(96, "OLD", 5u)
    return LoopLibrary().add(LoopFixtures.memberLoop, BASE).noteMembers(listOf("ANA", "BO"), LoopFixtures.loopId)
        .noteNodes(listOf(NodeId(11u), NodeId(12u)), LoopFixtures.loopId)
        .add(trek, BASE + 60_000).add(home, BASE + 120_000).activate(trek.loopId, BASE + 180_000)
        .add(old, BASE + 200_000).retire(old.loopId, PastReason.EndedBy("DI"), BASE + 240_000).activate(trek.loopId, BASE + 250_000)
}
