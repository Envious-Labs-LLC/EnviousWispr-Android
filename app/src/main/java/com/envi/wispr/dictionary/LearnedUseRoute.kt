package com.envi.wispr.dictionary

import com.envi.wispr.polish.LocalPolishModel
import java.util.UUID

/**
 * #574 B6-R9: which later-use checker a take uses, chosen once at take start from the saved local polish model, and the
 * key that ties the take's warm-up to its one check. A saved-model change applies from the next take.
 */
internal data class LearnedUseRoute(val route: String, val key: String, val token: Long = 0L) {
    /** Set when the take's warm-up confirmed a ready checker for this key; the check is dispatched only then. */
    val ready = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Least budget left at dispatch: measured p95 score plus IPC, publication and editor handoff (B6-R9 r3 #5, r4 #5). */
    val dispatchFloorMs: Long get() = if (route == ROUTE_MICRO) 650L else 600L

    companion object {
        fun routeFor(saved: LocalPolishModel): String = if (saved == LocalPolishModel.EG1_MICRO) ROUTE_MICRO else ROUTE_S1

        fun forTake(saved: LocalPolishModel, token: Long = 0L): LearnedUseRoute =
            LearnedUseRoute(route = routeFor(saved), key = UUID.randomUUID().toString(), token = token)
    }
}
