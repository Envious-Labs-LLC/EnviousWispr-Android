package com.envi.wispr.feedback

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import com.envi.wispr.BuildConfig
import com.envi.wispr.telemetry.Telemetry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

internal enum class FeedbackPhase { EDITING, SAVING, SAVED }
internal data class FeedbackFormState(
    val draft: FeedbackDraft = FeedbackDraft(), val loaded: Boolean = false,
    val phase: FeedbackPhase = FeedbackPhase.EDITING, val includeDiagnostics: Boolean = false,
    val diagnostics: String? = null, val snapshotLoading: Boolean = false,
    val problem: String? = null, val presentation: Long = 0, val offline: Boolean = false,
)

/** One process-owned feedback draft/submission, matching Mac FeedbackSubmission.shared. Contains no window references. */
internal class FeedbackController internal constructor(
    private val store: FeedbackStore,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val loadSnapshot: () -> String? = { null },
    private val defaultConsent: () -> Boolean = { Telemetry.status().postHog },
    private val telemetryStatus: () -> Telemetry.Status = { Telemetry.status() },
    private val feedbackDestination: () -> FeedbackDestination? = { FeedbackDestination.parse(BuildConfig.TELEMETRY_SENTRY_DSN) },
    private val scheduleDelivery: (String) -> Unit = {},
    private val isOnline: () -> Boolean = { true },
    private val feedbackContext: () -> FeedbackContext = { FeedbackDiagnostics.context() },
    private val graphemeCount: (String) -> Int = ::feedbackGraphemes,
) {
    private constructor(context: Context) : this(
        store = FeedbackDelivery.store(context.applicationContext),
        loadSnapshot = { FeedbackDiagnostics.snapshot(context.applicationContext, FeedbackDiagnostics.context()) },
        scheduleDelivery = { id -> FeedbackDelivery.schedule(context.applicationContext, id) },
        isOnline = {
            try {
                context.applicationContext
                    .getSystemService(android.net.ConnectivityManager::class.java)
                    .activeNetwork != null
            } catch (_: Exception) {
                true
            }
        },
    )

    companion object {
        internal const val UNAVAILABLE_PROBLEM = "Feedback isn't available right now. Your message will stay here."
        internal const val UNDELIVERED_PROBLEM = "A saved report couldn't be delivered. It is still on this phone."

        @Volatile private var instance: FeedbackController? = null
        fun of(context: Context): FeedbackController = instance ?: synchronized(this) {
            instance ?: FeedbackController(context.applicationContext).also { instance = it }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val writes = Mutex()
    private val mutable = mutableStateOf(FeedbackFormState())
    val state: FeedbackFormState get() = mutable.value
    private var generation = 0L

    private fun initialDraft(doc: FeedbackDocument): FeedbackDraft =
        doc.draft.copy(revision = maxOf(doc.draft.revision, doc.admittedRevision) + 1)

    private fun hasUndeliveredWarning(doc: FeedbackDocument): Boolean =
        doc.records.any { it.state != FeedbackRecordState.PENDING } ||
            (doc.records.isNotEmpty() && feedbackDestination() == null)

    fun open(restoredConsent: Boolean? = null): Long {
        generation++
        val token = generation
        mutable.value = mutable.value.copy(
            presentation = token,
            phase = if (mutable.value.phase == FeedbackPhase.SAVING) FeedbackPhase.SAVING else FeedbackPhase.EDITING,
            problem = null,
            includeDiagnostics = restoredConsent ?: defaultConsent(),
            diagnostics = null,
            snapshotLoading = true,
        )
        scope.launch {
            val doc = withContext(ioDispatcher) { runCatching { store.read() }.getOrNull() }
            if (generation == token && !mutable.value.loaded && doc != null) {
                mutable.value = mutable.value.copy(draft = initialDraft(doc), loaded = true, problem = null)
            }
            val snapshot = withContext(ioDispatcher) { runCatching { loadSnapshot() }.getOrNull() }
            if (generation == token) {
                val current = mutable.value
                val problem = when {
                    !current.loaded -> UNAVAILABLE_PROBLEM
                    doc != null && hasUndeliveredWarning(doc) -> UNDELIVERED_PROBLEM
                    else -> current.problem
                }
                mutable.value = current.copy(
                    diagnostics = snapshot,
                    snapshotLoading = false,
                    includeDiagnostics = current.includeDiagnostics && snapshot != null,
                    problem = problem,
                )
            }
        }
        return token
    }

    fun close(token: Long) { if (generation == token) generation++ }
    fun includeDiagnostics(token: Long, include: Boolean) { if (generation == token) mutable.value = mutable.value.copy(includeDiagnostics = include) }
    fun edit(token: Long, message: String, email: String) {
        if (generation != token || !mutable.value.loaded || mutable.value.phase == FeedbackPhase.SAVED) return
        val draft = FeedbackDraft(mutable.value.draft.revision + 1, message, email)
        mutable.value = mutable.value.copy(draft = draft, problem = null)
        scope.launch {
            writes.withLock {
                val saved = withContext(ioDispatcher) { runCatching { store.saveDraft(draft) }.isSuccess }
                if (!saved) mutable.value = mutable.value.copy(problem = "Your draft couldn't be saved. Your message is still here.")
            }
        }
    }

    fun send(token: Long) {
        if (generation != token || mutable.value.phase != FeedbackPhase.EDITING) return
        val form = mutable.value
        if (!form.loaded || form.phase == FeedbackPhase.SAVING || FeedbackValidation.issue(form.draft, graphemeCount) != null ||
            (form.includeDiagnostics && form.snapshotLoading)) return
        if (feedbackDestination() == null) {
            mutable.value = form.copy(problem = UNAVAILABLE_PROBLEM)
            return
        }
        val telemetry = telemetryStatus()
        val id = if (telemetry.postHog || form.includeDiagnostics) FeedbackValidation.canonicalId(telemetry.installId) else null
        val report = FeedbackRecord(
            UUID.randomUUID().toString().replace("-", ""),
            System.currentTimeMillis(),
            form.draft.message.trim(),
            form.draft.email.trim().ifEmpty { null },
            if (form.includeDiagnostics) form.diagnostics else null,
            id,
            feedbackContext(),
        )
        mutable.value = form.copy(phase = FeedbackPhase.SAVING, problem = null)
        scope.launch {
            val result = writes.withLock { withContext(ioDispatcher) { runCatching { store.admit(form.draft, report) }.getOrNull() } }
            if (result == FeedbackStore.Admission.SAVED || result == FeedbackStore.Admission.ALREADY_SAVED) {
                // Queueing is a limb of a DURABLY saved report. Startup recovery repairs a scheduling failure.
                withContext(ioDispatcher) {
                    runCatching {
                        scheduleDelivery(if (result == FeedbackStore.Admission.ALREADY_SAVED) store.read().admittedId!! else report.id)
                    }
                }
                val latest = mutable.value
                val draft = if (latest.draft.revision == form.draft.revision) FeedbackDraft(form.draft.revision + 1) else latest.draft
                val online = isOnline()
                mutable.value = latest.copy(
                    draft = draft,
                    phase = if (generation == form.presentation) FeedbackPhase.SAVED else FeedbackPhase.EDITING,
                    offline = !online,
                )
            } else {
                val problem = when (result) {
                    FeedbackStore.Admission.FULL -> "Too many reports are waiting to send. Your message will stay here."
                    FeedbackStore.Admission.STALE -> "Your message changed. Please review it before sending."
                    null -> "Your report couldn't be saved. Your message will stay here."
                    FeedbackStore.Admission.SAVED, FeedbackStore.Admission.ALREADY_SAVED -> error("Handled admission")
                }
                mutable.value = mutable.value.copy(phase = FeedbackPhase.EDITING, problem = problem)
            }
        }
    }
}
