package com.envi.wispr.mnn

/**
 * Small synchronous JNI surface over the pinned Alibaba MNN runtime, for EG-1 Micro (#531).
 * Calls are serialized by PolishService, which runs in its own process; [abort] and [resetAbort] are the
 * exceptions, safe from any thread while a generation runs. Failures return "ERROR: ..." like `S1Native`.
 */
object MnnNative {
    init {
        System.loadLibrary("enviouswispr-mnn")
    }

    /**
     * Loads the model whose folder holds [configPath] (must be that folder's `config.json`) on [backend] ("cpu" or
     * "opencl"), keeping the weight cache in [cacheDir], which must exist outside the model folder. A non-empty
     * [prefixDir] (an existing folder) turns on prefix reuse: every request then runs as its own prefix session and
     * reuses the saved system-prompt state (#531 plan §3.6). Returns "" or an error.
     */
    external fun loadModel(configPath: String, backend: String, threads: Int, cacheDir: String, prefixDir: String): String

    /** Builds or confirms the saved prefix state for [systemPrompt]; false when prefix reuse is off or it failed. */
    external fun warmPrefix(systemPrompt: String): Boolean

    /** Generates up to [maxTokens], refusing a prompt whose tokens plus [maxTokens] exceed [contextLimit]. */
    external fun generate(systemPrompt: String, userPrompt: String, maxTokens: Int, contextLimit: Int): String

    /**
     * How the last [generate] ended: [end code (0 stop token, 1 token cap, 2 aborted, 3 engine error, 4 refused),
     * generated tokens, prompt tokens, prefill ms, decode ms].
     */
    external fun lastEnd(): IntArray

    /** Clears the abort flag; call before arming a deadline. */
    external fun resetAbort()

    /** Asks the running (or next) generation to stop before its next token. */
    external fun abort()
    external fun unload()

    /**
     * #574 later-use checker: creates the checker child from [loraPath], a `--lora_split` add-on exported against the loaded
     * base. Native code frees the child before every base reset. Returns "" or an error.
     */
    external fun checkerLoad(loraPath: String): String

    external fun checkerLoaded(): Boolean
    external fun checkerUnload()

    /** Tokens after the instructions (the first [headChars] chars of [prompt]) as [checkerScorePrimed] splits it; -1 if none. */
    external fun checkerRestTokens(prompt: String, headChars: Int): Int

    /** Reads the instruction tokens of [prompt] into the child, dropping any earlier primed state; honours [abort]. */
    external fun checkerPrime(prompt: String, headChars: Int): Boolean

    /**
     * Scores [prompt] on the primed child (one tokenization; the primed tokens must be its prefix; rest ≤ [maxRest]).
     * Returns [status, pB/(pA+pB), rest tokens]; status 0 scored, 1 aborted, 2 engine failure, 3 not primed for this
     * prompt, 4 rest too long. Always spends the primed state.
     */
    external fun checkerScorePrimed(prompt: String, maxRest: Int): DoubleArray

    /** Lab bench only (#574 B6 speed sweep): extra set_config keys, a JSON object body without braces, for the next load. */
    external fun benchExtraConfig(extra: String)

    /** Lab bench only (#574 B6): instruction KV kept between rows; see mnn_jni.cpp checkerScoreResident. */
    external fun checkerScoreResident(prompt: String, prefixChars: Int): DoubleArray

    /** Lab bench only: [status (0 scored, 2 failed), pB/(pA+pB), pA, pB, prompt tokens, ms]; useBase scores the base alone. */
    external fun checkerScore(prompt: String, useBase: Boolean): DoubleArray

    /** Debug libraries only: the bridge's text conversion Java -> UTF-8 -> Java. */
    external fun testTextRoundTrip(value: String): String

    /** Debug libraries only: the UTF-8 bytes the bridge hands MNN, as lowercase hex. */
    external fun testUtf8Hex(value: String): String

    /** Debug libraries only: raises the abort flag once the next generation has produced [tokens] tokens. */
    external fun testAbortAfterTokens(tokens: Int)

    /** Debug libraries only: raises the abort flag right after the next prefix call (between the two prefills). */
    external fun testAbortAfterPrefixCall()

    /**
     * Debug libraries only: MNN's own one-call generation, the oracle for the step loop, on a model loaded without
     * prefix reuse. Throws in release.
     */
    external fun referenceResponse(systemPrompt: String, userPrompt: String, maxTokens: Int): String
}
