package com.envi.wispr.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.models.ModelDeliveryControlStore
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelDownloadPolicy
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.OwnFieldAdmission
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.shortcuts.RecordingOverlayState
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns only onboarding interaction state; engines and delivery remain in their existing owners.
 *
 * Practice is a REAL dictation: the floating lips appear beside the practice box because the box is
 * the one field of our own the accessibility service admits ([OwnFieldAdmission]), a tap or a hold
 * on them runs the session owner exactly as a Gmail field would, and the words land through the
 * normal insertion path. This model only watches: the owner's published phase for the headline, and
 * the History row the take wrote for the verdict ([judgePracticeTake]).
 */
internal class OnboardingViewModel(application: Application, private val saved: SavedStateHandle) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val preferences = AppPreferences(context)
    private val refreshes = ModelManifest.ONBOARDING.associate { it.id to MutableStateFlow(0) }
    private val work = WorkManager.getInstance(context)
    private val networkChanges: Flow<Int> = callbackFlow {
        fun emitWifi() { trySend(ModelDownloadPolicy.onWifi(context)) }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = emitWifi()
            override fun onLost(network: Network) = emitWifi()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = emitWifi()
        }
        val registered = connectivity != null && runCatching {
            connectivity.registerDefaultNetworkCallback(callback)
        }.isSuccess
        emitWifi()
        awaitClose {
            if (registered) runCatching { connectivity?.unregisterNetworkCallback(callback) }
        }
    }.conflate().distinctUntilChanged().map { if (it) 1 else 0 }
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)
    private val transcripts by lazy { TranscriptRepository(EnviousWisprDatabase.get(context).transcriptDao()) }
    var practicePhase by mutableStateOf(RecordingOverlayState.Phase.IDLE)
        private set
    var lesson by mutableStateOf(if (saved.get<Boolean>("practice_hold_lesson") == true) PracticeLesson.HOLD else PracticeLesson.TAP)
        private set
    var draft by mutableStateOf(TextFieldValue(saved.get<String>("practice_draft").orEmpty()))
        private set
    /** The tap lesson landed once: Finish setup is available. */
    var practiceComplete by mutableStateOf(saved.get<Boolean>("practice_complete") ?: false)
        private set
    var holdComplete by mutableStateOf(saved.get<Boolean>("practice_hold_complete") ?: false)
        private set
    /** The verdict on the last take, or null before the first take and while one is running. */
    var practiceOutcome by mutableStateOf<PracticeOutcome?>(null)
        private set
    /** The gesture behind the take in progress, or null when there is none or it carried no bubble token. */
    var takeHeld by mutableStateOf<Boolean?>(null)
        private set
    var downloadMessage by mutableStateOf("")
        private set
    /** Calm post-return reassurance on Permissions after leaving for Accessibility and returning ungranted (#642). */
    var accessibilityReassuranceShown by mutableStateOf(saved.get<Boolean>(KEY_ACCESSIBILITY_REASSURANCE) ?: false)
        private set
    private var awaitingAccessibilityReturn: Boolean = saved.get<Boolean>(KEY_AWAITING_ACCESSIBILITY_RETURN) ?: false
    /** Application-owned tracker for identified practice takes so leaving mid-take never drops telemetry (#560). */
    private val practiceTracker by lazy { ModelBootstrapApplication.takeDelivery(context).practice }
    /** The visible practice take for UI rendering; durable reporting lives in [practiceTracker] (#176, #560). */
    private val practiceLazy = lazy { PracticeTakeFollower(practiceTracker) }
    private val practice by practiceLazy
    private var rows: List<TranscriptEntity> = emptyList()
    private var trackerState: PracticeTrackerState = PracticeTrackerState()
    private var watching: Job? = null
    /** Outlives a rotation, so the last permission asked for is not forgotten (#642). */
    val permissionReport = SetupPermissionReport(Telemetry::capture)
    private val engines = EngineWarmUp(context, viewModelScope)
    /** Clearable launcher-icon holder read at draw time without retaining [ImageBitmap]s in Compose snapshot state. */
    internal val iconWall = ClearableIconWall()
    val wallVersion: StateFlow<Int> get() = iconWall.wallVersion
    internal val demoIconLoadRequests: Int get() = iconLoader.loadRequests
    /** The phone's own launcher icons for the demo's first scene; empty until [loadDemoIcons] has run. */
    val demoIcons: StateFlow<List<ImageBitmap>> get() = icons
    private val icons = MutableStateFlow<List<ImageBitmap>>(emptyList())
    @Volatile internal var queryLauncherActivities: (PackageManager, Intent) -> List<ResolveInfo> = { pm, intent ->
        pm.queryIntentActivities(intent, 0)
    }
    private val iconLoader = DemoIconLoader(
        scope = viewModelScope,
        iconWall = iconWall,
        iconsFlow = icons,
    ) { loadLauncherIcons(context) }
    val practicing: Boolean get() = practicePhase != RecordingOverlayState.Phase.IDLE || practiceOutcome == PracticeOutcome.WORKING

    private fun modelFlow(model: ModelDescriptor): Flow<ModelUiState> {
        val observations = combine(
            work.getWorkInfosForUniqueWorkFlow(ModelDeliveryWorker.downloadWorkName(model)),
            work.getWorkInfosForUniqueWorkFlow(ModelDeliveryWorker.adoptionWorkName(model)),
        ) { download, adoption -> preferredModelWork(download, adoption) }
        return observeSetupModelProgress(observations, refreshes.getValue(model.id), viewModelScope,
            verify = { ModelStorage.isReady(context, model) },
            project = { info, ready ->
                val state = workUiState(info, ready, model, context)
                if (state.action == com.envi.wispr.models.ModelUiAction.RESUME) state.copy(
                    bytes = com.envi.wispr.models.ModelDeliveryStore(ModelStorage.root(context)).stagedBytes(model),
                    total = model.files.sumOf { it.expectedBytes },
                ) else state
            },
            reproject = networkChanges)
    }

    val downloads = combine(modelFlow(ModelManifest.parakeet), modelFlow(ModelManifest.s1)) { speech, polish -> listOf(speech, polish) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun isSetupModelReady(index: Int, model: ModelDescriptor): Boolean =
        downloads.value.getOrNull(index)?.health == ModelHealth.READY ||
            runCatching { ModelStorage.installed(context, model) }.getOrNull() == model

    fun startSetup() {
        viewModelScope.launch {
            // Navigation is committed before worker admission. No late write can undo Back.
            preferences.setOnboardingStep(OnboardingStage.DOWNLOADS.ordinal)?.let { stage ->
                Telemetry.capture(AnalyticsEvent.OnboardingStageReached(stage.name.lowercase(), Telemetry.secondsSinceProcessStart()))
            }
            downloadAction {
                ModelManifest.ONBOARDING.mapIndexedNotNull { index, model ->
                    if (isSetupModelReady(index, model)) null
                    else model.also { ModelDeliveryWorker.enqueueSetup(context, it) }
                }
            }
        }
    }

    fun resumeDownloads() = downloadAction {
        val controls = ModelDeliveryControlStore(ModelStorage.root(context))
        ModelManifest.ONBOARDING.mapIndexedNotNull { index, model ->
            val alreadyReady = isSetupModelReady(index, model)
            val infos = work.getWorkInfosForUniqueWork(ModelDeliveryWorker.downloadWorkName(model)).get()
            if (infos.any(ModelDeliveryWorker::isRemoving)) return@mapIndexedNotNull null
            val activeWorkState = infos.firstOrNull { !it.state.isFinished }?.state
            val controlState = controls.read(model)
            if (!shouldRestartOnboardingModel(alreadyReady, activeWorkState, controlState)) {
                return@mapIndexedNotNull null
            }
            ModelDeliveryWorker.enqueueSetup(context, model, restart = true)
            model
        }
    }

    fun useMobileData() = downloadAction {
        // "Use mobile data" is the "Download models" setting itself (#108), so later updates follow the same choice.
        preferences.setModelDownloadsOnMobileData(true)
        ModelDeliveryWorker.reapplyNetwork(context)
        ModelManifest.ONBOARDING.filterIndexed { index, model -> !isSetupModelReady(index, model) }
    }

    fun pauseDownloads() = downloadAction {
        ModelManifest.ONBOARDING.mapIndexedNotNull { index, model ->
            if (isSetupModelReady(index, model)) null
            else model.also { ModelDeliveryWorker.pause(context, it) }
        }
    }

    private fun downloadAction(block: suspend () -> Collection<ModelDescriptor>) {
        viewModelScope.launch {
            downloadMessage = ""
            val touched = try {
                withContext(Dispatchers.IO) { block() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                downloadMessage = "Couldn’t update the download. Please try again."
                emptyList()
            }
            touched.forEach { model -> refreshes[model.id]?.update { it + 1 } }
        }
    }

    /** Every edit is accepted, the words the service puts in the box included: the box is a real editor. */
    fun editDraft(value: TextFieldValue) {
        draft = value
        saved["practice_draft"] = value.text
    }

    /** Records that the user opened the Accessibility setup route from Permissions (#642). */
    fun markAccessibilityAsked() {
        awaitingAccessibilityReturn = true
        saved[KEY_AWAITING_ACCESSIBILITY_RETURN] = true
    }

    /** Clears any pending Accessibility return expectation when asking for another permission (#642). */
    fun clearPendingAccessibilityReturn() {
        if (!awaitingAccessibilityReturn) return
        awaitingAccessibilityReturn = false
        saved[KEY_AWAITING_ACCESSIBILITY_RETURN] = false
    }

    /** Updates the calm post-return Accessibility reassurance card when Permissions resumes (#642). */
    fun onPermissionsResumed(autoPaste: AutoPasteAvailability) {
        val returningFromAccessibility = awaitingAccessibilityReturn
        clearPendingAccessibilityReturn()
        updateAccessibilityReassurance(returningFromAccessibility, autoPaste)
    }

    /** Clears the reassurance card as soon as auto-paste becomes live (#642). */
    fun syncAccessibilityReassurance(autoPaste: AutoPasteAvailability) {
        updateAccessibilityReassurance(returningFromAccessibility = false, autoPaste = autoPaste)
    }

    private fun updateAccessibilityReassurance(returningFromAccessibility: Boolean, autoPaste: AutoPasteAvailability) {
        val next = nextAccessibilityReassuranceShown(accessibilityReassuranceShown, returningFromAccessibility, autoPaste)
        if (next != accessibilityReassuranceShown) {
            accessibilityReassuranceShown = next
            saved[KEY_ACCESSIBILITY_REASSURANCE] = next
        }
    }

    /**
     * Once required setup permissions are live on the permissions screen, or while demo or practice is
     * showing AND the app is started (#631): load the engines now, so the first take is quick. Released
     * when the screen moves on or the app stops (Home, lock), because a heavy model held while nothing is
     * on screen is idle cost (`architecture-rules.md` RULE: no-idle-cost; Codex review round 5). Waiting
     * until required permissions are live avoids starting heavy process binds right before the Android
     * Settings trip for Accessibility stops the app and discards them.
     */
    fun warmEngines() {
        engines.start()
        EngineWarmUp.registerActive(engines)
    }

    /**
     * Load up to [DEMO_ICON_LIMIT] launcher icons, once, off the main thread. Only apps a launcher
     * would list (the manifest declares that query); a phone with few of them repeats the wall.
     */
    fun loadDemoIcons() = iconLoader.load()

    /** Cancel any in-flight icon decode and immediately release all retained demo icon bitmaps. */
    fun clearDemoIcons() = iconLoader.clear()

    private suspend fun loadLauncherIcons(appContext: Context): List<ImageBitmap> {
        val pm = appContext.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val size = (DEMO_ICON_PX * appContext.resources.displayMetrics.density).toInt().coerceAtLeast(48)
        val activities = queryLauncherActivities(pm, launcher)
            .filter { it.activityInfo.packageName != appContext.packageName }
            .take(DEMO_ICON_LIMIT)
        return decodeLauncherIconBitmaps(
            entries = activities,
            loadDrawable = { it.loadIcon(pm) },
            rasterize = { it.toBitmap(size, size).asImageBitmap() },
        )
    }

    fun coolEngines() {
        EngineWarmUp.unregisterActive(engines)
        engines.stop()
    }

    /**
     * The practice box is on screen while started: admit it to the accessibility service and follow the
     * owner and History until [leavePractice]. Called on start and undone on stop so translucent
     * `VoiceInputActivity` launches pause without withdrawing admission, while Home/app-switch still
     * withdraws it and split-screen takes remain excluded by focused-window and `PRACTICE_FIELD_ID` checks.
     * Idempotent, so a recomposition costs nothing.
     */
    fun enterPractice() {
        if (watching?.isActive == true) return
        OwnFieldAdmission.admit(PRACTICE_FIELD_ID)
        trackerState = practiceTracker.state.value
        watching = viewModelScope.launch {
            launch { RecordingOverlayState.snapshots.collect { snapshot -> followOwner(snapshot) } }
            launch { practiceTracker.state.collect { latest -> trackerState = latest; judge() } }
            launch { transcripts.transcripts.collect { latest -> rows = latest; judge() } }
        }
    }

    /**
     * Stop following new takes on screen. An in-flight take (not yet IDLE) is cleared from UI state on
     * return, while all identified takes stay tracked in [practiceTracker] so their final verdict still
     * emits `onboarding.practice` once (#560).
     */
    fun leavePractice() {
        watching?.cancel()
        watching = null
        if (practiceLazy.isInitialized() && practice.leave()) {
            practicePhase = RecordingOverlayState.Phase.IDLE
            practiceOutcome = null
            takeHeld = null
        }
        OwnFieldAdmission.withdraw(PRACTICE_FIELD_ID)
        PasteAccessibilityService.refreshBubble()
    }

    /** After the tap lesson landed: teach the hold. */
    fun startHoldLesson() {
        if (practicing) return
        lesson = PracticeLesson.HOLD
        saved["practice_hold_lesson"] = true
        if (practiceLazy.isInitialized()) practice.forgetVisible()
        practiceOutcome = null
    }

    /**
     * Follow the owner's take of the PRACTICE BOX. A take aimed anywhere else (the owner names its
     * target once pinned) is not this screen's: it is not shown and not judged, whatever window is in
     * front (split screen keeps two apps resumed; Codex review round 9).
     */
    private fun followOwner(snapshot: RecordingOverlayState.Snapshot) {
        val busy = snapshot.phase != RecordingOverlayState.Phase.IDLE
        val ours = busy && snapshot.targetFieldId == PRACTICE_FIELD_ID
        if (busy && !ours) {
            // Someone else's take, or ours before the owner has named its target: nothing to show yet.
            val running = practice.take?.takeIf { !it.ended }
            if (running != null) {
                val newerTake = snapshot.takeId != null && running.takeId != null && snapshot.takeId != running.takeId
                if (!newerTake) return
                // IDLE was conflated before the next take started: end the previous practice take first.
                practicePhase = RecordingOverlayState.Phase.IDLE
                practice.follow(ours = false, transcriptId = null, held = null, lesson = lesson, takeId = null)
                takeHeld = null
                judge()
                return
            }
            practicePhase = RecordingOverlayState.Phase.IDLE
            return
        }
        practicePhase = snapshot.phase
        practice.follow(
            ours = ours,
            transcriptId = snapshot.transcriptId.takeIf { it > 0L },
            held = snapshot.requestToken?.held,
            lesson = lesson,
            takeId = snapshot.takeId,
        )
        takeHeld = practice.take?.takeIf { !it.ended }?.held
        judge()
    }

    /** Re-judge the visible take off its terminal delivery outcome (falling back to History). */
    private fun judge() {
        val judgement = practice.judge(rows, trackerState) ?: return
        if (judgement.landedHold) {
            holdComplete = true
            saved["practice_hold_complete"] = true
        }
        if (judgement.landedTap) {
            practiceComplete = true
            saved["practice_complete"] = true
        }
        // Only the visible take drives the screen; earlier takes still resolving only unlock completion.
        if (practice.take == null) return
        practiceOutcome = judgement.shown
    }

    override fun onCleared() {
        clearDemoIcons()
        leavePractice()
        coolEngines()
        super.onCleared()
    }

    companion object {
        /** The practice box's accessibility view id: its Compose test tag, exported as a resource id. */
        const val PRACTICE_FIELD_ID = "envious_practice_field"
        const val DEMO_ICON_LIMIT = 29 // Prime cap so 29 distinct icons stagger diagonally across 7 columns (#631).
        /** Icons draw at 56 dp; 64 dp of pixels keeps them crisp at that size. */
        const val DEMO_ICON_PX = 64
        private const val KEY_ACCESSIBILITY_REASSURANCE = "accessibility_reassurance_shown"
        private const val KEY_AWAITING_ACCESSIBILITY_RETURN = "awaiting_accessibility_return"
    }
}

/**
 * Holds decoded demo launcher icons outside Compose snapshot state so [clear] drops the sole strong
 * reference synchronously on `ON_STOP` without waiting for a Compose recomposition frame.
 */
internal class ClearableIconWall {
    private val iconsRef = AtomicReference<List<ImageBitmap>>(emptyList())
    private val _wallVersion = MutableStateFlow(0)
    val wallVersion: StateFlow<Int> get() = _wallVersion

    fun snapshot(): List<ImageBitmap> = iconsRef.get()

    internal fun set(icons: List<ImageBitmap>) {
        iconsRef.set(icons)
        _wallVersion.update { it + 1 }
    }

    fun clear() {
        val hadIcons = iconsRef.getAndSet(emptyList()).isNotEmpty()
        if (hadIcons) {
            _wallVersion.update { it + 1 }
        }
    }
}

/**
 * Coordinates single-flight IO loading and cooperative cancellation for [ClearableIconWall] so a
 * late IO completion after [clear] can never repopulate icons.
 */
internal class DemoIconLoader(
    private val scope: CoroutineScope,
    private val iconWall: ClearableIconWall,
    private val iconsFlow: MutableStateFlow<List<ImageBitmap>>,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val fetchIcons: suspend () -> List<ImageBitmap>,
) {
    private var iconsJob: Job? = null
    internal var loadRequests: Int = 0
        private set

    fun load() {
        loadRequests++
        if (iconWall.snapshot().isNotEmpty() || iconsJob?.isActive == true) return
        lateinit var job: Job
        job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                val loaded = fetchIcons()
                withContext(mainDispatcher) {
                    if (isActive && iconsJob === job) {
                        iconWall.set(loaded)
                        iconsFlow.value = loaded
                        iconsJob = null
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                withContext(mainDispatcher) {
                    if (iconsJob === job) {
                        iconsJob = null
                    }
                }
            }
        }
        iconsJob = job
        job.start()
    }

    fun clear() {
        iconsJob?.cancel()
        iconsJob = null
        iconWall.clear()
        iconsFlow.value = emptyList()
    }
}

/**
 * Loads launcher drawables and rasterizes each icon sequentially while rechecking coroutine
 * cancellation between lookup and bitmap allocation so stopped screens skip offscreen rendering.
 */
internal suspend fun <T> decodeLauncherIconBitmaps(
    entries: List<T>,
    loadDrawable: (T) -> Drawable?,
    rasterize: (Drawable) -> ImageBitmap,
): List<ImageBitmap> {
    val loaded = ArrayList<ImageBitmap>(entries.size)
    for (entry in entries) {
        currentCoroutineContext().ensureActive()
        val drawable = runCatching { loadDrawable(entry) }.getOrNull() ?: continue
        currentCoroutineContext().ensureActive()
        runCatching { rasterize(drawable) }
            .getOrNull()
            ?.let(loaded::add)
    }
    return loaded
}
