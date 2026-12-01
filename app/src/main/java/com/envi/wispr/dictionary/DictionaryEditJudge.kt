package com.envi.wispr.dictionary

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.Closeable
import java.nio.IntBuffer

/** Qualified asset boundary for local test fixtures. All calls run on the test worker. */
internal class DictionaryEditJudge(private val modelFile: File) {
    fun logits(packet: IntArray): FloatArray {
        require(packet.size == DictionaryTokenizer.PACKED_SIZE)
        return open().use { it.logits(packet) }
    }

    /** One ONNX session for one or more packets; [logits] opens one per call. The lab bench (#574) reuses one. */
    fun open(): Session = Session(modelFile)

    class Session internal constructor(modelFile: File) : Closeable {
        private val environment = OrtEnvironment.getEnvironment()
        private val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        private val session = try {
            environment.createSession(modelFile.absolutePath, options)
        } catch (error: Throwable) {
            options.close()
            throw error
        }

        fun logits(packet: IntArray): FloatArray {
            require(packet.size == DictionaryTokenizer.PACKED_SIZE)
            val count = DictionaryTokenizer.SEQUENCE_LENGTH
            val shape = longArrayOf(1, count.toLong())
            return OnnxTensor.createTensor(environment, IntBuffer.wrap(packet, 0, count).slice(), shape).use { ids ->
                OnnxTensor.createTensor(environment, IntBuffer.wrap(packet, count, count).slice(), shape).use { mask ->
                    session.run(mapOf("input_ids" to ids, "attention_mask" to mask)).use { outputs ->
                        val result = outputs.get("logits").orElseThrow() as OnnxTensor
                        check(result.info.shape.contentEquals(longArrayOf(1, 2)))
                        FloatArray(2).also { result.floatBuffer.get(it) }.apply {
                            check(all(Float::isFinite)) { "Non-finite Dictionary logits" }
                        }
                    }
                }
            }
        }

        override fun close() {
            try {
                session.close()
            } finally {
                options.close()
            }
        }
    }
}
