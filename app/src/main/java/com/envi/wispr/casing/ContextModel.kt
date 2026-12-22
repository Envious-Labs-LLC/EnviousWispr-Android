package com.envi.wispr.casing

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.exp

/**
 * How likely it is that a word keeps its capital where it stands, from the two words on each side.
 *
 * The arithmetic and the weights are the Windows app's (`ArmBContextVeto.cs`), ported whole: the feature
 * strings are hashed, so changing one character of one of them changes the answer silently.
 * `ContextModelTest` holds the two copies together. The file carries a cut-off per language; this app
 * does not use it, see `ContinuationCasing`.
 */
internal class ContextModel private constructor(
    private val weights: ByteBuffer,
    private val bias: Float,
    private val scale: Float,
    private val locale: Locale,
) {
    /** 0 means certainly an ordinary word here, 1 certainly a capital. [left] ends where [dictation] begins. */
    fun keepProbability(left: String, dictation: String): Double {
        val before = left.words().toList()
        val after = dictation.words().take(WORDS_READ).toList()
        val raw = after.firstOrNull().orEmpty()
        val bare = raw.trim(*EDGES)
        val word = bare.lowercase(locale)
        val p1 = Neighbour(before.getOrNull(before.size - 1), "<BOS>")
        val p2 = Neighbour(before.getOrNull(before.size - 2), "<BOS>")
        val n1 = Neighbour(after.getOrNull(1), "<EOS>")
        val n2 = Neighbour(after.getOrNull(2), "<EOS>")
        val p1Letters = p1.clean.filter(Char::isLetter)
        val p1AllCapitals = (p1.exists && p1.clean.length > 1 && p1Letters.isNotEmpty() && p1Letters.all(Char::isUpperCase)).bit
        val p1End = p1.raw?.lastOrNull()?.takeIf { !it.isLetterOrDigit() }?.toString().orEmpty()
        val n1Punctuation = (n1.raw != null && n1.raw.none(Char::isLetterOrDigit)).bit

        var sum = 0
        fun add(feature: String) {
            val hash = fnv1a(feature)
            val weight = weights.get((hash % weights.limit().toUInt()).toInt()).toInt()
            sum += if (hash shr 31 == 0u) weight else -weight
        }
        add("b")
        add("w=$word")
        add("len=${minOf(word.length, 12)}")
        add("dot=${(raw.endsWith('.') && bare.length <= 2).bit}")
        add("p1=${p1.low}")
        add("p2=${p2.low}")
        add("p12=${p2.low}|${p1.low}")
        add("p1c=${p1.capital}")
        add("p1ac=$p1AllCapitals")
        add("p1p=$p1End")
        add("n1=${n1.low}")
        add("n2=${n2.low}")
        add("n12=${n1.low}|${n2.low}")
        add("n1c=${n1.capital}")
        add("n1p=$n1Punctuation")
        add("pc_nc=${p1.capital}|${n1.capital}")
        add("p1_w=${p1.low}|$word")
        add("w_n1=$word|${n1.low}")
        add("p1_n1=${p1.low}|${n1.low}")
        add("p1c_w=${p1.capital}|$word")
        add("w_n1c=$word|${n1.capital}")
        add("p2_p1c=${p2.low}|${p1.capital}")
        for (size in 2..minOf(5, word.length)) {
            val end = word.takeLast(size)
            add("s$size=$end")
            add("p1_s$size=${p1.low}|$end")
            if (size <= 4) add("pre$size=${word.take(size)}")
        }
        if (word.length == 1) {
            add("is1=1")
            add("is1_p1=${p1.low}")
            add("is1_n1=${n1.low}")
        }
        return 1 / (1 + exp(-(bias + sum * scale.toDouble())))
    }

    /** A word beside the seam; [missing] is what the model was trained to read when there is none. */
    private inner class Neighbour(val raw: String?, missing: String) {
        val exists = raw != null
        val clean = raw?.trim(*EDGES) ?: missing
        val low = if (raw == null) missing else clean.lowercase(locale)
        val capital = (exists && clean.firstOrNull()?.isUpperCase() == true).bit
    }

    companion object {
        /** Marks that hang on a word without being part of it. */
        val EDGES = charArrayOf('.', '!', '?', ',', ';', ':')

        private const val MAGIC = 0x31425745 // "EWB1"
        private const val WORDS_READ = 3
        private val Boolean.bit get() = if (this) 1 else 0

        /**
         * The words, without direction marks and other characters nobody sees. No regex: its `\s` leaves the
         * no-break space of "Vraiment ?" out on the JVM and takes it in on Android.
         */
        private fun String.words(): Sequence<String> =
            filterNot { it.category == CharCategory.FORMAT }
                .map { if (it.isWhitespace()) ' ' else it }.joinToString("")
                .splitToSequence(' ').filter(String::isNotEmpty)

        private fun fnv1a(text: String): UInt =
            text.encodeToByteArray().fold(0x811c9dc5u) { hash, byte -> (hash xor byte.toUByte().toUInt()) * 0x01000193u }

        /** Throws [IllegalArgumentException] when the file is not the model or lacks [language]. */
        fun open(bytes: ByteBuffer, language: String): ContextModel {
            val data = bytes.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            data.position(0)
            require(data.remaining() > 8 && data.getInt() == MAGIC) { "not a context model" }
            repeat(data.getInt()) {
                val name = ByteArray(data.get().toInt()).also(data::get).decodeToString()
                val size = data.getInt()
                val bias = data.getFloat()
                val scale = data.getFloat()
                data.getFloat() // the file's own cut-off, unused here
                require(size in 1..data.remaining()) { "wrong length" }
                if (name == language) {
                    val weights = data.slice().also { it.limit(size) }
                    return ContextModel(weights, bias, scale, Locale.forLanguageTag(language))
                }
                data.position(data.position() + size)
            }
            throw IllegalArgumentException("no $language in the context model")
        }
    }
}
