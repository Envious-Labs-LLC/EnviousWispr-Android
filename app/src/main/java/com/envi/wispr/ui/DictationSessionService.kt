package com.envi.wispr.ui

import com.envi.wispr.snippets.matchSnippets
import com.envi.wispr.BuildConfig
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.dictionary.DictionaryMemoryAdmission
import com.envi.wispr.dictionary.DictionaryUseWarmup
import com.envi.wispr.dictionary.LearnedUseRoute
import com.envi.wispr.dictionary.checkDictionaryUse
import com.envi.wispr.dictionary.learnedUseDispatchAllowed
import android.app.Notification
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.envi.wispr.debug.DeveloperSwitches
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.paste.AccessibilityPermission
import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.AutoPasteReadiness
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.polish.BackgroundCloser
import com.envi.wispr.polish.MlKitLanguageDetector
import com.envi.wispr.polish.PolishFailureNotice
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.settings.MemorySaver
import com.envi.wispr.shortcuts.BubbleRequestToken
import com.envi.wispr.shortcuts.DictationNotificationController
import com.envi.wispr.shortcuts.DictationSurfaceState
import com.envi.wispr.vocabulary.CustomTermRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The Android shell around one dictation take: lifecycle, command parsing, foreground state, and the
 * concrete Android calls the owner needs, each one line. The take itself, its state machine and every
 * decision about it, lives in [DictationSessionCoordinator] (#186). This service stops itself after every
 * take, so the next command creates a fresh instance and a fresh coordinator that begins IDLE.
 *
 * Owns a dictation session without placing an Activity above the user's typing app.
 */
class DictationSessionService : Service() {
    companion object {
        internal const val ACTION_START = "com.envi.wispr.action.START_DICTATION"
        internal const val ACTION_TOGGLE = "com.envi.wispr.action.TOGGLE_DICTATION"
        internal const val ACTION_STOP = "com.envi.wispr.action.STOP_DICTATION"
        internal const val ACTION_CANCEL = "com.envi.wispr.action.CANCEL_DICTATION"
        private const val EXTRA_FOREGROUND_COMMAND = "foreground_command"

        /** The floating bubble's request token (`BubbleRequestToken.encode`), on START, STOP and CANCEL. */
        internal const val EXTRA_REQUEST = "bubble_request"

        /**
         * `TriggerSource.wire` on a START or TOGGLE: which surface asked (issue #176). A bubble request
         * carries its own answer in its token; every other surface names itself here or reads `unknown`.
         */
        internal const val EXTRA_TRIGGER_SOURCE = "trigger_source"

        /** Only a start or toggle is refused, and only on a blocked phone; stop and cancel always pass. */
        internal fun startRefused(action: String, tier: com.envi.wispr.device.DeviceTier): Boolean =
            tier == com.envi.wispr.device.DeviceTier.BLOCKED && (action == ACTION_START || action == ACTION_TOGGLE)

        internal fun sendCommand(context: Context, action: String, requestToken: String? = null, trigger: TriggerSource? = null) {
            // #449 chunk 2: every surface starts a take through here, so a blocked phone is refused BEFORE the
            // foreground service exists (a refusal inside the service would still owe Android a notification).
            if (startRefused(action, com.envi.wispr.device.DeviceTier.current)) {
                Toast.makeText(context, UnsupportedPhoneCopy.START_REFUSED, Toast.LENGTH_LONG).show()
                return
            }
            val intent = Intent(context, DictationSessionService::class.java).setAction(action)
            if (requestToken != null) intent.putExtra(EXTRA_REQUEST, requestToken)
            if (trigger != null) intent.putExtra(EXTRA_TRIGGER_SOURCE, trigger.wire)
            if (shouldStartSessionForeground(action)) {
                intent.putExtra(EXTRA_FOREGROUND_COMMAND, true)
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Reads the dictation's language off the finished transcript for this side's deterministic fallback
     * (#107). Built in `onCreate`, not as a field initializer and NOT lazily, for the reason
     * `PolishService` gives: a field initializer has no context yet, and a `Lazy` reopens the
     * close-versus-first-use race above the detector's own lock. Constructing loads no model; the bundled
     * model is loaded on the first detection and released in `onDestroy`, which is what keeps this
     * long-running process free of a resident model between dictations.
     */
    private lateinit var languageDetector: MlKitLanguageDetector
    private lateinit var preferences: SessionPreferencesSource
    private lateinit var bindings: PipelineBindings
    private lateinit var coordinator: DictationSessionCoordinator

    /**
     * The Android calls the owner makes, each one line, built once in `onCreate` and handed to the coordinator;
     * not a field, so the Service holds exactly its five adapters (`SessionOwnerShapeTest`).
     */
    private fun createHost(): SessionHost = object : SessionHost {
        override fun promoteToForeground(processing: Boolean) =
            this@DictationSessionService.promoteToForeground(processing)

        override fun updateProcessingNotification() = updateNotification(processing = true)

        override fun updateSurfacePhase(phase: DictationSurfaceState.Phase) {
            DictationSurfaceState.update(this@DictationSessionService, phase)
        }

        override fun beginRecordingFeedback(takeId: String) = com.envi.wispr.audio.RecordingSoundOutput.admit(takeId)
        override fun prepareRecordingSound(takeId: String, pairing: com.envi.wispr.audio.RecordingSoundPairing, volume: com.envi.wispr.audio.RecordingSoundVolume, onReady: () -> Unit) = com.envi.wispr.audio.RecordingSoundOutput.prepare(applicationContext, takeId, pairing, volume, onReady)
        override fun playRecordingSound(takeId: String, pairing: com.envi.wispr.audio.RecordingSoundPairing, moment: com.envi.wispr.audio.RecordingSoundMoment): Boolean = com.envi.wispr.audio.RecordingSoundOutput.play(takeId, pairing, moment)
        override fun finishRecordingFeedback(takeId: String) = com.envi.wispr.audio.RecordingSoundOutput.finish(takeId)

        override fun vibrate(cue: HapticCue) = this@DictationSessionService.vibrate(cue)

        override fun toastFromService(line: String) {
            Toast.makeText(this@DictationSessionService, line, Toast.LENGTH_LONG).show()
        }

        override fun toastFromApplication(line: String) {
            Toast.makeText(applicationContext, line, Toast.LENGTH_LONG).show()
        }

        override fun showPolishNotice(notice: PolishFailureNotice) {
            DictationNotificationController.showPolishNotice(this@DictationSessionService, notice)
        }

        override fun showEarbudRefusalNotice(notice: EarbudRefusalNotice): EarbudGuidanceNoticeResult =
            DictationNotificationController.showEarbudRefusalNotice(this@DictationSessionService, notice)

        override fun copyToClipboard(text: String): Boolean = runCatching {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("EnviousWispr", text))
        }.isSuccess

        override fun autoPasteAvailability(): AutoPasteAvailability =
            this@DictationSessionService.autoPasteAvailability()

        override fun stopSelfNow() {
            stopSelf()
        }

        // The hold is a limb: nothing it throws may stop the take's own unbind or its polish.
        override fun speechModelTakeStarted(takeId: String) {
            runCatching { com.envi.wispr.models.ModelBootstrapApplication.speechKeepAlive(this@DictationSessionService)?.takeStarted(takeId) }
        }

        override fun speechModelUsed(takeId: String) {
            runCatching { com.envi.wispr.models.ModelBootstrapApplication.speechKeepAlive(this@DictationSessionService)?.transcriptArrived(takeId) }
        }

        override fun speechModelReleaseForLocalPolish(takeId: String) {
            runCatching { com.envi.wispr.models.ModelBootstrapApplication.speechKeepAlive(this@DictationSessionService)?.releaseForLocalPolish(takeId) }
            runCatching { EngineWarmUp.releaseActiveForLocalPolish() }
        }

        override fun speechModelTakeEnded(takeId: String) {
            runCatching { com.envi.wispr.models.ModelBootstrapApplication.speechKeepAlive(this@DictationSessionService)?.takeEnded(takeId) }
        }

        override fun registerSettlementCandidate(takeId: String) {
            ModelBootstrapApplication.takeDelivery(this@DictationSessionService).settlement.registerCandidate(takeId)
        }

        override fun onTakeDeliveryTerminal(takeId: String, result: String) {
            ModelBootstrapApplication.takeDelivery(this@DictationSessionService).onTerminal(takeId, result)
        }

        override fun postToMain(runnable: Runnable) {
            mainHandler.post(runnable)
        }

        override fun postToMainDelayed(delayMs: Long, runnable: Runnable) {
            mainHandler.postDelayed(runnable, delayMs)
        }

        override fun cancelMainDelayed(runnable: Runnable) {
            mainHandler.removeCallbacks(runnable)
        }

        override fun onMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

        override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    }

    private fun promoteToForeground(processing: Boolean): ForegroundPromotion =
        promoteSessionForegroundIfNotTimedOut(
            platform = AndroidForegroundPlatform(this),
            processing = processing,
            timedOut = timedOutSessionServices.isTimedOut(this),
        ) { sessionNotification(processing) }

    private fun updateNotification(processing: Boolean) {
        if (timedOutSessionServices.isTimedOut(this)) return
        updateSessionNotification(AndroidForegroundPlatform(this)) { sessionNotification(processing) }
    }

    private fun sessionNotification(processing: Boolean): Notification =
        if (processing) {
            DictationNotificationController.processing(this)
        } else {
            DictationNotificationController.listening(
                context = this,
                autoPaste = autoPasteAvailability(),
                // The live field, not the session snapshot: this runs before `beginSession`
                // freezes one, and it is the field that snapshot is taken from. It is null on a
                // cold start, which is the state the notification has to be able to say nothing
                // about rather than guess at.
                clipboard = preferences.clipboardPolicy,
            )
        }

    private fun vibrate(cue: HapticCue) {
        if (cue.honoursSystemHapticSetting &&
            Settings.System.getInt(contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 1
        ) {
            return
        }
        runCatching {
            // VibratorManager (API 31) is always present at minSdk 33 (#260); the runCatching stays, so a
            // vibrator failure costs the cue and nothing else.
            val vibrator = getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
            if (vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(cue.durationMs, cue.amplitude))
            }
        }
    }

    /**
     * Liveness is a volatile read. The permission half is a `Settings.Secure` lookup, which the
     * platform serves from a per-process cache after the first call. Read only when a session
     * starts and when a dictation falls back, never at idle (`architecture-rules.md`
     * RULE: no-idle-cost). The setting alone cannot answer this: it still names a crashed service.
     */
    private fun autoPasteAvailability(): AutoPasteAvailability = AutoPasteReadiness.evaluate(
        permission = AccessibilityPermissionCheck.of(AccessibilityPermission.isGranted(this)),
        // ONE read of liveness and the marker together, in memory: this runs before startForeground and
        // on the fallback's thread, where two reads could straddle a reconnect (#131).
        lifecycle = PasteAccessibilityService.lifecycle.current.value,
    )

    override fun onCreate() {
        super.onCreate()
        PasteAccessibilityService.loadStopMarker(applicationContext)
        languageDetector = MlKitLanguageDetector(applicationContext)
        val customTermRepository = CustomTermRepository(applicationContext)
        val providerConfiguration = ProviderConfigurationRepository(applicationContext)
        preferences = SessionPreferencesSource(
            preferenceStates = AppPreferences(applicationContext).authoritativeState,
            terms = customTermRepository.observeTerms(),
            migrateLegacyTerms = { customTermRepository.migrateLegacySharedPreferences(applicationContext) },
            log = DebugSessionLog,
            totalMemoryBytes = MemorySaver.totalMemoryBytes(applicationContext),
        )
        bindings = PipelineBindings(applicationContext, mainHandler, DebugSessionLog)
        val host = createHost()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mainDispatcher = Dispatchers.Main.immediate
        coordinator = DictationSessionCoordinator(
            matchSnippets = applicationContext::matchSnippets,
            host = host,
            surface = OverlayRecorderSurface,
            notices = SessionNoticePresenter(OverlayRecorderSurface, AccessibilityInsertionGateway, host, scope, mainDispatcher, DebugSessionLog),
            insertion = AccessibilityInsertionGateway,
            log = DebugSessionLog,
            preferences = preferences,
            dictionaryReady = { DictionaryConsent.allowed },
            loadLearnedInventory = if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) customTermRepository::learnedUseInventory else null,
            checkLearnedUse = { proposal, original, deadline, canSend, use ->
                // Only a checker its warm-up confirmed for this take, and only with the measured budget left; rechecked at
                // bind and again at the Binder send (B6-R9, review r2 #9).
                val allowed = { canSend() && learnedUseDispatchAllowed(use, deadline) }
                if (allowed()) checkDictionaryUse(applicationContext, proposal.spelling, original, proposal.text, use, deadline, allowed) else null
            },
            chooseLearnedUse = if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) {
                {
                    // One take-start snapshot of the saved model, with its authorization token (null: no check this take).
                    // The saved route cached off the take path; any saved-model write bumps the take's token first, so a stale
                    // pairing abstains rather than mixing models (review r4 #5, r5 #5).
                    DictionaryConsent.savedRoute?.let { route ->
                        DictionaryConsent.useToken(route)?.let { token -> LearnedUseRoute(route, java.util.UUID.randomUUID().toString(), token) }
                    }
                }
            } else null,
            learnedUseAuthorized = { use -> DictionaryConsent.useTokenValid(use.route, use.token) },
            onTakeAdmitted = { DictionaryConsent.onTakeStarted(applicationContext) },
            prewarmLearnedUse = if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) {
                { use ->
                    if (DictionaryConsent.useAllowed(use.route) && DictionaryMemoryAdmission.allowsWarmup(applicationContext, use.route)) {
                        DictionaryUseWarmup.start(applicationContext, use)
                    } else null
                }
            } else null,
            historyWrites = ModelBootstrapApplication.historyWrites(applicationContext),
            historySaves = ModelBootstrapApplication.historySaves(applicationContext),
            rescuedWords = ModelBootstrapApplication.rescuedWords(applicationContext),
            historyRecovery = ModelBootstrapApplication.historyRecovery(applicationContext),
            recordingProtection = ModelBootstrapApplication.recordingProtection(applicationContext),
            languageDetector = languageDetector,
            loadPolicy = {
                AppPreferences(applicationContext).recoverBeforeTake(providerConfiguration)
                providerConfiguration.loadPolicy()
            },
            lastReadPolicy = { ProviderConfigurationRepository.lastProcessRead() },
            recordProcessing = { observation ->
                ModelBootstrapApplication.historyWrites(applicationContext).enqueue("processing_result") {
                    providerConfiguration.recordProcessing(observation)
                }
            },
            pipeline = bindings,
            capturedAudio = CapturedAudioFiles.forProcess(
                RecordingArchive(
                    dir = { getExternalFilesDir(RecordingArchive.FOLDER) },
                    warn = DebugSessionLog::warn,
                    // The Developer page's Keep recordings switch (#375): off by default in a release build, so a
                    // customer's phone keeps no audio. The flag file is written by DeveloperSwitches in main.
                    enabled = { DeveloperSwitches.of(applicationContext).keepRecordingsNow() },
                ),
            ),
            scope = scope,
            mainDispatcher = mainDispatcher,
        )
        coordinator.onCreated()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND_COMMAND, false) == true) {
            val admitted = ensureForegroundForCommand(
                platform = AndroidForegroundPlatform(this),
                hasAdmittedTake = coordinator.hasAdmittedTake,
                isProcessing = coordinator.isProcessing,
                notification = ::sessionNotification,
                fallbackNotification = { DictationNotificationController.minimal(this) },
                timedOut = timedOutSessionServices.isTimedOut(this),
            )
            if (!admitted) {
                coordinator.refuseForegroundStart()
                return START_NOT_STICKY
            }
        }
        val request = BubbleRequestToken.parse(intent?.getStringExtra(EXTRA_REQUEST))
        val trigger = TriggerSource.fromExtra(intent?.getStringExtra(EXTRA_TRIGGER_SOURCE))
        coordinator.handleCommand(intent?.action ?: ACTION_START, request, trigger)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleSessionForegroundTimeout(
            instance = this,
            startId = startId,
            fgsType = fgsType,
            demoteForeground = {
                stopForeground(STOP_FOREGROUND_REMOVE)
                runCatching { DictationNotificationController.dismiss(this) }
            },
            onCoordinatorTimeout = if (::coordinator.isInitialized) {
                { coordinator.onForegroundTimeout(fgsType) }
            } else {
                null
            },
            stopService = { stopSelf() },
        )
    }

    override fun onDestroy() {
        // The session is invalidated FIRST, then the detector's vendor close goes to a background worker, never main
        // (#306); a detection already counted in still keeps the client open until it leaves (#279).
        if (::coordinator.isInitialized) coordinator.destroy()
        if (::languageDetector.isInitialized) BackgroundCloser.PROCESS.close(languageDetector)
        stopForeground(STOP_FOREGROUND_REMOVE)
        DictationNotificationController.dismiss(this)
        timedOutSessionServices.clear(this)
        super.onDestroy()
    }
}
