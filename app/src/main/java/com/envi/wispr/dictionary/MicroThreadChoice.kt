package com.envi.wispr.dictionary

/**
 * #574 B6-R9: how many MNN threads the EG-1 Micro checker uses on this phone, learned from its own take-start prime
 * times. Measured 2026-12-01 in `:dictionary` (Test Lab, 12 takes each, check median 1 thread vs 4): Galaxy S26 422 vs
 * 608 ms, Galaxy S25 503 vs 150, Pixel 9 636 vs 437, Pixel 8 733 vs 334. The S25 and S26 report the same allowed and
 * fastest cores, so no core-topology rule separates them; the prime time (read off the deadline at every take) ranked
 * the two settings correctly on all four phones.
 *
 * Rule: try each candidate once, then use the one with the lower smoothed score time per scored token once both have
 * one (the part a take waits for), else the lower smoothed prime time. On the Galaxy S26 the two prime times are close
 * (778 vs 986 ms) and a 10-take run once settled on 4 threads and missed 2 checks; the score time separates them.
 * Every [EXPLORE_EVERY]th take re-measures the other, so a phone whose conditions change converges again. Pure: the
 * caller persists [State].
 */
internal object MicroThreadChoice {
    val CANDIDATES = listOf(1, 4)
    const val EXPLORE_EVERY = 16
    // When one setting is clearly faster, re-measuring the other costs a missed check (Pixel 8 1 thread, Galaxy S26 4
    // threads, 2026-12-01: each exploration take missed 800 ms), so it is rare then.
    const val EXPLORE_EVERY_WHEN_CLEAR = 128
    private const val CLEAR_RATIO = 1.3
    private const val SMOOTHING = 0.3

    data class State(val primeMs: Map<Int, Double> = emptyMap(), val takes: Int = 0, val scoreMsPerToken: Map<Int, Double> = emptyMap())

    /** The thread count for the next take; [firstGuess] (the polish rule) is tried first on a new phone. */
    fun choose(state: State, firstGuess: Int): Int {
        val untried = CANDIDATES.filter { it !in state.primeMs }
        if (untried.isNotEmpty()) return if (firstGuess in untried) firstGuess else untried.first()
        val byScore = CANDIDATES.all { it in state.scoreMsPerToken }
        val best = CANDIDATES.minBy { if (byScore) state.scoreMsPerToken.getValue(it) else state.primeMs.getValue(it) }
        val metric = { t: Int -> if (byScore) state.scoreMsPerToken.getValue(t) else state.primeMs.getValue(t) }
        val other = CANDIDATES.first { it != best }
        val every = if (metric(other) / metric(best) >= CLEAR_RATIO) EXPLORE_EVERY_WHEN_CLEAR else EXPLORE_EVERY
        return if (state.takes > 0 && state.takes % every == 0) other else best
    }

    /** Folds one measured prime into the state. */
    fun record(state: State, threads: Int, primeMs: Double): State {
        if (threads !in CANDIDATES || primeMs <= 0) return state
        val previous = state.primeMs[threads]
        val smoothed = if (previous == null) primeMs else previous + SMOOTHING * (primeMs - previous)
        return state.copy(primeMs = state.primeMs + (threads to smoothed), takes = state.takes + 1)
    }

    /** Folds one measured score (ms per scored token) into the state. */
    fun recordScore(state: State, threads: Int, msPerToken: Double): State {
        if (threads !in CANDIDATES || msPerToken <= 0) return state
        val previous = state.scoreMsPerToken[threads]
        val smoothed = if (previous == null) msPerToken else previous + SMOOTHING * (msPerToken - previous)
        return state.copy(scoreMsPerToken = state.scoreMsPerToken + (threads to smoothed))
    }

    fun encode(state: State): String =
        (listOf("takes=${state.takes}") + state.primeMs.map { (t, ms) -> "$t=$ms" } +
            state.scoreMsPerToken.map { (t, ms) -> "s$t=$ms" }).joinToString(";")

    fun decode(text: String?): State = runCatching {
        var takes = 0
        val prime = mutableMapOf<Int, Double>()
        val score = mutableMapOf<Int, Double>()
        text.orEmpty().split(';').filter { '=' in it }.forEach { part ->
            val (key, value) = part.split('=', limit = 2)
            when {
                key == "takes" -> takes = value.toInt()
                key.startsWith("s") -> key.drop(1).toIntOrNull()?.takeIf { it in CANDIDATES }?.let { score[it] = value.toDouble() }
                else -> key.toIntOrNull()?.takeIf { it in CANDIDATES }?.let { prime[it] = value.toDouble() }
            }
        }
        State(prime, takes, score)
    }.getOrDefault(State())
}
