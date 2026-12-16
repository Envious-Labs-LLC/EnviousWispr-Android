package com.envi.wispr.telemetry

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.vocabulary.CustomTermRepository
import kotlinx.coroutines.flow.first

/**
 * The `app.launched` row's facts (issue #176, plan §3.1): the phone, the permissions, the models and
 * the PERSISTED settings, read once per main-process run by the bootstrap. Settings are projections of
 * what is stored, never the UI's defaults: a booleans is `on`/`off`, the pause is a number, the bubble
 * look is its enum name, the microphone pick is `auto`/`picked` (the product name never leaves), and
 * the polish policy is `PolishContext`'s token. A read that fails is the `unknown` token for every
 * setting, so a stranger's phone that cannot read its preferences is visible as such.
 */
internal object AppLaunchFacts {
    const val UNKNOWN = "unknown"

    suspend fun read(context: Context, freshInstall: Boolean): AnalyticsEvent.AppLaunched {
        val preferences = runCatching { AppPreferences(context).authoritativeState.first() }.getOrNull()
        val policyRead = runCatching { ProviderConfigurationRepository(context).loadPolicy() }.getOrNull()
        val policy = policyRead?.freshPolicy?.let { PolishContext.from(it).encode() } ?: UNKNOWN
        val selectedLocalModel = when (val fresh = policyRead?.freshPolicy) {
            is PolishPolicy.LocalS1 -> fresh.model
            null -> null
            else -> runCatching { ProviderConfigurationRepository(context).loadLocalPolishModel() }.getOrNull()
        }
        val localPolishModel = selectedLocalModel?.wire ?: UNKNOWN
        val customWords = runCatching { CustomTermRepository(context).list().size }.getOrNull()
        // Read once (#622), after the stop marker: the legacy field keeps its false fallback; the auto-paste facts see the failure.
        val autoPaste = AutoPasteLaunchFacts.read(context)
        return AnalyticsEvent.AppLaunched(
            deviceModel = Build.MODEL.orEmpty(),
            osVersion = Build.VERSION.RELEASE.orEmpty(),
            isFreshInstall = freshInstall,
            // Whether the phone can dictate and polish now (#108, #528), so a previous revision mid-update counts as ready.
            modelsReady = runCatching {
                isModelsReady(selectedLocalModel) { descriptor -> ModelStorage.usable(context, descriptor) != null }
            }.getOrDefault(false),
            accessibilityGranted = autoPaste.granted ?: false,
            micGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            onboardingComplete = preferences?.onboardingComplete ?: false,
            customWordsCount = customWords,
            installSource = InstallSource.of(context),
            testLab = runCatching { Settings.System.getString(context.contentResolver, FIREBASE_TEST_LAB) == "true" }.getOrDefault(false),
            settings = settingsProjection(preferences, policy, localPolishModel),
            autoPaste = autoPaste.facts,
        )
    }

    /** Whether speech recognition and the selected local polish model are both usable (#528). */
    internal fun isModelsReady(
        selectedLocalModel: LocalPolishModel?,
        isUsable: (ModelDescriptor) -> Boolean,
    ): Boolean =
        SpeechEngine.entries.any { isUsable(it.descriptor) } &&
            selectedLocalModel != null &&
            isUsable(selectedLocalModel.descriptor())

    /** Firebase's documented marker on Test Lab and Play pre-launch report devices (#468). */
    private const val FIREBASE_TEST_LAB = "firebase.test.lab"

    /** Pure, so the projection is testable against a literal without a phone. */
    fun settingsProjection(
        state: AppPreferencesState?,
        polishPolicy: String,
        localPolishModel: String = if (state == null) UNKNOWN else LocalPolishModel.S1_MINI.wire,
    ): Map<String, Any> {
        if (state == null) {
            return SETTING_KEYS.associateWith { UNKNOWN } + mapOf(
                POLISH_POLICY to polishPolicy,
                LOCAL_POLISH_MODEL to localPolishModel,
            )
        }
        return mapOf(
            FILLER_REMOVAL to onOff(state.fillerRemovalEnabled),
            EMOJI_FORMATTER to onOff(state.emojiFormatterEnabled),
            SPOKEN_PUNCTUATION to onOff(state.spokenPunctuationEnabled),
            AUTO_COPY_TO_CLIPBOARD to onOff(state.autoCopyToClipboard),
            RESTORE_CLIPBOARD_AFTER_PASTE to onOff(state.restoreClipboardAfterPaste),
            SMART_INSERTION to onOff(state.smartInsertionEnabled),
            AUTO_STOP_ON_SILENCE to onOff(state.autoStopOnSilenceEnabled),
            SILENCE_PAUSE_SECONDS to state.silencePauseSeconds,
            INPUT_DEVICE to TakeFacts.inputDeviceToken(state.inputDevicePick),
            SHOW_BLUETOOTH_TIPS to onOff(state.showBluetoothTips),
            KEEP_EARBUDS_READY to onOff(state.keepEarbudsReady),
            DYNAMIC_COLOR to onOff(state.dynamicColorEnabled),
            BUBBLE_LOOK to state.bubbleLook.name.lowercase(),
            SPEECH_ENGINE to state.speechEngine.id,
            POLISH_POLICY to polishPolicy,
            LOCAL_POLISH_MODEL to localPolishModel,
        )
    }

    const val ON = "on"
    const val OFF = "off"

    fun onOff(value: Boolean): String = if (value) ON else OFF

    // The setting names: the `app.launched` keys AND the `settings.changed` row's `setting` values (#307).
    const val FILLER_REMOVAL = "filler_removal"
    const val EMOJI_FORMATTER = "emoji_formatter"
    const val SPOKEN_PUNCTUATION = "spoken_punctuation"
    const val AUTO_COPY_TO_CLIPBOARD = "auto_copy_to_clipboard"
    const val RESTORE_CLIPBOARD_AFTER_PASTE = "restore_clipboard_after_paste"
    const val SMART_INSERTION = "smart_insertion"
    const val AUTO_STOP_ON_SILENCE = "auto_stop_on_silence"
    const val SILENCE_PAUSE_SECONDS = "silence_pause_seconds"
    const val INPUT_DEVICE = "input_device"
    const val SHOW_BLUETOOTH_TIPS = "show_bluetooth_tips"
    const val KEEP_EARBUDS_READY = "keep_earbuds_ready"
    const val DYNAMIC_COLOR = "dynamic_color"
    const val BUBBLE_LOOK = "bubble_look"
    const val SPEECH_ENGINE = "speech_engine"
    const val POLISH_POLICY = "polish_policy"
    const val LOCAL_POLISH_MODEL = "local_polish_model"

    /** The ten settings projected as [ON] or [OFF]. */
    val ON_OFF_SETTINGS: List<String> = listOf(
        FILLER_REMOVAL, EMOJI_FORMATTER, SPOKEN_PUNCTUATION, AUTO_COPY_TO_CLIPBOARD, RESTORE_CLIPBOARD_AFTER_PASTE,
        SMART_INSERTION, AUTO_STOP_ON_SILENCE, SHOW_BLUETOOTH_TIPS, KEEP_EARBUDS_READY, DYNAMIC_COLOR,
    )

    /** Every persisted setting the projection reports; [POLISH_POLICY] and [LOCAL_POLISH_MODEL] are the repository's, read separately. */
    private val SETTING_KEYS: List<String> = ON_OFF_SETTINGS + listOf(SILENCE_PAUSE_SECONDS, INPUT_DEVICE, BUBBLE_LOOK, SPEECH_ENGINE)

    /** Every name a `settings.changed` row can carry. */
    val SETTING_NAMES: List<String> = SETTING_KEYS + POLISH_POLICY + LOCAL_POLISH_MODEL
}

/**
 * The current installer of record (#468), including whether that record names Google Play. A closed
 * token: the installer's own package name never leaves the phone. The record is mutable and says nothing about
 * where an APK file was downloaded. [NONE] means no installer of record: adb, a system app, or an installer since
 * removed. A test device is told apart by `test_lab`, not by this token.
 */
internal enum class InstallSource {
    PLAY, GALAXY_STORE, PACKAGE_INSTALLER, NONE, OTHER, UNKNOWN;

    val wire: String get() = name.lowercase()

    companion object {
        /** This copy's installer, read once per call; a read that fails is [UNKNOWN]. Also read by What's New (#38). */
        fun of(context: Context): InstallSource = runCatching {
            from(context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName)
        }.getOrDefault(UNKNOWN)

        /** [installer] is `InstallSourceInfo.installingPackageName`; an installer we do not name is [OTHER]. */
        fun from(installer: String?): InstallSource = when (installer) {
            null -> NONE
            "com.android.vending" -> PLAY
            "com.sec.android.app.samsungapps" -> GALAXY_STORE
            "com.google.android.packageinstaller", "com.android.packageinstaller" -> PACKAGE_INSTALLER
            else -> OTHER
        }
    }
}
