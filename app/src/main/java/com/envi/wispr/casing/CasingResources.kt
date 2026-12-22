package com.envi.wispr.casing

import android.content.res.AssetManager
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The bundled word lists and context model, opened one language at a time and only when a dictation asks.
 *
 * Nothing is cached: a mapping costs no heap, and dropping the reference is what keeps
 * `architecture-rules.md` RULE: no-idle-cost true between dictations.
 */
internal class CasingResources(private val read: (String) -> ByteBuffer) {

    fun words(language: String): WordGraph = WordGraph.open(read("$language.graph"))

    fun model(language: String): ContextModel = ContextModel.open(read("context.weights"), language)

    companion object {
        /** Maps the files where they lie in the APK, which `app/build.gradle.kts` `noCompress` makes possible. */
        fun from(assets: AssetManager) = CasingResources { name ->
            assets.openFd("casing/$name").use { file ->
                FileInputStream(file.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    file.startOffset,
                    file.declaredLength,
                )
            }
        }
    }
}
