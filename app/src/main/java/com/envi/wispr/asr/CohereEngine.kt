package com.envi.wispr.asr

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Cohere Small (#644): Cohere Transcribe 2 Nano run through [CohereRecipe]. */
internal class CohereEngine private constructor(private val model: CohereModel, features: CohereFeatures, text: CohereText) : SpeechRecognizer {
    private val recipe = CohereRecipe(model, features, text)

    override fun transcribe(source: FloatSampleSource, cancellation: AsrCancellation, observer: AsrObserver): CohereRecipe.Result =
        model.withInvocation(cancellation, observer) { recipe.transcribe(source) }

    override fun close() = model.close()

    companion object {
        const val FRONTEND = "nano-frontend.f32"
        const val VOCABULARY = "nano-vocab.txt"
        private const val THREADS = 4

        /** The small files are read first, so a bad one fails before any native session is open. */
        fun open(directory: File): CohereEngine {
            val table = ByteBuffer.wrap(File(directory, FRONTEND).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val features = CohereFeatures(FloatArray(table.remaining()).also { table.get(it) })
            val text = CohereText.read(File(directory, VOCABULARY))
            return CohereEngine(CohereModel.open(directory, THREADS), features, text)
        }
    }
}
