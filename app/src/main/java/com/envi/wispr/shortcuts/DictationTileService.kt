package com.envi.wispr.shortcuts

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.ui.DictationSessionService
import com.envi.wispr.ui.InternalVoiceLauncherActivity
import com.envi.wispr.ui.TriggerSource

private const val TILE_TAG = "DictationTile"
private const val TILE_LAUNCH_REQUEST_CODE = 20

internal const val LABEL_IDLE = "EnviousWispr"
internal const val LABEL_LISTENING = "Listening"
internal const val LABEL_PROCESSING = "Processing"
internal const val SUBTITLE_IDLE = "Tap to dictate"
internal const val SUBTITLE_LISTENING = "Tap to stop"
internal const val SUBTITLE_PROCESSING = "Working locally"

/** The affordance SystemUI currently shows on the Quick Settings tile at click time. */
internal enum class TileAffordance {
    START,
    STOP,
    PROCESSING,
    UNAVAILABLE,
}

/** Reads what the user visibly tapped off [qsTile]'s published state and subtitle. */
internal fun readTileAffordance(tileState: Int?, subtitle: CharSequence?): TileAffordance = when (tileState) {
    Tile.STATE_INACTIVE -> TileAffordance.START
    Tile.STATE_ACTIVE -> if (subtitle?.toString() == SUBTITLE_PROCESSING) {
        TileAffordance.PROCESSING
    } else {
        TileAffordance.STOP
    }
    else -> TileAffordance.UNAVAILABLE
}

/**
 * Single exhaustive click policy for [DictationTileService].
 *
 * - Live [DictationSurfaceState.Phase.PROCESSING]: refreshes tile and returns (no-op).
 * - Live [DictationSurfaceState.Phase.LISTENING]: sends [DictationSessionService.ACTION_STOP] inside
 *   `runCatching` (including while locked, so an active mic can always be stopped immediately).
 * - Live [DictationSurfaceState.Phase.IDLE]:
 *   - If the tile still visibly showed [TileAffordance.STOP] ("Tap to stop") right as the take ended,
 *     sends idempotent [DictationSessionService.ACTION_STOP] inside `runCatching` and refreshes the tile
 *     to `IDLE` without ever starting a new recording.
 *   - If the tile showed [TileAffordance.PROCESSING] or [TileAffordance.UNAVAILABLE], refreshes the tile
 *     to `IDLE` without starting.
 *   - Only [TileAffordance.START] starts dictation, gated behind [isLocked] / [unlockAndRun] with
 *     post-unlock re-validation (`!isLocked && phase == IDLE`).
 */
internal fun handleDictationTileClick(
    affordance: TileAffordance,
    readPhase: () -> DictationSurfaceState.Phase,
    isLocked: () -> Boolean,
    syncTile: (DictationSurfaceState.Phase) -> Unit,
    stopActive: () -> Unit,
    unlockAndRun: (Runnable) -> Unit,
    launchStart: () -> Unit,
    onError: (String, Throwable) -> Unit,
) {
    when (val phase = readPhase()) {
        DictationSurfaceState.Phase.PROCESSING -> {
            syncTile(phase)
        }
        DictationSurfaceState.Phase.LISTENING -> {
            runCatching { stopActive() }
                .onFailure { onError("Unable to stop dictation from Quick Settings tile", it) }
        }
        DictationSurfaceState.Phase.IDLE -> when (affordance) {
            TileAffordance.STOP -> {
                runCatching { stopActive() }
                    .onFailure { onError("Unable to stop dictation from Quick Settings tile", it) }
                syncTile(DictationSurfaceState.Phase.IDLE)
            }
            TileAffordance.PROCESSING,
            TileAffordance.UNAVAILABLE,
            -> {
                syncTile(DictationSurfaceState.Phase.IDLE)
            }
            TileAffordance.START -> {
                if (isLocked()) {
                    runCatching {
                        unlockAndRun(
                            Runnable {
                                if (!isLocked() && readPhase() == DictationSurfaceState.Phase.IDLE) {
                                    runCatching { launchStart() }
                                        .onFailure {
                                            onError("Unable to start dictation after unlock from Quick Settings tile", it)
                                        }
                                }
                            },
                        )
                    }.onFailure { onError("Unable to unlock before starting dictation from Quick Settings tile", it) }
                } else {
                    runCatching { launchStart() }
                        .onFailure { onError("Unable to start dictation from Quick Settings tile", it) }
                }
            }
        }
    }
}

class DictationTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        renderTile(DictationSurfaceState.read(this))
    }

    override fun onClick() {
        super.onClick()
        val tile = qsTile
        handleDictationTileClick(
            affordance = readTileAffordance(tile?.state, tile?.subtitle),
            readPhase = { DictationSurfaceState.read(this) },
            isLocked = { isLocked },
            syncTile = ::renderTile,
            stopActive = { DictationSessionService.sendCommand(this, DictationSessionService.ACTION_STOP) },
            unlockAndRun = { runnable -> unlockAndRun(runnable) },
            launchStart = ::launchInternalDictation,
            onError = { message, error -> DebugLogger.error(TILE_TAG, message, error) },
        )
    }

    private fun renderTile(phase: DictationSurfaceState.Phase) {
        qsTile?.apply {
            state = when (phase) {
                DictationSurfaceState.Phase.IDLE -> Tile.STATE_INACTIVE
                DictationSurfaceState.Phase.LISTENING,
                DictationSurfaceState.Phase.PROCESSING,
                -> Tile.STATE_ACTIVE
            }
            label = when (phase) {
                DictationSurfaceState.Phase.IDLE -> LABEL_IDLE
                DictationSurfaceState.Phase.LISTENING -> LABEL_LISTENING
                DictationSurfaceState.Phase.PROCESSING -> LABEL_PROCESSING
            }
            subtitle = when (phase) {
                DictationSurfaceState.Phase.IDLE -> SUBTITLE_IDLE
                DictationSurfaceState.Phase.LISTENING -> SUBTITLE_LISTENING
                DictationSurfaceState.Phase.PROCESSING -> SUBTITLE_PROCESSING
            }
            updateTile()
        }
    }

    private fun launchInternalDictation() {
        val launcher = Intent(this, InternalVoiceLauncherActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(InternalVoiceLauncherActivity.EXTRA_START, true)
            putExtra(InternalVoiceLauncherActivity.EXTRA_TRIGGER_SOURCE, TriggerSource.TILE.wire)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    TILE_LAUNCH_REQUEST_CODE,
                    launcher,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launcher)
        }
    }
}
