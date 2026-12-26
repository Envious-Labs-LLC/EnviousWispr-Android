package com.envi.wispr.about

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.paste.AccessibilityPermission
import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.AutoPasteReadiness
import com.envi.wispr.ui.ModelUpdatePromptDecision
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
 * when the user opens EnviousWispr or comes back to it (#671, [isRatingVisit]) and then leaves it quiet. Nothing of
 * ours appears around Google's card.
 */

/** The stored inputs, read once per attempt by `AppPreferences.readReviewPromptPrefs`. */
internal data class ReviewPromptPrefs(val onboardingComplete: Boolean, val lastAskedMs: Long?, val noticeUsed: Boolean = false)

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

/** Why a visit by an established user who could be asked ended without asking Play (`review_prompt.held` `reason`, #671). */
internal enum class ReviewHeldReason(val wire: String) {
    LEFT_EARLY("left_early"),
    NEVER_QUIET("never_quiet"),
    OTHER_SERVICE("other_service"),
    FAILED_TAKE("failed_take"),
    BUSY("busy"),
    MODEL_QUESTION("model_question"),
    PLAY_REQUEST_OPEN("play_request_open"),
    AUTO_PASTE_UNAVAILABLE("auto_paste_unavailable"),
}

/**
 * Current auto-paste readiness for rating gates (#671): combines Android's permission setting with
 * `PasteAccessibilityService`'s pushed liveness through [AutoPasteReadiness.evaluate], failing closed on error.
 */
internal fun readAutoPasteAvailability(context: Context): AutoPasteAvailability {
    val permission = runCatching { AccessibilityPermissionCheck.of(AccessibilityPermission.isGranted(context)) }
        .getOrDefault(AccessibilityPermissionCheck.UNCHECKED)
    return AutoPasteReadiness.evaluate(permission, PasteAccessibilityService.lifecycle.current.value)
}

/**
 * Process run-ledger hold shared by both rating routes (#671). No journal means no one reported this process's
 * endings: hold rather than guess.
 */
internal fun reviewLedgerHold(): ReviewHeldReason? =
    if (Telemetry.journal == null) ReviewHeldReason.FAILED_TAKE else ReviewRunLedger.RUN.hold

/** Whether [availability] blocks a rating prompt right now (#671). Exhaustive over [AutoPasteAvailability]. */
internal fun autoPasteReviewHold(availability: AutoPasteAvailability): ReviewHeldReason? = when (availability) {
    AutoPasteAvailability.LIVE -> null
    AutoPasteAvailability.NOT_PERMITTED,
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY,
    AutoPasteAvailability.PERMITTED_NOT_RUNNING,
    -> ReviewHeldReason.AUTO_PASTE_UNAVAILABLE
}

/**
 * Whether auto-paste permission is off (not merely waiting to bind on cold start), so an in-app visit holds
 * immediately even if toggled back on in-place without pausing (#671).
 */
internal fun autoPasteRevoked(availability: AutoPasteAvailability): Boolean = when (availability) {
    AutoPasteAvailability.NOT_PERMITTED,
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY,
    -> true
    AutoPasteAvailability.PERMITTED_NOT_RUNNING,
    AutoPasteAvailability.LIVE,
    -> false
}

/** How much delivered use each way of asking needs, on that many separate local days. */
internal enum class ReviewUse(val minCompleted: Int, val minDays: Int) {
    CARD(10, 3),
    NOTICE(20, 5),
}

internal object ReviewPolicy {

    val COOLDOWN_MS: Long = TimeUnit.DAYS.toMillis(90)

    /** Whether someone asked at [lastAskedMs] must still be left alone. A time later than now holds (clock moved back). */
    fun coolingDown(lastAskedMs: Long?, nowMs: Long): Boolean =
        lastAskedMs != null && (lastAskedMs > nowMs || nowMs - lastAskedMs < COOLDOWN_MS)

    /** The checks that need no History read. */
    fun gate(prefs: ReviewPromptPrefs, source: InstallSource, nowMs: Long): ReviewHold? {
        return when {
            !prefs.onboardingComplete -> ReviewHold.ONBOARDING
            source != InstallSource.PLAY -> ReviewHold.NOT_PLAY
            coolingDown(prefs.lastAskedMs, nowMs) -> ReviewHold.ASKED_RECENTLY
            else -> null
        }
    }

    /**
     * [completedAtMs] is when each delivered dictation was made. Rows dated after [nowMs] are ignored; days are
     * local dates in [zone].
     */
    fun decide(prefs: ReviewPromptPrefs, source: InstallSource, completedAtMs: List<Long>, nowMs: Long, zone: ZoneId, need: ReviewUse): ReviewEligibility {
        gate(prefs, source, nowMs)?.let { return ReviewEligibility.Hold(it) }
        // One pass that stops once both thresholds are met, so a long History costs no more than it must.
        var count = 0
        val days = HashSet<java.time.LocalDate>()
        for (createdAtMs in completedAtMs) {
            if (createdAtMs > nowMs) continue
            count++
            if (days.size < need.minDays) days += Instant.ofEpochMilli(createdAtMs).atZone(zone).toLocalDate()
            if (count >= need.minCompleted && days.size >= need.minDays) return ReviewEligibility.Ask
        }
        return ReviewEligibility.Hold(if (count < need.minCompleted) ReviewHold.TOO_FEW_DICTATIONS else ReviewHold.TOO_FEW_DAYS)
    }
}

/**
 * Whether the user opened this instance themselves: from the launcher icon, or from Recents, which replays the launcher
 * intent with `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` ([fromRecents]). Every other way in (the microphone redirect, the
 * polish notice, the accessibility guide's return) is an explicit intent with no action. The same launcher intent sent
 * by Android Settings ("App info, Open") or another app does not count: [fromHomeApp] carries [openedByHomeApp].
 */
internal fun isUserOpen(
    action: String?,
    launcherCategory: Boolean,
    hasData: Boolean,
    fromRecents: Boolean,
    /** Asked last, only for an open that already looks like a launcher tap: it reads the sender's extras. */
    fromHomeApp: () -> Boolean,
): Boolean = action == Intent.ACTION_MAIN && launcherCategory && !hasData && (fromRecents || fromHomeApp())

/** Time away that makes coming back a new visit rather than a pause. */
internal val RATING_VISIT_AWAY_MS: Long = TimeUnit.MINUTES.toMillis(5)

/**
 * Whether a start of the app's screen is a visit that may ask (#671): the first start of an instance the user opened,
 * or a return to one after [RATING_VISIT_AWAY_MS]. Times are `elapsedRealtime`; a [stoppedAtMs] later than [nowMs] is
 * from before a reboot and does not count. Null means this instance never stopped, or its state was not kept.
 */
internal fun isRatingVisit(openedByUser: Boolean, restored: Boolean, stoppedAtMs: Long?, nowMs: Long): Boolean = when {
    !openedByUser -> false
    stoppedAtMs == null -> !restored
    else -> nowMs - stoppedAtMs >= RATING_VISIT_AWAY_MS
}

/**
 * The rating requests' install source: Play only when Play both is the installer of record and started the install.
 * The installer of record can be set by hand (`adb install -i com.android.vending`) without Play doing anything;
 * the initiating installer cannot. Telemetry keeps its own classification ([InstallSource.of]).
 */
internal fun reviewInstallSource(installer: String?, initiator: String?): InstallSource {
    val recorded = InstallSource.from(installer)
    return if (recorded == InstallSource.PLAY && initiator != PLAY_STORE_PACKAGE) InstallSource.OTHER else recorded
}

internal fun reviewInstallSource(context: android.content.Context): InstallSource = try {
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
 * One attempt, from the stored inputs to Play's card. Runs on the main thread; reads hop to [io]. An established
 * user's attempt waits for a quiet moment, then asks; ending without asking reports one `held` reason. A cancellation
 * after the request started reports `not_resumed` once. The guard is released exactly once, here, never by Play.
 */
internal class PlayReviewAttempt(
    private val readPrefs: suspend () -> ReviewPromptPrefs?,
    private val installSource: () -> InstallSource,
    private val delivered: suspend (nowMs: Long) -> List<Long>,
    /**
     * Suspends until the model-update question has decided for this visit, then says whether it shows: that
     * question always comes first, so a visit that shows it never shows the card.
     */
    private val modelUpdateQuestion: suspend () -> Boolean,
    private val reserve: suspend (nowMs: Long) -> Unit,
    private val gateway: ReviewGateway,
    private val inForeground: () -> Boolean,
    /**
     * What the card would land on, or null: a recent failed take ([ReviewRunLedger]), a dictation, delivery, Undo
     * notice or recording recovery in progress, or an assistive service but ours (its actions reach no touch
     * callback, so its users are never asked).
     */
    private val blocker: () -> ReviewHeldReason?,
    /** Live auto-paste readiness (#671); initial revoked state is captured when this visit is created. */
    private val autoPaste: () -> AutoPasteAvailability,
    private val keyboardOpen: () -> Boolean,
    /** Each touch, key and window-focus change while the attempt waits. */
    private val disturbances: Flow<Unit>,
    private val detachListeners: () -> Unit,
    private val report: (ReviewPromptResult) -> Unit,
    private val held: (ReviewHeldReason) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val inFlight: AtomicBoolean = IN_FLIGHT,
    private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
) {
    /**
     * Whether auto-paste permission was already off when this visit started (before `screenReady`, preferences,
     * History, or the model question): a user who toggles it back on in-place via the Accessibility Shortcut is not
     * asked on that same recovery visit (#671).
     */
    private val revokedAtStart: Boolean = autoPasteRevoked(autoPaste())

    /** True from the moment the wait succeeds and Play is asked: from then on a touch or a focus loss ends the attempt instead of postponing it. */
    var asking = false
        private set

    private fun activeBlocker(): ReviewHeldReason? {
        val current = blocker()
        if (current == ReviewHeldReason.OTHER_SERVICE) return current
        if (revokedAtStart) return ReviewHeldReason.AUTO_PASTE_UNAVAILABLE
        return autoPasteReviewHold(autoPaste()) ?: current
    }

    suspend fun run() {
        if (!inFlight.compareAndSet(false, true)) return
        var reported = false
        var established = false
        fun hold(reason: ReviewHeldReason) {
            if (reported) return
            reported = true
            held(reason)
        }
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
                withContext(io) { ReviewPolicy.decide(prefs, source, delivered(nowMs), nowMs, zoneId, ReviewUse.CARD) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return
            }
            if (eligibility != ReviewEligibility.Ask) return
            established = true
            waitForQuiet()?.let {
                hold(it)
                return
            }
            val flow = try {
                withTimeoutOrNull(requestTimeoutMs) { gateway.request() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PlayRequestStillOpen) {
                // Play was not asked: an earlier request is still open. A hold, never a `requested` row.
                asking = false
                hold(ReviewHeldReason.PLAY_REQUEST_OPEN)
                return
            } catch (_: Exception) {
                null
            }
            if (flow == null) {
                send(ReviewPromptResult.REQUEST_FAILED)
                return
            }
            // Play may have taken seconds: a take or a departure since then ends the attempt before any cooldown is spent.
            if (!inForeground() || activeBlocker() != null) {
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
            if (!inForeground() || activeBlocker() != null) {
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
            if (asking) send(ReviewPromptResult.NOT_RESUMED) else if (established) hold(activeBlocker() ?: ReviewHeldReason.LEFT_EARLY)
            throw cancelled
        } finally {
            detachListeners()
            inFlight.set(false)
        }
    }

    /**
     * Null once [QUIET_MS] passed with no disturbance and nothing in the way. Conditions are read when each window ends,
     * so a take or recovery that finishes with the screen untouched is noticed too. Otherwise why the visit never asks.
     */
    private suspend fun waitForQuiet(): ReviewHeldReason? {
        var outcome: ReviewHeldReason? = null
        val ended = withTimeoutOrNull(MAX_WAIT_MS) {
            while (true) {
                if (modelUpdateQuestion()) {
                    outcome = ReviewHeldReason.MODEL_QUESTION
                    break
                }
                if (revokedAtStart || autoPasteRevoked(autoPaste())) {
                    outcome = blocker().takeIf { it == ReviewHeldReason.OTHER_SERVICE }
                        ?: ReviewHeldReason.AUTO_PASTE_UNAVAILABLE
                    break
                }
                val undisturbed = withTimeoutOrNull(QUIET_MS) { disturbances.first() } == null
                if (undisturbed && !modelUpdateQuestion() && inForeground() && !keyboardOpen() && activeBlocker() == null) {
                    asking = true // Here, with the checks: a touch from now on ends the attempt.
                    break
                }
            }
            true
        }
        return if (ended == null) activeBlocker() ?: ReviewHeldReason.NEVER_QUIET else outcome
    }

    companion object {
        /** One attempt at a time per process; never a permanent latch. */
        private val IN_FLIGHT = AtomicBoolean(false)
        const val REQUEST_TIMEOUT_MS = 5_000L
        const val QUIET_MS = 3_000L
        const val MAX_WAIT_MS = 120_000L
    }
}

/** One visit's running attempt. [disturbed] is called on the main thread for every touch and key in the app. */
internal class ReviewVisit(val job: Job, private val asking: () -> Boolean, private val disturbances: MutableSharedFlow<Unit>) {
    /** Postpones an attempt that is still waiting; ends one that has asked Play, so the card never lands on someone busy. */
    fun disturbed() {
        if (asking()) job.cancel() else disturbances.tryEmit(Unit)
    }
}

/** The Android side: when an attempt starts, what postpones or cancels it, and Play itself. Holds no state between visits. */
internal object PlayReviewPrompt {
    /**
     * Starts one attempt for this visit once [screenReady] first reports true (the screen past its loading view). The
     * first pause ends it for good. A touch, key or window-focus change postpones it until Play is asked and ends it
     * afterwards; before the cooldown is reserved that costs nothing.
     */
    fun start(
        activity: ComponentActivity,
        screenReady: Flow<Boolean>,
        prefs: AppPreferences,
        history: TranscriptRepository,
        ledger: () -> ReviewHeldReason?,
    ): ReviewVisit {
        val disturbances = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val accessibility = activity.getSystemService(AccessibilityManager::class.java)
        var detach = {}
        val attempt = PlayReviewAttempt(
            readPrefs = prefs::readReviewPromptPrefs,
            installSource = { reviewInstallSource(activity) },
            delivered = history::deliveredCreatedAtMs,
            modelUpdateQuestion = {
                ViewModelProvider(activity)[ModelUpdatePromptDecision::class.java].showsQuestion.first { it != null } == true
            },
            reserve = prefs::setReviewPromptLastAskedMs,
            gateway = playReviewGateway({ ReviewManagerFactory.create(activity.applicationContext) }, activity),
            inForeground = { isForeground(activity) },
            blocker = {
                when {
                    accessibility == null || assistiveServiceOn(accessibility, activity) -> ReviewHeldReason.OTHER_SERVICE
                    RecordingOverlayState.snapshots.value.phase != RecordingOverlayState.Phase.IDLE ||
                        PasteAccessibilityService.insertionPending ||
                        PasteAccessibilityService.undoNoticeShowing ||
                        ModelBootstrapApplication.historyRecovery(activity.applicationContext).busy -> ReviewHeldReason.BUSY
                    else -> ledger()
                }
            },
            autoPaste = { readAutoPasteAvailability(activity) },
            keyboardOpen = {
                ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            },
            disturbances = disturbances,
            detachListeners = { detach() },
            report = { Telemetry.capture(AnalyticsEvent.ReviewPromptRequested(it)) },
            held = { Telemetry.capture(AnalyticsEvent.ReviewPromptHeld(it)) },
        )
        val job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            screenReady.first { it }
            attempt.run()
        }
        val visit = ReviewVisit(job, attempt::asking, disturbances)
        val pause = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) job.cancel() }
        // Focus coming back is a change too: it restarts the quiet window, and ends nothing.
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (!focused || !attempt.asking) visit.disturbed() }
        val focusObserver = activity.window.decorView.viewTreeObserver
        var attached = true
        detach = {
            if (attached) {
                attached = false
                activity.lifecycle.removeObserver(pause)
                // A listener added before the view attached moves to the live observer, and the old one dies.
                val live = focusObserver.takeIf { it.isAlive } ?: activity.window.decorView.viewTreeObserver
                if (live.isAlive) live.removeOnWindowFocusChangeListener(focus)
            }
        }
        activity.lifecycle.addObserver(pause)
        focusObserver.addOnWindowFocusChangeListener(focus)
        job.invokeOnCompletion { detach() }
        job.start()
        return visit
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
