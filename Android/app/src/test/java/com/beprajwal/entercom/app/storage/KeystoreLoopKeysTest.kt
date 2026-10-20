package com.beprajwal.entercom.app.storage

import com.beprajwal.entercom.loop.KeyAccessibility
import com.beprajwal.entercom.loop.LoopKeyUnavailableException
import com.beprajwal.entercom.loop.LoopKeyCorruptException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class KeystoreLoopKeysTest {
    @get:Rule val temp = TemporaryFolder()
    private val account = "01".repeat(16)
    private val seedAccount get() = "$account.starter"
    private val bytes = ByteArray(32) { it.toByte() }
    private class Provider : WrappingKeyProvider {
        val keys = mutableMapOf<String, SecretKey>()
        val created = mutableListOf<Pair<String, Boolean>>()
        var readError: Exception? = null
        override fun read(alias: String): SecretKey? { readError?.let { throw it }; return keys[alias] }
        override fun create(alias: String, unlockedRequired: Boolean): SecretKey {
            created += alias to unlockedRequired
            return SecretKeySpec(ByteArray(32) { (created.size + it).toByte() }, "AES").also { keys[alias] = it }
        }
    }
    private fun directory(): Path = temp.newFolder().toPath()
    private fun storage(dir: Path, provider: Provider = Provider(), sdk: Int = 35, locked: () -> Boolean = { false }) =
        KeystoreLoopKeys(dir, provider, sdk, locked)

    @Test fun roundtripUsesVersionedCiphertextFreshNonceAndAccountAad() {
        val dir = directory(); val provider = Provider(); val keys = storage(dir, provider)
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        val first = Files.readAllBytes(dir.resolve("$account.key"))
        assertEquals(1, first[0].toInt()); assertEquals(0, first[1].toInt())
        assertEquals(62, first.size)
        assertArrayEquals(bytes, keys.read(account))
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        assertFalse(first.contentEquals(Files.readAllBytes(dir.resolve("$account.key"))))
        val other = "02".repeat(16)
        Files.copy(dir.resolve("$account.key"), dir.resolve("$other.key"))
        assertThrows(LoopKeyCorruptException::class.java) { keys.read(other) }
        assertTrue(Files.exists(dir.resolve("$other.key")))
        assertEquals(listOf(KeystoreLoopKeys.LOOP_ALIAS to false), provider.created)
    }
    @Test fun api35StarterUsesDistinctUnlockedWrapper() {
        val dir = directory(); val provider = Provider(); val keys = storage(dir, provider)
        keys.write(seedAccount, bytes, KeyAccessibility.WHEN_UNLOCKED)
        val blob = Files.readAllBytes(dir.resolve("$seedAccount.key"))
        assertEquals(1, blob[1].toInt())
        assertEquals(listOf(KeystoreLoopKeys.LOOP_ALIAS to false, KeystoreLoopKeys.STARTER_ALIAS to true), provider.created)
        assertArrayEquals(bytes, keys.read(seedAccount))
    }
    @Test fun api33And34StarterUsesOrdinaryWrapperAndApplicationUnlockGuard() {
        for (sdk in listOf(33, 34)) {
            var locked = false
            val dir = directory(); val provider = Provider(); val keys = storage(dir, provider, sdk) { locked }
            keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
            keys.write(seedAccount, bytes, KeyAccessibility.WHEN_UNLOCKED)
            assertEquals(0, Files.readAllBytes(dir.resolve("$seedAccount.key"))[1].toInt())
            assertEquals(listOf(KeystoreLoopKeys.LOOP_ALIAS to false), provider.created)
            locked = true
            assertThrows(Exception::class.java) { keys.read(seedAccount) }
            assertThrows(Exception::class.java) { keys.write(seedAccount, bytes, KeyAccessibility.WHEN_UNLOCKED) }
            assertArrayEquals(bytes, keys.read(account))
            locked = false; assertArrayEquals(bytes, keys.read(seedAccount))
        }
    }
    @Test fun legacySigningBlobRetainsOriginalModeAfterOsUpgradeAndIsStillGuarded() {
        val dir = directory(); val provider = Provider()
        storage(dir, provider, 34).write(seedAccount, bytes, KeyAccessibility.WHEN_UNLOCKED)
        assertArrayEquals(bytes, storage(dir, provider, 35).read(seedAccount))
        assertThrows(Exception::class.java) { storage(dir, provider, 35) { true }.read(seedAccount) }
        assertFalse(provider.keys.containsKey(KeystoreLoopKeys.STARTER_ALIAS))
    }
    @Test fun missingFileAloneReturnsNullAndTransientErrorsPreserveCiphertext() {
        val dir = directory(); val provider = Provider(); val keys = storage(dir, provider)
        assertNull(keys.read(account))
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        val original = Files.readAllBytes(dir.resolve("$account.key"))
        provider.readError = IOException("Keystore temporarily unavailable")
        assertThrows(LoopKeyUnavailableException::class.java) { keys.read(account) }
        assertThrows(LoopKeyUnavailableException::class.java) { keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK) }
        assertArrayEquals(original, Files.readAllBytes(dir.resolve("$account.key")))
    }
    @Test fun missingWrappingKeyNeverRegeneratesWhenDependentCiphertextExists() {
        val dir = directory(); val provider = Provider(); val keys = storage(dir, provider)
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        val original = Files.readAllBytes(dir.resolve("$account.key"))
        provider.keys.clear()
        assertThrows(Exception::class.java) { keys.read(account) }
        assertThrows(Exception::class.java) { keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK) }
        assertThrows(Exception::class.java) { keys.write("02".repeat(16), bytes, KeyAccessibility.AFTER_FIRST_UNLOCK) }
        assertArrayEquals(original, Files.readAllBytes(dir.resolve("$account.key")))
        assertEquals(1, provider.created.size)
    }
    @Test fun malformedModeVersionTruncationAndTamperingAreErrorsWithoutDeletion() {
        val dir = directory(); val provider = Provider(); val keys = storage(dir, provider)
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        val good = Files.readAllBytes(dir.resolve("$account.key"))
        val malformed = listOf(good.copyOf().also { it[0] = 2 }, good.copyOf().also { it[1] = 2 },
            good.copyOf().also { it[1] = 1 }, good.copyOf(15), good.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() })
        for (bad in malformed) {
            Files.write(dir.resolve("$account.key"), bad)
            assertThrows(LoopKeyCorruptException::class.java) { keys.read(account) }
            assertArrayEquals(bad, Files.readAllBytes(dir.resolve("$account.key")))
        }
    }
    @Test fun failedAtomicReplacementKeepsPreviousBlobAndKey() {
        val dir = directory(); val provider = Provider(); val keys = storage(dir, provider)
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        val original = Files.readAllBytes(dir.resolve("$account.key"))
        val failing = KeystoreLoopKeys(dir, provider, 35, { false }, replaceBlob = { _, _ -> throw IOException("disk full") })
        assertThrows(IOException::class.java) { failing.write(account, ByteArray(32) { 9 }, KeyAccessibility.AFTER_FIRST_UNLOCK) }
        assertArrayEquals(original, Files.readAllBytes(dir.resolve("$account.key")))
        assertArrayEquals(bytes, keys.read(account))
    }
    @Test fun accountsAndDeletionAddressOnlyValidatedBlobNames() {
        val dir = directory(); val keys = storage(dir)
        keys.write(account, bytes, KeyAccessibility.AFTER_FIRST_UNLOCK)
        keys.write(seedAccount, bytes, KeyAccessibility.WHEN_UNLOCKED)
        Files.write(dir.resolve("pending.tmp"), byteArrayOf(1))
        assertEquals(setOf(account, seedAccount), keys.accounts())
        assertThrows(IllegalArgumentException::class.java) { keys.read("../escape") }
        keys.delete(account); keys.delete(account)
        assertNull(keys.read(account)); assertEquals(setOf(seedAccount), keys.accounts())
        assertTrue(Files.exists(dir.resolve("pending.tmp")))
    }
}
