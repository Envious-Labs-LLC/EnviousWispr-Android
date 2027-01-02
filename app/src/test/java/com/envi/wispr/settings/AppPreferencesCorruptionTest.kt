package com.envi.wispr.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelDownloadPolicy
import com.envi.wispr.models.ModelFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Product Outcome + Drift Guard (#126): corrupt DataStore settings recover cleanly to defaults without
 * deleting unrelated user files, remain writable afterward, preserve #193 read-error propagation on
 * `authoritativeState`, isolate `developerStored` and `ModelDownloadPolicy.anyNetwork` from read failures
 * and unrelated malformed keys, and keep the production `enviousWisprDataStore` delegate wired.
 */
class AppPreferencesCorruptionTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun productionDelegateWiresCorruptionHandler() {
        val sourceFile = listOf(
            File("src/main/java/com/envi/wispr/settings/AppPreferences.kt"),
            File("app/src/main/java/com/envi/wispr/settings/AppPreferences.kt"),
        ).first(File::isFile)
        val source = sourceFile.readText()
        val afterStart = source.substringAfter("private val Context.enviousWisprDataStore by preferencesDataStore(")
        var depth = 1
        var endIndex = 0
        while (endIndex < afterStart.length && depth > 0) {
            when (afterStart[endIndex]) {
                '(' -> depth++
                ')' -> depth--
            }
            if (depth > 0) endIndex++
        }
        val delegateBlock = afterStart.substring(0, endIndex)
        assertTrue(
            "enviousWisprDataStore must preserve enviouswispr_settings name",
            delegateBlock.contains("\"enviouswispr_settings\""),
        )
        assertTrue(
            "enviousWisprDataStore must wire AppPreferences.corruptionHandler()",
            Regex("""corruptionHandler\s*=\s*AppPreferences\.corruptionHandler\(""").containsMatchIn(delegateBlock),
        )
    }

    @Test
    fun corruptPreferencesFileResetsToDefaultsPreservesSiblingsAndAcceptsFutureWrites() = runBlocking {
        val dataDir = folder.newFolder("app_data")
        val datastoreDir = File(dataDir, "datastore").apply { mkdirs() }
        val prefsFile = File(datastoreDir, "enviouswispr_settings.preferences_pb")
        val siblingDb = File(dataDir, "enviouswispr.db").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val siblingSecrets = File(dataDir, "provider-secrets.v1").apply { writeText("OPENAI=v1:opaque") }
        val siblingModel = File(dataDir, "model.bin").apply { writeBytes(byteArrayOf(9, 8, 7)) }

        prefsFile.writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0x01, 0x7F, 0x13))

        val corruptEvents = mutableListOf<CorruptionException>()
        val job = SupervisorJob()
        try {
            val store = PreferenceDataStoreFactory.create(
                corruptionHandler = AppPreferences.corruptionHandler { corruptEvents += it },
                scope = CoroutineScope(job + Dispatchers.IO),
                produceFile = { prefsFile },
            )
            val preferences = AppPreferences(store)

            assertEquals(AppPreferencesState(), preferences.state.first())
            assertEquals(AppPreferencesState(), preferences.authoritativeState.first())
            assertEquals(
                DeveloperStored(unlocked = false, detailedLog = false, keepRecordings = false),
                preferences.developerStored.first(),
            )
            assertEquals(1, corruptEvents.size)

            preferences.setThemeMode(ThemeMode.DARK)
            preferences.setAutoStopOnSilenceEnabled(true)

            val updated = preferences.authoritativeState.first()
            assertEquals(ThemeMode.DARK, updated.themeMode)
            assertTrue(updated.autoStopOnSilenceEnabled)
        } finally {
            // DataStore frees the file only when its scope has finished, and the reopen below uses the same file.
            job.cancelAndJoin()
        }

        // Unrelated Room, Keystore, and model files remain untouched on disk.
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), siblingDb.readBytes())
        assertEquals("OPENAI=v1:opaque", siblingSecrets.readText())
        assertArrayEquals(byteArrayOf(9, 8, 7), siblingModel.readBytes())

        // Reopening the repaired file keeps written settings without re-triggering corruption recovery.
        val reopenEvents = mutableListOf<CorruptionException>()
        val reopenJob = SupervisorJob()
        try {
            val reopened = PreferenceDataStoreFactory.create(
                corruptionHandler = AppPreferences.corruptionHandler { reopenEvents += it },
                scope = CoroutineScope(reopenJob + Dispatchers.IO),
                produceFile = { prefsFile },
            )
            val state = AppPreferences(reopened).authoritativeState.first()
            assertEquals(ThemeMode.DARK, state.themeMode)
            assertTrue(state.autoStopOnSilenceEnabled)
            assertTrue(reopenEvents.isEmpty())
        } finally {
            reopenJob.cancelAndJoin()
        }
    }

    @Test
    fun ioExceptionFallsBackSafelyExceptAuthoritativeStateFor193() = runBlocking {
        val failing = AppPreferences(FailingDataStore(IOException("disk read failure")))

        assertEquals(AppPreferencesState(speechProcessingReadError = true), failing.state.first())
        assertEquals(DeveloperStored(unlocked = false, detailedLog = false, keepRecordings = false), failing.developerStored.first())
        assertEquals(BubbleVisibilityStored(), failing.bubbleVisibilityStored.first())
        assertFalse(failing.dictionaryConsent.first())
        assertEquals(null, failing.readReviewPromptPrefs())
        assertFalse(ModelDownloadPolicy.anyNetwork(failing, SAMPLE_MODEL))

        val propagated = assertThrows(IOException::class.java) {
            runBlocking { failing.authoritativeState.first() }
        }
        assertEquals("disk read failure", propagated.message)
    }

    @Test
    fun cancellationExceptionPropagatesFromAllGuardedReads() {
        val cancelled = AppPreferences(FailingDataStore(CancellationException("cancelled")))

        assertThrows(CancellationException::class.java) {
            runBlocking { cancelled.state.first() }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { cancelled.developerStored.first() }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { ModelDownloadPolicy.anyNetwork(cancelled, SAMPLE_MODEL) }
        }
    }

    @Test
    fun modelDownloadPolicyIgnoresMalformedUnrelatedSpeechProcessing() = runBlocking {
        val globalAllowed = AppPreferences(
            InMemoryDataStore(
                preferencesOf(
                    stringPreferencesKey("speech_processing") to "corrupt-processing-value",
                    booleanPreferencesKey("onboarding_mobile_data") to true,
                ),
            ),
        )
        assertTrue(globalAllowed.state.first().speechProcessingReadError)
        assertTrue(ModelDownloadPolicy.anyNetwork(globalAllowed, SAMPLE_MODEL))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { globalAllowed.authoritativeState.first() }
        }

        val revisionApproved = AppPreferences(
            InMemoryDataStore(
                preferencesOf(
                    stringPreferencesKey("speech_processing") to "corrupt-processing-value",
                    booleanPreferencesKey("onboarding_mobile_data") to false,
                    stringSetPreferencesKey("model_mobile_data_approved_revisions") to setOf(
                        ModelDownloadPolicy.revisionKey(SAMPLE_MODEL),
                    ),
                ),
            ),
        )
        assertTrue(ModelDownloadPolicy.anyNetwork(revisionApproved, SAMPLE_MODEL))
    }

    @Test
    fun healthyUnsetDeveloperSwitchesKeepNullForBuildDefaults() = runBlocking {
        val healthyEmpty = AppPreferences(InMemoryDataStore(emptyPreferences()))
        assertEquals(
            DeveloperStored(unlocked = false, detailedLog = null, keepRecordings = null),
            healthyEmpty.developerStored.first(),
        )
    }

    private class InMemoryDataStore(
        private val initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(initial)

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(initial)
    }

    private class FailingDataStore(
        private val failure: Throwable,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw failure }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            throw failure
    }

    private companion object {
        val SAMPLE_MODEL = ModelDescriptor(
            id = "demo",
            engineId = "test",
            displayName = "Demo",
            creator = "Test",
            license = "Apache-2.0",
            notice = "",
            pinnedRevision = "a".repeat(40),
            files = listOf(
                ModelFile(
                    name = "model.bin",
                    expectedBytes = 4L,
                    sha256 = "0".repeat(64),
                    sourceUrl = "https://huggingface.co/test/demo/resolve/${"a".repeat(40)}/model.bin",
                ),
            ),
        )
    }
}
