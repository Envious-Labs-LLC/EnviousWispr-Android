package com.envi.wispr.providers

import android.content.SharedPreferences
import android.security.KeyStoreException as AndroidKeyStoreException
import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.IllegalBlockSizeException
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishFailure
import com.envi.wispr.providers.ui.ApiKeyTelemetry

/**
 * Product Outcome (audit F3): when this fails, a user whose Android Keystore alias was dropped or
 * invalidated, or whose stored secret blob corrupted, is permanently locked out of saving a replacement
 * API key or clearing the broken provider — OR a transient Keystore outage is mistaken for permanent
 * key loss and silently corrupts rollback safety or wipes valid keys.
 */
class ProviderKeystoreRecoveryTest {
    @Test fun unpackEncryptedPayloadRejectsTruncatedTagBlobsAsUnreadable() {
        val encoder = Base64.getEncoder()
        // Unsupported prefix, bad Base64, nonce-only (12 B), partial GCM tag (13..27 B), and tag-only (28 B).
        val invalidPayloads = listOf(
            "v2:${encoder.encodeToString(ByteArray(32))}",
            "no-version-separator",
            "v1:%%%not-base64%%%",
            "v1:${encoder.encodeToString(ByteArray(12))}",
            "v1:${encoder.encodeToString(ByteArray(13))}",
            "v1:${encoder.encodeToString(ByteArray(27))}",
            "v1:${encoder.encodeToString(ByteArray(28))}",
        )
        invalidPayloads.forEach { payload ->
            assertThrows("payload '$payload' must fail as UnreadableProviderSecretException", UnreadableProviderSecretException::class.java) {
                AndroidKeystoreSecretStore.unpackEncryptedPayload(payload)
            }
        }

        // Minimum valid shape: 12-byte nonce + 16-byte GCM tag + 1 byte of ciphertext (29 bytes).
        val minimumValid = ByteArray(29) { it.toByte() }
        assertEquals(29, AndroidKeystoreSecretStore.unpackEncryptedPayload("v1:${encoder.encodeToString(minimumValid)}").size)
    }

    @Test fun onlyConfirmedNonTransientKeyStoreCodesCountAsKeyLoss() {
        assertTrue(AndroidKeystoreSecretStore.isConfirmedKeyStoreError(AndroidKeyStoreException.ERROR_KEY_DOES_NOT_EXIST, isTransientFailure = false))
        assertTrue(AndroidKeystoreSecretStore.isConfirmedKeyStoreError(AndroidKeyStoreException.ERROR_KEY_CORRUPTED, isTransientFailure = false))

        assertFalse(AndroidKeystoreSecretStore.isConfirmedKeyStoreError(AndroidKeyStoreException.ERROR_KEY_DOES_NOT_EXIST, isTransientFailure = true))
        assertFalse(AndroidKeystoreSecretStore.isConfirmedKeyStoreError(AndroidKeyStoreException.ERROR_KEY_CORRUPTED, isTransientFailure = true))

        val nonKeyLossCodes = listOf(
            AndroidKeyStoreException.ERROR_KEYMINT_FAILURE,
            AndroidKeyStoreException.ERROR_KEYSTORE_FAILURE,
            AndroidKeyStoreException.ERROR_KEYSTORE_UNINITIALIZED,
            AndroidKeyStoreException.ERROR_INTERNAL_SYSTEM_ERROR,
            AndroidKeyStoreException.ERROR_PERMISSION_DENIED,
            AndroidKeyStoreException.ERROR_USER_AUTHENTICATION_REQUIRED,
            AndroidKeyStoreException.ERROR_INCORRECT_USAGE,
            AndroidKeyStoreException.ERROR_OTHER,
        )
        nonKeyLossCodes.forEach { code ->
            assertFalse("code=$code must not classify as permanent key loss", AndroidKeystoreSecretStore.isConfirmedKeyStoreError(code, isTransientFailure = false))
        }
    }

    @Test fun keyLossAndDecryptClassifierSeparatesPermanentLossFromAmbiguousBackendErrors() {
        val invalidated = KeyPermanentlyInvalidatedException("permanently invalidated")
        assertTrue(AndroidKeystoreSecretStore.isConfirmedKeyLoss(invalidated))
        assertTrue(AndroidKeystoreSecretStore.isConfirmedKeyLoss(InvalidKeyException("wrapped", invalidated)))
        assertTrue(AndroidKeystoreSecretStore.isConfirmedKeyLoss(UnrecoverableKeyException("wrapped").apply { initCause(invalidated) }))
        assertTrue(AndroidKeystoreSecretStore.classifyDecryptFailure(invalidated) is UnreadableProviderSecretException)

        // GCM tag mismatch makes that blob unreadable without claiming the shared Keystore alias is lost.
        val badTag = AEADBadTagException("tag mismatch")
        assertFalse(AndroidKeystoreSecretStore.isConfirmedKeyLoss(badTag))
        assertTrue(AndroidKeystoreSecretStore.classifyDecryptFailure(badTag) is UnreadableProviderSecretException)

        // Ambiguous/wrapped backend errors from lookup, cipher init, and finalization must propagate unmodified.
        val ambiguousErrors = listOf(
            UnrecoverableKeyException("keystore2 lookup outage"),
            InvalidKeyException("keystore2 cipher init outage"),
            IllegalBlockSizeException("keystore2 finalization outage"),
            KeyStoreException("keystore service unavailable"),
            ProviderException("binder fault"),
            IOException("storage read fault"),
            IllegalStateException("lock recovery failed"),
        )
        ambiguousErrors.forEach { error ->
            assertFalse("${error.javaClass.simpleName} must not be treated as confirmed key loss", AndroidKeystoreSecretStore.isConfirmedKeyLoss(error))
            assertSame(error, AndroidKeystoreSecretStore.classifyDecryptFailure(error))
        }
    }

    @Test fun saveProviderRecoversFromConfirmedUnreadableSecret() {
        val prefs = InMemoryPreferences()
        val secrets = ScriptedSecrets().apply {
            getFailure[Provider.OPENAI] = UnreadableProviderSecretException("provider secret key missing")
        }
        val checker = RecordingKeyChecker()
        val repo = ProviderConfigurationRepository(prefs, secrets, checker)

        repo.saveProvider(Provider.OPENAI, "gpt-test", null, "sk-replacement", SelfHostedProtocol.OPENAI_COMPATIBLE)

        assertEquals(listOf(Provider.OPENAI to "sk-replacement"), checker.calls)
        assertEquals("sk-replacement", secrets.values[Provider.OPENAI])
        assertEquals(PolishMode.PROVIDER, repo.loadMode())
        assertEquals("gpt-test", repo.load()?.model)
        assertEquals("sk-replacement", repo.load()?.apiKey)
    }

    @Test fun clearSelectionAndRemoveKeyRecoverFromConfirmedUnreadableSecret() {
        val prefs = InMemoryPreferences()
        val secrets = ScriptedSecrets()
        val checker = RecordingKeyChecker()
        val repo = ProviderConfigurationRepository(prefs, secrets, checker)
        repo.saveProvider(Provider.OPENAI, "gpt-test", null, "sk-initial", SelfHostedProtocol.OPENAI_COMPATIBLE)

        // Stage alias loss / corrupt blob on the selected provider.
        secrets.getFailure[Provider.OPENAI] = UnreadableProviderSecretException("tag mismatch")
        repo.removeKey(Provider.OPENAI)

        assertEquals(PolishMode.OFFLINE_S1, repo.loadMode())
        assertNull(repo.load())
        assertFalse(secrets.values.containsKey(Provider.OPENAI))
        assertEquals(listOf(Provider.OPENAI), secrets.removed)
    }

    @Test fun blankKeyEditStillRefusesWhenStoredSecretIsUnreadable() {
        val prefs = InMemoryPreferences()
        val secrets = ScriptedSecrets().apply {
            getFailure[Provider.OPENAI] = UnreadableProviderSecretException("corrupt blob")
        }
        val checker = RecordingKeyChecker()
        val repo = ProviderConfigurationRepository(prefs, secrets, checker)

        assertThrows(IllegalArgumentException::class.java) {
            repo.saveProvider(Provider.OPENAI, "gpt-new", null, null, SelfHostedProtocol.OPENAI_COMPATIBLE)
        }
        assertEquals(0, checker.calls.size)
        assertEquals(0, secrets.puts)
        assertNull(prefs.values["provider"])
    }

    @Test fun failedPreferencesCommitAfterCorruptRollbackRemovesNewlyWrittenKey() {
        val prefs = InMemoryPreferences(failCommit = true)
        val secrets = ScriptedSecrets().apply {
            getFailure[Provider.OPENAI] = UnreadableProviderSecretException("corrupt blob")
        }
        val checker = RecordingKeyChecker()
        val repo = ProviderConfigurationRepository(prefs, secrets, checker)

        val thrown = runCatching {
            repo.saveProvider(Provider.OPENAI, "gpt-test", null, "sk-new", SelfHostedProtocol.OPENAI_COMPATIBLE)
        }.exceptionOrNull()

        assertTrue("expected plain IllegalStateException, got $thrown", thrown is IllegalStateException && thrown !is InconsistentProviderStorageException)
        assertFalse(secrets.values.containsKey(Provider.OPENAI))
        assertEquals(listOf(Provider.OPENAI), secrets.removed)
        assertNull(prefs.values["provider"])
    }

    @Test fun wrappedKeystoreAndIoFailuresAbortSaveAndSelectedRemoveBeforeAnyMutation() {
        val transientFailures: List<Throwable> = listOf(
            UnrecoverableKeyException("wrapped lookup backend error"),
            InvalidKeyException("wrapped cipher init backend error"),
            IllegalBlockSizeException("wrapped cipher finalization backend error"),
            KeyStoreException("keystore service unavailable"),
            ProviderException("keystore binder fault"),
            IOException("file lock failed"),
            IllegalStateException("recovery check failed"),
        )

        transientFailures.forEach { failure ->
            val prefs = InMemoryPreferences()
            val secrets = ScriptedSecrets()
            val checker = RecordingKeyChecker()
            val repo = ProviderConfigurationRepository(prefs, secrets, checker)
            repo.saveProvider(Provider.OPENAI, "gpt-old", null, "sk-valid", SelfHostedProtocol.OPENAI_COMPATIBLE)
            checker.calls.clear()
            secrets.puts = 0
            secrets.removed.clear()
            val snapshotBefore = prefs.values.toMap()

            secrets.getFailure[Provider.OPENAI] = failure

            val saveError = runCatching {
                repo.saveProvider(Provider.OPENAI, "gpt-new", null, "sk-replacement", SelfHostedProtocol.OPENAI_COMPATIBLE)
            }.exceptionOrNull()
            assertSame("saveProvider must propagate ${failure.javaClass.simpleName}", failure, saveError)
            assertEquals("saveProvider must not call keyCheck on ${failure.javaClass.simpleName}", 0, checker.calls.size)
            assertEquals("saveProvider must not write secret on ${failure.javaClass.simpleName}", 0, secrets.puts)
            assertEquals("saveProvider must not mutate prefs on ${failure.javaClass.simpleName}", snapshotBefore, prefs.values.toMap())
            assertEquals("sk-valid", secrets.values[Provider.OPENAI])

            val removeError = runCatching { repo.clearSelection() }.exceptionOrNull()
            assertSame("clearSelection must propagate ${failure.javaClass.simpleName}", failure, removeError)
            assertTrue("clearSelection must not remove secret on ${failure.javaClass.simpleName}", secrets.removed.isEmpty())
            assertEquals("clearSelection must not mutate prefs on ${failure.javaClass.simpleName}", snapshotBefore, prefs.values.toMap())
            assertEquals("sk-valid", secrets.values[Provider.OPENAI])
        }
    }

    /**
     * Product Outcome (W2-01: multilang P1-10, NET-17): provider capability routing, telemetry tokens,
     * discovery classifiers, endpoint validation, and JSON parsing stay invariant under Turkish locale
     * and reject non-finite numeric overflows.
     */
    @Test fun providerCapabilitiesDiscoveryAndTelemetryStayInvariantUnderTurkishLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("\"thinkingBudget\":0", ProviderModelCapabilities.geminiThinkingConfig("GEMINI-2.5-FLASH"))
            assertTrue(ProviderModelCapabilities.openAiFields("GPT-5.4-MINI").contains("\"none\""))
            assertTrue(ProviderModelCapabilities.claudeFields("CLAUDE-SONNET-5-5").contains("between_tools"))
            assertEquals("unverified_timed_out", ApiKeyTelemetry.unverified(PolishFailure.TIMED_OUT))
            assertTrue(ModelListRules.isRecommended("GPT-5.4-MINI"))
            assertEquals(
                ValidationResult.Valid,
                ProviderConfigurationValidator.validate(
                    ProviderConfiguration(Provider.SELF_HOSTED_POLISH, "HTTPS://example.test/polish"),
                    null,
                ),
            )
            assertNull(ProviderJson.parseOrNull("{\"n\":1e500}"))
            assertNull(ProviderJson.parseOrNull("{\"n\":-1e500}"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    /**
     * Product Outcome (W2-01: NET-03, room-datastore P1-4, P2-4):
     * (1) post-rename .bak deletion failure never aborts an already committed secret file;
     * (2) writeProcessing preserves the #574 pre-commit barrier while skipping the post-commit bump on
     *     failed commit and throwing on failed restoration;
     * (3) non-ASCII API keys are rejected before keyCheck or secret mutation.
     */
    @Test fun postRenameBackupDeleteFailureStillCommitsAndWriteProcessingPreservesPreCommitBarrier() {
        // (1) AndroidKeystoreSecretStore.commitPreparedFile tolerates post-rename .bak deletion failure.
        val tempDir = Files.createTempDirectory("keystore-bak-test").toFile()
        try {
            val temporary = File(tempDir, "provider-secrets.v1.tmp").apply { writeText("OPENAI=v1:new") }
            val target = File(tempDir, "provider-secrets.v1")
            val backup = File(tempDir, "provider-secrets.v1.bak").apply { writeText("OPENAI=v1:old") }
            val warnings = mutableListOf<String>()

            AndroidKeystoreSecretStore.commitPreparedFile(
                temporary = temporary,
                target = target,
                backup = backup,
                deleteBackup = { false },
                logWarn = { warnings += it },
            )
            assertEquals("OPENAI=v1:new", target.readText())
            assertFalse(temporary.exists())
            assertTrue(backup.exists())
            assertEquals(1, warnings.size)

            // Failed rename restores backup to target and throws.
            val missingTmp = File(tempDir, "missing.tmp")
            val target2 = File(tempDir, "provider-secrets-2.v1")
            val backup2 = File(tempDir, "provider-secrets-2.v1.bak").apply { writeText("OPENAI=v1:restored") }
            assertThrows(IllegalStateException::class.java) {
                AndroidKeystoreSecretStore.commitPreparedFile(missingTmp, target2, backup2)
            }
            assertEquals("OPENAI=v1:restored", target2.readText())
            assertFalse(backup2.exists())
        } finally {
            tempDir.deleteRecursively()
        }

        // (2) writeProcessing keeps pre-commit #574 barrier and fires post-commit bump only on accepted commit.
        val successBumps = AtomicInteger()
        val okRepo = ProviderConfigurationRepository(
            InMemoryPreferences(),
            ScriptedSecrets(),
            RecordingKeyChecker(),
            beforeSavedModelChange = { successBumps.incrementAndGet() },
        )
        okRepo.setLocalPolishModel(LocalPolishModel.EG1_MICRO)
        assertEquals("accepted local-model commit must fire pre-commit and post-commit barriers", 2, successBumps.get())

        val failedCommitBumps = AtomicInteger()
        // Mutates in-memory values before failing commit (matching Android SharedPreferencesImpl) so this
        // test fails if writeProcessing skips restoring the previous model in memory.
        val failFirstOnlyPrefs = InMemoryPreferences(mutateMemoryBeforeFail = true)
        val failCommitRepo = ProviderConfigurationRepository(
            failFirstOnlyPrefs,
            ScriptedSecrets(),
            RecordingKeyChecker(),
            beforeSavedModelChange = { failedCommitBumps.incrementAndGet() },
        )
        failCommitRepo.setLocalPolishModel(LocalPolishModel.S1_MINI)
        failedCommitBumps.set(0)
        failFirstOnlyPrefs.failNextCommits(1)
        val commitFailure = assertThrows(IllegalStateException::class.java) {
            failCommitRepo.setLocalPolishModel(LocalPolishModel.EG1_MICRO)
        }
        assertEquals("Could not save processing settings", commitFailure.message)
        assertEquals(
            "failed commit must roll back uncommitted in-memory SharedPreferences value",
            LocalPolishModel.S1_MINI,
            failCommitRepo.loadLocalPolishModel(),
        )
        assertEquals("failed local-model commit must keep pre-commit #574 barrier and skip post-commit bump", 1, failedCommitBumps.get())

        // Failed restoration throws the explicit restoration failure without a second barrier bump.
        val failedRestoreBumps = AtomicInteger()
        val alwaysFailRepo = ProviderConfigurationRepository(
            InMemoryPreferences(failCommit = true, mutateMemoryBeforeFail = true),
            ScriptedSecrets(),
            RecordingKeyChecker(),
            beforeSavedModelChange = { failedRestoreBumps.incrementAndGet() },
        )
        val restoreFailure = assertThrows(IllegalStateException::class.java) {
            alwaysFailRepo.setLocalPolishModel(LocalPolishModel.EG1_MICRO)
        }
        assertEquals("Could not confirm processing settings restoration", restoreFailure.message)
        assertEquals(1, failedRestoreBumps.get())

        // (3) Non-ASCII keys fail validation before keyCheck or secret writes.
        val checker = RecordingKeyChecker()
        val secrets = ScriptedSecrets()
        val repo = ProviderConfigurationRepository(InMemoryPreferences(), secrets, checker)
        listOf("sk-\u200Babc", "sk-\u00A0abc", "sk\u2014abc", "sk-\uD83D\uDE00", "sk-a b").forEach { badKey ->
            assertThrows(IllegalArgumentException::class.java) {
                repo.saveProvider(Provider.OPENAI, "gpt-test", null, badKey, SelfHostedProtocol.OPENAI_COMPATIBLE)
            }
        }
        assertEquals(0, checker.calls.size)
        assertEquals(0, secrets.puts)
    }

    private class RecordingKeyChecker : ProviderKeyChecker {
        val calls = mutableListOf<Pair<Provider, String>>()
        override fun check(provider: Provider, apiKey: String): ProviderKeyCheck {
            calls += provider to apiKey
            return ProviderKeyCheck.Accepted
        }
    }

    private class ScriptedSecrets : SecretStore {
        val values = ConcurrentHashMap<Provider, String>()
        val getFailure = ConcurrentHashMap<Provider, Throwable>()
        val removed = mutableListOf<Provider>()
        var puts = 0

        override fun put(provider: Provider, secret: String) {
            puts++
            getFailure.remove(provider)
            values[provider] = secret
        }

        override fun get(provider: Provider): String? {
            getFailure[provider]?.let { throw it }
            return values[provider]
        }

        override fun remove(provider: Provider) {
            removed += provider
            getFailure.remove(provider)
            values.remove(provider)
        }

        override fun storedProviders(): Set<Provider> = values.keys.filter { !getFailure.containsKey(it) }.toSet()
    }

    private class InMemoryPreferences(
        private val failCommit: Boolean = false,
        failCommitCount: Int = 0,
        private val mutateMemoryBeforeFail: Boolean = false,
    ) : SharedPreferences {
        private val remainingFailedCommits = AtomicInteger(failCommitCount)
        val values = ConcurrentHashMap<String, Any>()

        fun failNextCommits(count: Int) {
            remainingFailedCommits.set(count)
        }

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any>()
            private val removes = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { if (value == null) removes.add(key) else puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { if (values == null) removes.add(key) else puts[key] = values }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = apply { removes.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                val shouldFail = failCommit || remainingFailedCommits.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
                if (shouldFail && !mutateMemoryBeforeFail) return false
                if (clearAll) values.clear()
                removes.forEach { values.remove(it) }
                values.putAll(puts)
                return !shouldFail
            }
            override fun apply() { commit() }
        }
    }
}
