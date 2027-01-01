package com.envi.wispr.settings

import android.content.Context
import androidx.datastore.core.CorruptionException
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.audio.RecordingSoundPairing
import com.envi.wispr.audio.RecordingSoundVolume
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.insertion.ClipboardInsertionPolicy
import com.envi.wispr.paste.BubbleLook
import com.envi.wispr.ui.OnboardingStage
import com.envi.wispr.ui.SetupModels
import com.envi.wispr.ui.SetupDraft
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.providers.SetupPolish
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.envi.wispr.audio.InputDevicePick
import com.envi.wispr.vad.SilenceStopDetector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.enviousWisprDataStore by preferencesDataStore(
    name = "enviouswispr_settings",
    corruptionHandler = AppPreferences.corruptionHandler(),
)

internal data class AppPreferencesState(
    val recordingSoundsEnabled: Boolean = false,
    val recordingSoundPairing: RecordingSoundPairing = RecordingSoundPairing.DEFAULT,
    val recordingSoundVolume: RecordingSoundVolume = RecordingSoundVolume.DEFAULT,
    val recordingVibrationEnabled: Boolean = true,
    val onboardingStep: Int = 0,
    val setupLanguage: String? = null,
    val setupPending: Boolean = false,
    /**
     * "Download models": false is Wi-Fi only (the default), true is Wi-Fi or mobile data (#108). It governs every
     * model download through `ModelDownloadPolicy`; setup's "Use mobile data" sets it, under the key that held that
     * setup-only choice, so the choice carries over.
     */
    val modelDownloadsOnMobileData: Boolean = false,
    /** Model revisions (`ModelDownloadPolicy.revisionKey`) the user chose to download now on mobile data (#108). */
    val mobileDataApprovedRevisions: Set<String> = emptySet(),
    /** Model revisions whose update prompt was answered either way, so it shows once per revision (#108). */
    val answeredUpdatePrompts: Set<String> = emptySet(),
    val onboardingComplete: Boolean = false,
    val onboardingDismissed: Boolean = false,
    val lastSeenWhatsNewVersion: String? = null,
    // OFF by default, so what a user sees out of the box is EnviousWispr rather than their wallpaper.
    // The two defaults have to agree: this one is what the UI renders before DataStore has delivered,
    // and `mapState` is what it settles on. They disagreed once and the app flashed the wrong theme.
    val dynamicColorEnabled: Boolean = false,
    /** System, Light, or Dark override for the app UI (`PAR-097`). Same default in `mapState`. */
    val themeMode: ThemeMode = ThemeMode.DEFAULT,
    val speechProcessing: ProcessingPreference = ProcessingPreference.DEFAULT,
    val speechProcessingReadError: Boolean = false,
    /** How the floating button and its recorder pills look. Same default here and in `mapState`. */
    val bubbleLook: BubbleLook = BubbleLook.DEFAULT,
    val fillerRemovalEnabled: Boolean = true,
    val emojiFormatterEnabled: Boolean = true,
    val spokenPunctuationEnabled: Boolean = false,
    val casualModeEnabled: Boolean = false,
    val englishSpelling: com.envi.wispr.cleanup.EnglishSpelling = com.envi.wispr.cleanup.EnglishSpelling.AMERICAN,
    val autoCopyToClipboard: Boolean = true,
    val restoreClipboardAfterPaste: Boolean = true,
    val smartInsertionEnabled: Boolean = true,
    // OFF by default, matching the one canonical default across all three platforms. Auto-stop is
    // actively wrong for someone who pauses to think mid-sentence, so it is opted into, never out of.
    val autoStopOnSilenceEnabled: Boolean = false,
    val silencePauseSeconds: Float = SilenceStopDetector.DEFAULT_PAUSE_SECONDS,
    /** "auto", or "<type>|<name>": the microphone the user picked. Crosses the binder as-is. */
    val inputDevicePick: String = InputDevicePick.AUTO,
    /**
     * After a take on earbuds, keep the link open for 30 s with silent playback so the next take starts
     * at once (founder 2026-09-18). Frozen per take; crosses the binder on the start call. On by default.
     */
    val keepEarbudsReady: Boolean = true,
    /** "Unload model after" for the speech model (#37). Read live by `SpeechModelKeepAlive`; same default in `mapState`. */
    val speechModelUnload: SpeechModelUnload = SpeechModelUnload.DEFAULT,
    /** The user's own "Memory saver" choice (#639); null until they touch the switch, when [MemorySaver] decides. */
    val memorySaverChoice: Boolean? = null,
    /** The speech engine the user chose (#644); it runs when its model is installed (`SpeechEngine.resolve`). */
    val speechEngine: SpeechEngine = SpeechEngine.DEFAULT,
) {
    val hasUnreadWhatsNew: Boolean
        get() = com.envi.wispr.about.ReleaseNotes.hasUnread(
            lastSeenVersion = lastSeenWhatsNewVersion,
            onboardingComplete = onboardingComplete,
            onboardingDismissed = onboardingDismissed,
        )
}

/** The Developer page's stored values (#378); a null switch was never set. */
internal data class DeveloperStored(val unlocked: Boolean, val detailedLog: Boolean?, val keepRecordings: Boolean?)

/**
 * Where the idle floating bubble may appear (#523): the package names of apps the user hid it in, and whether
 * it shows on password boxes. Kept OUT of [AppPreferencesState] on purpose, like [DeveloperStored]: that state
 * feeds `app.launched` and the settings telemetry, and the user's app list never leaves the phone. Defaults
 * are a fresh install's: nothing hidden by app, password boxes hidden.
 */
internal data class BubbleVisibilityStored(
    val hiddenApps: Set<String> = emptySet(),
    val showOnPasswords: Boolean = false,
)

internal fun AppPreferencesState.cleanupOptions(): CleanupOptions = CleanupOptions(
    removeFillers = fillerRemovalEnabled,
    spokenEmoji = emojiFormatterEnabled,
    spokenPunctuation = spokenPunctuationEnabled,
    englishSpelling = englishSpelling,
    casualMode = casualModeEnabled,
)

internal fun AppPreferencesState.clipboardInsertionPolicy(): ClipboardInsertionPolicy = ClipboardInsertionPolicy(
    autoCopyToClipboard = autoCopyToClipboard,
    restoreClipboardAfterPaste = restoreClipboardAfterPaste,
    smartInsertion = smartInsertionEnabled,
)

internal class AppPreferences internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.applicationContext.enviousWisprDataStore)

    /**
     * Propagates unrecovered read/decode errors by design (#193) so [com.envi.wispr.ui.SessionPreferencesSource]
     * and app launch telemetry never mistake read failures for saved defaults. Protobuf file corruption is
     * repaired to safe default preferences beforehand by [corruptionHandler] on [enviousWisprDataStore].
     */
    val authoritativeState: Flow<AppPreferencesState> = dataStore.data
        .map { mapState(it) }

    val state: Flow<AppPreferencesState> = dataStore.data.map { mapState(it, strictProcessing = false) }
        .catch { exception ->
            if (exception is IOException) {
                emit(AppPreferencesState(speechProcessingReadError = true))
            } else {
                throw exception
            }
        }

    private fun mapState(preferences: Preferences, strictProcessing: Boolean = true): AppPreferencesState = AppPreferencesState(
        recordingSoundsEnabled = preferences[Keys.RECORDING_SOUNDS] ?: false,
        recordingSoundPairing = RecordingSoundPairing.fromStorage(preferences[Keys.RECORDING_SOUND_PAIRING]),
        recordingSoundVolume = RecordingSoundVolume.fromStorage(preferences[Keys.RECORDING_SOUND_VOLUME]),
        recordingVibrationEnabled = preferences[Keys.RECORDING_VIBRATION] ?: true,
        onboardingStep = storedOnboardingStep(preferences),
        setupLanguage = preferences[Keys.SETUP_LANGUAGE],
        setupPending = preferences[Keys.SETUP_ATTEMPT] != null || preferences[Keys.SETUP_RETRY] != null,
        modelDownloadsOnMobileData = preferences[Keys.MODEL_DOWNLOADS_ON_MOBILE_DATA] ?: false,
        mobileDataApprovedRevisions = preferences[Keys.MOBILE_DATA_APPROVED_REVISIONS] ?: emptySet(),
        answeredUpdatePrompts = preferences[Keys.ANSWERED_UPDATE_PROMPTS] ?: emptySet(),
        onboardingComplete = preferences[Keys.ONBOARDING_COMPLETE] ?: false,
        onboardingDismissed = preferences[Keys.ONBOARDING_DISMISSED] ?: false,
        lastSeenWhatsNewVersion = preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION],
        dynamicColorEnabled = preferences[Keys.DYNAMIC_COLOR] ?: false,
        themeMode = ThemeMode.fromStorage(preferences[Keys.THEME_MODE]),
        speechProcessing = if (strictProcessing) ProcessingPreference.decode(preferences[Keys.SPEECH_PROCESSING]) else
            runCatching { ProcessingPreference.decode(preferences[Keys.SPEECH_PROCESSING]) }.getOrDefault(ProcessingPreference.DEFAULT),
        speechProcessingReadError = runCatching { ProcessingPreference.decode(preferences[Keys.SPEECH_PROCESSING]) }.isFailure,
        bubbleLook = BubbleLook.fromStorage(preferences[Keys.BUBBLE_LOOK]),
        speechModelUnload = SpeechModelUnload.fromStorage(preferences[Keys.SPEECH_MODEL_UNLOAD]),
        memorySaverChoice = preferences[Keys.MEMORY_SAVER],
        speechEngine = SpeechEngine.of(preferences[Keys.SPEECH_ENGINE]),
        fillerRemovalEnabled = preferences[Keys.FILLER_REMOVAL] ?: true,
        emojiFormatterEnabled = preferences[Keys.EMOJI_FORMATTER] ?: true,
        spokenPunctuationEnabled = preferences[Keys.SPOKEN_PUNCTUATION] ?: false,
        casualModeEnabled = preferences[Keys.CASUAL_MODE] ?: false,
        englishSpelling = com.envi.wispr.cleanup.EnglishSpelling.fromStored(preferences[Keys.ENGLISH_SPELLING]),
        autoCopyToClipboard = preferences[Keys.AUTO_COPY_TO_CLIPBOARD] ?: true,
        restoreClipboardAfterPaste = preferences[Keys.RESTORE_CLIPBOARD_AFTER_PASTE] ?: true,
        smartInsertionEnabled = preferences[Keys.SMART_INSERTION] ?: true,
        autoStopOnSilenceEnabled = preferences[Keys.AUTO_STOP_ON_SILENCE] ?: false,
        // A stored value outside the slider's range is a corrupt or foreign write, never a choice
        // anyone made, so it reads as the default rather than being honoured.
        silencePauseSeconds = SilenceStopDetector.sanitisePauseSeconds(
            preferences[Keys.SILENCE_PAUSE_SECONDS] ?: SilenceStopDetector.DEFAULT_PAUSE_SECONDS,
        ),
        // Stored as the string the binder carries; garbage reads as Auto at the parse, never here.
        inputDevicePick = preferences[Keys.INPUT_DEVICE_PICK] ?: InputDevicePick.AUTO,
        keepEarbudsReady = preferences[Keys.KEEP_EARBUDS_READY] ?: true,
    )

    suspend fun setRecordingSoundsEnabled(enabled: Boolean) { dataStore.edit { it[Keys.RECORDING_SOUNDS] = enabled } }

    suspend fun setRecordingSoundPairing(pairing: RecordingSoundPairing) { dataStore.edit { it[Keys.RECORDING_SOUND_PAIRING] = pairing.storageKey } }

    suspend fun setRecordingSoundVolume(volume: RecordingSoundVolume) { dataStore.edit { it[Keys.RECORDING_SOUND_VOLUME] = volume.storageKey } }

    suspend fun setRecordingVibrationEnabled(enabled: Boolean) { dataStore.edit { it[Keys.RECORDING_VIBRATION] = enabled } }

    /**
     * @return the stage now stored when the stored step changed, else null. Read and written in ONE edit, so a
     * repeated write of the step already stored (a double tap) reports no new stage (#563).
     */
    suspend fun setOnboardingStep(step: Int): OnboardingStage? {
        var reached: OnboardingStage? = null
        dataStore.edit { preferences ->
            reached = null
            // The last stage, read off the enum: a literal here silently pinned setup to its old last screen
            // when the demo stage was added (emulator, 2026-09-14).
            val next = step.coerceIn(0, OnboardingStage.entries.lastIndex)
            reached = OnboardingStage.entries[next].takeIf { storedOnboardingStep(preferences) != next }
            preferences[Keys.ONBOARDING_STEP] = next
            preferences[Keys.ONBOARDING_VERSION] = 2
            preferences[Keys.ONBOARDING_DISMISSED] = false
        }
        return reached
    }

    /**
     * The one step move nobody taps (#563): the downloads finishing moves setup on. Stored only while setup still
     * stands at [from], neither dismissed nor complete, in ONE edit, so it can never overwrite a "Set up later",
     * a Back or a tap that landed first, and never clears a dismissal. @return the stage stored, else null.
     */
    suspend fun advanceOnboardingStep(from: OnboardingStage, to: OnboardingStage): OnboardingStage? {
        var reached: OnboardingStage? = null
        dataStore.edit { preferences ->
            reached = null
            if (to <= from || storedOnboardingStep(preferences) != from.ordinal) return@edit
            if (preferences[Keys.ONBOARDING_DISMISSED] == true || preferences[Keys.ONBOARDING_COMPLETE] == true) return@edit
            preferences[Keys.ONBOARDING_STEP] = to.ordinal
            preferences[Keys.ONBOARDING_VERSION] = 2
            reached = to
        }
        return reached
    }

    /** The step `mapState` reads: steps stored before version 2 restart setup. */
    private fun storedOnboardingStep(preferences: Preferences): Int =
        if (preferences[Keys.ONBOARDING_VERSION] == 2) preferences[Keys.ONBOARDING_STEP] ?: 0 else 0

    /** One journal for the narrow gap between the provider commit and the step/speech commit.
     * Keep the attempted selection for explicit retry after recovery. It never drives dictation. */
    data class SetupAttempt(val language: String, val models: SetupModels, val before: SetupPolish,
        val id: String = java.util.UUID.randomUUID().toString(),
    ) {
        val after = before.choosing(models.polish).let {
            if (it == before || before.mode == PolishMode.PROVIDER || before.explicitlyOff) before else it.copy(owner = id)
        }
        val draft get() = listOf(language, models.speech.id, models.polish?.wire.orEmpty()).joinToString("|")
        fun encode() = listOf(draft, id, before.mode.name, before.model.wire, before.owner, before.pending).joinToString("|")

        companion object {
            fun draft(value: String): SetupDraft {
                val fields = value.split('|', limit = 4)
                return SetupDraft(fields[0], SpeechEngine.of(fields[1]), LocalPolishModel.fromWireOrNull(fields[2]))
            }

            fun decode(value: String): SetupAttempt {
                val fields = value.split('|', limit = 8)
                val models = SetupModels(SpeechEngine.of(fields[1]), LocalPolishModel.fromWireOrNull(fields[2]))
                return SetupAttempt(fields[0], models, SetupPolish(PolishMode.valueOf(fields[4]),
                    LocalPolishModel.fromWire(fields[5]), fields[7], fields[6]), fields[3])
            }
        }
    }

    private suspend fun recoverLocked(provider: ProviderConfigurationRepository) {
        val raw = dataStore.data.first()[Keys.SETUP_ATTEMPT] ?: return
        val attempt = SetupAttempt.decode(raw)
        provider.changeSetupPolish(attempt.after, attempt.before)
        dataStore.edit {
            it[Keys.SETUP_RETRY] = attempt.draft
            it.remove(Keys.SETUP_ATTEMPT)
        }
    }

    suspend fun recoverSetup(provider: ProviderConfigurationRepository): SetupDraft? =
        setupLock.withLock {
            recoverLocked(provider)
            dataStore.data.first()[Keys.SETUP_RETRY]?.let(SetupAttempt::draft)
        }

    // Normal takes skip DataStore after the first check. A pending write re-arms recovery.
    suspend fun policyForTake(provider: ProviderConfigurationRepository) = setupLock.withLock {
        if (!setupChecked) {
            recoverLocked(provider)
            setupChecked = true
        }
        provider.loadPolicy()
    }

    suspend fun confirmSetup(language: String, models: SetupModels, cloud: Boolean, provider: ProviderConfigurationRepository) = setupLock.withLock {
        recoverLocked(provider)
        val before = provider.setupPolish()
        check((before.mode == PolishMode.PROVIDER) == cloud)
        check(models.polish == null || !before.explicitlyOff && !cloud)
        val attempt = SetupAttempt(language, models, before)
        val encoded = attempt.encode()
        dataStore.edit { values ->
            check(storedOnboardingStep(values) == OnboardingStage.WELCOME.ordinal)
            check(values[Keys.ONBOARDING_COMPLETE] != true && values[Keys.ONBOARDING_DISMISSED] != true)
            values[Keys.SETUP_ATTEMPT] = encoded
        }
        setupChecked = false
        try {
            check(provider.changeSetupPolish(attempt.before, attempt.after))
            dataStore.edit { values ->
                check(values[Keys.SETUP_ATTEMPT] == encoded)
                check(values[Keys.ONBOARDING_COMPLETE] != true && values[Keys.ONBOARDING_DISMISSED] != true)
                values[Keys.SPEECH_ENGINE] = attempt.models.speech.id
                values[Keys.SETUP_LANGUAGE] = attempt.language
                values[Keys.ONBOARDING_STEP] = OnboardingStage.DOWNLOADS.ordinal
                values[Keys.ONBOARDING_VERSION] = 2
                values.remove(Keys.SETUP_ATTEMPT)
                values.remove(Keys.SETUP_RETRY)
            }
            setupChecked = true
        } catch (failure: Exception) {
            // If cancellation raced a successful final write, the absent journal prevents a rollback.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { recoverLocked(provider) }
            throw failure
        }
    }

    suspend fun setModelDownloadsOnMobileData(allowed: Boolean) {
        dataStore.edit { it[Keys.MODEL_DOWNLOADS_ON_MOBILE_DATA] = allowed }
    }

    /** One answer to a revision's update prompt: [downloadNow] also lets that revision use mobile data (#108). */
    suspend fun answerUpdatePrompt(revisionKey: String, downloadNow: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.ANSWERED_UPDATE_PROMPTS] = (preferences[Keys.ANSWERED_UPDATE_PROMPTS] ?: emptySet()) + revisionKey
            if (downloadNow) {
                preferences[Keys.MOBILE_DATA_APPROVED_REVISIONS] = (preferences[Keys.MOBILE_DATA_APPROVED_REVISIONS] ?: emptySet()) + revisionKey
            }
        }
    }

    suspend fun dismissOnboarding() {
        dataStore.edit { preferences ->
            val priorSetup =
                preferences[Keys.ONBOARDING_COMPLETE] == true || preferences[Keys.ONBOARDING_DISMISSED] == true
            preferences[Keys.ONBOARDING_DISMISSED] = true
            if (preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] == null && !priorSetup) {
                preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] = com.envi.wispr.about.ReleaseNotes.currentContentVersion
            }
        }
    }

    suspend fun resumeOnboarding() {
        dataStore.edit { preferences ->
            val priorSetup =
                preferences[Keys.ONBOARDING_DISMISSED] == true || preferences[Keys.ONBOARDING_COMPLETE] == true
            if (preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] == null && priorSetup) {
                preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] = LEGACY_UNSEEN_VERSION
            }
            preferences[Keys.ONBOARDING_DISMISSED] = false
        }
    }

    /** @return whether this call completed setup, read and written in ONE edit, so a completion counts once (#563). */
    suspend fun completeOnboarding(stillCurrent: (SpeechEngine) -> Boolean = { true }): Boolean {
        var completedNow = false
        dataStore.edit { preferences ->
            if (preferences[Keys.SETUP_ATTEMPT] != null || preferences[Keys.SETUP_RETRY] != null || !stillCurrent(SpeechEngine.of(preferences[Keys.SPEECH_ENGINE]))) return@edit
            completedNow = preferences[Keys.ONBOARDING_COMPLETE] != true
            val priorSetup =
                preferences[Keys.ONBOARDING_COMPLETE] == true || preferences[Keys.ONBOARDING_DISMISSED] == true
            preferences[Keys.ONBOARDING_COMPLETE] = true
            preferences[Keys.ONBOARDING_DISMISSED] = false
            if (preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] == null && !priorSetup) {
                preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] = com.envi.wispr.about.ReleaseNotes.currentContentVersion
            }
        }
        return completedNow
    }

    suspend fun markWhatsNewSeen(version: String = com.envi.wispr.about.ReleaseNotes.currentContentVersion) {
        dataStore.edit { preferences ->
            if (preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] != version) {
                preferences[Keys.LAST_SEEN_WHATS_NEW_VERSION] = version
            }
        }
    }

    /**
     * The Play rating prompt's inputs, read once from storage (#611). Null when the read fails: the prompt then
     * stays quiet, so it never decides from the defaults [state] emits after an I/O error.
     */
    suspend fun readReviewPromptPrefs(): com.envi.wispr.about.ReviewPromptPrefs? = try {
        val preferences = dataStore.data.first()
        com.envi.wispr.about.ReviewPromptPrefs(
            onboardingComplete = preferences[Keys.ONBOARDING_COMPLETE] ?: false,
            lastAskedMs = preferences[Keys.REVIEW_PROMPT_LAST_ASKED_MS],
            noticeUsed = preferences[Keys.RATING_NOTICE_USED] ?: false,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /**
     * Takes the one rating notification (#671): true for the single caller that may act on it. With [posting] it also
     * starts the shared 90-day cooldown, and is refused while one runs; without, the card may still ask.
     */
    suspend fun claimRatingNotice(nowMs: Long, posting: Boolean): Boolean {
        var won = false
        dataStore.edit {
            val held = posting && com.envi.wispr.about.ReviewPolicy.coolingDown(it[Keys.REVIEW_PROMPT_LAST_ASKED_MS], nowMs)
            won = it[Keys.RATING_NOTICE_USED] != true && !held
            if (won) {
                it[Keys.RATING_NOTICE_USED] = true
                if (posting) it[Keys.REVIEW_PROMPT_LAST_ASKED_MS] = nowMs
            }
        }
        return won
    }

    /**
     * Starts the rating requests' shared 90-day cooldown (#611, #671): before Play is asked to show its card, and once
     * the user has opened the Play listing to rate.
     */
    suspend fun setReviewPromptLastAskedMs(nowMs: Long) {
        dataStore.edit { it[Keys.REVIEW_PROMPT_LAST_ASKED_MS] = nowMs }
    }

    suspend fun setDynamicColorEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.DYNAMIC_COLOR] = enabled
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { preferences ->
            preferences[Keys.THEME_MODE] = mode.storageKey
        }
    }

    suspend fun setSpeechModelUnload(choice: SpeechModelUnload) {
        dataStore.edit { preferences -> preferences[Keys.SPEECH_MODEL_UNLOAD] = choice.storageKey }
    }

    suspend fun setSpeechEngine(engine: SpeechEngine) {
        dataStore.edit { preferences -> preferences[Keys.SPEECH_ENGINE] = engine.id }
    }

    /** Moves the choice off a removed engine, unless the user has picked another one since (#644). */
    suspend fun moveSpeechEngine(from: SpeechEngine, to: SpeechEngine) {
        dataStore.edit { preferences ->
            if (SpeechEngine.of(preferences[Keys.SPEECH_ENGINE]) == from) preferences[Keys.SPEECH_ENGINE] = to.id
        }
    }

    suspend fun setMemorySaver(on: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.MEMORY_SAVER] = on }
    }

    suspend fun setBubbleLook(look: BubbleLook) {
        dataStore.edit { preferences -> preferences[Keys.BUBBLE_LOOK] = look.storageKey }
    }

    suspend fun setFillerRemovalEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.FILLER_REMOVAL] = enabled
        }
    }

    suspend fun setEmojiFormatterEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.EMOJI_FORMATTER] = enabled
        }
    }

    suspend fun setEnglishSpelling(spelling: com.envi.wispr.cleanup.EnglishSpelling) {
        dataStore.edit { it[Keys.ENGLISH_SPELLING] = spelling.name }
    }

    suspend fun setSpokenPunctuationEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.SPOKEN_PUNCTUATION] = enabled
        }
    }

    suspend fun setCasualModeEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.CASUAL_MODE] = enabled
        }
    }

    suspend fun setAutoCopyToClipboard(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.AUTO_COPY_TO_CLIPBOARD] = enabled }
    }

    suspend fun setRestoreClipboardAfterPaste(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.RESTORE_CLIPBOARD_AFTER_PASTE] = enabled }
    }

    suspend fun setSmartInsertionEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.SMART_INSERTION] = enabled }
    }

    suspend fun setAutoStopOnSilenceEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.AUTO_STOP_ON_SILENCE] = enabled }
    }

    suspend fun setInputDevicePick(pick: InputDevicePick) {
        dataStore.edit { preferences -> preferences[Keys.INPUT_DEVICE_PICK] = pick.serialize() }
    }

    suspend fun setKeepEarbudsReady(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.KEEP_EARBUDS_READY] = enabled }
    }

    /**
     * The hidden Developer page's stored values (#378), kept OUT of [AppPreferencesState] on purpose: that
     * state feeds `app.launched` and the settings telemetry, and neither the unlock nor the two switches may
     * ever reach PostHog or Sentry. A switch never set reads null; `DeveloperSwitches` owns its default (on in
     * a debuggable build, off otherwise) and is the only writer of these keys.
     */
    val developerStored: Flow<DeveloperStored> = dataStore.data
        .map { preferences ->
            DeveloperStored(
                unlocked = preferences[Keys.DEVELOPER_UNLOCKED] ?: false,
                detailedLog = preferences[Keys.DETAILED_LOG],
                keepRecordings = preferences[Keys.KEEP_RECORDINGS],
            )
        }
        .catch { exception ->
            if (exception is IOException) {
                DebugLogger.error(TAG, "Developer settings read failed; using defaults", exception)
                emit(DeveloperStored(unlocked = false, detailedLog = false, keepRecordings = false))
            } else {
                throw exception
            }
        }

    /**
     * Reads only the mobile-data model download keys so unrelated malformed settings such as speech processing
     * cannot affect download decisions, failing closed to Wi-Fi only on [IOException].
     */
    internal suspend fun readModelDownloadPolicy(): Pair<Boolean, Set<String>> {
        return try {
            val preferences = dataStore.data.first()
            val allowsMobileData = preferences[Keys.MODEL_DOWNLOADS_ON_MOBILE_DATA] ?: false
            val approvedRevisions = preferences[Keys.MOBILE_DATA_APPROVED_REVISIONS].orEmpty()
            allowsMobileData to approvedRevisions
        } catch (failure: IOException) {
            DebugLogger.error(TAG, "Download policy read failed; using Wi-Fi only", failure)
            false to emptySet()
        }
    }

    /**
     * Where the idle bubble may appear (#523), outside [AppPreferencesState] (see [BubbleVisibilityStored]).
     * A read failure emits the defaults, so the bubble fails OPEN in every app: a wrong hide costs the primary
     * trigger, a wrong show costs one button on screen.
     */
    val bubbleVisibilityStored: Flow<BubbleVisibilityStored> = dataStore.data
        .map { preferences ->
            BubbleVisibilityStored(
                hiddenApps = preferences[Keys.BUBBLE_HIDDEN_APPS] ?: emptySet(),
                showOnPasswords = preferences[Keys.BUBBLE_SHOW_ON_PASSWORDS] ?: false,
            )
        }
        .catch { exception ->
            if (exception is IOException) emit(BubbleVisibilityStored()) else throw exception
        }

    /** Adds or removes one app; a blank package name is never stored. */
    suspend fun setBubbleHiddenInApp(packageName: String, hidden: Boolean) {
        if (packageName.isBlank()) return
        dataStore.edit { preferences ->
            val current = preferences[Keys.BUBBLE_HIDDEN_APPS] ?: emptySet()
            preferences[Keys.BUBBLE_HIDDEN_APPS] = if (hidden) current + packageName else current - packageName
        }
    }

    suspend fun setBubbleShowOnPasswords(show: Boolean) {
        dataStore.edit { preferences -> preferences[Keys.BUBBLE_SHOW_ON_PASSWORDS] = show }
    }

    suspend fun setDeveloperUnlocked() {
        dataStore.edit { it[Keys.DEVELOPER_UNLOCKED] = true }
    }

    suspend fun setDetailedLog(on: Boolean) {
        dataStore.edit { it[Keys.DETAILED_LOG] = on }
    }

    suspend fun setKeepRecordings(on: Boolean) {
        dataStore.edit { it[Keys.KEEP_RECORDINGS] = on }
    }

    /** Clamped on the way in as well as on the way out, so a bad value never reaches storage. */
    suspend fun setSilencePauseSeconds(seconds: Float) {
        val safe = SilenceStopDetector.sanitisePauseSeconds(seconds)
        dataStore.edit { preferences -> preferences[Keys.SILENCE_PAUSE_SECONDS] = safe }
    }

    /** Deliberate per-install opt-in, kept out of the shared settings telemetry snapshot. */
    val dictionaryConsent: Flow<Boolean> = dataStore.data.map {
        it[Keys.DICTIONARY_REQUESTED] == true &&
            it[Keys.DICTIONARY_NOTICE_VERSION] == com.envi.wispr.dictionary.DictionaryConsent.NOTICE_VERSION
    }.catch { failure -> if (failure is IOException) emit(false) else throw failure }

    suspend fun setDictionaryConsent(enabled: Boolean, noticeVersion: Int) {
        dataStore.edit {
            it[Keys.DICTIONARY_REQUESTED] = enabled
            if (enabled) it[Keys.DICTIONARY_NOTICE_VERSION] = noticeVersion
        }
    }

    private object Keys {
        val SETUP_RETRY = stringPreferencesKey("setup_retry")
        val SETUP_ATTEMPT = stringPreferencesKey("setup_attempt")
        val SETUP_LANGUAGE = stringPreferencesKey("setup_language")
        val DICTIONARY_REQUESTED = booleanPreferencesKey("dictionary_requested")
        val DICTIONARY_NOTICE_VERSION = intPreferencesKey("dictionary_notice_version")
        val BUBBLE_HIDDEN_APPS = stringSetPreferencesKey("bubble_hidden_apps")
        val BUBBLE_SHOW_ON_PASSWORDS = booleanPreferencesKey("bubble_show_on_passwords")
        val RECORDING_SOUNDS = booleanPreferencesKey("recording_sounds_enabled")
        val RECORDING_SOUND_PAIRING = stringPreferencesKey("recording_sound_pairing")
        val RECORDING_SOUND_VOLUME = stringPreferencesKey("recording_sound_volume")
        val RECORDING_VIBRATION = booleanPreferencesKey("recording_vibration_enabled")
        val ONBOARDING_VERSION = intPreferencesKey("onboarding_version")
        // The setup-only key since before #108; its stored value is the setting's, so it keeps its name on disk.
        val MODEL_DOWNLOADS_ON_MOBILE_DATA = booleanPreferencesKey("onboarding_mobile_data")
        val MOBILE_DATA_APPROVED_REVISIONS = stringSetPreferencesKey("model_mobile_data_approved_revisions")
        val ANSWERED_UPDATE_PROMPTS = stringSetPreferencesKey("model_update_prompts_answered")
        val ONBOARDING_STEP = intPreferencesKey("onboarding_step")
        val ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        val ONBOARDING_DISMISSED = booleanPreferencesKey("onboarding_dismissed")
        val LAST_SEEN_WHATS_NEW_VERSION = stringPreferencesKey("last_seen_whats_new_version")
        val REVIEW_PROMPT_LAST_ASKED_MS = longPreferencesKey("review_prompt_last_asked_ms")
        val RATING_NOTICE_USED = booleanPreferencesKey("rating_notice_used")
        val SPEECH_PROCESSING = stringPreferencesKey("speech_processing")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val BUBBLE_LOOK = stringPreferencesKey("bubble_look")
        val SPEECH_MODEL_UNLOAD = stringPreferencesKey("speech_model_unload")
        val MEMORY_SAVER = booleanPreferencesKey("memory_saver")
        val SPEECH_ENGINE = stringPreferencesKey("speech_engine")
        val FILLER_REMOVAL = booleanPreferencesKey("filler_removal_enabled")
        val EMOJI_FORMATTER = booleanPreferencesKey("emoji_formatter_enabled")
        val ENGLISH_SPELLING = stringPreferencesKey("english_spelling")
        val SPOKEN_PUNCTUATION = booleanPreferencesKey("spoken_punctuation_enabled")
        val CASUAL_MODE = booleanPreferencesKey("casual_mode_enabled")
        val AUTO_COPY_TO_CLIPBOARD = booleanPreferencesKey("auto_copy_to_clipboard")
        val RESTORE_CLIPBOARD_AFTER_PASTE = booleanPreferencesKey("restore_clipboard_after_paste")
        val SMART_INSERTION = booleanPreferencesKey("smart_insertion_enabled")
        val AUTO_STOP_ON_SILENCE = booleanPreferencesKey("auto_stop_on_silence_enabled")
        val SILENCE_PAUSE_SECONDS = floatPreferencesKey("silence_pause_seconds")
        val INPUT_DEVICE_PICK = stringPreferencesKey("input_device_pick")
        val KEEP_EARBUDS_READY = booleanPreferencesKey("keep_earbuds_ready")
        val DEVELOPER_UNLOCKED = booleanPreferencesKey("developer_unlocked")
        val DETAILED_LOG = booleanPreferencesKey("developer_detailed_log")
        val KEEP_RECORDINGS = booleanPreferencesKey("developer_keep_recordings")
    }

    internal companion object {
        private val setupLock = Mutex()
        @Volatile private var setupChecked = false
        private const val TAG = "AppPreferences"
        private const val LEGACY_UNSEEN_VERSION = ""

        internal fun corruptionHandler(
            onCorrupt: (CorruptionException) -> Unit = { failure ->
                DebugLogger.error(TAG, "Settings file corrupt; reset to defaults", failure)
            },
        ): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { failure ->
                onCorrupt(failure)
                // Pin debug switches off after corruption recovery so debuggable builds never silently
                // re-enable detailed logging or recording retention across a corrupted store reset.
                preferencesOf(
                    Keys.DETAILED_LOG to false,
                    Keys.KEEP_RECORDINGS to false,
                )
            }
    }
}
