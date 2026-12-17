package com.envi.wispr.asr

import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/** The model half of the Cohere Transcribe decode (#644), behind a seam so [CohereRecipe] is pure Kotlin. */
internal interface CohereRunner {
    val cancellation: AsrCancellation
    fun encode(features: CohereFeatures.Mel): CohereEncoded
}

/** One encoded part. [next] feeds [tokens] starting at [position] and answers the most likely next token. */
internal interface CohereEncoded : AutoCloseable {
    fun next(tokens: LongArray, position: Int): Int
}

/**
 * Cohere Transcribe 2 Nano's published recipe (#644): parts of at most 35 s cut at a quiet point, log-mel features, and a
 * greedy decode with the language left to the model. [REPEAT_CYCLES] is ours: on noise the model can repeat a phrase until the
 * output limit, and the guard changed no real-speech benchmark output.
 */
internal class CohereRecipe(private val runner: CohereRunner, private val features: CohereFeatures, private val text: CohereText) {
    class Result(
        override val text: String,
        override val windows: Int,
        override val repeatStops: Int,
        override val limitHits: Int,
        /** Token ids per part, for the parity test. */
        val tokens: List<List<Int>>,
    ) : SpeechDecoding {
        override val repairs: Int get() = 0
    }

    private var repeatStops = 0
    private var limitHits = 0

    fun transcribe(source: FloatSampleSource): Result {
        repeatStops = 0
        limitHits = 0
        val parts = ArrayList<List<Int>>()
        var start = 0
        while (start < source.size) {
            runner.cancellation.check()
            val audio = source.copyRange(start, minOf(start + MAX_PART, source.size))
            val length = if (start + audio.size < source.size) quietCut(audio) else audio.size
            if (length >= MIN_PART) parts += decode(if (length == audio.size) audio else audio.copyOf(length))
            start += length
        }
        return Result(CohereText.join(parts.map(text::decode)), parts.size, repeatStops, limitHits, parts)
    }

    private fun decode(audio: FloatArray): List<Int> {
        val mel = features.of(audio) { runner.cancellation.check() }
        return runner.encode(mel).useAsrNative { encoded ->
            val out = ArrayList<Int>()
            var feed = AUTOMATIC_PROMPT
            var position = 0
            while (true) {
                if (out.size >= MAX_TOKENS) { limitHits++; break }
                runner.cancellation.check()
                val token = encoded.next(feed, position)
                if (token == END) break
                out += token
                val keep = repeatTrim(out)
                if (keep != null) {
                    out.subList(keep, out.size).clear()
                    repeatStops++
                    break
                }
                position += feed.size
                feed = longArrayOf(token.toLong())
            }
            out
        }
    }

    companion object {
        /** Versioned identity of this application's decoding recipe. */
        const val RECIPE_ID = "cohere-nano-android-v1"
        const val MAX_PART = 560_000
        private const val MIN_PART = 480
        private const val CUT_SEARCH = 80_000
        private const val CUT_WINDOW = 1_600
        const val MAX_TOKENS = 506
        private const val END = 3
        /** Verbatim text, language detected by the model. From the export's `config.json`. */
        private val AUTOMATIC_PROMPT = longArrayOf(13764, 7, 4, 5, 221, 21)
        private const val REPEAT_PERIOD = 8
        private const val REPEAT_CYCLES = 12
        private const val REPEAT_TOKENS = 24
        private const val REPEAT_KEPT = 3

        /** The start of the quietest 0.1 s in the part's last 5 s. Only for a full part, which is longer than the search. */
        internal fun quietCut(audio: FloatArray): Int {
            var best = audio.size
            var lowest = Double.MAX_VALUE
            var at = maxOf(CUT_WINDOW, audio.size - CUT_SEARCH)
            while (at < audio.size - CUT_WINDOW) {
                var energy = 0.0
                for (i in at until at + CUT_WINDOW) energy += audio[i].toDouble() * audio[i]
                if (energy < lowest) { lowest = energy; best = at }
                at += CUT_WINDOW
            }
            return best
        }

        /** How many tokens to keep when the tail is one short pattern over and over; null while it is not. */
        internal fun repeatTrim(tokens: List<Int>): Int? {
            for (period in 1..REPEAT_PERIOD) {
                val run = maxOf(REPEAT_CYCLES * period, REPEAT_TOKENS)
                if (tokens.size < run) continue
                if ((tokens.size - run + period until tokens.size).all { tokens[it] == tokens[it - period] }) {
                    return tokens.size - run + REPEAT_KEPT * period
                }
            }
            return null
        }
    }
}

/** Log-mel features as the published recipe makes them. [tables] is the export's window (400) then 128 mel filters of 257 bins. */
internal class CohereFeatures(private val tables: FloatArray) {
    /** [values] is `[frames, 128]`; frames from [valid] on are zero. */
    class Mel(val values: FloatArray, val frames: Int, val valid: Int)

    init { require(tables.size == WINDOW + MELS * BINS) { "Unexpected audio table size ${tables.size}" } }

    private val window = FloatArray(FFT).also { tables.copyInto(it, (FFT - WINDOW) / 2, 0, WINDOW) }
    private val cosines = DoubleArray(FFT / 2) { cos(2 * Math.PI * it / FFT) }
    private val sines = DoubleArray(FFT / 2) { -sin(2 * Math.PI * it / FFT) }
    private val bands = Array(MELS) { m ->
        val used = (0 until BINS).filter { tables[WINDOW + m * BINS + it] != 0f }
        if (used.isEmpty()) IntRange.EMPTY else used.first()..used.last()
    }

    fun of(audio: FloatArray, checkpoint: () -> Unit = {}): Mel {
        val valid = audio.size / HOP
        val frames = valid + 1
        val wave = FloatArray(audio.size + FFT)
        wave[FFT / 2] = audio[0]
        for (i in 1 until audio.size) wave[FFT / 2 + i] = audio[i] - PREEMPHASIS * audio[i - 1]
        val mel = FloatArray(frames * MELS)
        val re = DoubleArray(FFT)
        val im = DoubleArray(FFT)
        val power = DoubleArray(BINS)
        for (frame in 0 until frames) {
            if (frame % 64 == 0) checkpoint()
            for (i in 0 until FFT) {
                val from = Integer.reverse(i) ushr (32 - FFT_BITS)
                re[i] = (wave[frame * HOP + from] * window[from]).toDouble()
                im[i] = 0.0
            }
            transform(re, im)
            for (k in 0 until BINS) power[k] = re[k] * re[k] + im[k] * im[k]
            for (m in 0 until MELS) {
                var sum = 0.0
                for (k in bands[m]) sum += tables[WINDOW + m * BINS + k] * power[k]
                mel[frame * MELS + m] = ln(sum + LOG_FLOOR).toFloat()
            }
        }
        normalise(mel, frames, valid)
        return Mel(mel, frames, valid)
    }

    /** In-place radix-2 transform of bit-reversed input. */
    private fun transform(re: DoubleArray, im: DoubleArray) {
        var size = 2
        while (size <= FFT) {
            val half = size / 2
            val stride = FFT / size
            for (start in 0 until FFT step size) for (k in 0 until half) {
                val c = cosines[k * stride]
                val s = sines[k * stride]
                val low = start + k
                val high = low + half
                val x = re[high] * c - im[high] * s
                val y = re[high] * s + im[high] * c
                re[high] = re[low] - x
                im[high] = im[low] - y
                re[low] += x
                im[low] += y
            }
            size *= 2
        }
    }

    private fun normalise(mel: FloatArray, frames: Int, valid: Int) {
        for (m in 0 until MELS) {
            var mean = 0.0
            for (f in 0 until valid) mean += mel[f * MELS + m]
            mean /= valid
            var variance = 0.0
            for (f in 0 until valid) { val d = mel[f * MELS + m] - mean; variance += d * d }
            val scale = 1.0 / (sqrt(variance / (valid - 1)) + 1e-5)
            for (f in 0 until frames) mel[f * MELS + m] = if (f < valid) ((mel[f * MELS + m] - mean) * scale).toFloat() else 0f
        }
    }

    companion object {
        const val MELS = 128
        private const val FFT = 512
        private const val FFT_BITS = 9
        private const val WINDOW = 400
        private const val HOP = 160
        private const val BINS = FFT / 2 + 1
        private const val PREEMPHASIS = 0.97f
        private const val LOG_FLOOR = 5.9604644775390625e-8
    }
}
