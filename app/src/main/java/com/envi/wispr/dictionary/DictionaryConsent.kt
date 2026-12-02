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
    private val saveToken = java.util.concurrent.atomic.AtomicLong()

    /** The token an edit captures at dispatch. */
    fun currentSaveToken(): Long = saveToken.get()

    /** Runs [save] only while learning is allowed and [token] is still current, under the Off mutex. */
    suspend fun <T> saveIfCurrent(token: Long, save: suspend () -> T?): T? = writeMutex.withLock {
        if (token != saveToken.get() || !allowed) null else save()
    }

    // Changes begin on main. Disk work reads this only to drop superseded requests.
    @Volatile private var request = 0L

    fun restore(context: Context) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
        val app = context.applicationContext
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
            val ownRequest = ++request
            publish(if (enabled) State.PREPARING else State.STOPPING)
            // Off: STOPPING (published above) has closed observation and later use; then invalidate in-flight saves and
            // cancel the transfers this switch queued, by their ids (Play route F1).
            if (!enabled) {
                writeMutex.withLock { saveToken.incrementAndGet() }
                val ids = synchronized(capturedTransfers) { capturedTransfers.toList().also { capturedTransfers.clear() } }
                withContext(Dispatchers.IO) { runCatching { com.envi.wispr.models.ModelDeliveryWorker.cancelCaptured(app, ids) } }
            }
            try {
                preferenceWrites.withLock {
                    if (request == ownRequest) AppPreferences(app).setDictionaryConsent(enabled, NOTICE_VERSION)
                }
            } catch (_: IOException) {
                if (request == ownRequest) publish(if (enabled) State.SAVE_ON_FAILED else State.SAVE_OFF_FAILED)
                return@launch
            }
            if (request != ownRequest) return@launch
            if (enabled) verify(app, ownRequest) else publish(State.OFF)
        }
    }

    private suspend fun verify(context: Context, ownRequest: Long) {
        publish(State.PREPARING)
        modelChecks.withLock {
            while (request == ownRequest) {
                val revision = sharedModelRevision.get()
                val route = LearnedUseRoute.routeFor(
                    com.envi.wispr.providers.ProviderConfigurationRepository(context).loadLocalPolishModel(),
                )
                val learning = withContext(Dispatchers.IO) { DictionaryFiles.learningReady(context) }
                if (request != ownRequest) return
                var useFiles = withContext(Dispatchers.IO) { DictionaryFiles.useFilesReady(context, route) }
                val base = if (route == ROUTE_MICRO) ModelManifest.eg1Micro else ModelManifest.s1
                missingBaseState.value = base.takeUnless { withContext(Dispatchers.IO) { ModelStorage.isReady(context, it) } }
                if (request != ownRequest) return
                // Queue whatever the switch owes and is missing; bases are offered by their own screens, never here.
                DictionaryFiles.downloadsFor(route).forEach { model ->
                    if (request == ownRequest && !withContext(Dispatchers.IO) { ModelStorage.isReady(context, model) }) {
                        runCatching { com.envi.wispr.models.ModelDeliveryWorker.enqueueDictionary(context, model) }
                            .getOrNull()?.let { synchronized(capturedTransfers) { capturedTransfers += it } }
                    }
                }
                // EG-1 Micro: the private engine cache is built once, outside dictation, by `:dictionary` (B6-R9).
                if (useFiles && route == ROUTE_MICRO) {
                    // The build runs only between takes and with memory headroom (B6-R9 r5 #2, review r1 #7).
                    var waited = 0L
                    while (request == ownRequest && waited < PREPARE_ADMISSION_WAIT_MS &&
                        !(ModelSwapGate.main.idle && DictionaryMemoryAdmission.allowsWarmup(context))
                    ) {
                        kotlinx.coroutines.delay(PREPARE_ADMISSION_POLL_MS)
                        waited += PREPARE_ADMISSION_POLL_MS
                    }
                    if (request != ownRequest) return
                    useFiles = ModelSwapGate.main.idle && DictionaryMemoryAdmission.allowsWarmup(context) &&
                        prepareDictionaryUse(context, ROUTE_MICRO, MICRO_PREPARE_WAIT_MS) == true
                }
                if (request != ownRequest) return
                if (revision == sharedModelRevision.get()) {
                    verifiedRevision = revision
                    useRoute = route.takeIf { learning && useFiles }
                    publish(if (learning) State.READY else State.MODELS_MISSING)
                    return
                }
            }
        }
    }

    /** The model store holds its file lock until the change finishes. Verify reads through that same lock. */
    fun sharedModelChanged(context: Context) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
        // Bumped before any re-verification, synchronously: a later-use approval taken under the old revision fails its
        // recheck at publication (B6-R9 authorization).
        sharedModelRevision.incrementAndGet()
        useRoute = null
        appScope.launch {
            if (current.value == State.READY || current.value == State.MODELS_MISSING) {
                verify(context.applicationContext, request)
            }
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
