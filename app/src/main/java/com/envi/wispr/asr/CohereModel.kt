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
        OnnxTensor.createTensor(environment, direct(features.values), longArrayOf(1, frames, CohereFeatures.MELS.toLong())).useAsrNative { mel ->
            val mask = ByteBuffer.allocateDirect(features.frames)
            for (i in 0 until features.valid) mask.put(i, 1)
            OnnxTensor.createTensor(environment, mask, longArrayOf(1, frames), OnnxJavaType.BOOL).useAsrNative { valid ->
                run(AsrObserver.Stage.ENCODER, encoder, mapOf("input_features" to mel, "input.attention_mask" to valid)).useAsrNative { encoded ->
                    val cross = run(AsrObserver.Stage.PREPROCESSOR, cacheSetup, mapOf(
                        "encoder_outputs.last_hidden_state" to encoded.get("last_hidden_state").get() as OnnxTensor,
                        "encoder_outputs.attention_mask" to encoded.get("output.attention_mask").get() as OnnxTensor,
                    ))
                    return Part(cross, (features.valid - 1) / ENCODER_STRIDE + 1)
                }
            }
        }
    }

    /** One part's decoder state: the cross-attention cache, and the last step's result, which owns the self-attention cache. */
    private inner class Part(private val cross: OrtSession.Result, validFrames: Int) : CohereEncoded {
        private val inputs = HashMap<String, OnnxTensor>()
        private val owned = ArrayList<AutoCloseable>()
        private var previous: OrtSession.Result? = null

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
            } catch (failure: Throwable) {
                useAsrNative { throw failure }
            }
        }

        override fun next(tokens: LongArray, position: Int): Int {
            val shape = longArrayOf(1, tokens.size.toLong())
            val result = OnnxTensor.createTensor(environment, LongBuffer.wrap(tokens), shape).useAsrNative { ids ->
                OnnxTensor.createTensor(environment, LongBuffer.wrap(LongArray(tokens.size) { (position + it).toLong() }), shape).useAsrNative { positions ->
                    run(AsrObserver.Stage.DECODER, decoder, inputs + mapOf("input_ids" to ids, "position_ids" to positions))
                }
            }
            // The new result is owned before the one whose cache it read is released.
            val spent = previous
            previous = result
            for (entry in result) if (entry.key.startsWith("present.")) {
                inputs["past_key_values." + entry.key.removePrefix("present.")] = entry.value as OnnxTensor
            }
            closeAsrNative(listOfNotNull(spent))
            val logits = (result.get("logits").get() as OnnxTensor).floatBuffer
            val scores = FloatArray(logits.remaining()).also { logits.get(it) }
            val base = scores.size - VOCABULARY
            var best = 0
            for (i in 1 until VOCABULARY) if (scores[base + i] > scores[base + best]) best = i
            return best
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

        private fun direct(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); rewind() }
    }
}
