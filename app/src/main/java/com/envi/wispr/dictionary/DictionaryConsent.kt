package com.envi.wispr.dictionary

import android.content.Context
import com.envi.wispr.BuildConfig
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.vocabulary.DictionaryVocabularyRevision
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Default-process authority for the opt-in lab build. Every state except Ready withholds access. */
internal object DictionaryConsent {
    // 2: the Play pilot (#574) downloads its files and reads the field after dictation; lab opt-ins confirm again.
    const val NOTICE_VERSION = 2
    private const val MICRO_PREPARE_WAIT_MS = 180_000L
    private const val PREPARE_ADMISSION_WAIT_MS = 10L * 60_000L
    private const val PREPARE_ADMISSION_POLL_MS = 15_000L
    private const val PREPARE_ATTEMPTS = 8

    enum class State { OFF, PREPARING, READY, MODELS_MISSING, STOPPING, SAVE_ON_FAILED, SAVE_OFF_FAILED }

    private val current = MutableStateFlow(State.OFF)
    val state = current.asStateFlow()
    private val sharedModelRevision = AtomicLong()
    @Volatile private var verifiedRevision = -1L
    /** Learning from edits: the edit judge files verified (#574 B6-R9 readiness split). */
    val allowed: Boolean get() = current.value == State.READY &&
        verifiedRevision == sharedModelRevision.get() && ModelSwapGate.main.open
    // The checker route whose files (and, for EG-1 Micro, private cache) verified with the last READY; null when none.
    private val useRouteState = MutableStateFlow<String?>(null)
    private var useRoute: String?
        get() = useRouteState.value
        set(value) { useRouteState.value = value }
    private val missingBaseState = MutableStateFlow<com.envi.wispr.models.ModelDescriptor?>(null)
    /** The saved model's base when later use needs it and it is not installed (offered, never queued, by Dictionary). */
    val missingBase = missingBaseState.asStateFlow()

    // The route whose checker download the user confirmed (the switch confirms the route saved at that moment). A later
    // saved-model change asks again before downloading the other checker (Play route I2, review r2 #10).
    // Persisted, so a restart never treats an unconfirmed route as confirmed (review r3 #8).
    private var confirmedRoute: String?
        get() = confirmationPrefs?.getString(KEY_CONFIRMED_ROUTE, null)
        set(value) { confirmationPrefs?.edit()?.apply { if (value == null) remove(KEY_CONFIRMED_ROUTE) else putString(KEY_CONFIRMED_ROUTE, value) }?.apply() }
    @Volatile private var confirmationPrefs: android.content.SharedPreferences? = null
    private const val KEY_CONFIRMED_ROUTE = "confirmed_route"

    private fun bindPrefs(context: Context) {
        if (confirmationPrefs == null) confirmationPrefs = context.applicationContext.getSharedPreferences("dictionary_learning_route", Context.MODE_PRIVATE)
    }

    /** Retry: re-verifies and re-queues missing files for the confirmed route only; it never confirms a new route. */
    fun retry(context: Context) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
        val app = context.applicationContext
        bindPrefs(app)
        appScope.launch { if (current.value == State.READY || current.value == State.MODELS_MISSING) verify(app, request, explicit = true) }
    }
    private val routeToConfirmState = MutableStateFlow<com.envi.wispr.models.ModelDescriptor?>(null)
    /** The checker descriptor waiting for the user's download confirmation after a saved-model change, or null. */
    val routeToConfirm = routeToConfirmState.asStateFlow()

    /**
     * A notification Resume: the saved-consent check, the enqueue and the id capture happen under the same mutex Off takes,
     * so the resumed transfer is either refused or cancelled by Off (review r3 #5).
     */
    suspend fun resumeTransfer(context: Context, model: com.envi.wispr.models.ModelDescriptor, workId: java.util.UUID?) = submissions.withLock {
        bindPrefs(context)
        val routeConfirmed = model == ModelManifest.dictionaryLearning ||
            confirmedRoute == (if (model == ModelManifest.dictionaryCheckMicro) ROUTE_MICRO else ROUTE_S1)
        if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE && routeConfirmed && workId != null &&
            AppPreferences(context.applicationContext).dictionaryConsent.first()
        ) {
            // The paused-transfer check runs inside the same lock Cancel takes, with the enqueue (review r9 #3).
            com.envi.wispr.models.ModelDeliveryWorker.enqueueDictionary(context, model, explicit = true, requirePaused = workId)?.let { capturedTransfers += it }
        }
    }

    /** Confirms downloading the pending route's checker (the one shown at the click) and re-verifies. */
    fun confirmRouteDownload(context: Context) {
        val app = context.applicationContext
        val shown = routeToConfirmState.value ?: return
        appScope.launch {
            confirmedRoute = if (shown == ModelManifest.dictionaryCheckMicro) ROUTE_MICRO else ROUTE_S1
            routeToConfirmState.value = null
            if (current.value == State.READY || current.value == State.MODELS_MISSING) verify(app, request, explicit = true)
        }
    }

    /** True when any self-learning file is still on this phone (Off keeps them until Remove). */
    fun filesRetained(context: Context): Boolean =
        ModelManifest.DICTIONARY.any { model ->
            // The same inventory Remove deletes: the final folder and every staging, `.old` or quarantine artifact (r4 #8).
            ModelStorage.directory(context, model).exists() || ModelStorage.deliveryStore(context).hasArtifacts(model)
        } || DictionaryMicroJudge.cacheBytes(context) > 0L

    // The saved local model's checker route, read off the take path (at verify and after every saved-model write), so take
    // start never blocks on settings storage to choose an optional checker (review r5 #5).
    @Volatile var savedRoute: String? = null
        private set

    private fun refreshSavedRoute(context: Context) {
        appScope.launch {
            savedRoute = withContext(Dispatchers.IO) {
                runCatching { LearnedUseRoute.routeFor(com.envi.wispr.providers.ProviderConfigurationRepository(context.applicationContext).loadLocalPolishModel()) }.getOrNull()
            }
        }
    }

    @Volatile private var prepareInFlight = false
    @Volatile private var buildStarted = false
    private val offGate = Any()

    /**
     * A take started: a Micro cache build that was requested but may not have begun loading is aborted (it stops before
     * loading, or drops its result before committing), and preparation retries between takes (review r6 #2).
     */
    fun onTakeStarted(context: Context) {
        // Read under the take-admission lock that also records a build's start (review r11 #1).
        val started = synchronized(ModelSwapGate.main) { buildStarted }
        // Only a build that has not passed start admission is stopped; an admitted one finishes and publishes if its
        // authorization still holds (review r10 #3; the planned overlap).
        if (prepareInFlight && !started) abortDictionaryPrepare(context.applicationContext)
    }

    /** The verified later-use route, for the Dictionary screen (null while that route's files download or prepare). */
    val useReady = useRouteState.asStateFlow()

    /** Later use on [route]: learning allowed and that route's checker verified under the same model revision. */
    fun useAllowed(route: String): Boolean = allowed && useRoute == route

    /**
     * A take's later-use authorization (B6-R9, review r1 #5): the model revision at take start, or null when [route] is not
     * allowed. Any consent, route, file or cache change bumps the revision first, so [useTokenValid] then fails.
     */
    fun useToken(route: String): Long? = sharedModelRevision.get().takeIf { useAllowed(route) && verifiedRevision == it }

    fun useTokenValid(route: String, token: Long): Boolean = useAllowed(route) && sharedModelRevision.get() == token

    /** The route whose later-use check verified, for the Dictionary screen; null while it is missing or preparing. */
    val readyUseRoute: String? get() = useRoute?.takeIf { allowed }
    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val preferenceWrites = Mutex()
    private val modelChecks = Mutex()

    // Play route E2/F3/G3: the learned-pair save and Off share one mutex. A save captures [saveToken] when its edit is
    // dispatched and commits only if the token is unchanged inside the mutex; Off bumps it inside the same mutex. So Off
    // either lands before the check (the save is dropped) or after the commit (the pair is the user's last action before
    // Off and stays visible with Undo and Remove).
    private val writeMutex = Mutex()
    private val capturedTransfers = mutableSetOf<java.util.UUID>()
    // Orders dictionary download submission and id capture against Off (review r2 #6).
    private val submissions = Mutex()
    private val saveToken = java.util.concurrent.atomic.AtomicLong()

    /** The token an edit captures at dispatch. */
    fun currentSaveToken(): Long = saveToken.get()

    /** Runs [save] only while learning is allowed and [token] is still current, under the Off mutex. */
    suspend fun <T> saveIfCurrent(token: Long, takeId: String? = null, save: suspend () -> T?): T? = writeMutex.withLock {
        when {
            token != saveToken.get() -> null.also { com.envi.wispr.debug.DebugLogger.log("DictionaryEdit", "Save refused: check=save_token_stale", takeId) }
            !allowed -> null.also { com.envi.wispr.debug.DebugLogger.log("DictionaryEdit", "Save refused: check=learning_not_allowed", takeId) }
            else -> save()
        }
    }

    // Changes begin on main. Disk work reads this only to drop superseded requests.
    @Volatile private var request = 0L

    fun restore(context: Context) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
        val app = context.applicationContext
        bindPrefs(app)
        appScope.launch {
            if (request != 0L) return@launch
            val optedIn = AppPreferences(app).dictionaryConsent.first()
            if (request == 0L && optedIn) verify(app, 0L)
        }
    }

    fun setRequested(context: Context, enabled: Boolean) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
        val app = context.applicationContext
        appScope.launch {
            // Off is ordered with a Micro cache commit running in this process (review r9 #1).
            val ownRequest = synchronized(offGate) { ++request }
            publish(if (enabled) State.PREPARING else State.STOPPING)
            // Off: STOPPING (published above) has closed observation and later use; in-flight saves are invalidated.
            if (!enabled) {
                writeMutex.withLock { saveToken.incrementAndGet() }
                DictionaryUseWarmup.closeAll()
                // A Micro cache build queued or running stops before it loads, or before it commits (review r5 #3).
                abortDictionaryPrepare(app)
            }
            bindPrefs(app)
            // On: the route saved now is confirmed BEFORE consent is saved; Off clears it only AFTER Off is saved, so a
            // death in between never leaves consent on with a route nobody confirmed (review r4 #6).
            if (enabled) confirmedRoute = LearnedUseRoute.routeFor(
                com.envi.wispr.providers.ProviderConfigurationRepository(app).loadLocalPolishModel(),
            ) else routeToConfirmState.value = null
            try {
                preferenceWrites.withLock {
                    if (request == ownRequest) AppPreferences(app).setDictionaryConsent(enabled, NOTICE_VERSION)
                }
            } catch (_: IOException) {
                if (request == ownRequest) publish(if (enabled) State.SAVE_ON_FAILED else State.SAVE_OFF_FAILED)
                return@launch
            }
            // Off is saved before any transfer is cancelled, so every worker admission after this point reads Off; then
            // the transfers this switch queued are cancelled by id, under the same mutex their submission holds (review
            // r2 #6, Play route F1).
            if (!enabled) {
                val ids = submissions.withLock { capturedTransfers.toList().also { capturedTransfers.clear() } }
                withContext(Dispatchers.IO) { runCatching { com.envi.wispr.models.ModelDeliveryWorker.cancelCaptured(app, ids) } }
            }
            if (!enabled && request == ownRequest) confirmedRoute = null
            if (request != ownRequest) return@launch
            if (enabled) verify(app, ownRequest, explicit = true) else publish(State.OFF)
        }
    }

    private suspend fun verify(context: Context, ownRequest: Long, explicit: Boolean = false) {
        publish(State.PREPARING)
        modelChecks.withLock {
            while (request == ownRequest) {
                val revision = sharedModelRevision.get()
                val route = LearnedUseRoute.routeFor(withContext(Dispatchers.IO) {
                    com.envi.wispr.providers.ProviderConfigurationRepository(context).loadLocalPolishModel()
                })
                savedRoute = route
                val learning = withContext(Dispatchers.IO) { DictionaryFiles.learningReady(context) }
                if (request != ownRequest) return
                val base = withContext(Dispatchers.IO) { DictionaryFiles.installedBase(context, route) }
                val useFiles = withContext(Dispatchers.IO) { DictionaryFiles.useFilesReady(context, route, base) }
                if (request != ownRequest) return
                missingBaseState.value = when {
                    base != null -> null
                    route == ROUTE_MICRO -> ModelManifest.eg1Micro
                    else -> ModelManifest.s1
                }
                // Queue whatever the switch owes and is missing, ordered against Off by [submissions] so no id escapes Off. A
                // checker for a route the user has not confirmed is offered instead (saved model changed after the switch).
                DictionaryFiles.downloadsFor(route).forEach { model ->
                    val unconfirmedChecker = model != ModelManifest.dictionaryLearning && route != confirmedRoute
                    if (!withContext(Dispatchers.IO) { ModelStorage.isReady(context, model) }) {
                        if (unconfirmedChecker) { routeToConfirmState.value = model; return@forEach }
                        submissions.withLock {
                            if (request == ownRequest) {
                                runCatching { withContext(Dispatchers.IO) { com.envi.wispr.models.ModelDeliveryWorker.enqueueDictionary(context, model, explicit) } }
                                    .getOrNull()?.let { capturedTransfers += it }
                            }
                        }
                    }
                }
                // A committed EG-1 Micro cache is checked directly (it lives in this app's own storage).
                val useReadyNow = base != null && useFiles && (route != ROUTE_MICRO ||
                    withContext(Dispatchers.IO) { DictionaryMicroJudge.cachePublished(context, base) })
                if (request != ownRequest) return
                if (revision == sharedModelRevision.get()) {
                    // Edit learning turns on as soon as its own files verify, never waiting on Micro preparation (review r2 #7).
                    verifiedRevision = revision
                    useRoute = route.takeIf { learning && useReadyNow }
                    publish(if (learning) State.READY else State.MODELS_MISSING)
                    if (learning && useFiles && !useReadyNow && route == ROUTE_MICRO) prepareMicro(context, ownRequest, revision)
                    return
                }
            }
        }
    }

    /** Builds the EG-1 Micro private cache between takes, then turns Micro later use on if nothing changed meanwhile. */
    private val preparing = java.util.concurrent.atomic.AtomicBoolean(false)

    // The newest preparation asked for while one runs; launched when the running one releases the slot (review r9 #2).
    @Volatile private var pendingPrepare: Pair<Long, Long>? = null

    private fun prepareMicro(context: Context, ownRequest: Long, revision: Long) {
        // One preparation at a time (review r8 #2); a newer request waits for the slot instead of being dropped.
        if (!preparing.compareAndSet(false, true)) { pendingPrepare = ownRequest to revision; return }
        appScope.launch {
          try {
            repeat(PREPARE_ATTEMPTS) {
                var waited = 0L
                while (request == ownRequest && waited < PREPARE_ADMISSION_WAIT_MS &&
                    !(ModelSwapGate.main.idle && DictionaryMemoryAdmission.allowsWarmup(context, ROUTE_MICRO))
                ) {
                    kotlinx.coroutines.delay(PREPARE_ADMISSION_POLL_MS)
                    waited += PREPARE_ADMISSION_POLL_MS
                }
                if (request != ownRequest || revision != sharedModelRevision.get()) return@launch
                if (!(ModelSwapGate.main.idle && DictionaryMemoryAdmission.allowsWarmup(context, ROUTE_MICRO))) return@launch
                prepareInFlight = true
                buildStarted = false
                val stillWanted = { request == ownRequest && revision == sharedModelRevision.get() && current.value == State.READY }
                val ready = try {
                    prepareDictionaryUse(
                        context, ROUTE_MICRO, MICRO_PREPARE_WAIT_MS,
                        // Rechecked when the connection arrives, right before the request is sent (review r4 #4).
                        canSend = { stillWanted() && ModelSwapGate.main.idle && DictionaryMemoryAdmission.allowsWarmup(context, ROUTE_MICRO) },
                        // Asked by the worker right before loading (no take admitted, memory).
                        mayStart = {
                            // Memory first; then "no take admitted" and "this build started" are one step under the take
                            // admission lock, so a take is either refused-over or sees the build as started (review r11 #1).
                            // Memory first (a slow query); then wanted, revision and no take, with the start recorded, as one
                            // step under the Off gate and the take-admission monitor (review r12 #1).
                            DictionaryMemoryAdmission.allowsWarmup(context, ROUTE_MICRO) && synchronized(offGate) {
                                synchronized(ModelSwapGate.main) { (stillWanted() && ModelSwapGate.main.idle).also { if (it) buildStarted = true } }
                            }
                        },
                        // Authorized and performed here, under the gate Off takes, so Off and the rename are ordered (r9 #1).
                        commit = { generation ->
                            DictionaryMicroJudge.commitStaged(context, DictionaryModelLock.of(context), generation) { rename ->
                                // Request and model revision rechecked after the lease, in one step with Off and with every
                                // revision advance (review r10 #1, #2).
                                synchronized(offGate) { stillWanted() && rename() }
                            }
                        },
                    ) == true
                } finally {
                    prepareInFlight = false
                    buildStarted = false
                }
                // Publish only if this request and the model revision it verified are still current.
                if (ready && request == ownRequest && revision == sharedModelRevision.get() && current.value == State.READY) {
                    useRoute = ROUTE_MICRO
                    return@launch
                }
                // Not ready (a take started, memory, or a contended lease): wait for the next quiet moment and try again.
                kotlinx.coroutines.delay(PREPARE_ADMISSION_POLL_MS)
            }
          } finally {
            preparing.set(false)
            pendingPrepare?.let { (nextRequest, nextRevision) ->
                pendingPrepare = null
                if (nextRequest == request) prepareMicro(context, nextRequest, nextRevision)
            }
          }
        }
    }

    /** The model store holds its file lock until the change finishes. Verify reads through that same lock. */
    fun sharedModelChanged(context: Context) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
        // Bumped before any re-verification, synchronously: a later-use approval taken under the old revision fails its
        // recheck at publication (B6-R9 authorization). Ordered with a Micro cache commit (review r10 #2).
        synchronized(offGate) { sharedModelRevision.incrementAndGet() }
        useRoute = null
        DictionaryUseWarmup.closeAll()
        refreshSavedRoute(context)
        appScope.launch {
            if (current.value == State.READY || current.value == State.MODELS_MISSING) {
                verify(context.applicationContext, request)
            }
        }
    }

    /**
     * Qualification builds only: the replayed-take bench installs its own fixture files, so it marks later use on [route]
     * verified at the current revision and gets the take token, as the app does after [verify]. Null in every other build.
     */
    internal fun authorizeForLab(route: String): Long? {
        if (!com.envi.wispr.BuildConfig.DICTIONARY_LAB) return null
        synchronized(offGate) {
            verifiedRevision = sharedModelRevision.get()
            useRoute = route
            current.value = State.READY
            return verifiedRevision
        }
    }

    private fun publish(value: State) {
        if (value != State.READY) useRoute = null
        if (current.value == value) return
        current.value = value
        DictionaryVocabularyRevision.invalidateAuthorization()
        if (value != State.READY) PasteAccessibilityService.stopDictionaryObservation()
    }
}
