package com.envi.wispr.polish

import android.content.Context
import android.system.Os
import com.envi.wispr.debug.DebugLogger
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmApplyChatTemplateOutput
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** How one generation ended (#385): the engine's own stop word and token counts, never text. */
internal data class GenerationEnd(val stopReason: String, val generatedTokens: Long, val promptTokens: Long, val cap: Int) {
    /** True when the answer used the whole budget, so it may have been cut off rather than finished. */
    val reachedCap: Boolean get() = generatedTokens >= cap

    /**
     * True when the engine stopped for lack of room, so the end of the text is missing (#641). The engine's own word
     * decides: the portable engine can lower the cap to the room left and stop below [cap], and a normal end of
     * sequence is complete even at [cap].
     */
    val cutOff: Boolean get() = stopReason == "length" || (reachedCap && stopReason != "eos")

    /** One line for the local log: counts and the engine's stop word only. */
    fun logLine(): String =
        "S1 generation ended: stop=$stopReason generated=$generatedTokens prompt=$promptTokens cap=$cap reachedCap=$reachedCap"
}

internal class S1RuntimeReleaseException(cause: Throwable) : IllegalStateException("Local runtime release failed", cause)

internal class S1RuntimeInitializationException(cause: Throwable) : IllegalStateException("Local runtime initialization failed", cause)

/** Single owner for S1 inference. PolishService serializes every call onto one worker thread. */
internal class S1GenieXRuntime(private val context: Context) : S1Runtime {
    internal constructor(
        context: Context,
        initializeSdkAction: () -> Unit,
        createSession: (modelPath: String, computeUnit: String) -> LlmSession,
    ) : this(context) {
        this.initializeSdkAction = initializeSdkAction
        this.createSession = createSession
    }

    internal interface LlmSession : AutoCloseable {
        suspend fun reset(): Int
        suspend fun applyChatTemplate(
            messages: Array<ChatMessage>,
            tools: String?,
            enableThinking: Boolean,
            addGenerationPrompt: Boolean,
        ): Result<LlmApplyChatTemplateOutput>
        fun generateStreamFlow(prompt: String, config: GenerationConfig): Flow<LlmStreamResult>
    }

    private class SdkLlmSession(private val delegate: LlmWrapper) : LlmSession {
        override suspend fun reset(): Int = delegate.reset()
        override suspend fun applyChatTemplate(
            messages: Array<ChatMessage>,
            tools: String?,
            enableThinking: Boolean,
            addGenerationPrompt: Boolean,
        ): Result<LlmApplyChatTemplateOutput> =
            delegate.applyChatTemplate(messages, tools, enableThinking, addGenerationPrompt)
        override fun generateStreamFlow(prompt: String, config: GenerationConfig): Flow<LlmStreamResult> =
            delegate.generateStreamFlow(prompt, config)
        override fun close() = delegate.close()
    }

    private var initializeSdkAction: () -> Unit = { initializeGenieXSdk(context) }
    private var createSession: (modelPath: String, computeUnit: String) -> LlmSession = { modelPath, computeUnit ->
        SdkLlmSession(buildSdkLlm(modelPath, computeUnit))
    }
    private var llm: LlmSession? = null

    override var failedComputeUnits: String = ""
        private set
    override var initializationFailed: Boolean = false
        private set
    override var activeComputeUnit: String = "unloaded"
        private set

    /**
     * How the last [generate] ended, as the engine reported it: counts and the engine's own stop word, never
     * text (#385: whether a cut-off answer stopped on the cap or on its own end of sequence). Null until a
     * generation completes; [generate] clears it first, so a timed-out or failed call leaves it null.
     */
    @Volatile
    override var lastGeneration: GenerationEnd? = null
        private set

    override fun load(selection: S1ModelSelection, computeUnits: List<String>): String {
        failedComputeUnits = ""; initializationFailed = false
        close()
        try { initializeSdkAction() } catch (error: Throwable) {
            initializationFailed = true
            throw S1RuntimeInitializationException(error)
        }

        val loaded = try {
            loadFirstS1Backend(
                units = computeUnits,
                onFailed = { unit, failure ->
                    DebugLogger.warn(TAG, "GenieX backend $unit failed: ${DebugLogger.classChain(failure)}")
                },
            ) { computeUnit ->
                createSession(selection.file.path, computeUnit)
            }
        } catch (error: S1BackendLoadException) { failedComputeUnits = error.failedCodes; throw error }
        llm = loaded.runtime; activeComputeUnit = loaded.backend; failedComputeUnits = loaded.failedCodes
        return "GenieX 0.4.0 llama.cpp on ${loaded.backend}"
    }

    /**
     * @return the generated text, `""` when the non-BMP sentinel codec refuses a part cleanly to fail open
     * without killing `:polish` (#532), or null when [timeoutMs] expired first. The timeout is COOPERATIVE: it
     * cancels the collecting coroutine at a suspension point and cannot prove the native generation
     * stopped, so the caller treats null exactly like a hard expiry and never reuses this runtime (#75).
     */
    override fun generate(systemPrompt: String, userPrompt: String, maxTokens: Int, timeoutMs: Long): String? {
        val active = checkNotNull(llm) { "S1 runtime is not loaded" }
        lastGeneration = null
        val masked = when (val result = GenieXNonBmpSentinel.mask(systemPrompt, userPrompt)) {
            is GenieXNonBmpSentinel.MaskResult.Ready -> result
            GenieXNonBmpSentinel.MaskResult.Overflow -> {
                DebugLogger.warn(TAG, "GenieX non-BMP sentinel table overflow; refusing part to deterministic fallback")
                return ""
            }
        }
        val output = StringBuilder()
        val completed = runBlocking {
          withTimeoutOrNull(timeoutMs) {
            check(active.reset() == 0) { "S1 context reset failed" }
            val formatted = active.applyChatTemplate(
                messages = arrayOf(
                    ChatMessage("system", masked.systemPrompt),
                    ChatMessage("user", masked.userPrompt),
                ),
                tools = null,
                enableThinking = false,
                addGenerationPrompt = true,
            ).getOrThrow().formattedText

            val sampler = SamplerConfig().apply {
                temperature = 0.000001f
                topK = 1
                topP = 1.0f
                minP = 0.000001f
                repetitionPenalty = 1.0f
                seed = 1
            }
            val generation = GenerationConfig().apply {
                this.maxTokens = maxTokens
                samplerConfig = sampler
            }
            active.generateStreamFlow(formatted, generation).collect { result ->
                when (result) {
                    is LlmStreamResult.Token -> output.append(result.text)
                    // A diagnostic must never end a take: the engine builds this from native code, so a field
                    // it leaves null throws here, and a dropped line is the whole cost.
                    is LlmStreamResult.Completed -> lastGeneration = runCatching {
                        GenerationEnd(
                            stopReason = result.profile.stopReason,
                            generatedTokens = result.profile.generatedTokens,
                            promptTokens = result.profile.promptTokens,
                            cap = maxTokens,
                        )
                    }.getOrNull()
                    is LlmStreamResult.Error -> throw result.throwable
                }
            }
            true
          }
        }
        if (completed != true) return null
        return when (val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(output.toString(), masked.table)) {
            is GenieXNonBmpSentinel.UnmaskResult.Accepted -> {
                if (unmasked.strippedMalformed) {
                    DebugLogger.warn(TAG, "GenieX stripped malformed PUA sentinel token from output")
                }
                unmasked.text
            }
            is GenieXNonBmpSentinel.UnmaskResult.PreservationFailed -> {
                DebugLogger.warn(TAG, "GenieX non-BMP preservation refused part: kind=${unmasked.droppedKind.wire}")
                ""
            }
        }
    }

    override fun close() {
        try { llm?.close() } catch (error: Throwable) { throw S1RuntimeReleaseException(error) }
        llm = null
        activeComputeUnit = "unloaded"
    }

    private companion object {
        const val TAG = "S1GenieXRuntime"

        private fun buildSdkLlm(modelPath: String, computeUnit: String): LlmWrapper = runBlocking {
            LlmWrapper.builder()
                .llmCreateInput(
                    LlmCreateInput(
                        model_path = modelPath,
                        config = ModelConfig(
                            nCtx = S1Config.CONTEXT_SIZE,
                            nThreads = S1Config.THREAD_COUNT,
                            nThreadsBatch = S1Config.THREAD_COUNT,
                            nBatch = S1Config.BATCH_SIZE,
                            nUBatch = S1Config.UBATCH_SIZE,
                            nSeqMax = 1,
                            nGpuLayers = -1,
                        ),
                        runtime_id = "llama_cpp",
                        compute_unit = computeUnit,
                    ),
                )
                .build()
                .getOrThrow()
        }

        private fun initializeGenieXSdk(context: Context) {
            // GenieX can emit full prompts at debug/verbose levels. Disable its logger before init;
            // EnviousWispr keeps its own content-free timing and backend diagnostics.
            Os.setenv("GENIEX_LOG", "none", true)
            // #473: on a Galaxy S22 (v69 DSP) GenieX 0.4.0 exposes a NULL Hexagon device after its DSP session fails,
            // and llama.cpp aborts this process during the model load. Offered routes are GPU and CPU only
            // (`ProcessingEnvironment.standardPolishBackends`). In this binary NDEV=0 alone does not remove the device
            // on the S22; ARCH=75 with NDEV=0 exposes none (Test Lab SC-51C, 2026-10-23). Set both before the SDK and
            // the native logger below. Verified against GenieX 0.4.0 only: revalidate on a GenieX upgrade.
            Os.setenv("GGML_HEXAGON_ARCH", "75", true)
            Os.setenv("GGML_HEXAGON_NDEV", "0", true)
            val completed = CountDownLatch(1)
            val failure = AtomicReference<String?>(null)
            val sdk = GenieXSdk.getInstance()
            check(S1NativeLog.installContentFreeLogger() == 0) { "Unable to silence GenieX content logs" }
            sdk.init(context.applicationContext, object : GenieXSdk.InitCallback {
                override fun onSuccess() {
                    completed.countDown()
                }

                override fun onFailure(reason: String) {
                    failure.set(reason)
                    completed.countDown()
                }
            })
            check(completed.await(10, TimeUnit.SECONDS)) { "GenieX initialization timed out" }
            failure.get()?.let { error(it) }
        }
    }
}
