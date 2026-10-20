package com.beprajwal.entercom.app.storage

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.beprajwal.entercom.loop.KeyAccessibility
import com.beprajwal.entercom.loop.LoopKeyCorruptException
import com.beprajwal.entercom.loop.LoopKeyStorage
import com.beprajwal.entercom.loop.LoopKeyUnavailableException
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device wrapping keys stay in AndroidKeyStore; only ciphertext reaches app files. */
internal interface WrappingKeyProvider {
    fun read(alias: String): SecretKey?
    fun create(alias: String, unlockedRequired: Boolean): SecretKey
}

class KeystoreLoopKeys internal constructor(
    private val directory: Path,
    private val provider: WrappingKeyProvider,
    private val sdk: Int,
    private val isDeviceLocked: () -> Boolean,
    private val replaceBlob: (Path, ByteArray) -> Unit = ::replaceKeyBlob,
) : LoopKeyStorage {
    constructor(context: Context) : this(
        context.noBackupFilesDir.toPath().resolve("loop-keys"), AndroidWrappingKeys(), Build.VERSION.SDK_INT,
        { context.getSystemService(KeyguardManager::class.java).isDeviceLocked },
    )

    override fun read(account: String): ByteArray? {
        val path = path(account)
        val blob = try { Files.readAllBytes(path) } catch (_: NoSuchFileException) {
            return null
        } catch (failure: IOException) { throw LoopKeyUnavailableException("Cannot read loop key", failure) }
        val mode = validateBlob(account, blob)
        guardUnlocked(account)
        val key = wrappingKey(mode, allowCreate = false)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(2, 14)))
            cipher.updateAAD(aad(account, mode))
            cipher.doFinal(blob, 14, blob.size - 14)
        } catch (failure: BadPaddingException) {
            throw LoopKeyCorruptException("Loop key authentication failed", failure)
        } catch (failure: java.security.GeneralSecurityException) {
            throw LoopKeyUnavailableException("Cannot unwrap loop key", failure)
        }
    }

    override fun write(account: String, bytes: ByteArray, accessibility: KeyAccessibility) {
        val path = path(account)
        require(bytes.size == 32) { "new loop secrets are 32 bytes" }
        val starter = account.endsWith(".starter")
        require((accessibility == KeyAccessibility.WHEN_UNLOCKED) == starter)
        guardUnlocked(account)
        Files.createDirectories(directory)
        val stored = storedModes()
        // The ordinary wrapper is established only for a fresh store. A missing
        // alias beside any old ciphertext is a recovery error, never a fresh key.
        wrappingKey(0, allowCreate = stored.isEmpty())
        val mode = if (starter && sdk >= 35) 1 else 0
        val key = wrappingKey(mode, allowCreate = if (mode == 0) stored.isEmpty() else 1 !in stored)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // AndroidKeyStore generates the fresh GCM nonce itself (randomized encryption).
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val nonce = cipher.iv
        check(nonce.size == 12) { "AES-GCM must use a 12-byte nonce" }
        cipher.updateAAD(aad(account, mode))
        val ciphertext = cipher.doFinal(bytes)
        replaceBlob(path, byteArrayOf(1, mode.toByte()) + nonce + ciphertext)
    }

    override fun delete(account: String) { Files.deleteIfExists(path(account)) }

    override fun accounts(): Set<String> {
        val files = try { Files.list(directory) } catch (_: NoSuchFileException) { return emptySet() }
        return files.use { stream ->
            stream.iterator().asSequence().map { it.fileName.toString() }.filter { it.endsWith(".key") }
                .map { it.removeSuffix(".key") }.filter { ACCOUNT.matches(it) }.toSet()
        }
    }

    private fun storedModes(): Set<Int> = accounts().mapTo(mutableSetOf()) { account ->
        val blob = try { Files.readAllBytes(path(account)) } catch (failure: IOException) {
            throw LoopKeyUnavailableException("Cannot inspect existing key", failure)
        }
        validateBlob(account, blob)
    }

    private fun guardUnlocked(account: String) {
        if (account.endsWith(".starter") && isDeviceLocked()) throw LoopKeyUnavailableException("Unlock the phone to use its starter key")
    }

    private fun wrappingKey(mode: Int, allowCreate: Boolean): SecretKey {
        val alias = if (mode == 1) STARTER_ALIAS else LOOP_ALIAS
        return try {
            provider.read(alias) ?: if (allowCreate) provider.create(alias, mode == 1)
            else throw LoopKeyUnavailableException("Wrapping key missing; existing secrets preserved")
        } catch (failure: LoopKeyUnavailableException) {
            throw failure
        } catch (failure: Exception) {
            throw LoopKeyUnavailableException("Wrapping key unavailable", failure)
        }
    }

    private fun validateBlob(account: String, blob: ByteArray): Int {
        if (blob.size < 30 || blob[0].toInt() != 1) throw LoopKeyCorruptException("Unknown or truncated loop key blob")
        val mode = blob[1].toInt()
        if (mode !in 0..1 || mode == 1 && !account.endsWith(".starter")) throw LoopKeyCorruptException("Invalid loop key wrapping mode")
        return mode
    }
    private fun path(account: String): Path {
        require(ACCOUNT.matches(account)) { "invalid loop key account" }
        return directory.resolve("$account.key")
    }
    private fun aad(account: String, mode: Int) = byteArrayOf(1, mode.toByte()) + account.toByteArray(Charsets.UTF_8)

    companion object {
        internal const val LOOP_ALIAS = "entercom.loop.wrap.v1"
        internal const val STARTER_ALIAS = "entercom.starter.wrap.v1"
        private val ACCOUNT = Regex("[0-9a-f]{32}(\\.starter)?")
    }
}

internal class AndroidWrappingKeys(private val aliasPrefix: String = "") : WrappingKeyProvider {
    private fun store(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override fun read(alias: String): SecretKey? {
        val keyStore = store()
        if (!keyStore.containsAlias(aliasPrefix + alias)) return null
        return keyStore.getKey(aliasPrefix + alias, null) as? SecretKey
            ?: throw LoopKeyUnavailableException("Stored wrapping alias is not a secret key")
    }
    override fun create(alias: String, unlockedRequired: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(aliasPrefix + alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .setUnlockedDeviceRequired(unlockedRequired).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run { init(spec); generateKey() }
    }
}

private fun replaceKeyBlob(path: Path, bytes: ByteArray) {
    val temporary = Files.createTempFile(path.parent, ".loop-key-", ".tmp")
    try {
        Files.write(temporary, bytes)
        try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING) }
    } finally {
        try { Files.deleteIfExists(temporary) } catch (_: IOException) { /* An unreferenced temporary file is harmless. */ }
    }
}
