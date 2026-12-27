package com.envi.wispr.ui

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import com.envi.wispr.shortcuts.DictationNotificationController

/** Actual OS ownership, including a rejected type change during an existing take (#498). */
internal enum class ForegroundPromotion { ACTIVE, RETAINED_MICROPHONE, BACKGROUND_CONTINUATION, REFUSED }

/** Android boundary only. No cached eligibility or mutable foreground-success flag. */
internal interface ForegroundPlatform {
    val currentType: Int
    fun start(notification: Notification, type: Int)
    fun update(notification: Notification)
}

internal class AndroidForegroundPlatform(private val service: Service) : ForegroundPlatform {
    override val currentType: Int get() = service.foregroundServiceType
    override fun start(notification: Notification, type: Int) =
        service.startForeground(DictationNotificationController.NOTIFICATION_ID, notification, type)
    override fun update(notification: Notification) = DictationNotificationController.update(service, notification)
}

/** Notification failure cannot prevent recording stop or delivery of already recorded words. */
internal fun updateSessionNotification(platform: ForegroundPlatform, notification: () -> Notification) {
    try {
        platform.update(notification())
    } catch (error: Exception) {
        DebugSessionLog.warn("Session notification update failed: ${error.javaClass.simpleName}")
    }
}

/**
 * Satisfies Android's `startForegroundService()` obligation on an incoming foreground command.
 * Whenever OS foreground ownership is absent (`FOREGROUND_SERVICE_TYPE_NONE`), promotes using
 * `DATA_SYNC` for an already-admitted take (e.g. degraded `BACKGROUND_CONTINUATION`) or
 * `MICROPHONE` for a fresh take, falling back to [fallbackNotification] if rich notification
 * construction throws so `startForeground()` is still attempted. Returns false only when a fresh
 * start was refused and admission must abort.
 */
internal fun ensureForegroundForCommand(
    platform: ForegroundPlatform,
    hasAdmittedTake: Boolean,
    isProcessing: Boolean,
    notification: (processing: Boolean) -> Notification,
    fallbackNotification: (() -> Notification)? = null,
    timedOut: Boolean = false,
): Boolean {
    if (timedOut) return hasAdmittedTake
    if (platform.currentType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) {
        val promotion = promoteSessionForeground(platform, processing = hasAdmittedTake) {
            buildWithFallback({ notification(hasAdmittedTake) }, fallbackNotification)
        }
        return hasAdmittedTake || promotion != ForegroundPromotion.REFUSED
    }
    updateSessionNotification(platform) { notification(isProcessing) }
    return true
}

private fun buildWithFallback(
    primary: () -> Notification,
    fallback: (() -> Notification)?,
): Notification = try {
    primary()
} catch (error: Exception) {
    if (fallback == null) throw error
    DebugSessionLog.warn("Session notification construction failed; using minimal fallback: ${error.javaClass.simpleName}")
    fallback()
}

internal fun promoteSessionForeground(
    platform: ForegroundPlatform,
    processing: Boolean,
    notification: () -> Notification,
): ForegroundPromotion {
    val requested = if (processing) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    if (platform.currentType == requested) {
        updateSessionNotification(platform, notification)
        return ForegroundPromotion.ACTIVE
    }
    val built = try {
        notification()
    } catch (error: Exception) {
        DebugSessionLog.warn("Session notification construction failed: ${error.javaClass.simpleName}")
        return if (processing) retainedForeground(platform) else ForegroundPromotion.REFUSED
    }
    try {
        platform.start(built, requested)
    } catch (_: ForegroundServiceStartNotAllowedException) {
        if (!processing) return ForegroundPromotion.REFUSED
        // This is the same take, with capture already closed. A rejected type change must not throw
        // away its audio. Read Android's actual state: background continuation is explicitly degraded
        // and may be stopped by the OS; the existing speech/polish bounds and teardown still apply.
        val outcome = retainedForeground(platform)
        DebugSessionLog.warn("Processing foreground change refused: $outcome")
        updateSessionNotification(platform) { built }
        return outcome
    }
    return ForegroundPromotion.ACTIVE
}

private fun retainedForeground(platform: ForegroundPlatform): ForegroundPromotion =
    if (platform.currentType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) {
        ForegroundPromotion.RETAINED_MICROPHONE
    } else {
        ForegroundPromotion.BACKGROUND_CONTINUATION
    }

/**
 * Tracks live [DictationSessionService] instances that Android has timed out via `Service.onTimeout`
 * until `onDestroy` clears that instance. Keyed by instance identity so a destroyed older instance
 * never clears a newer one and a fresh service instance always starts clean.
 */
internal class TimedOutServiceTracker {
    private val timedOut: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    @Synchronized fun markTimedOut(instance: Any) {
        timedOut.add(instance)
    }

    @Synchronized fun clear(instance: Any) {
        timedOut.remove(instance)
    }

    @Synchronized fun isTimedOut(instance: Any): Boolean = timedOut.contains(instance)

    @Synchronized fun hasTimedOutInstance(): Boolean = timedOut.isNotEmpty()
}

internal val timedOutSessionServices = TimedOutServiceTracker()

/**
 * Whether [action] should be sent via `startForegroundService()` with `EXTRA_FOREGROUND_COMMAND`.
 * When a live [DictationSessionService] instance is already demoted by `Service.onTimeout`, new
 * START/TOGGLE commands route via plain `startService()` so Android does not arm a pending
 * `startForeground()` obligation on the timed-out instance while it finishes or stops.
 */
internal fun shouldStartSessionForeground(
    action: String,
    tracker: TimedOutServiceTracker = timedOutSessionServices,
): Boolean = (action == DictationSessionService.ACTION_START || action == DictationSessionService.ACTION_TOGGLE) &&
    !tracker.hasTimedOutInstance()

/**
 * Promotes [platform] unless this service instance already timed out under Android 15+
 * (`Service.onTimeout`), in which case a processing take stays in [ForegroundPromotion.BACKGROUND_CONTINUATION]
 * and a fresh start returns [ForegroundPromotion.REFUSED] without calling `startForeground` or reposting.
 */
internal fun promoteSessionForegroundIfNotTimedOut(
    platform: ForegroundPlatform,
    processing: Boolean,
    timedOut: Boolean,
    notification: () -> Notification,
): ForegroundPromotion {
    if (timedOut) {
        return if (processing) ForegroundPromotion.BACKGROUND_CONTINUATION else ForegroundPromotion.REFUSED
    }
    return promoteSessionForeground(platform, processing, notification)
}

/**
 * Handles Android 15+ (`Service.onTimeout(startId, fgsType)`) at the Android service boundary.
 * Marks [instance] timed out and demotes out of foreground synchronously first so the OS will not
 * throw `ForegroundServiceDidNotStopInTimeException` and subsequent service boundaries will not
 * re-promote or repost notifications, then delegates take-level preservation or teardown to the
 * coordinator (or stops the Service directly if demotion failed or no coordinator exists).
 */
internal fun handleSessionForegroundTimeout(
    instance: Any,
    startId: Int,
    fgsType: Int,
    demoteForeground: () -> Unit,
    onCoordinatorTimeout: (() -> Unit)?,
    stopService: () -> Unit,
    tracker: TimedOutServiceTracker = timedOutSessionServices,
) {
    DebugSessionLog.warn("Session foreground service timed out (startId=$startId, fgsType=$fgsType)")
    tracker.markTimedOut(instance)
    val demoted = try {
        demoteForeground()
        true
    } catch (error: Exception) {
        DebugSessionLog.warn("Foreground demotion on timeout failed: ${error.javaClass.simpleName}")
        false
    }
    if (!demoted || onCoordinatorTimeout == null) {
        stopService()
        return
    }
    onCoordinatorTimeout()
}
