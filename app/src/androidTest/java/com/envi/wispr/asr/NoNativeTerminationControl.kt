// Controlled test-only mutation of TdtModel, checkpoint 9adb126f48380ac2e3519afe45420afe8d3a2162, source SHA256 c5e068dfdf42a756477e95db1adf0444af031eec31eb3bd56586ccc6008ca250.
// ONLY native setTerminate is removed; Kotlin cancellation checks, native calls and resource cleanup remain.
package com.envi.wispr.asr

import ai.onnxruntime.OrtException
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Parakeet TDT 0.6b v3 on ONNX Runtime (#374): the onnx-asr layout of three sessions, the audio front end
 * (`nemo128.onnx`, shipped in the APK), the int8 encoder and the combined decoder/joint of the shipped speech model (`ModelManifest.parakeet`).
 *
 * Tensors/results and invocation-owned options close on the native worker. Required cleanup failure
 * remains typed so the owner can poison the process instead of treating incomplete free as success.
 */
internal class NoNativeTerminationControl private constructor(
    private val environment: OrtEnvironment,
    private val preprocessor: OrtSession,
    private val encoder: OrtSession,
    private val decoderJoint: OrtSession,
    override val vocab: List<String>,
) : TdtRunner {

    private class Invocation(
        val cancellation: AsrCancellation,
        val shrinking: OrtSession.RunOptions,
        val decoder: OrtSession.RunOptions,
        val observer: AsrObserver,
        val number: Long,
    ) { var serial = 0L }
    /** Accessed only by the native worker; cancellation receives only protected option controls. */
    private var invocation: Invocation? = null
    private var nextInvocation = 0L
    val modelIdentity: Long = identities.incrementAndGet()
    override val cancellation: AsrCancellation get() = checkNotNull(invocation).cancellation
    override val observer: AsrObserver get() = checkNotNull(invocation).observer

    fun <T> withInvocation(cancellation: AsrCancellation, observer: AsrObserver = AsrObserver.NONE, work: () -> T): T {
        check(invocation == null) { "Speech model already has an invocation" }
        cancellation.check()
        val options = ArrayList<OrtSession.RunOptions>(2)
        var lease: AutoCloseable? = null
        val retirement = AutoCloseable {
            invocation = null
            lease?.close() // Detach waits for any live control call before the worker closes its handles.
            closeAsrNative(options.asReversed())
        }
        return retirement.useAsrNative {
            val shrinking = OrtSession.RunOptions().also { options += it }
            shrinking.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0")
            val decoder = OrtSession.RunOptions().also { options += it }
            lease = cancellation.attach {
                var failure: Throwable? = null
                options.forEach { option ->
                    try { Unit /* MUTATION: native termination removed */ } catch (error: Throwable) {
                        val previous = failure
                        if (previous == null) failure = error else if (error !== previous) previous.addSuppressed(error)
                    }
                }
                failure?.let { throw it }
            }
            invocation = Invocation(cancellation, shrinking, decoder, observer, ++nextInvocation)
            try { cancellation.check(); work() }
            catch (failure: OrtException) {
                if (cancellation.isCancelled) throw AsrCancelled()
                throw failure
            }
        }
    }

    private fun run(stage: AsrObserver.Stage, session: OrtSession, options: OrtSession.RunOptions, work: () -> OrtSession.Result): OrtSession.Result {
        val active = checkNotNull(invocation)
        active.cancellation.check()
        val call = AsrObserver.Call(modelIdentity, active.number, ++active.serial, stage,
            System.identityHashCode(session), active.number * 2 + if (options === active.decoder) 1 else 0, Thread.currentThread().id)
        active.observer.entered(call)
        val result = try { work() } catch (failure: OrtException) {
            active.observer.failed(call, failure) // SAME run's raw status, before cancellation mapping.
            throw failure
        }
        try { active.observer.returned(call) }
        catch (failure: Throwable) { result.useAsrNative { throw failure } }
        return result
    }

    private val stateShape = decoderJoint.inputInfo.getValue("input_states_1").info.let {
        (it as ai.onnxruntime.TensorInfo).shape.copyOf().also { shape -> shape[1] = 1 }
    }
    private val stateSize = stateShape.fold(1L) { a, b -> a * b }.toInt()
    private val outputs = setOf("outputs", "output_states_1", "output_states_2")

    override fun encode(samples: FloatArray, length: Int): Encoded {
        cancellation.check()
        val active = checkNotNull(invocation)
        lateinit var values: FloatArray
        var dims = 0
        var total = 0
        var frames = 0
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(samples), longArrayOf(1, samples.size.toLong())).useAsrNative { wave ->
            OnnxTensor.createTensor(environment, LongBuffer.wrap(longArrayOf(length.toLong())), longArrayOf(1)).useAsrNative { waveLength ->
                run(AsrObserver.Stage.PREPROCESSOR, preprocessor, active.shrinking) {
                    preprocessor.run(mapOf("waveforms" to wave, "waveforms_lens" to waveLength), active.shrinking)
                }.useAsrNative { features ->
                    val encoded = run(AsrObserver.Stage.ENCODER, encoder, active.shrinking) { encoder.run(
                        mapOf(
                            "audio_signal" to features.get("features").get() as OnnxTensor,
                            "length" to features.get("features_lens").get() as OnnxTensor,
                        ),
                        active.shrinking,
                    ) }
                    encoded.useAsrNative {
                        cancellation.check()
                        val output = encoded.get("outputs").get() as OnnxTensor
                        val shape = output.info.shape // [1, D, T]
                        dims = shape[1].toInt()
                        total = shape[2].toInt()
                        val valid = (encoded.get("encoded_lengths").get() as OnnxTensor).longBuffer.get(0).toInt()
                        values = frameMajor(output.floatBuffer, dims, total)
                        frames = min(valid, total)
                    }
                }
            }
        }
        // Constructed after all encode-side tensors close, so a cleanup failure there cannot orphan Window's native tensors.
        return Window(values, dims, total, frames)
    }

    override fun initialState(): DecoderState = DecoderState(FloatArray(stateSize), FloatArray(stateSize))

    override fun step(encoded: Encoded, frame: Int, previousToken: Int, state: DecoderState): Step {
        cancellation.check()
        val active = checkNotNull(invocation)
        val window = encoded as Window
        window.load(frame, previousToken, state)
        run(AsrObserver.Stage.DECODER, decoderJoint, active.decoder) {
            decoderJoint.run(window.inputs, outputs, active.decoder)
        }.useAsrNative { result ->
            cancellation.check()
            // A fresh heap copy at position 0, scanned in place: the same comparisons as copying it into an array first.
            val logits = (result.get("outputs").get() as OnnxTensor).floatBuffer
            val base = logits.position()
            val size = logits.remaining()
            val vocabSize = vocab.size
            check(size >= vocabSize) { "Decoder returned $size logits, fewer than the $vocabSize vocabulary" }
            val token = argmax(logits, base, base + vocabSize) { if ((it - base) % 256 == 0) active.cancellation.check() }
            val bin = argmax(logits, base + vocabSize, base + size) { if ((it - base) % 256 == 0) active.cancellation.check() }
            return Step(token, bin, DecoderState(state(result, "output_states_1"), state(result, "output_states_2")))
        }
    }

    /**
     * The step's new state. ONNX Runtime 1.30's [OnnxTensor.getFloatBuffer] returns a freshly allocated heap copy that
     * nothing else references, so when that copy is exactly one state its array is the state; otherwise copy as before.
     */
    private fun state(result: OrtSession.Result, name: String): FloatArray {
        val buffer = (result.get(name).get() as OnnxTensor).floatBuffer
        if (buffer.hasArray() && buffer.arrayOffset() == 0 && buffer.position() == 0 &&
            buffer.remaining() == stateSize && buffer.array().size == stateSize) {
            return buffer.array()
        }
        return FloatArray(stateSize).also { buffer.get(it) }
    }

    override fun close() {
        check(invocation == null) { "Cannot close a speech model during native work" }
        closeAsrNative(listOf(decoderJoint, encoder, preprocessor))
    }

    /**
     * One encoded window, frame-major (`[T, D]`) so a step's encoder column is one contiguous copy, and the decoder/joint
     * inputs every step rewrites in place. The tensors wrap native-order direct buffers, which ONNX Runtime reads without a
     * copy, so a step allocates no tensor, buffer or map. Closed on the native worker with the window.
     */
    private inner class Window(private val values: FloatArray, private val dims: Int, private val total: Int, override val frames: Int) : Encoded {
        private val column = directFloats(dims)
        private val target = directInts(1)
        private val targetLength = directInts(1).apply { put(0, 1) }
        private val first = directFloats(stateSize)
        private val second = directFloats(stateSize)
        /** Registered one by one, so a creation that throws still closes the ones made before it. */
        val inputs = LinkedHashMap<String, OnnxTensor>()

        init {
            try {
                inputs["encoder_outputs"] = OnnxTensor.createTensor(environment, column, longArrayOf(1, dims.toLong(), 1))
                inputs["targets"] = OnnxTensor.createTensor(environment, target, longArrayOf(1, 1))
                inputs["target_length"] = OnnxTensor.createTensor(environment, targetLength, longArrayOf(1))
                inputs["input_states_1"] = OnnxTensor.createTensor(environment, first, stateShape)
                inputs["input_states_2"] = OnnxTensor.createTensor(environment, second, stateShape)
            } catch (failure: Throwable) {
                useAsrNative { throw failure }
            }
        }

        fun load(frame: Int, previousToken: Int, state: DecoderState) {
            require(frame in 0 until total) { "Frame $frame outside $total encoder frames" }
            require(state.first.size == stateSize && state.second.size == stateSize) { "Decoder state is not $stateSize values" }
            column.clear(); column.put(values, frame * dims, dims); column.rewind()
            target.put(0, previousToken)
            first.clear(); first.put(state.first); first.rewind()
            second.clear(); second.put(state.second); second.rewind()
        }

        override fun close() = closeAsrNative(inputs.values)
    }

    companion object {
        private val identities = AtomicLong()
        const val ENCODER = "encoder-model.int8.onnx"
        const val DECODER_JOINT = "decoder_joint-model.int8.onnx"
        const val VOCAB = "vocab.txt"

        /** Opens the three sessions, or throws after closing any it opened. [preprocessor] is the asset's bytes. */
        fun open(modelDirectory: File, preprocessor: ByteArray, threads: Int): NoNativeTerminationControl {
            val environment = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions()
            val opened = ArrayList<OrtSession>(3)
            try {
                options.useAsrNative {
                    options.setIntraOpNumThreads(threads)
                    options.setInterOpNumThreads(1)
                    options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    opened += environment.createSession(preprocessor, options)
                    opened += environment.createSession(File(modelDirectory, ENCODER).path, options)
                    opened += environment.createSession(File(modelDirectory, DECODER_JOINT).path, options)
                }
                return NoNativeTerminationControl(environment, opened[0], opened[1], opened[2], readVocab(File(modelDirectory, VOCAB)))
            } catch (failure: Throwable) {
                try { closeAsrNative(opened.asReversed()) } catch (cleanup: AsrCleanupFailure) {
                    if (cleanup !== failure) cleanup.addSuppressed(failure)
                    throw cleanup
                }
                throw failure
            }
        }

        /** Channel-major `[D, T]` encoder output (from [source]'s current position) as frame-major `[T, D]`. */
        internal fun frameMajor(source: FloatBuffer, dims: Int, total: Int): FloatArray {
            require(dims >= 0 && total >= 0) { "Negative encoder dimensions: dims=$dims, total=$total" }
            val count = dims.toLong() * total
            require(count <= Int.MAX_VALUE && source.remaining().toLong() >= count) {
                "Encoder output has ${source.remaining()} floats, fewer than ${dims}x$total"
            }
            val out = FloatArray(count.toInt())
            val base = source.position()
            if (source.hasArray()) {
                val array = source.array()
                val offset = source.arrayOffset() + base
                for (t in 0 until total) {
                    val dst = t * dims
                    for (d in 0 until dims) out[dst + d] = array[offset + d * total + t]
                }
            } else {
                for (t in 0 until total) {
                    val dst = t * dims
                    for (d in 0 until dims) out[dst + d] = source.get(base + d * total + t)
                }
            }
            return out
        }

        /**
         * The offset from [from] of the first largest score in `[from, until)`, read by absolute buffer index; `0` when the
         * range holds one score or none. [checkpoint] sees each compared absolute index first, so callers keep their
         * cancellation cadence.
         */
        internal inline fun argmax(scores: FloatBuffer, from: Int, until: Int, checkpoint: (Int) -> Unit = {}): Int {
            if (from + 1 >= until) return 0
            var best = 0
            if (scores.hasArray()) {
                val array = scores.array()
                val offset = scores.arrayOffset()
                var bestScore = array[offset + from]
                for (i in from + 1 until until) {
                    checkpoint(i)
                    val score = array[offset + i]
                    if (score > bestScore) {
                        bestScore = score
                        best = i - from
                    }
                }
            } else {
                var bestScore = scores.get(from)
                for (i in from + 1 until until) {
                    checkpoint(i)
                    val score = scores.get(i)
                    if (score > bestScore) {
                        bestScore = score
                        best = i - from
                    }
                }
            }
            return best
        }

        /** `vocab.txt`: one `<piece> <id>` per line. */
        fun readVocab(file: File): List<String> {
            val pieces = HashMap<Int, String>()
            file.forEachLine { line ->
                val split = line.lastIndexOf(' ')
                if (split > 0) pieces[line.substring(split + 1).toInt()] = line.substring(0, split)
            }
            return List((pieces.keys.maxOrNull() ?: -1) + 1) { pieces[it] ?: "" }
        }
    }
}

private fun min(a: Int, b: Int) = if (a < b) a else b

private fun directFloats(size: Int): FloatBuffer =
    ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

private fun directInts(size: Int): IntBuffer =
    ByteBuffer.allocateDirect(size * Int.SIZE_BYTES).order(ByteOrder.nativeOrder()).asIntBuffer()
