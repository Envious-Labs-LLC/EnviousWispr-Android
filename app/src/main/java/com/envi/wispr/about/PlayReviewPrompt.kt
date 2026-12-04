package com.envi.wispr.about

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelUpdates
import com.envi.wispr.paste.AccessibilityPermission
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.shortcuts.RecordingOverlayState
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.InstallSource
import com.envi.wispr.telemetry.Telemetry
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * Google Play's rating card for established users (#611; plan docs/feature-requests/issue-611-2026-12-04-play-in-app-review.md).
 * The card needs one of our activities in front, and a dictation ends while another app is, so it is asked for only
 * when the user opens EnviousWispr from its launcher icon. Nothing of ours appears around Google's card.
 */

/** The stored inputs, read once per attempt by `AppPreferences.readReviewPromptPrefs`. */
internal data class ReviewPromptPrefs(val onboardingComplete: Boolean, val lastAskedMs: Long?)

/** Why an open does not ask. Holds are the normal case and send nothing. */
internal enum class ReviewHold { ONBOARDING, NOT_PLAY, ASKED_RECENTLY, TOO_FEW_DICTATIONS, TOO_FEW_DAYS }

internal sealed interface ReviewEligibility {
    data object Ask : ReviewEligibility
    data class Hold(val reason: ReviewHold) : ReviewEligibility
}

/** How far an attempt that reached Play got (`review_prompt.requested` `result`). None claims the card appeared. */
internal enum class ReviewPromptResult(val wire: String) {
    LAUNCH_CALLED("launch_called"),
    REQUEST_FAILED("request_failed"),
    COOLDOWN_WRITE_FAILED("cooldown_write_failed"),
    NOT_RESUMED("not_resumed"),
    LAUNCH_FAILED("launch_failed"),
}

internal object ReviewPolicy {

    const val MIN_COMPLETED = 10
    const val MIN_DAYS = 3
    val COOLDOWN_MS: Long = TimeUnit.DAYS.toMillis(90)

    /** The checks that need no History read. A [ReviewPromptPrefs.lastAskedMs] later than now holds (clock moved back). */
    fun gate(prefs: ReviewPromptPrefs, source: InstallSource, nowMs: Long): ReviewHold? {
        val lastAsked = prefs.lastAskedMs
        return when {
            !prefs.onboardingComplete -> ReviewHold.ONBOARDING
            source != InstallSource.PLAY -> ReviewHold.NOT_PLAY
            lastAsked != null && (lastAsked > nowMs || nowMs - lastAsked < COOLDOWN_MS) -> ReviewHold.ASKED_RECENTLY
            else -> null
        }
    }

    /**
     * [completedAtMs] is when each delivered dictation was made. Rows dated after [nowMs] are ignored; days are
     * local dates in [zone].
     */
    fun decide(prefs: ReviewPromptPrefs, source: InstallSource, completedAtMs: List<Long>, nowMs: Long, zone: ZoneId): ReviewEligibility {
        gate(prefs, source, nowMs)?.let { return ReviewEligibility.Hold(it) }
        // One pass that stops once both thresholds are met, so a long History costs no more than it must.
        var count = 0
        val days = HashSet<java.time.LocalDate>()
        for (createdAtMs in completedAtMs) {
            if (createdAtMs > nowMs) continue
            count++
            if (days.size < MIN_DAYS) days += Instant.ofEpochMilli(createdAtMs).atZone(zone).toLocalDate()
            if (count >= MIN_COMPLETED && days.size >= MIN_DAYS) return ReviewEligibility.Ask
        }
        return ReviewEligibility.Hold(if (count < MIN_COMPLETED) ReviewHold.TOO_FEW_DICTATIONS else ReviewHold.TOO_FEW_DAYS)
    }
}

/**
 * Only a fresh open from the launcher icon may ask. Every other way into the app (the microphone redirect, the
 * polish notice, the accessibility guide's return) is an explicit intent with no action, a restored or recreated
 * activity has saved state, and a cold return from Recents replays the launcher intent with
 * `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`, which [fromRecents] carries. The same launcher intent sent by Android
 * Settings ("App info, Open") or another app is not a launcher open: [fromHomeApp] carries [openedByHomeApp].
 */
internal fun isFreshLauncherOpen(
    restored: Boolean,
    action: String?,
    launcherCategory: Boolean,
    hasData: Boolean,
    fromRecents: Boolean,
    /** Asked last, only for an open that already looks like a launcher tap: it reads the sender's extras. */
    fromHomeApp: () -> Boolean,
): Boolean = !restored && !fromRecents && action == Intent.ACTION_MAIN && launcherCategory && !hasData && fromHomeApp()

/**
 * The rating card's install source: Play only when Play both is the installer of record and started the install.
 * The installer of record can be set by hand (`adb install -i com.android.vending`) without Play doing anything;
 * the initiating installer cannot. Telemetry keeps its own classification ([InstallSource.of]).
 */
internal fun reviewInstallSource(installer: String?, initiator: String?): InstallSource {
    val recorded = InstallSource.from(installer)
    return if (recorded == InstallSource.PLAY && initiator != PLAY_STORE_PACKAGE) InstallSource.OTHER else recorded
}

private fun reviewInstallSource(context: android.content.Context): InstallSource = try {
    val info = context.packageManager.getInstallSourceInfo(context.packageName)
    reviewInstallSource(info.installingPackageName, info.initiatingPackageName)
} catch (_: Exception) {
    InstallSource.UNKNOWN
}

private const val PLAY_STORE_PACKAGE = "com.android.vending"

/** A referrer the sender supplied itself, rather than Android's record of the caller: never trusted. */
internal fun callerNamedReferrer(hasReferrerExtra: Boolean, hasReferrerNameExtra: Boolean): Boolean =
    hasReferrerExtra || hasReferrerNameExtra

/**
 * Whether the phone's own home screen opened us. Android Settings' "App info, Open" and any other app sends the
 * same launcher intent, so the sender decides: the activity's referrer must be the default home app. Unknown either
 * way (no referrer, no home app resolved, or a referrer the sender wrote itself) is not a launcher open.
 */
internal fun openedByHomeApp(activity: Activity): Boolean = try {
    senderIsHomeApp(activity)
} catch (_: Exception) {
    // Extras that cannot be decoded (BadParcelableException) or a failed lookup: an unknown sender, so no card. The
    // screen itself opens as always.
    false
}

private fun senderIsHomeApp(activity: Activity): Boolean {
    // A sender may name its own referrer in these extras and pose as the home app; Android's record of the caller
    // stands only when neither is present.
    val extras = activity.intent?.extras
    if (callerNamedReferrer(extras?.containsKey(Intent.EXTRA_REFERRER) == true, extras?.containsKey(Intent.EXTRA_REFERRER_NAME) == true)) return false
    val sender = activity.referrer?.takeIf { it.scheme == "android-app" }?.host ?: return false
    val home = activity.packageManager.resolveActivity(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
        PackageManager.MATCH_DEFAULT_ONLY,
    )?.activityInfo?.packageName ?: return false
    return sender == home
}

/**
 * Play's prepared card. [launch] must not suspend. Its return is what we count: Play's later completion can be
 * lost (the task removed from Recents while the card is up) and says nothing about the card or a rating anyway.
 */
internal fun interface ReviewFlow {
    fun launch()
}

/** Thrown before Play is asked when this process's earlier request has not answered: a silent hold, never a row. */
internal class PlayRequestStillOpen : IllegalStateException("an earlier Play request is still open")

/** Play's request, behind a seam so the attempt is tested without Play. Throws when Play cannot prepare a card. */
internal fun interface ReviewGateway {
    suspend fun request(): ReviewFlow
}

/**
 * One attempt, from the stored inputs to Play's card. Runs on the main thread; reads hop to [io]. A cancellation
 * after the request started reports `not_resumed` once. The guard is released exactly once, here, never by Play.
 */
internal class PlayReviewAttempt(
    private val readPrefs: suspend () -> ReviewPromptPrefs?,
    private val installSource: () -> InstallSource,
    private val delivered: suspend (nowMs: Long) -> List<Long>,
    /**
     * True when any model update is pending (read off main): the visit may owe the model-update question, which
     * always comes first, so the card waits for a later visit. Covers more than the question itself (fails closed).
     */
    private val modelUpdatePending: () -> Boolean,
    private val reserve: suspend (nowMs: Long) -> Unit,
    private val gateway: ReviewGateway,
    private val inForeground: () -> Boolean,
    /**
     * True when every take of this process run went well ([ReviewRunLedger], #611), no dictation is starting, recording or
     * processing, no insertion (a History retry included) is
     * waiting for its editor, no dictionary Undo notice is on screen, no earlier recording is being recovered, and no assistive service but ours is on
     * (its actions reach no touch callback, so its users are never asked): the card never lands on a take, a
     * delivery, another of our surfaces, or someone at work.
     */
    private val nothingToInterrupt: () -> Boolean,
    private val detachListeners: () -> Unit,
    private val report: (ReviewPromptResult) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val inFlight: AtomicBoolean = IN_FLIGHT,
    private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
) {
    suspend fun run() {
        if (!inFlight.compareAndSet(false, true)) return
        var reported = false
        var requestStarted = false
        fun send(result: ReviewPromptResult) {
            if (reported) return
            reported = true
            report(result)
        }
        try {
            val nowMs = clock()
            val zoneId = zone()
            val prefs = readPrefs() ?: return
            val source = installSource()
            if (ReviewPolicy.gate(prefs, source, nowMs) != null) return
            // The read and the day count both run off the main thread.
            val eligibility = try {
                withContext(io) {
                    if (modelUpdatePending()) null else ReviewPolicy.decide(prefs, source, delivered(nowMs), nowMs, zoneId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return
            }
            if (eligibility != ReviewEligibility.Ask) return
            if (!inForeground() || !nothingToInterrupt()) return
            requestStarted = true
            val flow = try {
                withTimeoutOrNull(requestTimeoutMs) { gateway.request() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PlayRequestStillOpen) {
                // Play was not asked: an earlier request is still open. A hold, so no row (one request, one row).
                requestStarted = false
                return
            } catch (_: Exception) {
                null
            }
            if (flow == null) {
                send(ReviewPromptResult.REQUEST_FAILED)
                return
            }
            // Play may have taken seconds: a take or a departure since then ends the attempt before any cooldown is spent.
            if (!inForeground() || !nothingToInterrupt()) {
                send(ReviewPromptResult.NOT_RESUMED)
                return
            }
            try {
                reserve(clock())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                send(ReviewPromptResult.COOLDOWN_WRITE_FAILED)
                return
            }
            // From here to the launch call nothing suspends, so no cancellation can land between check and launch.
            if (!inForeground() || !nothingToInterrupt()) {
                send(ReviewPromptResult.NOT_RESUMED)
                return
            }
            detachListeners() // Play's card takes focus; it must not cancel its own attempt.
            val launched = try {
                flow.launch()
                true
            } catch (_: Exception) {
                false
            }
            send(if (launched) ReviewPromptResult.LAUNCH_CALLED else ReviewPromptResult.LAUNCH_FAILED)
        } catch (cancelled: CancellationException) {
            if (requestStarted) send(ReviewPromptResult.NOT_RESUMED)
            throw cancelled
        } finally {
            detachListeners()
            inFlight.set(false)
        }
    }

    companion object {
        /** One attempt at a time per process; never a permanent latch. */
        private val IN_FLIGHT = AtomicBoolean(false)
        const val REQUEST_TIMEOUT_MS = 5_000L
    }
}

/** The Android side: when an attempt starts, what cancels it, and Play itself. Holds no state between opens. */
internal object PlayReviewPrompt {
    private const val GRACE_MS = 1_500L

    /**
     * Starts one attempt for this open once [screenReady] first reports true (the screen past its loading view). The first pause from the moment it
     * starts, or the first window-focus loss from the moment it starts, cancels it for good; returning does not
     * restart it. The caller cancels the returned job on the user's first touch or key in the app: someone busy
     * (typing a History search, say) is never interrupted, and before the cooldown is reserved that costs nothing.
     */
    fun start(
        activity: ComponentActivity,
        screenReady: Flow<Boolean>,
        prefs: AppPreferences,
        history: TranscriptRepository,
        runWentWell: () -> Boolean,
    ): Job =
        activity.lifecycleScope.launch {
            val accessibility = activity.getSystemService(AccessibilityManager::class.java)
            val job = coroutineContext[Job] ?: return@launch
            val pause = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) job.cancel() }
            val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (!focused) job.cancel() }
            var focusObserver: ViewTreeObserver? = null
            var attached = true
            val detach = {
                if (attached) {
                    attached = false
                    activity.lifecycle.removeObserver(pause)
                    // A listener added before the view attached moves to the live observer, and the old one dies.
                    val live = focusObserver?.takeIf { it.isAlive } ?: activity.window.decorView.viewTreeObserver
                    if (focusObserver != null && live.isAlive) live.removeOnWindowFocusChangeListener(focus)
                }
            }
            // Both from the start: a pause, or a focus loss (the notification shade takes focus without a pause), while
            // the shell loads ends this visit's attempt.
            activity.lifecycle.addObserver(pause)
            focusObserver = activity.window.decorView.viewTreeObserver.also { it.addOnWindowFocusChangeListener(focus) }
            try {
                screenReady.first { it }
                delay(GRACE_MS)
                PlayReviewAttempt(
                    readPrefs = prefs::readReviewPromptPrefs,
                    installSource = { reviewInstallSource(activity) },
                    delivered = history::deliveredCreatedAtMs,
                    modelUpdatePending = {
                        val root = ModelStorage.root(activity)
                        ModelManifest.all.any { ModelUpdates.owed(root, it) }
                    },
                    reserve = prefs::setReviewPromptLastAskedMs,
                    gateway = playReviewGateway({ ReviewManagerFactory.create(activity.applicationContext) }, activity),
                    inForeground = { isForeground(activity) },
                    nothingToInterrupt = {
                        runWentWell() &&
                            accessibility != null && !assistiveServiceOn(accessibility, activity) &&
                            RecordingOverlayState.snapshots.value.phase == RecordingOverlayState.Phase.IDLE &&
                            !PasteAccessibilityService.insertionPending &&
                            !PasteAccessibilityService.undoNoticeShowing &&
                            !ModelBootstrapApplication.historyRecovery(activity.applicationContext).busy
                    },
                    detachListeners = detach,
                    report = { Telemetry.capture(AnalyticsEvent.ReviewPromptRequested(it)) },
                ).run()
            } finally {
                detach()
            }
        }

    /**
     * A screen reader exploring by touch, or any accessibility service but ours (Switch Access, Voice Access, a
     * braille display...): their actions reach no touch or key callback here, so someone using one is never asked
     * and keeps the Rate button. Fails closed on any other service, assistive or not.
     */
    private fun assistiveServiceOn(accessibility: AccessibilityManager, activity: Activity): Boolean =
        accessibility.isTouchExplorationEnabled ||
            AccessibilityPermission.othersEnabled(activity) ||
            accessibility.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo?.serviceInfo?.packageName != activity.packageName }

    private fun isForeground(activity: Activity): Boolean =
        !activity.isFinishing && activity.hasWindowFocus() &&
            (activity as? ComponentActivity)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
}

/**
 * Play's request and launch over the manager [managerFactory] builds (the real one, or Play's `FakeReviewManager` in a device test). The
 * prepared [ReviewInfo] goes to the launch unchanged. Nothing listens for the launch's completion, so nothing
 * outlives the call.
 */
internal fun playReviewGateway(
    /** Built only once every hold has passed: an ineligible visit never touches Play, and a build failure is `request_failed`. */
    managerFactory: () -> ReviewManager,
    activity: Activity,
    outstanding: AtomicBoolean = PLAY_REQUEST_OUTSTANDING,
) = ReviewGateway {
    // Our timeout ends only our wait; Play's own request may still be open. One at a time per process: a Play that
    // never answers is asked nothing more until it does (fails closed).
    if (!outstanding.compareAndSet(false, true)) throw PlayRequestStillOpen()
    val manager = try {
        managerFactory()
    } catch (failure: Exception) {
        outstanding.set(false)
        throw failure
    }
    val info = suspendCancellableCoroutine<ReviewInfo> { continuation ->
        // Play's Task cannot drop a listener, so the listener holds only this slot, emptied on cancellation:
        // a late answer never keeps a closed screen alive.
        val slot = AtomicReference<CancellableContinuation<ReviewInfo>?>(continuation)
        continuation.invokeOnCancellation { slot.set(null) }
        val request = try {
            manager.requestReviewFlow()
        } catch (failure: Exception) {
            outstanding.set(false)
            throw failure
        }
        request.addOnCompleteListener { task ->
            outstanding.set(false)
            val waiting = slot.getAndSet(null) ?: return@addOnCompleteListener
            if (task.isSuccessful) waiting.resume(task.result)
            else waiting.resumeWithException(task.exception ?: IllegalStateException("review request failed"))
        }
    }
    ReviewFlow { manager.launchReviewFlow(activity, info) }
}

/** True while a Play review request this process made has not answered, whoever stopped waiting for it. */
private val PLAY_REQUEST_OUTSTANDING = AtomicBoolean(false)
