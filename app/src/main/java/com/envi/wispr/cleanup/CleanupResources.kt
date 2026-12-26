package com.envi.wispr.cleanup

import java.io.InputStream
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Sorted ASCII word list searched directly as UTF-8 bytes so nothing is parsed into a large Set.
 * Matches macOS `OrdinaryEnglishWords`: checks exact lower-case word or base before `'s` / `’s`.
 */
internal class OrdinaryEnglishWords(private val bytes: ByteArray) {
    fun contains(word: String): Boolean {
        val lower = word.lowercase(Locale.ROOT)
        if (containsExactly(lower)) return true
        for (possessive in POSSESSIVES) {
            if (lower.endsWith(possessive)) {
                return containsExactly(lower.dropLast(possessive.length))
            }
        }
        return false
    }

    private fun containsExactly(word: String): Boolean {
        val key = word.toByteArray(Charsets.UTF_8)
        if (key.isEmpty()) return false
        var low = 0
        var high = bytes.size
        while (low < high) {
            var start = low + (high - low) / 2
            while (start > low && bytes[start - 1] != NEWLINE) start--
            var end = start
            while (end < bytes.size && bytes[end] != NEWLINE) end++
            val cmp = compareLine(start, end, key)
            when {
                cmp == 0 -> return true
                cmp < 0 -> low = minOf(end + 1, bytes.size)
                else -> high = start
            }
        }
        return false
    }

    private fun compareLine(start: Int, end: Int, key: ByteArray): Int {
        val lineLen = end - start
        val limit = minOf(lineLen, key.size)
        for (i in 0 until limit) {
            val a = bytes[start + i].toInt() and 0xFF
            val b = key[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return lineLen - key.size
    }

    private companion object {
        const val NEWLINE: Byte = '\n'.code.toByte()
        val POSSESSIVES = listOf("'s", "\u2019s")
    }
}

/** Bundled, immutable small tables. Loaded on the existing processing worker, once per process. */
internal object CleanupResources {
    // The application installs its asset reader before any service can process text. JVM tests read the
    // SAME source assets through their resource classpath, not a second test-authored dictionary.
    @Volatile private var reader: (String) -> InputStream? = { name -> CleanupResources::class.java.getResourceAsStream("/cleanup/$name") }
    fun installAssetReader(read: (String) -> InputStream?) { reader = read }

    private fun <T> nullableLoad(block: () -> T): T? = try { block() } catch (_: Exception) { null }

    data class Emoji(val phrase: String, val glyph: String, val synonyms: List<String>)
    val emoji: List<Emoji>? by lazy {
        nullableLoad {
            val text = checkNotNull(reader("emoji-dictionary.json")).bufferedReader().use { it.readText() }
            Json.parseToJsonElement(text).jsonArray.map { element ->
                val row = element.jsonObject
                Emoji(row.getValue("phrase").jsonPrimitive.content, row.getValue("emoji").jsonPrimitive.content,
                    row["synonyms"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty())
            }.also { require(it.isNotEmpty() && it.all { e -> e.phrase.isNotBlank() && e.glyph.isNotBlank() }) }
        }
    }
    val british: Map<String, String>? by lazy {
        nullableLoad {
            val text = checkNotNull(reader("british-spelling.json")).bufferedReader().use { it.readText() }
            Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.content }
                .also { require(it.isNotEmpty() && it.all { (key, value) -> key.isNotBlank() && value.isNotBlank() }) }
        }
    }
    val ordinaryEnglishWords: OrdinaryEnglishWords? by lazy {
        nullableLoad {
            val bytes = checkNotNull(reader("ordinary-words.txt")).use { it.readBytes() }
            require(bytes.isNotEmpty())
            OrdinaryEnglishWords(bytes)
        }
    }
    val firstNames: Set<String>? by lazy {
        nullableLoad {
            checkNotNull(reader("first-names.txt")).bufferedReader().useLines { lines ->
                lines.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
            }.also { require(it.isNotEmpty()) }
        }
    }

    fun readPhoneMetadataBytes(): ByteArray? = nullableLoad {
        checkNotNull(reader("phone-number-metadata.json")).use { it.readBytes() }.also { require(it.isNotEmpty()) }
    }
}
