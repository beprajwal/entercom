package com.beprajwal.entercom.loop

import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException

/** Blocking IO; the coordinator serializes calls on its IO lane. */
interface LoopStore {
    fun load(): LoopLibrary
    fun peek(): LoopLibrary
    fun save(library: LoopLibrary)
}

enum class KeyAccessibility { AFTER_FIRST_UNLOCK, WHEN_UNLOCKED }

interface LoopKeyStorage {
    /** Null means definite absence; unavailable and corrupt items throw distinct errors. */
    fun read(account: String): ByteArray?
    fun write(account: String, bytes: ByteArray, accessibility: KeyAccessibility)
    fun delete(account: String)
    fun accounts(): Set<String>
}

class LoopKeyUnavailableException(message: String = "Loop key unavailable", cause: Throwable? = null) : Exception(message, cause)
class LoopKeyCorruptException(message: String = "Loop key corrupt", cause: Throwable? = null) : Exception(message, cause)

interface LoopFiles {
    fun readIndex(): ByteArray?
    fun replaceIndex(bytes: ByteArray)
}

/** A preview/test store; library values already detach mutable model records. */
class InMemoryLoopStore(private var library: LoopLibrary = LoopLibrary()) : LoopStore {
    @Synchronized override fun load(): LoopLibrary = library
    @Synchronized override fun peek(): LoopLibrary = library
    @Synchronized override fun save(library: LoopLibrary) { this.library = library }
}

/**
 * Key-first commit: a failed precommit never removes an old referenced secret.
 * Root keys and an established starter identity cannot rotate under one loop ID.
 * Callers serialize cross-instance IO; peek is strictly read-only.
 */
class FileLoopStore(private val files: LoopFiles, private val keys: LoopKeyStorage) : LoopStore {
    @Synchronized override fun load(): LoopLibrary = read(repair = true)
    @Synchronized override fun peek(): LoopLibrary = read(repair = false)

    private fun read(repair: Boolean): LoopLibrary {
        val bytes = files.readIndex() ?: return LoopLibrary()
        val index = LoopIndex.decode(bytes)
        val saved = index.saved.mapNotNull { record ->
            val root = keys.read(record.loopId.hex) ?: return@mapNotNull null
            checkRoot(root)
            val separate = if (record.starter != null) readSigning(record.loopId.hex + ".starter").bytes else null
            val seed = if (root.size == 64) root.copyOfRange(32, 64) else separate
            val signing = seed?.takeIf { it.size == 32 && record.starter != null &&
                Crypto.constantTimeEquals(Loop.publicKeyFor(it), record.starter.publicKey) }
            SavedLoop(Loop(record.loopId, root.copyOf(32), record.config, record.starter, signing),
                record.joinedAtMillis, record.lastOnAirMillis, record.membersSeen, record.nodesSeen)
        }
        val library = LoopLibrary(saved, index.activeLoopId, index.past, index.endedLoopIds)
        // Do not repair a partial read: all index/key decoding must have succeeded first.
        if (repair && saved.size != index.saved.size) files.replaceIndex(LoopIndex.encode(library))
        return library
    }

    private data class SigningRead(val bytes: ByteArray?, val unavailable: LoopKeyUnavailableException? = null)
    private data class Prepared(val entry: SavedLoop, val existing: ByteArray?, val signing: SigningRead, val previouslySaved: Boolean)

    private fun readSigning(account: String): SigningRead = try { SigningRead(keys.read(account)) }
        catch (unavailable: LoopKeyUnavailableException) { SigningRead(null, unavailable) }

    @Synchronized override fun save(library: LoopLibrary) {
        val old = files.readIndex()?.let(LoopIndex::decode)
        val oldRecords = old?.saved?.associateBy { it.loopId }.orEmpty()
        // Preflight every existing identity/read before writing any account.
        val prepared = library.saved.map { entry ->
            val loop = entry.loop
            val previous = oldRecords[loop.loopId]
            val existing = keys.read(loop.loopId.hex)
            existing?.let(::checkRoot)
            if (previous != null && existing != null && !Crypto.constantTimeEquals(existing.copyOf(32), loop.keyData))
                throw LoopKeyCorruptException("A saved loop's root key cannot change under its ID")
            if (previous?.starter != null && previous.starter != loop.starter)
                throw LoopKeyCorruptException("A saved loop's starter identity cannot change")
            val signing = if (loop.starter != null) readSigning(loop.loopId.hex + ".starter") else SigningRead(null)
            if (previous != null && loop.signingKey != null && signing.bytes != null &&
                !Crypto.constantTimeEquals(loop.signingKey!!, signing.bytes))
                throw LoopKeyCorruptException("A saved signing identity cannot be overwritten")
            Prepared(entry, existing, signing, previous != null)
        }
        for ((entry, existing, signing, previouslySaved) in prepared) {
            val loop = entry.loop
            val account = loop.loopId.hex
            val seed = loop.signingKey
            var preserveCombined = existing?.size == 64 && seed == null
            if (seed != null) {
                if (signing.unavailable != null) {
                    // A locked item may already exist. Keep it; never create a combined record.
                    if (!previouslySaved && existing?.size != 64) throw signing.unavailable
                    preserveCombined = existing?.size == 64
                } else if (signing.bytes == null || !Crypto.constantTimeEquals(signing.bytes, seed)) {
                    try {
                        keys.write(account + ".starter", seed, KeyAccessibility.WHEN_UNLOCKED)
                    } catch (unavailable: LoopKeyUnavailableException) {
                        if (existing?.size == 64 && Crypto.constantTimeEquals(existing.copyOfRange(32, 64), seed))
                            preserveCombined = true
                        else throw unavailable
                    }
                }
            }
            if (!preserveCombined && (existing == null || !Crypto.constantTimeEquals(existing, loop.keyData)))
                keys.write(account, loop.keyData, KeyAccessibility.AFTER_FIRST_UNLOCK)
        }
        files.replaceIndex(LoopIndex.encode(library))
        // The new index is committed. Cleanup failures merely leave unreferenced accounts.
        val keep = library.saved.flatMap { listOf(it.loop.loopId.hex, it.loop.loopId.hex + ".starter") }.toSet()
        val accounts = try { keys.accounts() } catch (_: Exception) { emptySet() }
        for (account in accounts - keep) try { keys.delete(account) } catch (_: Exception) { /* Retry next save. */ }
    }

    private fun checkRoot(bytes: ByteArray) {
        if (bytes.size != 32 && bytes.size != 64) throw LoopKeyCorruptException("A loop secret must be 32 bytes (64 only for a legacy combined record)")
    }
}

/** Same-directory replacement; only an unsupported atomic move permits the non-atomic fallback. */
class NioLoopFiles(private val indexPath: Path) : LoopFiles {
    override fun readIndex(): ByteArray? = try { Files.readAllBytes(indexPath) } catch (_: NoSuchFileException) { null }

    override fun replaceIndex(bytes: ByteArray) {
        val target = indexPath.toAbsolutePath()
        val directory = target.parent
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, ".loops-", ".tmp")
        try {
            Files.write(temporary, bytes)
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { Files.deleteIfExists(temporary) }
    }
}
