package com.envi.wispr.dictionary

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.IntBuffer

/** Qualified asset boundary for local test fixtures. All calls run on the test worker. */
internal class DictionaryEditJudge(private val modelFile: File) {
    fun logits(packet: IntArray): FloatArray {
        require(packet.size == DictionaryTokenizer.PACKED_SIZE)
        val count = DictionaryTokenizer.SEQUENCE_LENGTH
        val shape = longArrayOf(1, count.toLong())
        val environment = OrtEnvironment.getEnvironment()
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(4)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            environment.createSession(modelFile.absolutePath, options).use { session ->
                OnnxTensor.createTensor(environment, IntBuffer.wrap(packet, 0, count).slice(), shape).use { ids ->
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
        }
    }
}
