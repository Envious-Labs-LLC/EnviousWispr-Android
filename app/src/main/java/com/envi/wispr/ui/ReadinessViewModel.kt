package com.envi.wispr.ui

import android.Manifest
import android.content.Context
import android.os.PowerManager
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.paste.AccessibilityPermission
import com.envi.wispr.paste.AccessibilityShortcut
import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.AutoPasteReadiness
import com.envi.wispr.paste.LastServiceStop
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.paste.PasteLifecycle
import com.envi.wispr.paste.StopMarkerState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal data class AppReadiness(
    val microphoneGranted: Boolean = false,
    val notificationsGranted: Boolean = false,
    /** UNCHECKED until the first real read, so a default can never pass for a verified revocation (#131). */
    val accessibility: AccessibilityPermissionCheck = AccessibilityPermissionCheck.UNCHECKED,
    /** Some speech engine can dictate now (#644). */
    val speechModelReady: Boolean = false,
    /** The speech engines whose models are usable now; the Transcription page and the model cards read each one (#644). */
    val speechEnginesReady: Set<SpeechEngine> = emptySet(),
    val polishModelReady: Boolean = false,
    val onboardingPolishModelReady: Boolean = false,
    val eg1PolishModelReady: Boolean = false,
    /**
     * False until the first file check answers (#403). The model fields hold their `false` defaults
     * until then, which is "not checked yet", never "missing"; a surface that alarms on a missing model
     * waits for this.
     */
    val modelsChecked: Boolean = false,
    /** An Android accessibility shortcut is assigned to our service (#475); using it switches auto-paste off. */
    val accessibilityShortcutOn: Boolean = false,
    /**
     * Whether Android lets the app ignore battery optimisation (#622): what choosing Unrestricted in App info sets.
     * Null until read, or when the read failed; the battery help shows only on a read `false`.
     */
    val batteryUnrestricted: Boolean? = null,
    /**
     * Whether auto-paste is verified revoked, unbound, and recorded an orderly stop ([LastServiceStop.CLEAN])
     * after previously connecting on this install (#622 Part 2). Derived live in [ReadinessViewModel.state]
     * from [accessibility] and `PasteAccessibilityService.lifecycle.current` (never stored from resume alone);
     * false on UNCHECKED, GRANTED, bound, Loading, Unavailable, NEVER, and UNCLEAN.
     */
    val autoPasteStoppedCleanly: Boolean = false,
) {
    val requiredModelsReady: Boolean
        get() = speechModelReady && polishModelReady

    val coreReady: Boolean
        get() = microphoneGranted && requiredModelsReady

    /**
     * The facts `refreshPermissions` reads on every resume, so a change made in Android Settings shows on return; the
     * model fields stay as the file check left them. Every permission-side field goes through here (#475: the
     * shortcut fact once missed this path and never reached the screen).
     */
    fun withPermissionFacts(
        microphoneGranted: Boolean,
        notificationsGranted: Boolean,
        accessibility: AccessibilityPermissionCheck,
        accessibilityShortcutOn: Boolean,
        batteryUnrestricted: Boolean?,
    ): AppReadiness = copy(
        microphoneGranted = microphoneGranted,
        notificationsGranted = notificationsGranted,
        accessibility = accessibility,
        accessibilityShortcutOn = accessibilityShortcutOn,
        batteryUnrestricted = batteryUnrestricted,
    )
}

/** The platform facts every screen reads (#218): permissions, models, and the live auto-paste answer. */
internal data class ReadinessUiState(
    /** False only in the initial value; every value built from a real emission sets it (the root gate). */
    val loaded: Boolean = false,
    val readiness: AppReadiness = AppReadiness(),
    val autoPaste: AutoPasteAvailability = AutoPasteReadiness.initial,
)

/**
 * Owns what the app knows about the phone (#218): the permission and model snapshot the activity pushes,
 * joined with the paste service's pushed liveness. It lives in `ui/` because it reads the platform and two
 * packages, not one feature.
 */
internal class ReadinessViewModel(
    private val appContext: Context,
) : ViewModel() {
    private val readiness = MutableStateFlow(AppReadiness())

    init {
        // Off the main thread; until it answers, readiness gives the answer it gave before #131.
        PasteAccessibilityService.loadStopMarker(appContext)
    }

    // Derived, never stored. AppReadiness is a snapshot written wholesale from the Settings screen,
    // so a liveness field inside it would go stale between pushes; combining here gives the answer
    // exactly one producer and no second home (`architecture-rules.md` RULE: own-state-locally).
    // Assigned directly, with no operator after it: AutoPasteReadiness.observe owns the join, and
    // projecting its answer back down here would put the permission fact in charge again.
    private val autoPaste = AutoPasteReadiness.observe(
        permission = readiness.map { it.accessibility },
        lifecycle = PasteAccessibilityService.lifecycle.current,
    )

    val state: StateFlow<ReadinessUiState> = observeReadinessState(
        readiness = readiness,
        autoPaste = autoPaste,
        lifecycle = PasteAccessibilityService.lifecycle.current,
    ).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ReadinessUiState(),
    )

    fun updateVerifiedModels(snapshot: AppReadiness) {
        readiness.value = readiness.value.withVerifiedModels(snapshot)
    }

    fun refreshPermissions() {
        readiness.value = readiness.value.withPermissionFacts(
            microphoneGranted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            notificationsGranted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            accessibility = AccessibilityPermissionCheck.of(AccessibilityPermission.isGranted(appContext)),
            accessibilityShortcutOn = AccessibilityShortcut.assignedToUs(appContext),
            batteryUnrestricted = runCatching {
                appContext.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(appContext.packageName)
            }.getOrNull(),
        )
    }

    class Factory(
        private val appContext: Context,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ReadinessViewModel::class.java))
            return ReadinessViewModel(appContext) as T
        }
    }
}

/**
 * Pure UI-presentation predicate for #622 Part 2: true ONLY when accessibility is verified revoked,
 * no paste service instance is bound, and the in-memory stop marker loaded as [LastServiceStop.CLEAN].
 * Exhaustive so any new permission, marker, or stop state breaks compilation here.
 */
internal fun isCleanAutoPasteStop(
    accessibility: AccessibilityPermissionCheck,
    lifecycle: PasteLifecycle,
): Boolean = when (accessibility) {
    AccessibilityPermissionCheck.UNCHECKED,
    AccessibilityPermissionCheck.GRANTED,
    -> false
    AccessibilityPermissionCheck.REVOKED ->
        !lifecycle.bound && when (val marker = lifecycle.marker) {
            StopMarkerState.Loading,
            StopMarkerState.Unavailable,
            -> false
            is StopMarkerState.Available -> when (marker.stop) {
                LastServiceStop.NEVER,
                LastServiceStop.UNCLEAN,
                -> false
                LastServiceStop.CLEAN -> true
            }
        }
}

/**
 * Joins [readiness], the observed [autoPaste] availability, and [lifecycle] into [ReadinessUiState],
 * deriving [AppReadiness.autoPasteStoppedCleanly] live whenever any source updates (#622 Part 2).
 */
internal fun observeReadinessState(
    readiness: Flow<AppReadiness>,
    autoPaste: Flow<AutoPasteAvailability>,
    lifecycle: Flow<PasteLifecycle>,
): Flow<ReadinessUiState> = combine(readiness, autoPaste, lifecycle) { currentReadiness, autoPasteStatus, currentLifecycle ->
    ReadinessUiState(
        loaded = true,
        readiness = currentReadiness.copy(
            autoPasteStoppedCleanly = isCleanAutoPasteStop(currentReadiness.accessibility, currentLifecycle),
        ),
        autoPaste = autoPasteStatus,
    )
}

/**
 * Reads the facts Android will only answer when asked. Auto-paste LIVENESS is not one of them: the
 * setting string still names a service that has crashed, and so do `AccessibilityManager.isEnabled`
 * and `getEnabledAccessibilityServiceList`, which project the same setting. Liveness is pushed by
 * `PasteAccessibilityService.isBound`, and the two are combined in [ReadinessViewModel].
 */
internal fun readAppReadiness(
    context: Context,
    polishModel: ModelDescriptor = ModelManifest.s1,
): AppReadiness {
    val accessibility = AccessibilityPermissionCheck.of(AccessibilityPermission.isGranted(context))

    // "Can I dictate" (#108): a previous revision still verifies while its update downloads. The model cards keep
    // reading the current revision through ModelWorkViewModel, so they still offer the update.
    // Checked side by side: the first check after the app starts reads every byte of each, gigabytes in all, and no engine
    // can be picked until it answers (#644).
    val installed = (SpeechEngine.entries.map { it.descriptor } + ModelManifest.s1 + ModelManifest.eg1Micro + polishModel).distinct()
        .parallelStream().filter { runCatching { ModelStorage.installed(context, it) }.getOrNull() != null }.map { it.id }.collect(java.util.stream.Collectors.toSet())
    val speechEngines = SpeechEngine.entries.filterTo(mutableSetOf()) { it.descriptor.id in installed }
    val s1Ready = ModelManifest.s1.id in installed
    val eg1Ready = ModelManifest.eg1Micro.id in installed
    val selectedPolishReady = polishModel.id in installed

    return AppReadiness(
        microphoneGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED,
        notificationsGranted =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED,
        accessibility = accessibility,
        speechModelReady = speechEngines.isNotEmpty(),
        speechEnginesReady = speechEngines,
        polishModelReady = selectedPolishReady,
        onboardingPolishModelReady = s1Ready,
        eg1PolishModelReady = eg1Ready,
        modelsChecked = true,
    )
}
