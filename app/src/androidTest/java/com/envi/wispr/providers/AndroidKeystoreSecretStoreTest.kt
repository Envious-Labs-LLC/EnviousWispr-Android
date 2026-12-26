package com.envi.wispr.providers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreSecretStoreTest {
    private lateinit var context: Context
    private lateinit var store: AndroidKeystoreSecretStore

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        storageFiles().forEach(File::delete)
        store = AndroidKeystoreSecretStore(context)
    }

    @After fun tearDown() {
        storageFiles().forEach(File::delete)
    }

    @Test fun roundTripUsesKeystoreAndDoesNotPersistPlaintext() {
        val secret = "test-secret-never-for-production"
        store.put(Provider.OPENAI, secret)
        assertEquals(secret, store.get(Provider.OPENAI))
        val bytes = File(context.noBackupFilesDir, "provider-secrets.v1").readBytes()
        assertFalse(bytes.decodeToString().contains(secret))
        assertTrue(bytes.decodeToString().startsWith("OPENAI=v1:"))
    }

    @Test fun blankSecretsAreRejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            store.put(Provider.OPENAI, " \t\n")
        }
    }

    @Test fun rewritingASecretUsesAFreshGcmNonce() {
        store.put(Provider.OPENAI, "same-secret")
        val first = File(context.noBackupFilesDir, "provider-secrets.v1").readText()
        store.put(Provider.OPENAI, "same-secret")
        val second = File(context.noBackupFilesDir, "provider-secrets.v1").readText()
        assertNotEquals(first, second)
    }

    @Test fun ciphertextIsBoundToItsProviderByAad() {
        val file = File(context.noBackupFilesDir, "provider-secrets.v1")
        store.put(Provider.OPENAI, "openai-test")
        file.writeText(file.readText().replace("OPENAI=", "CLAUDE="))

        org.junit.Assert.assertThrows(GeneralSecurityException::class.java) {
            store.get(Provider.CLAUDE)
        }
    }

    @Test fun valuesCanBeRemovedAndAreIsolatedByProvider() {
        store.put(Provider.OPENAI, "openai-test")
        store.put(Provider.CLAUDE, "claude-test")
        store.remove(Provider.OPENAI)
        assertNull(store.get(Provider.OPENAI))
        assertEquals("claude-test", store.get(Provider.CLAUDE))
    }

    /**
     * Product Outcome (#103). The AI Polish tab asks this per tile, so a wrong answer either hides a key
     * the user stored or shows a connected row over a key that cannot be read.
     */
    @Test fun storedProvidersNamesEveryReadableKeyAndNothingElse() {
        assertEquals(emptySet<Provider>(), store.storedProviders())
        store.put(Provider.OPENAI, "openai-test")
        store.put(Provider.CLAUDE, "claude-test")
        assertEquals(setOf(Provider.OPENAI, Provider.CLAUDE), store.storedProviders())

        store.remove(Provider.OPENAI)
        assertEquals(setOf(Provider.CLAUDE), store.storedProviders())

        // A blob that will not decrypt is not a key anyone can use, so it is not reported. Staged the way
        // `ciphertextIsBoundToItsProviderByAad` stages it: the same bytes under the wrong provider name.
        val file = File(context.noBackupFilesDir, "provider-secrets.v1")
        file.writeText(file.readText().replace("CLAUDE=", "GEMINI="))
        assertEquals(emptySet<Provider>(), store.storedProviders())

        // A provider name this build does not know is skipped rather than throwing.
        file.writeText("SOME_FUTURE_PROVIDER=v1:not-base64")
        assertEquals(emptySet<Provider>(), store.storedProviders())
    }

    @Test fun removingTheLastValueRemovesTheBackingFile() {
        val file = File(context.noBackupFilesDir, "provider-secrets.v1")
        store.put(Provider.OPENAI, "openai-test")
        store.remove(Provider.OPENAI)
        assertFalse(file.exists())

        // Clearing the last value also clears the alias. A later write must provision a fresh key.
        store.put(Provider.OPENAI, "openai-test-again")
        assertEquals("openai-test-again", store.get(Provider.OPENAI))
    }

    @Test fun missingPrimaryRestoresBackupAndCleansRecoveryArtifacts() {
        val file = File(context.noBackupFilesDir, "provider-secrets.v1")
        val backup = File(context.noBackupFilesDir, "provider-secrets.v1.bak")
        val temporary = File(context.noBackupFilesDir, "provider-secrets.v1.tmp")
        store.put(Provider.OPENAI, "openai-recoverable")
        backup.writeBytes(file.readBytes())
        file.delete()
        temporary.writeText("partial encrypted write")

        assertEquals("openai-recoverable", store.get(Provider.OPENAI))
        assertTrue(file.exists())
        assertFalse(backup.exists())
        assertFalse(temporary.exists())
    }

    /**
     * Product Outcome (audit F3): when the real Android Keystore alias is deleted while ciphertext
     * remains on disk, reads must leave the alias absent rather than silently minting a new key,
     * replacement Save must restore a readable credential, and Clear/Remove must clean up the
     * retained ciphertext without locking the user out.
     */
    @Test fun aliasLossWithRetainedCiphertextLeavesReadsSideEffectFreeAndAllowsSaveAndClearRecovery() {
        val preferences = context.getSharedPreferences("envious_wispr_provider_configuration", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val acceptAll = ProviderKeyChecker { _, _ -> ProviderKeyCheck.Accepted }
        val repository = ProviderConfigurationRepository(context, store, acceptAll)
        val file = File(context.noBackupFilesDir, "provider-secrets.v1")
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        try {
            repository.saveProvider(Provider.OPENAI, "gpt-test", null, "sk-before-loss")
            assertTrue(file.exists())
            assertTrue(keyStore.containsAlias("enviouswispr.provider-secrets.v1"))

            // Stage real alias deletion while retaining the encrypted blob on disk.
            keyStore.deleteEntry("enviouswispr.provider-secrets.v1")
            assertFalse(keyStore.containsAlias("enviouswispr.provider-secrets.v1"))
            assertTrue(file.exists())

            // Reads must throw UnreadableProviderSecretException / return empty without minting a key.
            org.junit.Assert.assertThrows(UnreadableProviderSecretException::class.java) {
                store.get(Provider.OPENAI)
            }
            assertEquals(emptySet<Provider>(), store.storedProviders())
            assertFalse("reads must not mint a replacement Keystore alias", keyStore.containsAlias("enviouswispr.provider-secrets.v1"))

            // Replacement Save must regenerate the key and restore a readable credential.
            repository.saveProvider(Provider.OPENAI, "gpt-recovered", null, "sk-after-recovery")
            assertEquals("sk-after-recovery", store.get(Provider.OPENAI))
            assertEquals(setOf(Provider.OPENAI), store.storedProviders())
            assertEquals("gpt-recovered", repository.load()?.model)

            // Truncated ciphertext (12-byte nonce + partial tag, 16 bytes total) must classify as
            // UnreadableProviderSecretException and still allow replacement Save recovery.
            file.writeText("OPENAI=v1:${Base64.getEncoder().encodeToString(ByteArray(16))}")
            org.junit.Assert.assertThrows(UnreadableProviderSecretException::class.java) {
                store.get(Provider.OPENAI)
            }
            repository.saveProvider(Provider.OPENAI, "gpt-after-truncation", null, "sk-after-truncation")
            assertEquals("sk-after-truncation", store.get(Provider.OPENAI))

            // Restage alias loss while retaining ciphertext, then verify clearSelection cleans it up.
            keyStore.deleteEntry("enviouswispr.provider-secrets.v1")
            assertFalse(keyStore.containsAlias("enviouswispr.provider-secrets.v1"))
            assertTrue(file.exists())

            repository.clearSelection()
            assertEquals(PolishMode.OFFLINE_S1, repository.loadMode())
            assertNull(repository.load())
            assertFalse(file.exists())
            assertFalse(keyStore.containsAlias("enviouswispr.provider-secrets.v1"))
        } finally {
            preferences.edit().clear().commit()
        }
    }

    private fun storageFiles() = listOf(
        File(context.noBackupFilesDir, "provider-secrets.v1"),
        File(context.noBackupFilesDir, "provider-secrets.v1.tmp"),
        File(context.noBackupFilesDir, "provider-secrets.v1.bak"),
    )
}
