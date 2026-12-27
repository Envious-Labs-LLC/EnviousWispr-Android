package com.envi.wispr.providers

import android.content.Context
import android.security.KeyStoreException as AndroidKeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.envi.wispr.debug.DebugLogger
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.Key
import java.security.KeyStore
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Thrown by [AndroidKeystoreSecretStore] only when a stored secret is confirmed permanently unreadable
 * (malformed v1 payload, GCM authentication failure, or confirmed alias absence/corruption/permanent
 * invalidation), never for transient Keystore service, binder, or storage I/O failures.
 */
internal class UnreadableProviderSecretException(message: String, cause: Throwable? = null) :
    GeneralSecurityException(message, cause)

/** Stores only encrypted blobs in the app's no-backup directory. Plaintext never enters preferences or logs. */
internal class AndroidKeystoreSecretStore(context: Context) : SecretStore {
    private val file: File = File(context.applicationContext.noBackupFilesDir, "provider-secrets.v1")
    // All instances in the process share the same file and Keystore alias.
    private val lock = processLock

    /**
     * Two locks, because two things read this file: every instance in THIS process (the monitor) and the
     * `:polish` process, which reads the key at request time while the main process may be replacing it
     * (the file lock). Without the second, a write's temp file could be deleted by the other process's
     * `recoverFiles` mid-save, failing the save or leaving the engine without a key (#69 code review).
     */
    private inline fun <T> withStorageLock(action: () -> T): T = synchronized(lock) {
        RandomAccessFile(lockFile(), "rw").channel.use { channel ->
            val fileLock = channel.lock()
            try {
                action()
            } finally {
                fileLock.release()
            }
        }
    }

    override fun put(provider: Provider, secret: String) = withStorageLock {
        require(secret.isNotBlank()) { "secret must not be blank" }
        val values = readAll().toMutableMap()
        values[provider.name] = encrypt(provider, secret)
        writeAll(values)
    }

    override fun get(provider: Provider): String? = withStorageLock {
        readAll()[provider.name]?.let { decrypt(provider, it) }
    }

    /**
     * Reads the stored names and proves each one decrypts, under ONE storage lock so the answer describes
     * a single state of the file rather than three (#103). The plaintext is tested and dropped; nothing
     * decrypted is returned or retained.
     *
     * A name this build does not know is skipped rather than throwing, which is what a downgrade after a
     * new provider shipped looks like.
     */
    override fun storedProviders(): Set<Provider> = withStorageLock {
        readAll().entries.mapNotNullTo(mutableSetOf()) { (name, blob) ->
            val provider = runCatching { Provider.valueOf(name) }.getOrNull() ?: return@mapNotNullTo null
            provider.takeIf { runCatching { decrypt(it, blob).isNotBlank() }.getOrDefault(false) }
        }
    }

    override fun remove(provider: Provider) = withStorageLock {
        val values = readAll().toMutableMap()
        if (values.remove(provider.name) != null) {
            if (values.isEmpty()) {
                deleteStorageFiles()
                deleteKey()
            } else {
                writeAll(values)
            }
        }
    }

    private fun readAll(): Map<String, String> {
        recoverFiles()
        if (!file.exists()) return emptyMap()
        return file.readLines(StandardCharsets.UTF_8).mapNotNull { line ->
            val split = line.indexOf('=')
            if (split <= 0) null else line.substring(0, split) to line.substring(split + 1)
        }.toMap()
    }

    private fun writeAll(values: Map<String, String>) {
        recoverFiles()
        val temporary = temporaryFile()
        val backup = backupFile()
        val encoded = values.entries.joinToString("\n") { "${it.key}=${it.value}" }
        FileOutputStream(temporary).use { output ->
            output.write(encoded.toByteArray(StandardCharsets.UTF_8))
            output.fd.sync()
        }
        if (file.exists()) {
            check(!backup.exists() || backup.delete()) { "could not clear provider secret backup" }
            check(file.renameTo(backup)) { "could not back up provider secrets" }
        }
        commitPreparedFile(temporary, file, backup)
    }

    private fun recoverFiles() {
        val temporary = temporaryFile()
        val backup = backupFile()
        if (file.exists()) {
            check(!temporary.exists() || temporary.delete()) { "could not clear stale provider secret temp" }
            check(!backup.exists() || backup.delete()) { "could not clear stale provider secret backup" }
        } else if (backup.exists()) {
            check(backup.renameTo(file)) { "could not restore provider secrets" }
            check(!temporary.exists() || temporary.delete()) { "could not clear stale provider secret temp" }
        } else {
            check(!temporary.exists() || temporary.delete()) { "could not clear stale provider secret temp" }
        }
    }

    private fun deleteStorageFiles() {
        check(!file.exists() || file.delete()) { "could not delete provider secrets" }
        check(!temporaryFile().exists() || temporaryFile().delete()) { "could not delete provider secret temp" }
        check(!backupFile().exists() || backupFile().delete()) { "could not delete provider secret backup" }
    }

    private fun temporaryFile() = File(file.parentFile, "${file.name}.tmp")

    /** Never deleted with the storage files: a lock file that vanishes mid-lock is no lock. */
    private fun lockFile() = File(file.parentFile, "${file.name}.lock")

    private fun backupFile() = File(file.parentFile, "${file.name}.bak")

    private fun encrypt(provider: Provider, value: String): String {
        val cipher = initEncryptCipher()
        cipher.updateAAD(provider.name.toByteArray(StandardCharsets.UTF_8))
        val nonce = cipher.iv
        val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return "$FORMAT_VERSION:${Base64.getEncoder().encodeToString(nonce + encrypted)}"
    }

    private fun decrypt(provider: Provider, value: String): String {
        val packed = unpackEncryptedPayload(value)
        val existingKey = try {
            loadKey()
        } catch (failure: Exception) {
            throw classifyDecryptFailure(failure)
        } ?: throw UnreadableProviderSecretException("provider secret key missing")
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, existingKey, GCMParameterSpec(TAG_BITS, packed.copyOfRange(0, NONCE_BYTES)))
            cipher.updateAAD(provider.name.toByteArray(StandardCharsets.UTF_8))
            String(cipher.doFinal(packed.copyOfRange(NONCE_BYTES, packed.size)), StandardCharsets.UTF_8)
        } catch (failure: Exception) {
            throw classifyDecryptFailure(failure)
        }
    }

    /**
     * Reads the existing Keystore key without side effects. Never generates a key during a read.
     */
    private fun loadKey(): Key? = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        .getKey(KEY_ALIAS, null)

    /**
     * Prepares an encryption cipher during an explicit write. Regenerates [KEY_ALIAS] only when the
     * alias is absent or confirmed permanently lost/corrupted/invalidated; ambiguous or transient
     * Keystore backend errors propagate unmodified without deleting the shared alias.
     */
    private fun initEncryptCipher(): Cipher {
        val existing = try {
            loadKey()
        } catch (failure: Exception) {
            if (!isConfirmedKeyLoss(failure)) throw failure
            deleteKey()
            null
        }
        if (existing != null) {
            try {
                return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, existing) }
            } catch (failure: Exception) {
                if (!isConfirmedKeyLoss(failure)) throw failure
                deleteKey()
            }
        }
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, generateKey()) }
    }

    private fun deleteKey() {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
    }

    private fun generateKey() = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
        init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        generateKey()
    }

    internal companion object {
        private val processLock = Any()
        private const val KEY_ALIAS = "enviouswispr.provider-secrets.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION = "v1"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val MIN_ENCRYPTED_PAYLOAD_BYTES = NONCE_BYTES + TAG_BITS / Byte.SIZE_BITS
        private const val MAX_CAUSE_DEPTH = 8

        internal fun commitPreparedFile(
            temporary: File,
            target: File,
            backup: File,
            deleteBackup: (File) -> Boolean = File::delete,
            logWarn: (String) -> Unit = { message -> DebugLogger.warn("ProviderSecretStore", message) },
        ) {
            try {
                check(temporary.renameTo(target)) { "could not persist provider secrets" }
            } catch (failure: RuntimeException) {
                if (!target.exists() && backup.exists()) backup.renameTo(target)
                throw failure
            } finally {
                if (temporary.exists()) temporary.delete()
            }
            // Post-commit cleanup: never fail a committed write; recoverFiles() cleans stale .bak on next access.
            if (backup.exists() && !deleteBackup(backup)) {
                logWarn("Could not delete stale provider secret backup")
            }
        }

        /**
         * Validates the v1 prefix, Base64 encoding, and minimum payload length (12-byte GCM nonce +
         * 16-byte authentication tag + at least 1 ciphertext byte, since blank secrets are refused on
         * put). Rejecting short blobs before Cipher.doFinal prevents Keystore from surfacing a
         * truncated tag as an ambiguous IllegalBlockSizeException.
         */
        internal fun unpackEncryptedPayload(value: String): ByteArray {
            val separator = value.indexOf(':')
            if (separator <= 0 || value.substring(0, separator) != FORMAT_VERSION) {
                throw UnreadableProviderSecretException("unsupported encrypted provider secret version")
            }
            val packed = try {
                Base64.getDecoder().decode(value.substring(separator + 1))
            } catch (failure: IllegalArgumentException) {
                throw UnreadableProviderSecretException("invalid encrypted provider secret", failure)
            }
            if (packed.size <= MIN_ENCRYPTED_PAYLOAD_BYTES) {
                throw UnreadableProviderSecretException("invalid encrypted provider secret")
            }
            return packed
        }

        internal fun isConfirmedKeyStoreError(numericErrorCode: Int, isTransientFailure: Boolean): Boolean =
            !isTransientFailure && (
                numericErrorCode == AndroidKeyStoreException.ERROR_KEY_DOES_NOT_EXIST ||
                    numericErrorCode == AndroidKeyStoreException.ERROR_KEY_CORRUPTED
                )

        internal fun isConfirmedKeyLoss(error: Throwable): Boolean {
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < MAX_CAUSE_DEPTH && seen.add(current)) {
                if (current is KeyPermanentlyInvalidatedException) return true
                if (current is AndroidKeyStoreException &&
                    isConfirmedKeyStoreError(current.numericErrorCode, current.isTransientFailure)
                ) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        internal fun classifyDecryptFailure(error: Throwable): Throwable =
            if (error is AEADBadTagException || isConfirmedKeyLoss(error)) {
                UnreadableProviderSecretException("provider secret could not be decrypted", error)
            } else {
                error
            }
    }
}
