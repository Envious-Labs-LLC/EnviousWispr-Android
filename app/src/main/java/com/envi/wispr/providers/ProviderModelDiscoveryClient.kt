package com.envi.wispr.providers

import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.polish.PolishFailure

import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The key check (#61) and the live model list (#84), moved whole out of `ProviderPolishClient` (#189) so
 * Save and the model list no longer share an implementation class with the polish request. It holds no
 * provider branch of its own: every URL, header, envelope, verdict and paging decision comes from the
 * [ProviderAdapter] it takes from [ProviderAdapters.of]. It logs provider, status and verdict only, never a
 * key or a body.
 */
internal class ProviderModelDiscoveryClient(
    private val connectTimeoutMs: Int = ProviderPolishClient.DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = ProviderPolishClient.DEFAULT_READ_TIMEOUT_MS,
    private val overallTimeoutMs: Int = ProviderPolishClient.DEFAULT_OVERALL_TIMEOUT_MS,
    /** Test-only overrides for the probe endpoints, the same shape as the polish client's. */
    private val endpointOverrides: Map<Provider, String> = emptyMap(),
    /** Test-only overrides for the key-check (model-list) endpoints. */
    private val keyCheckOverrides: Map<Provider, String> = emptyMap(),
    /** Where the content-free diagnostics go; a JVM test passes no-ops so android.util.Log is never touched. */
    private val logInfo: (String) -> Unit = { DebugLogger.log(PROVIDER_LOG_TAG, it) },
    private val logWarn: (String) -> Unit = { DebugLogger.warn(PROVIDER_LOG_TAG, it) },
    /** The live model list's bounds (#84); a test shortens them. */
    private val discoveryTimeoutMs: Int = DISCOVERY_TIMEOUT_MS,
    private val probeTimeoutMs: Int = PROBE_TIMEOUT_MS,
    /** The HTTP round trip; the production default, a test may pass a fake. */
    private val transport: ProviderTransport = HttpProviderTransport(logWarn),
    /** Monotonic time; tests advance deadlines without depending on host scheduling. */
    private val nanoTime: () -> Long = System::nanoTime,
) : ProviderKeyChecker, ProviderModelDiscoverer {
    /**
     * Asks the provider's model-list endpoint whether [apiKey] works (#61): a GET with the same auth
     * headers the polish request uses, no body, no user content. Every transport failure is a verdict
     * of "unverified", never "rejected": only a status the provider actually sent can reject a key.
     */
    override fun check(provider: Provider, apiKey: String): ProviderKeyCheck {
        val adapter = ProviderAdapters.of(provider)
        val url = adapter.listUrl(keyCheckOverrides[provider]) ?: return ProviderKeyCheck.NotApplicable
        if (apiKey.isBlank() || !ProviderConfigurationValidator.hasValidApiKeyChars(apiKey)) {
            return ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST)
        }
        val plan = RequestPlan(url, adapter.authHeaders(apiKey), body = null, responseFormat = ProviderReplyFormat.NONE, method = "GET")
        // The constructor's timeouts still apply (a test shortens them); the check never waits past macOS's 15 s.
        val verdict = when (
            val transport = transport.run(
                plan,
                ProviderCancellation(),
                overallTimeoutMs.coerceIn(1, KEY_CHECK_TIMEOUT_MS),
                connectTimeoutMs.coerceIn(1, ProviderPolishClient.MAX_CONNECT_TIMEOUT_MS),
                readTimeoutMs.coerceIn(1, KEY_CHECK_TIMEOUT_MS),
            )
        ) {
            is Transport.Failed -> ProviderKeyCheck.Unverified(
                when (transport.kind) {
                    ProviderFailureKind.NETWORK -> PolishFailure.UNREACHABLE
                    ProviderFailureKind.TIMEOUT -> PolishFailure.TIMED_OUT
                    ProviderFailureKind.NO_API_KEY,
                    ProviderFailureKind.INVALID_CONFIGURATION,
                    ProviderFailureKind.CANCELLED,
                    ProviderFailureKind.HTTP_ERROR,
                    ProviderFailureKind.MALFORMED_RESPONSE,
                    ProviderFailureKind.RESPONSE_TOO_LARGE,
                    ProviderFailureKind.REDIRECT_REJECTED,
                    -> PolishFailure.BAD_REQUEST
                },
                transport.status,
            )
            is Transport.Response -> if (transport.status == 200 && transport.contentType != null && !isJsonContentType(transport.contentType)) {
                ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST, transport.status)
            } else {
                adapter.keyCheckVerdict(transport.status, transport.body)
            }
        }
        // Provider, status and verdict only: never the key, never the body.
        logInfo("Key check: $provider status=${keyCheckStatus(verdict)} verdict=${verdict::class.simpleName}")
        return verdict
    }

    /**
     * The live model list (#84), the macOS `discoverModels` shape: the list GET (Claude paginated), the
     * pure filter, then a five-token probe per model on [PROBE_EXECUTOR], leaving one request worker free
     * for non-probe provider work in this process, all under one whole-operation deadline. A probe that answers
     * about the KEY (401, or a KEY_REJECTED body) refuses the whole discovery; a transport failure never
     * locks a row. Nothing here carries user content: the list has no body and the probe says "Hi".
     */
    override fun discoverModels(provider: Provider, apiKey: String): ProviderDiscovery =
        discoverModels(provider, apiKey, ProviderCancellation())

    override fun discoverModels(
        provider: Provider,
        apiKey: String,
        cancellation: ProviderCancellation,
    ): ProviderDiscovery {
        val adapter = ProviderAdapters.of(provider)
        val listOverride = keyCheckOverrides[provider]
        var url = adapter.firstListPage(listOverride) ?: return ProviderDiscovery.Refused(ProviderKeyCheck.NotApplicable)
        if (apiKey.isBlank() || !ProviderConfigurationValidator.hasValidApiKeyChars(apiKey)) {
            return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST))
        }
        if (cancellation.isCancelled) {
            return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
        }
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(discoveryTimeoutMs.coerceAtLeast(1).toLong())
        fun remaining(): Int = ProviderDeadlines.remainingMillis(deadline, nanoTime())

        // The list, page by page for the one provider that pages.
        val rows = mutableListOf<ListedModel>()
        val seenCursors = HashSet<String>()
        var pages = 0
        while (pages < MAX_LIST_PAGES) {
            if (cancellation.isCancelled) {
                return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
            }
            pages++
            val plan = RequestPlan(url, adapter.authHeaders(apiKey), body = null, responseFormat = ProviderReplyFormat.NONE, method = "GET")
            val left = remaining()
            if (left <= 0) return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.TIMED_OUT))
            when (val transport = transport.run(plan, cancellation, left.coerceAtMost(KEY_CHECK_TIMEOUT_MS), connectTimeoutMs.coerceIn(1, ProviderPolishClient.MAX_CONNECT_TIMEOUT_MS), readTimeoutMs.coerceIn(1, KEY_CHECK_TIMEOUT_MS))) {
                is Transport.Failed -> {
                    if (cancellation.isCancelled) {
                        return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
                    }
                    if (rows.isNotEmpty()) break // a later page failed: the rows so far are the list
                    return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(unverifiedFailure(transport.kind), transport.status))
                }
                is Transport.Response -> {
                    if (transport.status != 200) {
                        if (rows.isNotEmpty()) break
                        return when (val verdict = adapter.keyCheckVerdict(transport.status, transport.body)) {
                            ProviderKeyCheck.Accepted -> ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST, transport.status))
                            ProviderKeyCheck.NotApplicable, is ProviderKeyCheck.Rejected, is ProviderKeyCheck.Denied, is ProviderKeyCheck.Unverified -> ProviderDiscovery.Refused(verdict)
                        }
                    }
                    val page = if (transport.contentType != null && !isJsonContentType(transport.contentType)) {
                        null
                    } else {
                        adapter.parseModelRows(transport.body)
                    }
                    if (page == null) {
                        // A malformed LATER page keeps the rows already fetched; a malformed first page is a refusal.
                        if (rows.isEmpty()) return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST, 200))
                        logWarn("Discovery: $provider page $pages malformed")
                        break
                    }
                    rows += page.rows
                    when (val next = adapter.nextListPage(page, seenCursors, listOverride)) {
                        ListAdvance.Done -> break
                        ListAdvance.Malformed -> { logWarn("Discovery: $provider pagination malformed after $pages page(s)"); break }
                        is ListAdvance.Next -> url = next.url
                    }
                }
            }
        }
        if (cancellation.isCancelled) {
            return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
        }
        val listed = rows.size
        val kept = adapter.filterModelRows(rows)
        if (kept.isEmpty()) {
            logInfo("Discovery: $provider listed=$listed kept=0")
            return ProviderDiscovery.Listed(emptyList(), System.currentTimeMillis())
        }

        // The probes, at most MAX_PROBES of them, three in flight, every one bounded by the remaining time.
        //
        // NEWEST FIRST, so the budget is spent on the rows the list will show at the top and on the models
        // `recommendedPick` may choose from (#104 review round 1). Provider order is not the user's order:
        // his key lists 69 OpenAI models and only 40 can be probed, so under list order the untested tail
        // was arbitrary and could have contained the newest thing he owns. Under this it is the OLDEST 29.
        //
        // Gemini publishes no dates, measured 2026-09-02, so for it this is a stable no-op and its tail is
        // still list order. That is the reason its dates are researched into `ModelNotes` instead.
        val toProbe = kept
            .sortedWith(compareBy({ it.releasedAt == null }, { -(it.releasedAt ?: 0L) }))
            .take(MAX_PROBES)
        val probeCancellation = ProviderCancellation()
        val consecutiveRateLimits = AtomicInteger(0)
        val cancelProbeRegistration = cancellation.onCancel { probeCancellation.cancel() }
        val futures = toProbe.map { row ->
            PROBE_EXECUTOR.submit<ProbeOutcome> {
                probe(adapter, row.id, apiKey, remaining(), probeCancellation, consecutiveRateLimits)
            }
        }
        val cancelFuturesRegistration = cancellation.onCancel {
            futures.asReversed().forEach { it.cancel(true) }
        }
        val access = HashMap<String, ModelAccess>()
        var cutOff = 0
        try {
            futures.forEachIndexed { index, future ->
                if (cancellation.isCancelled) {
                    return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
                }
                // A probe the deadline cuts off is UNVERIFIED, never locked; the list still comes back.
                val left = remaining()
                val outcome = if (left <= 0) null else try {
                    future.get(left.toLong(), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    null
                } catch (_: CancellationException) {
                    null
                } catch (failure: ExecutionException) {
                    logWarn("Discovery: $provider probe failed (${failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName})")
                    ProbeOutcome.Access(ModelAccess.UNVERIFIED)
                }
                if (cancellation.isCancelled) {
                    return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
                }
                when (outcome) {
                    null -> cutOff++
                    is ProbeOutcome.KeyRejected -> {
                        logInfo("Discovery: $provider probe rejected the key status=${outcome.status}")
                        return ProviderDiscovery.Refused(ProviderKeyCheck.Rejected(outcome.status))
                    }
                    is ProbeOutcome.Access -> access[toProbe[index].id] = outcome.access
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
        } finally {
            cancelFuturesRegistration.close()
            cancelProbeRegistration.close()
            probeCancellation.cancel()
            // Cancel the FIFO tail first. Interrupting a running probe frees its worker
            // to send another request if the queued probes are still runnable.
            futures.asReversed().forEach { it.cancel(true) }
        }
        val models = ModelListRules.sort(
            kept.map { row ->
                DiscoveredModel(
                    id = row.id,
                    displayName = adapter.displayName(row.id, row.displayName),
                    access = access[row.id] ?: ModelAccess.UNVERIFIED,
                    recommended = ModelListRules.isRecommended(row.id),
                    // The date the provider sent, carried through rather than re-derived. Dropping it here
                    // left OpenAI and Claude in discovery order under a header reading "Newest first",
                    // and the presentation tests could not see it because they injected dates straight
                    // into DiscoveredModel and never ran this mapping (#101 review round 1).
                    releasedAt = row.releasedAt,
                )
            },
        )
        logInfo(
            "Discovery: $provider listed=$listed kept=${kept.size} probed=${toProbe.size} cutOff=$cutOff " +
                "available=${models.count { it.access == ModelAccess.AVAILABLE }} unverified=${models.count { it.access == ModelAccess.UNVERIFIED }}",
        )
        return ProviderDiscovery.Listed(models, System.currentTimeMillis())
    }

    private fun unverifiedFailure(kind: ProviderFailureKind): PolishFailure = when (kind) {
        ProviderFailureKind.NETWORK -> PolishFailure.UNREACHABLE
        ProviderFailureKind.TIMEOUT -> PolishFailure.TIMED_OUT
        ProviderFailureKind.NO_API_KEY,
        ProviderFailureKind.INVALID_CONFIGURATION,
        ProviderFailureKind.CANCELLED,
        ProviderFailureKind.HTTP_ERROR,
        ProviderFailureKind.MALFORMED_RESPONSE,
        ProviderFailureKind.RESPONSE_TOO_LARGE,
        ProviderFailureKind.REDIRECT_REJECTED,
        -> PolishFailure.BAD_REQUEST
    }

    /**
     * One attempt's verdict, with the status and the reading that produced it, so the caller can tell WHY
     * it is unverified: the provider answered and said nothing useful, or it never answered at all.
     */
    private class ProbeAttempt(
        val outcome: ProbeOutcome,
        val status: Int?,
        val reply: ModelListRules.ProbeReply?,
        val retryableInconclusive: Boolean = false,
    )

    private class ProbeReplyReading(
        val reply: ModelListRules.ProbeReply,
        val retryableInconclusive: Boolean,
    )

    /**
     * One capped ask using production's model settings, then one larger-cap ask if it was inconclusive.
     * A failed second ask never condemns the model; both asks share one deadline and the chosen id.
     */
    private fun probe(
        adapter: ProviderAdapter,
        model: String,
        apiKey: String,
        remainingMs: Int,
        cancellation: ProviderCancellation,
        consecutiveRateLimits: AtomicInteger,
    ): ProbeOutcome {
        if (cancellation.isCancelled || consecutiveRateLimits.get() >= MAX_CONSECUTIVE_429) {
            return ProbeOutcome.Access(ModelAccess.UNVERIFIED)
        }
        // ONE DEADLINE FOR THE WHOLE LOGICAL PROBE, clamped to a single `probeTimeoutMs` and fixed before
        // the first ask. Both asks then share it by construction, which is why there is no test for the
        // arithmetic: the two attempts cannot each take a full timeout because there is only one budget to
        // spend (review round 4).
        //
        // What it prevents: handing the retry a fresh budget let one model run for nearly twice the probe
        // timeout, and with three workers in the pool several slow reasoning models could hold it past the
        // discovery deadline, leaving later models unverified — the very state this retry exists to clear.
        val budget = remainingMs.coerceAtMost(probeTimeoutMs.coerceAtLeast(1))
        if (budget <= 0) return ProbeOutcome.Access(ModelAccess.UNVERIFIED)
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget.toLong())
        val first = probeOnce(adapter, model, apiKey, deadline, ProbeStyle.DEFAULT, cancellation, consecutiveRateLimits)
            ?: return ProbeOutcome.Access(ModelAccess.UNVERIFIED)
        // ONLY a model that ANSWERED 200 with a parsed JSON envelope and said nothing useful is worth
        // asking again: every other status has already decided the model, and non-JSON/HTML captive-portal
        // replies are non-retryable inconclusive readings so we never double traffic against portals.
        if (first.status != 200 || first.reply != ModelListRules.ProbeReply.INCONCLUSIVE || !first.retryableInconclusive) {
            return first.outcome
        }
        val retry = probeOnce(adapter, model, apiKey, deadline, ProbeStyle.MORE_OUTPUT, cancellation, consecutiveRateLimits)
            ?: return first.outcome
        // A key revoked between asks is news; otherwise only a text answer improves the first verdict.
        if (retry.outcome is ProbeOutcome.KeyRejected) return retry.outcome
        return if (retry.reply == ModelListRules.ProbeReply.TEXT) retry.outcome else first.outcome
    }

    /**
     * One request to one model, spending whatever is left of the LOGICAL PROBE's deadline. Null when this
     * provider has no plan for this style, or when the deadline has already gone, so there is nothing to ask.
     *
     * It takes a deadline rather than a duration on purpose: a duration was clamped to `probeTimeoutMs`
     * here, once per call, so two calls could spend two full timeouts.
     */
    private fun probeOnce(
        adapter: ProviderAdapter,
        model: String,
        apiKey: String,
        deadline: Long,
        style: ProbeStyle,
        cancellation: ProviderCancellation,
        consecutiveRateLimits: AtomicInteger,
    ): ProbeAttempt? {
        if (cancellation.isCancelled || consecutiveRateLimits.get() >= MAX_CONSECUTIVE_429) return null
        val plan = adapter.probePlan(model, apiKey, style, endpointOverrides[adapter.provider]) ?: return null
        val budget = ProviderDeadlines.remainingMillis(deadline, nanoTime())
        if (budget <= 0) return null
        return when (val transport = transport.run(plan, cancellation, budget, connectTimeoutMs.coerceIn(1, ProviderPolishClient.MAX_CONNECT_TIMEOUT_MS), readTimeoutMs.coerceIn(1, budget))) {
            // A transport failure has no body at all; the null status makes this UNVERIFIED before the
            // reply is ever read, and the null reading stops it earning a retry it cannot use.
            is Transport.Failed ->
                ProbeAttempt(adapter.probeOutcome(null, null, ModelListRules.ProbeReply.NO_TEXT), null, null)
            is Transport.Response -> {
                if (transport.status == 429) consecutiveRateLimits.incrementAndGet() else consecutiveRateLimits.set(0)
                val reading = probeReply(plan.responseFormat, transport.body, transport.contentType)
                ProbeAttempt(
                    adapter.probeOutcome(transport.status, transport.body, reading.reply),
                    transport.status,
                    reading.reply,
                    reading.retryableInconclusive,
                )
            }
        }
    }

    private fun keyCheckStatus(verdict: ProviderKeyCheck): Int? = when (verdict) {
        ProviderKeyCheck.Accepted -> 200
        ProviderKeyCheck.NotApplicable -> null
        is ProviderKeyCheck.Rejected -> verdict.status
        is ProviderKeyCheck.Denied -> verdict.status
        is ProviderKeyCheck.Unverified -> verdict.status
    }

    private fun isJsonContentType(contentType: String): Boolean =
        contentType == "application/json" || contentType.endsWith("+json")

    /**
     * What this probe body carried, judged the way polish judges a real reply.
     *
     * Non-JSON content types (e.g. a captive portal's `200 text/html` login page) and unparseable bodies
     * are non-retryable [ModelListRules.ProbeReply.INCONCLUSIVE] rather than NO_TEXT so they map to
     * UNVERIFIED and preserve cached AVAILABLE models instead of locking every model out.
     */
    private fun probeReply(format: ProviderReplyFormat, body: String, contentType: String?): ProbeReplyReading {
        if (contentType != null && !isJsonContentType(contentType)) {
            return ProbeReplyReading(ModelListRules.ProbeReply.INCONCLUSIVE, retryableInconclusive = false)
        }
        val parsed = ProviderJson.parseOrNull(body)
            ?: return ProbeReplyReading(ModelListRules.ProbeReply.INCONCLUSIVE, retryableInconclusive = false)
        if (!format.replyText(parsed.root).isNullOrEmpty()) {
            return ProbeReplyReading(ModelListRules.ProbeReply.TEXT, retryableInconclusive = false)
        }
        return if (format.endedOfItsOwnAccord(parsed.root)) {
            ProbeReplyReading(ModelListRules.ProbeReply.NO_TEXT, retryableInconclusive = false)
        } else {
            ProbeReplyReading(ModelListRules.ProbeReply.INCONCLUSIVE, retryableInconclusive = true)
        }
    }

    internal companion object {
        /** Three probes in flight, leaving one request worker free for non-probe provider work in this process (#84). */
        val PROBE_EXECUTOR: ExecutorService = HttpProviderTransport.newIdleExpiringExecutor(3, "provider-probe")

        /** macOS's discovery timeout; one phone reading is never a calibration, so the reference value is kept. */
        const val KEY_CHECK_TIMEOUT_MS = 15_000
        /** The live model list (#84): one whole-operation deadline (the Mac has none; a phone needs one), a per-probe cap, page and probe counts. */
        const val DISCOVERY_TIMEOUT_MS = 60_000
        const val PROBE_TIMEOUT_MS = 10_000
        const val MAX_LIST_PAGES = 10
        const val MAX_PROBES = 40
        const val MAX_CONSECUTIVE_429 = 3
    }
}
