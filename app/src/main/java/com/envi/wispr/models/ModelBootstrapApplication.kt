package com.envi.wispr.models

import com.envi.wispr.snippets.matchSnippets
import com.envi.wispr.snippets.RecoveredSnippetText
import com.envi.wispr.snippets.snippetWordSpacing
import com.envi.wispr.telemetry.AppDefect
import com.envi.wispr.debug.DeveloperLogs
import com.envi.wispr.debug.DeveloperSwitches
import com.envi.wispr.debug.LocalLog
import android.app.Application
import android.content.Context
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.HistoryWriteQueue
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.telemetry.Telemetry
import com.envi.wispr.ui.DebugSessionLog
import com.envi.wispr.ui.HistorySaveObserver
import com.envi.wispr.ui.RescuedWords
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Enqueues idempotent model bootstrap before any launcher or side-button activity can run. */
class ModelBootstrapApplication : Application() {
    companion object {
        /**
         * The process's one History write queue (#115): the session owner and the paste service both write a
         * take's row, and the order those writes land in is the order they were enqueued here, on one worker
         * that outlives every Service. Built on first use, in the default process, where both writers live.
         */
        internal fun historyWrites(context: Context): HistoryWriteQueue =
            (context.applicationContext as ModelBootstrapApplication).historyWrites

        /**
         * The process's one History save observer (#304), beside the write queue and as long-lived: a save's
         * diagnostics must outlive the Service, which stops right after an ordinary take hands its words over.
         */
        internal fun historySaves(context: Context): HistorySaveObserver =
            (context.applicationContext as ModelBootstrapApplication).historySaves

        /**
         * The process's one rescue store (#288), beside the save observer and as long-lived: a take's words are kept on
         * the phone until History saves them, which can be after the Service has stopped.
         */
        internal fun rescuedWords(context: Context): RescuedWords =
            (context.applicationContext as ModelBootstrapApplication).rescuedWords

        /**
         * The process's one speech-model hold (#37), main process only: it must outlive each take's Service, which
         * stops after every take. Null in every other process and before `onCreate` reached the main-process gate.
         */
        internal fun speechKeepAlive(context: Context): com.envi.wispr.asr.SpeechModelKeepAlive? =
            (context.applicationContext as ModelBootstrapApplication).speechKeepAlive

        /** The process's one start-up History recovery (#346), shared by the session owner and the History screen. */
        internal fun historyRecovery(context: Context): com.envi.wispr.history.HistoryRecoveryCoordinator =
            (context.applicationContext as ModelBootstrapApplication).historyRecovery

        /** The process's one terminal-delivery observer (#560, #563): outlives both the Service and Practice screen. */
        internal fun takeDelivery(context: Context): com.envi.wispr.ui.TakeDeliveryObserver =
            (context.applicationContext as ModelBootstrapApplication).takeDeliveryObserver

        internal fun recordingProtection(context: Context): com.envi.wispr.ui.RecordingProtectionOwner =
            (context.applicationContext as ModelBootstrapApplication).recordingProtection

        internal fun protectedHistoryDeletion(context: Context): com.envi.wispr.history.ProtectedHistoryDeletion =
            (context.applicationContext as ModelBootstrapApplication).protectedHistoryDeletion
    }

    /** Set once in `onCreate`, behind the main-process gate; read only on the main thread. */
    private var speechKeepAlive: com.envi.wispr.asr.SpeechModelKeepAlive? = null

    /** Application-owned: the upgrade check outlives no process, and a process that dies before it runs re-checks on its next start. */
    private val speechUpgradeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val historyRecovery: com.envi.wispr.history.HistoryRecoveryCoordinator by lazy {
        com.envi.wispr.history.HistoryRecoveryCoordinator(
            repository = TranscriptRepository(EnviousWisprDatabase.get(this).transcriptDao()),
            rescuedWords = rescuedWords,
            // Never cancelled: a Service stopping must not cancel a run the History screen waits on.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            clock = System::currentTimeMillis,
            log = { DebugSessionLog.log(it) },
            warn = { DebugSessionLog.warn(it) },
        ).also { it.connectAudio(audioHistoryRecovery) }
    }

    private val rescuedWords: RescuedWords by lazy {
        RescuedWords(
            dir = java.io.File(filesDir, "rescued-words"),
            // Never cancelled: it lives as long as the process, like the queue.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            wallClock = System::currentTimeMillis,
            warn = { DebugSessionLog.warn(it) },
        )
    }

    private val historySaves: HistorySaveObserver by lazy {
        HistorySaveObserver(
            // Never cancelled: it lives as long as the process, like the queue.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            clock = SystemClock::elapsedRealtime,
            // The session's own log tag, where these lines were before #304.
            warn = { DebugSessionLog.warn(it) },
            defectSink = Telemetry::defect,
            breadcrumb = Telemetry::breadcrumb,
        )
    }

    private val historyWrites: HistoryWriteQueue by lazy {
        HistoryWriteQueue(
            TranscriptRepository(EnviousWisprDatabase.get(this).transcriptDao()),
            onOverload = { Telemetry.defect(AppDefect.HistoryQueueOverloaded) },
        )
    }

    private val takeDeliveryObserver by lazy {
        val deliveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        com.envi.wispr.ui.TakeDeliveryObserver(
            practice = com.envi.wispr.ui.PracticeTakeTracker(Telemetry::capture, deliveryScope),
            settlement = com.envi.wispr.ui.OnboardingSettlement(
                preferences = com.envi.wispr.settings.AppPreferences(this),
                selectedModels = { speech ->
                    val saved = com.envi.wispr.providers.ProviderConfigurationRepository(this).setupPolish()
                    com.envi.wispr.ui.SetupModels.active(speech, saved.mode, saved.model)
                },
                setupModelsReady = { selected -> selected.files.all { ModelStorage.usable(this, it) != null } },
                scope = deliveryScope,
            ),
            onDelivery = com.envi.wispr.about.ReviewRunLedger.RUN::delivered,
        )
    }

    private val recordingProtection by lazy {
        com.envi.wispr.ui.RecordingProtectionOwner(this, historyWrites, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    private val audioHistoryRecovery by lazy {
        com.envi.wispr.history.AudioHistoryRecovery(this,
            TranscriptRepository(EnviousWisprDatabase.get(this).transcriptDao()), historyWrites, rescuedWords,
            CoroutineScope(SupervisorJob() + Dispatchers.IO), recordingProtection,
            chosenEngine = { com.envi.wispr.settings.AppPreferences(this).state.first().speechEngine },
            transform = { raw, frozen ->
                val expansion = matchSnippets(raw)
                com.envi.wispr.polish.MlKitLanguageDetector(this).use { detector ->
                    val cleaned = com.envi.wispr.cleanup.recoverDeterministicText(expansion.masked, frozen.cleanup, frozen.terms, detector)
                    val text = expansion.restore(cleaned) ?: checkNotNull(expansion.restore(expansion.masked))
                    RecoveredSnippetText(text, if (expansion.fired) snippetWordSpacing(raw, detector) else null)
                }
            })
    }

    private val protectedHistoryDeletion by lazy {
        com.envi.wispr.history.ProtectedHistoryDeletion(this,
            TranscriptRepository(EnviousWisprDatabase.get(this).transcriptDao()), rescuedWords, recordingProtection, audioHistoryRecovery)
    }

    override fun onCreate() {
        super.onCreate()
        com.envi.wispr.cleanup.CleanupResources.installAssetReader { name -> assets.open("cleanup/$name") }
        val processName = Application.getProcessName()
        val isMain = processName == packageName
        // Every process's local log (#378), before anything logs: it writes only while the hidden Detailed
        // log switch's flag file exists, and costs no idle wake when it does not.
        LocalLog.start(this, if (isMain) "main" else processName.substringAfterLast(':'))
        // ABOVE the process gate on purpose (#176): every process, including `:audio`, `:asr`, `:vad`
        // and `:polish`, boots its own crash reporting here; only main goes on to PostHog. A limb: it
        // never throws and never blocks on the network.
        Telemetry.bootstrap(this)
        // After Sentry's handler exists, so the local log's crash flush wraps it and calls it exactly once.
        LocalLog.installCrashHook()
        if (!isMain) return
        // A new main process has no live session owner; a prior process's tile status cannot survive it.
        runCatching {
            com.envi.wispr.shortcuts.DictationSurfaceState.update(this, com.envi.wispr.shortcuts.DictationSurfaceState.Phase.IDLE)
        }.onFailure { com.envi.wispr.debug.DebugLogger.error("DictationSurface", "Startup status reset failed", it) }
        com.envi.wispr.feedback.FeedbackDelivery.recover(this)
        // Main owns the switches: repair the flag files from DataStore before the adb door serves a call.
        DeveloperSwitches.of(this).coldStartRepair()
        DeveloperLogs.of(this).startup()
        ModelDeliveryWorker.enqueueBootstrap(this, ModelManifest.parakeet)
        ModelDeliveryWorker.enqueueBootstrap(this, ModelManifest.s1)
        // #37: the speech-model hold follows "Unload model after" live; collected on main, where it is confined.
        val keepAlive = com.envi.wispr.asr.SpeechModelKeepAlive.create(this)
        speechKeepAlive = keepAlive
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            com.envi.wispr.settings.AppPreferences(this@ModelBootstrapApplication).state
                .map { it.speechModelUnload }
                .distinctUntilChanged()
                .collect { keepAlive.settingChanged(it) }
        }
        // #458: a phone still holding the retired speech model gets the current one on Wi-Fi; file checks off main.
        val app = this
        // #108: the swap gate opens once no admission is left half done (a cheap check for `.old`, no hashing), so
        // no engine binds while recovery could still move a model folder. The common start opens it right here.
        val modelStore = ModelStorage.deliveryStore(app)
        // Self-learning descriptors count only an interrupted rename; their staged downloads never hold the gate (r5 #1).
        val interrupted = runCatching {
            ModelManifest.all.any { if (it in ModelManifest.DICTIONARY) modelStore.interruptedRename(it) else modelStore.interruptedAdmission(it) }
        }.getOrDefault(true)
        if (!interrupted) ModelSwapGate.main.recovered()
        speechUpgradeScope.launch {
            // #492: an admission a process death interrupted is finished or undone before anything decides the
            // model is missing. Never throws; serialized with the worker by the store's per-model lock.
            if (interrupted) {
                ModelManifest.all.forEach { model ->
                    // Files the `:dictionary` engine may still hold from the previous process: a non-blocking try of the
                    // dictionary file lock, else left for the delivery worker (Play route E3/G2).
                    runCatching {
                        when {
                            !com.envi.wispr.dictionary.DictionaryModelLock.covers(model) -> modelStore.reconcile(model)
                            // Self-learning files: only an interrupted rename is undone at startup; a staged download is
                            // never promoted here, since consent may be off (review r4 #1). Delivery finishes it later.
                            // Preselected without the monitor, so an unrelated transfer holding it never delays startup (r6 #3).
                            model in ModelManifest.DICTIONARY && !modelStore.interruptedRename(model) -> false
                            model in ModelManifest.DICTIONARY -> modelStore.withModelLock(model) {
                                if (!modelStore.interruptedRename(model)) false
                                else com.envi.wispr.dictionary.DictionaryModelLock.of(app).withExclusive(0L) { modelStore.restoreOnly(model) } ?: false
                            }
                            // Store monitor first, then the non-blocking file-lock try (G2 order under the closed startup gate).
                            else -> modelStore.withModelLock(model) {
                                com.envi.wispr.dictionary.DictionaryModelLock.of(app).withExclusive(0L) { modelStore.reconcile(model) }
                            } ?: run {
                                // The lock was held (a previous process's engine): the delivery worker settles it under the
                                // full store, gate and lock order, queued now (refuter C1).
                                if (modelStore.interruptedRename(model)) ModelDeliveryWorker.enqueueOwedUpdate(app, model)
                                false
                            }
                        }
                    }
                        .onSuccess { if (it) com.envi.wispr.debug.DebugLogger.log("ModelDelivery", "Recovered an interrupted model admission (${model.id})") }
                }
                ModelSwapGate.main.recovered()
            }
            com.envi.wispr.dictionary.DictionaryConsent.restore(app)
            runCatching { ModelDeliveryWorker.reapplyNetwork(app, onlyLegacyWifi = true) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            SpeechModelUpgrade.run(app)
            Eg1ModelUpgrade.run(app)
            ModelUpdates.run(app)
        }
    }

    /**
     * #37, #621: the speech-model hold always goes when Android says this process is about to go
     * (`TRIM_MEMORY_COMPLETE`) or, below API 34 where it is still delivered, running memory is critical. On
     * `TRIM_MEMORY_BACKGROUND` (the process left the foreground, the one level API 34+ still sends besides UI_HIDDEN)
     * the idle hold goes and Never keeps it. A running take keeps its own binding either way.
     * Never on UI_HIDDEN: the recorder floats over other apps, so closing EnviousWispr's own screens says nothing.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL || level == TRIM_MEMORY_RUNNING_LOW) {
            EngineBindings.revokeColdCacheHold("trim-memory")
        }
        when {
            level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL -> {
                speechKeepAlive?.memoryCritical()
                com.envi.wispr.vad.SilenceVadService.clearIdleCache()
            }
            level >= TRIM_MEMORY_BACKGROUND -> speechKeepAlive?.backgrounded()
        }
    }
}
