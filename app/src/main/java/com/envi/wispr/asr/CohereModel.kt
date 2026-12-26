package com.envi.wispr.asr

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Cohere Transcribe 2 Nano on ONNX Runtime (#644): a 4-bit encoder, the decoder's cross-attention cache setup, and an int8
 * decoder that keeps its own cache. Cancellation, observation and cleanup follow [TdtModel]: options and tensors close on the
 * native worker, and a failed close stays typed so the owner can poison the process.
 */
internal class CohereModel private constructor(
    private val environment: OrtEnvironment,
    private val encoder: OrtSession,
    private val cacheSetup: OrtSession,
    private val decoder: OrtSession,
) : CohereRunner, AutoCloseable {
    private class Invocation(val cancellation: AsrCancellation, val options: OrtSession.RunOptions, val observer: AsrObserver, val number: Long) {
        var serial = 0L
    }
    /** Native worker only; cancellation receives only the protected option control. */
    private var invocation: Invocation? = null
    private var nextInvocation = 0L
    private val modelIdentity = identities.incrementAndGet()
    override val cancellation: AsrCancellation get() = checkNotNull(invocation).cancellation

    fun <T> withInvocation(cancellation: AsrCancellation, observer: AsrObserver, work: () -> T): T {
        check(invocation == null) { "Speech model already has an invocation" }
        cancellation.check()
        var options: OrtSession.RunOptions? = null
        var lease: AutoCloseable? = null
        val retirement = AutoCloseable {
            invocation = null
            lease?.close() // Detach waits for any live control call before the worker closes its handle.
            closeAsrNative(listOfNotNull(options))
        }
        return retirement.useAsrNative {
            val run = OrtSession.RunOptions().also { options = it }
            lease = cancellation.attach { run.setTerminate(true) }
            invocation = Invocation(cancellation, run, observer, ++nextInvocation)
            try { cancellation.check(); work() }
            catch (failure: OrtException) {
                if (cancellation.isCancelled) throw AsrCancelled()
                throw failure
            }
        }
    }

    private fun run(stage: AsrObserver.Stage, session: OrtSession, inputs: Map<String, OnnxTensor>): OrtSession.Result {
        val active = checkNotNull(invocation)
        active.cancellation.check()
        val call = AsrObserver.Call(modelIdentity, active.number, ++active.serial, stage,
            System.identityHashCode(session), active.number, Thread.currentThread().id)
        active.observer.entered(call)
        val result = try { session.run(inputs, active.options) } catch (failure: OrtException) {
            active.observer.failed(call, failure) // SAME run's raw status, before cancellation mapping.
            throw failure
        }
        try { active.observer.returned(call) }
        catch (failure: Throwable) { result.useAsrNative { throw failure } }
        return result
    }

    override fun encode(features: CohereFeatures.Mel): CohereEncoded {
        val frames = features.frames.toLong()
        var cross: OrtSession.Result? = null
        try {
            OnnxTensor.createTensor(environment, direct(features.values), longArrayOf(1, frames, CohereFeatures.MELS.toLong())).useAsrNative { mel ->
                val mask = ByteBuffer.allocateDirect(features.frames)
                for (i in 0 until features.valid) mask.put(i, 1)
                OnnxTensor.createTensor(environment, mask, longArrayOf(1, frames), OnnxJavaType.BOOL).useAsrNative { valid ->
                    run(AsrObserver.Stage.ENCODER, encoder, mapOf("input_features" to mel, "input.attention_mask" to valid)).useAsrNative { encoded ->
                        cross = run(AsrObserver.Stage.PREPROCESSOR, cacheSetup, mapOf(
                            "encoder_outputs.last_hidden_state" to encoded.get("last_hidden_state").get() as OnnxTensor,
                            "encoder_outputs.attention_mask" to encoded.get("output.attention_mask").get() as OnnxTensor,
                        ))
                    }
                }
            }
        } catch (failure: Throwable) {
            cross?.let { created ->
                try { closeAsrNative(listOf(created)) } catch (cleanup: AsrCleanupFailure) {
                    if (cleanup !== failure) cleanup.addSuppressed(failure)
                    throw cleanup
                }
            }
            throw failure
        }
        return Part(checkNotNull(cross), (features.valid - 1) / ENCODER_STRIDE + 1)
    }

    /**
     * One part's decoder state: the cross-attention cache, and the last step's result, which owns the self-attention cache.
     * [inputs] is the decoder's input map, updated in place each step. One-token steps rewrite the native-order direct
     * buffers behind [stepIds] and [stepPositions], which ONNX Runtime reads without a copy, so they allocate no tensor or map.
     */
    private inner class Part(private val cross: OrtSession.Result, validFrames: Int) : CohereEncoded {
        private val inputs = HashMap<String, OnnxTensor>()
        private val owned = ArrayList<AutoCloseable>()
        private var previous: OrtSession.Result? = null
        private val stepId = directLongs()
        private val stepPosition = directLongs()
        private lateinit var stepIds: OnnxTensor
        private lateinit var stepPositions: OnnxTensor
        /** `present.*` output name to the `past_key_values.*` input it feeds, built once per name. */
        private val pastNames = HashMap<String, String>()

        init {
            owned += cross
            try {
                for (entry in cross) if (entry.key.startsWith("cross_attn.")) inputs[entry.key] = entry.value as OnnxTensor
                val total = inputs.getValue("cross_attn.0.encoder.key").info.shape[2].toInt()
                val bias = FloatArray(total) { if (it < validFrames) 0f else MASKED }
                inputs["cross_bias"] = OnnxTensor.createTensor(environment, direct(bias), longArrayOf(1, 1, 1, total.toLong())).also { owned += it }
                for (layer in 0 until LAYERS) for (kind in listOf("key", "value")) {
                    inputs["past_key_values.$layer.decoder.$kind"] =
                        OnnxTensor.createTensor(environment, direct(FloatArray(0)), longArrayOf(1, HEADS, 0, HEAD_SIZE)).also { owned += it }
                }
                stepIds = OnnxTensor.createTensor(environment, stepId, longArrayOf(1, 1)).also { owned += it }
                stepPositions = OnnxTensor.createTensor(environment, stepPosition, longArrayOf(1, 1)).also { owned += it }
                inputs["input_ids"] = stepIds
                inputs["position_ids"] = stepPositions
            } catch (failure: Throwable) {
                useAsrNative { throw failure }
            }
        }

        override fun next(tokens: LongArray, position: Int): Int {
            val result = if (tokens.size == 1) {
                stepId.put(0, tokens[0])
                stepPosition.put(0, position.toLong())
                run(AsrObserver.Stage.DECODER, decoder, inputs)
            } else {
                prompt(tokens, position)
            }
            // The new result is owned before the one whose cache it read is released, and that release happens even when
            // adopting the new cache fails, so the spent result can never be orphaned.
            val spent = previous
            previous = result
            retireAfter(spent) {
                for (entry in result) if (entry.key.startsWith("present.")) {
                    inputs[pastNames.getOrPut(entry.key) { "past_key_values." + entry.key.removePrefix("present.") }] = entry.value as OnnxTensor
                }
            }
            // A fresh heap copy at position 0, scanned in place over the last position's scores only.
            val activeCancellation = cancellation
            activeCancellation.check()
            val logits = (result.get("logits").get() as OnnxTensor).floatBuffer
            return lastTokenArgmax(logits, VOCABULARY) { if (it % 256 == 0) activeCancellation.check() }
        }

        /** A multi-token feed (the prompt) uses its own tensors for that one run, then the step tensors return. */
        private fun prompt(tokens: LongArray, position: Int): OrtSession.Result {
            val shape = longArrayOf(1, tokens.size.toLong())
            return OnnxTensor.createTensor(environment, LongBuffer.wrap(tokens), shape).useAsrNative { ids ->
                OnnxTensor.createTensor(environment, LongBuffer.wrap(LongArray(tokens.size) { (position + it).toLong() }), shape).useAsrNative { positions ->
                    inputs["input_ids"] = ids
                    inputs["position_ids"] = positions
                    try { run(AsrObserver.Stage.DECODER, decoder, inputs) }
                    finally {
                        inputs["input_ids"] = stepIds
                        inputs["position_ids"] = stepPositions
                    }
                }
            }
        }

        override fun close() = closeAsrNative(listOfNotNull(previous) + owned.asReversed())
    }

    override fun close() {
        check(invocation == null) { "Cannot close a speech model during native work" }
        closeAsrNative(listOf(decoder, cacheSetup, encoder))
    }

    companion object {
        private val identities = AtomicLong()
        const val ENCODER = "nano-encoder.onnx"
        const val CACHE_SETUP = "nano-cache-init.onnx"
        const val DECODER = "nano-decoder.onnx"
        private const val VOCABULARY = 16_384
        private const val LAYERS = 4
        private const val HEADS = 4L
        private const val HEAD_SIZE = 128L
        private const val ENCODER_STRIDE = 8
        private const val MASKED = -1e4f

        /** Opens the three sessions, or throws after closing any it opened. The encoder runs once per part, so it keeps no arena. */
        fun open(directory: File, threads: Int): CohereModel {
            val environment = OrtEnvironment.getEnvironment()
            val opened = ArrayList<OrtSession>(3)
            fun session(name: String, arena: Boolean) = OrtSession.SessionOptions().useAsrNative { options ->
                options.setIntraOpNumThreads(threads)
                options.setInterOpNumThreads(1)
                options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                options.setCPUArenaAllocator(arena)
                environment.createSession(File(directory, name).path, options).also { opened += it }
            }
            try {
                return CohereModel(environment, session(ENCODER, false), session(CACHE_SETUP, false), session(DECODER, true))
            } catch (failure: Throwable) {
                try { closeAsrNative(opened.asReversed()) } catch (cleanup: AsrCleanupFailure) {
                    if (cleanup !== failure) cleanup.addSuppressed(failure)
                    throw cleanup
                }
                throw failure
            }
        }

        /** Runs [adopt], always closing [spent] afterwards with [AsrCleanupFailure] suppression rules preserved. */
        internal inline fun retireAfter(spent: AutoCloseable?, adopt: () -> Unit) {
            if (spent != null) spent.useAsrNative { adopt() } else adopt()
        }

        /**
         * Argmax over the last [vocabulary] scores in [logits] (relative to its current position), scanning in place
         * without copying into a second array. [checkpoint] sees each compared vocabulary offset `1 until vocabulary`.
         */
        internal inline fun lastTokenArgmax(
            logits: FloatBuffer,
            vocabulary: Int = VOCABULARY,
            checkpoint: (Int) -> Unit = {},
        ): Int {
            val remaining = logits.remaining()
            check(remaining >= vocabulary) { "Decoder returned $remaining logits, fewer than the $vocabulary vocabulary" }
            if (vocabulary <= 1) return 0
            val base = logits.position() + remaining - vocabulary
            var best = 0
            if (logits.hasArray()) {
                val array = logits.array()
                val offset = logits.arrayOffset() + base
                var bestScore = array[offset]
                for (i in 1 until vocabulary) {
                    checkpoint(i)
                    val score = array[offset + i]
                    if (score > bestScore) {
                        bestScore = score
                        best = i
                    }
                }
            } else {
                var bestScore = logits.get(base)
                for (i in 1 until vocabulary) {
                    checkpoint(i)
                    val score = logits.get(base + i)
                    if (score > bestScore) {
                        bestScore = score
                        best = i
                    }
                }
            }
            return best
        }

        private fun direct(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); rewind() }

        private fun directLongs(): LongBuffer = ByteBuffer.allocateDirect(Long.SIZE_BYTES).order(ByteOrder.nativeOrder()).asLongBuffer()
    }
}
