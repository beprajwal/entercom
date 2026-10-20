package com.beprajwal.entercom.app.storage

import android.app.KeyguardManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.beprajwal.entercom.loop.KeyAccessibility
import com.beprajwal.entercom.loop.LoopKeyUnavailableException
import java.nio.file.Files
import java.security.KeyStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explicit hardware probes: run individual methods at the stated lock/reboot stage.
 * These use synthetic data, isolated files and namespaced aliases; never live loop keys.
 * APK compilation is not evidence that lock, reboot or key loss passed on a device.
 */
@RunWith(AndroidJUnit4::class)
class LoopStoreDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = context.noBackupFilesDir.toPath().resolve("loop-store-device-probe")
    private val account = "e1".repeat(16)
    private val seedAccount = "$account.starter"
    private val payload = ByteArray(32) { it.toByte() }
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private fun keys() = KeystoreLoopKeys(directory, AndroidWrappingKeys(PREFIX), Build.VERSION.SDK_INT, { keyguard.isDeviceLocked })

    @Test fun writesSyntheticKeysBeforeManualLockOrReboot() {
        assertFalse("Run before locking the device", keyguard.isDeviceLocked)
        keys().write(account, payload, KeyAccessibility.AFTER_FIRST_UNLOCK)
        keys().write(seedAccount, payload, KeyAccessibility.WHEN_UNLOCKED)
        assertArrayEquals(payload, keys().read(account))
        assertArrayEquals(payload, keys().read(seedAccount))
    }

    @Test fun ordinaryKeyWorksWhileLockedButStarterDoesNot() {
        assertTrue("Run this method after locking the device", keyguard.isDeviceLocked)
        assertArrayEquals(payload, keys().read(account))
        assertThrows(LoopKeyUnavailableException::class.java) { keys().read(seedAccount) }
        assertTrue(Files.exists(directory.resolve("$seedAccount.key")))
    }

    @Test fun bothKeysReturnAfterUnlockIncludingAfterReboot() {
        assertFalse("Run after first unlock, including after reboot", keyguard.isDeviceLocked)
        assertArrayEquals(payload, keys().read(account))
        assertArrayEquals(payload, keys().read(seedAccount))
    }

    @Test fun missingWrappingAliasPreservesCiphertextInsteadOfRegenerating() {
        val isolated = context.noBackupFilesDir.toPath().resolve("loop-store-loss-probe")
        val prefix = "entercom.test.loss."
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        // A rerun may retain the intentionally unreadable previous probe; remove only test files.
        if (Files.exists(isolated.resolve("$account.key"))) Files.delete(isolated.resolve("$account.key"))
        val keys = KeystoreLoopKeys(isolated, AndroidWrappingKeys(prefix), Build.VERSION.SDK_INT, { keyguard.isDeviceLocked })
        keys.write(account, payload, KeyAccessibility.AFTER_FIRST_UNLOCK)
        val original = Files.readAllBytes(isolated.resolve("$account.key"))
        store.deleteEntry(prefix + KeystoreLoopKeys.LOOP_ALIAS)
        assertThrows(LoopKeyUnavailableException::class.java) { keys.read(account) }
        assertThrows(LoopKeyUnavailableException::class.java) { keys.write(account, payload, KeyAccessibility.AFTER_FIRST_UNLOCK) }
        assertArrayEquals(original, Files.readAllBytes(isolated.resolve("$account.key")))
        assertFalse(store.containsAlias(prefix + KeystoreLoopKeys.LOOP_ALIAS))
    }
    companion object { private const val PREFIX = "entercom.test.lock." }
}
