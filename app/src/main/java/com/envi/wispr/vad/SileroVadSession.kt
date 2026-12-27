package com.envi.wispr.vad

import android.content.res.AssetManager
import com.envi.wispr.debug.DebugLogger
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.InputStream
import java.nio.FloatBuffer
import java.security.MessageDigest

/**
 * One take's detector: the model handle, the framing, and the decision.
 *
 * The only file in this app that runs the Silero model. Everything above it sees a block of PCM go in
 * and a verdict come out.
 *
 * Since #374 it runs on ONNX Runtime directly, with the recurrent contract sherpa-onnx 1.12.29 used for this
 * v4 export (`silero-vad-model.cc` RunV4 and ResetV4): one 512-sample window `x` per call, the returned `new_h`
 * and `new_c` carried into the next call in order, both zeroed at every take start. **The model is still verified
 * before the runtime is allowed near it**, and the class still lives in its own process.
 */
internal class SileroVadSession private constructor(
    private val environment: OrtEnvironment?,
    private val session: OrtSession?,
    private var detector: SilenceStopDetector,
    private val customStep: ((window: FloatArray, h: FloatArray, c: FloatArray) -> WindowStep)?,
    private val customClose: (() -> Unit)?,
) : VadTakeSession {
    internal data class WindowStep(val probability: Float, val nextH: FloatArray, val nextC: FloatArray)

    private constructor(
        environment: OrtEnvironment,
        session: OrtSession,
        detector: SilenceStopDetector,
    ) : this(environment, session, detector, customStep = null, customClose = null)

    internal constructor(
        pauseSeconds: Float,
        step: (window: FloatArray, h: FloatArray, c: FloatArray) -> WindowStep,
        close: () -> Unit = {},
    ) : this(null, null, SilenceStopDetector(pauseSeconds), customStep = step, customClose = close)

    private var h = FloatArray(STATE_SIZE)
    private var c = FloatArray(STATE_SIZE)
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    private val samples = FloatArray(SilenceStopDetector.SAMPLES_PER_BLOCK)
    private val window = FloatArray(SilenceStopDetector.WINDOW_SAMPLES)
    private val windowProbabilities = FloatArray(SilenceStopDetector.WINDOWS_PER_BLOCK)

    /** True when this block ended the take. */
    override fun processBlock(pcm16: ByteArray): Boolean {
        check(!released.get()) { "Silero detector session was already released" }
        val sampleCount = decodeInto(pcm16, samples)
        if (sampleCount < SilenceStopDetector.WINDOW_SAMPLES) return false

        var produced = 0
        var offset = 0
        while (offset + SilenceStopDetector.WINDOW_SAMPLES <= sampleCount &&
            produced < windowProbabilities.size
        ) {
            System.arraycopy(samples, offset, window, 0, SilenceStopDetector.WINDOW_SAMPLES)
            // Each call advances the recurrent state, so calling it in window order IS the streaming contract.
            val probability = compute(window)
            check(probability.isFinite() && probability in 0f..1f) {
                "Silero returned an invalid speech probability"
            }
            windowProbabilities[produced] = probability
            produced++
            offset += SilenceStopDetector.WINDOW_SAMPLES
        }
        if (produced == 0) return false

        val block = SilenceStopDetector.blockProbability(windowProbabilities.copyOf(produced))
        return detector.onBlock(block)
    }

    /** One window through the model, carrying `h` and `c` to the next call. Closes every tensor and result. */
    private fun compute(window: FloatArray): Float {
        customStep?.let { step ->
            val output = step(window, h, c)
            check(output.nextH.size == STATE_SIZE && output.nextC.size == STATE_SIZE) {
                "Silero returned an unexpected recurrent state size"
            }
            h = output.nextH.copyOf()
            c = output.nextC.copyOf()
            return output.probability
        }
        val ortEnvironment = checkNotNull(environment) { "Missing ONNX environment" }
        val ortSession = checkNotNull(session) { "Missing ONNX session" }
        // Registered one by one inside the try, so a creation that throws still closes the ones made before it.
        val inputs = LinkedHashMap<String, OnnxTensor>()
        try {
            inputs["x"] = OnnxTensor.createTensor(ortEnvironment, FloatBuffer.wrap(window), longArrayOf(1, window.size.toLong()))
            inputs["h"] = OnnxTensor.createTensor(ortEnvironment, FloatBuffer.wrap(h), STATE_SHAPE)
            inputs["c"] = OnnxTensor.createTensor(ortEnvironment, FloatBuffer.wrap(c), STATE_SHAPE)
            ortSession.run(inputs).use { result ->
                val probability = (result.get("prob").get() as OnnxTensor).floatBuffer.get(0)
                h = FloatArray(STATE_SIZE).also { (result.get("new_h").get() as OnnxTensor).floatBuffer.get(it) }
                c = FloatArray(STATE_SIZE).also { (result.get("new_c").get() as OnnxTensor).floatBuffer.get(it) }
                return probability
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    /** Reset per-take recurrent state (`h`, `c`), scratch buffers, and silence detector without recreating `OrtSession`. */
    override fun reset(pauseSeconds: Float) {
        check(!released.get()) { "Silero detector session was already released" }
        clearTakeState()
        detector = SilenceStopDetector(pauseSeconds)
    }

    /** Zero recurrent and PCM scratch state between takes so no prior audio state lingers while idle. */
    override fun clearTakeState() {
        h.fill(0f)
        c.fill(0f)
        samples.fill(0f)
        window.fill(0f)
        windowProbabilities.fill(0f)
    }

    override fun release() {
        clearTakeState()
        if (!released.compareAndSet(false, true)) return
        runCatching { customClose?.invoke() ?: session?.close() }
            .onFailure { DebugLogger.warn(TAG, "Detector release failed: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "SileroVad"

        const val ASSET_NAME = "silero_vad.onnx"

        /**
         * The pinned artifact. From the sherpa-onnx asr-models release, fetched 2026-09-03, and
         * confirmed by its own embedded metadata to be silero-vad v4 exported to ONNX by k2-fsa with only
         * the 16 kHz branch kept. The bytes are the pin; the URL is only provenance, because the file
         * ships inside the signed APK and cannot change under us.
         */
        const val EXPECTED_BYTES = 643_854L
        const val EXPECTED_SHA256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"

        /** The v4 export's recurrent state: 2 layers x batch 1 x 64 (SileroVadSessionTest pins the names). */
        private val STATE_SHAPE = longArrayOf(2, 1, 64)
        private const val STATE_SIZE = 2 * 1 * 64

        /**
         * Open a detector for one take, or null if the model is not exactly the file we shipped.
         *
         * Returning null rather than throwing is the point: the caller turns it into "auto-stop is
         * unavailable for this take" and carries on recording.
         */
        fun open(assets: AssetManager, pauseSeconds: Float): SileroVadSession? {
            val bytes = readVerifiedModelBytes { assets.open(ASSET_NAME) } ?: return null

            val environment = OrtEnvironment.getEnvironment()
            val session = runCatching {
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(1)
                    environment.createSession(bytes, options)
                }
            }
                .onFailure { DebugLogger.warn(TAG, "Detector could not be created: ${it.javaClass.simpleName}") }
                .getOrNull() ?: return null

            return SileroVadSession(environment, session, SilenceStopDetector(pauseSeconds))
        }

        /**
         * Reads and SHA-256 verifies the pinned model in a single pass over [openAsset] so `:vad` never opens
         * or hashes the asset twice inside its start deadline.
         */
        internal fun readVerifiedModelBytes(openAsset: () -> InputStream): ByteArray? {
            val expected = EXPECTED_BYTES.toInt()
            val bytes = ByteArray(expected)
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0
            val outcome = runCatching {
                openAsset().use { input ->
                    while (total < expected) {
                        val count = input.read(bytes, total, expected - total)
                        if (count < 0) break
                        digest.update(bytes, total, count)
                        total += count
                    }
                    if (total == expected && input.read() >= 0) {
                        total++ // Refuse oversized assets without buffering past the pinned byte count.
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            val hash = outcome.getOrElse {
                DebugLogger.error(TAG, "Detector model could not be read", it)
                return null
            }
            if (total != expected || hash != EXPECTED_SHA256) {
                DebugLogger.error(
                    TAG,
                    "Detector model is not the one we shipped: $total bytes, refusing to load it",
                )
                return null
            }
            return bytes
        }

        /** Little-endian PCM16 to float. Returns how many samples were written. */
        internal fun decodeInto(pcm16: ByteArray, out: FloatArray): Int {
            val count = minOf(pcm16.size / 2, out.size)
            for (i in 0 until count) {
                val offset = i * 2
                val value = (pcm16[offset].toInt() and 0xFF) or (pcm16[offset + 1].toInt() shl 8)
                out[i] = value / 32768.0f
            }
            return count
        }
    }
}
