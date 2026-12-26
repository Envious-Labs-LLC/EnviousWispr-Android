package com.envi.wispr.dictionary

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer
import java.util.Locale

/**
 * Python 3 text semantics on Unicode scalar (`IntArray`) arrays, matching `PythonText` in
 * macOS `DictionaryClues.swift` and `scripts/dictionary-judge/reference.py`.
 */
internal object PythonText {
    /** Exact Python `str.isalnum()` (Unicode Letter Lu/Ll/Lt/Lm/Lo + Number Nd/Nl/No). */
    fun isAlphanumeric(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.UPPERCASE_LETTER.toInt(),
        Character.LOWERCASE_LETTER.toInt(),
        Character.TITLECASE_LETTER.toInt(),
        Character.MODIFIER_LETTER.toInt(),
        Character.OTHER_LETTER.toInt(),
        Character.DECIMAL_DIGIT_NUMBER.toInt(),
        Character.LETTER_NUMBER.toInt(),
        Character.OTHER_NUMBER.toInt(),
        -> true
        else -> false
    }

    /**
     * Exact Python `str.isspace()` (proven 29/29 identical across all 1,112,064 scalars).
     * Never use `Character.isWhitespace` (excludes NBSP U+00A0 and NEL U+0085).
     */
    fun isSpace(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.SPACE_SEPARATOR.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        -> true
        else -> cp in 0x0009..0x000D || cp in 0x001C..0x001F || cp == 0x0085
    }

    /** Exact Python `str.isdigit()` (Unicode Numeric_Type in {Decimal, Digit}). */
    fun isDecimalOrDigit(cp: Int): Boolean =
        Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt() || when (cp) {
            0x00B2, 0x00B3, 0x00B9, 0x19DA, 0x2070, 0x24EA, 0x24FF -> true
            in 0x1369..0x1371,
            in 0x2074..0x2079,
            in 0x2080..0x2089,
            in 0x2460..0x2468,
            in 0x2474..0x247C,
            in 0x2488..0x2490,
            in 0x24F5..0x24FD,
            in 0x2776..0x277E,
            in 0x2780..0x2788,
            in 0x278A..0x2792,
            in 0x10A40..0x10A43,
            in 0x10E60..0x10E68,
            in 0x11052..0x1105A,
            in 0x1F100..0x1F10A,
            -> true
            else -> false
        }

    /** Python `str.split()` on Unicode whitespace. */
    fun words(text: IntArray): List<IntArray> {
        val out = ArrayList<IntArray>()
        var i = 0
        while (i < text.size) {
            while (i < text.size && isSpace(text[i])) i++
            val start = i
            while (i < text.size && !isSpace(text[i])) i++
            if (i > start) out.add(text.copyOfRange(start, i))
        }
        return out
    }

    /**
     * Exact Python `str.lower()` (proven 0 / 1,112,064 diffs vs Python 3 on JDK 21, including
     * Greek Final_Sigma `ΝΙΚΟΣ -> νικος` and Turkish `İ -> i\u0307`).
     */
    fun lower(text: IntArray): IntArray =
        if (text.isEmpty()) text else String(text, 0, text.size).lowercase(Locale.ROOT).codePoints().toArray()

    /** `difflib.SequenceMatcher(None, a, b, autojunk=False).ratio()`, or `1.0` if both empty. */
    fun ratio(a: IntArray, b: IntArray): Double {
        val total = a.size + b.size
        return if (total == 0) 1.0 else (2.0 * matched(a, 0, a.size, b, 0, b.size)) / total.toDouble()
    }

    private fun matched(a: IntArray, a0: Int, a1: Int, b: IntArray, b0: Int, b1: Int): Int {
        var bestLen = 0
        var bestA = a0
        var bestB = b0
        val bLen = b1 - b0
        val ending = IntArray(bLen)
        for (i in a0 until a1) {
            var diagonal = 0
            for (col in 0 until bLen) {
                val above = ending[col]
                ending[col] = if (a[i] == b[b0 + col]) diagonal + 1 else 0
                diagonal = above
                if (ending[col] > bestLen) {
                    bestLen = ending[col]
                    bestA = i - bestLen + 1
                    bestB = b0 + col - bestLen + 1
                }
            }
        }
        if (bestLen == 0) return 0
        return bestLen +
            matched(a, a0, bestA, b, b0, bestB) +
            matched(a, bestA + bestLen, a1, b, bestB + bestLen, b1)
    }

    /**
     * Exact Python `round(float(value), digits)`: uses exact binary IEEE-754 value via
     * `BigDecimal(Double)` (NOT `BigDecimal.valueOf`) with `HALF_EVEN` tie-breaking.
     */
    fun round(value: Double, digits: Int): Double =
        if (!value.isFinite()) value else BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).toDouble()
}

/**
 * Exact Kotlin port of the 29 engineered clues (`letterClues` [18] + `wordClues` [5] +
 * `pieceClues` [6]) from `DictionaryClues.swift` and `scripts/dictionary-judge/reference.py`.
 */
internal object DictionaryClues {
    private val CYRILLIC: Map<Int, IntArray> = buildMap {
        putSingleMap("абвгдеёзийклмнопрстуфхыэ", "abvgdeoziiklmnoprstufhie")
        putMultiMap("жцчшщъьюяіїєґ", listOf("Z", "ts", "C", "S", "S", "", "", "iu", "ia", "i", "i", "e", "g"))
    }
    private val GREEK: Map<Int, IntArray> = buildMap {
        putSingleMap("αβγδεζηθικλμνξοπρσςτυφχω", "avgdeziTiklmnxoprsstifho")
    }
    private val FOLDED: Map<Int, IntArray> = buildMap {
        putMultiMap("ßłøæœđðþı", listOf("ss", "l", "o", "e", "e", "d", "d", "t", "i"))
    }
    private val COARSE: Map<Int, Int> = run {
        val from = "bdgvzSZCjx".codePoints().toArray()
        val to = "ptkfssssss".codePoints().toArray()
        HashMap<Int, Int>(from.size).apply {
            for (i in from.indices) put(from[i], to[i])
        }
    }
    private val STARTS: List<Pair<IntArray, IntArray>> = pairs(
        "kn" to "n", "wr" to "r", "ps" to "s", "pt" to "t",
    )
    private val GROUPS: List<Pair<IntArray, IntArray>> = pairs(
        "tsch" to "C", "sch" to "S", "tch" to "C", "eau" to "o", "ough" to "o", "igh" to "ai",
        "sh" to "S", "ch" to "C", "cz" to "C", "sz" to "S", "rz" to "Z", "ph" to "f", "th" to "t",
        "gh" to "g", "ck" to "k", "cq" to "k", "qu" to "kv", "wh" to "v", "dg" to "j", "gn" to "n",
        "nj" to "n", "lj" to "l", "oo" to "u", "ou" to "u", "ee" to "i", "ea" to "i", "ie" to "i",
        "ei" to "ai", "ey" to "ai", "ay" to "ai", "eu" to "oi", "aw" to "o", "au" to "o", "ow" to "o",
    )
    private val SINGLES: List<Pair<IntArray, IntArray>> = pairs(
        "c" to "k", "q" to "k", "x" to "ks", "w" to "v", "y" to "i", "h" to "",
    )

    private fun MutableMap<Int, IntArray>.putSingleMap(from: String, to: String) {
        val f = from.codePoints().toArray()
        val t = to.codePoints().toArray()
        for (i in f.indices) put(f[i], intArrayOf(t[i]))
    }

    private fun MutableMap<Int, IntArray>.putMultiMap(from: String, to: List<String>) {
        val f = from.codePoints().toArray()
        for (i in f.indices) put(f[i], to[i].codePoints().toArray())
    }

    private fun pairs(vararg list: Pair<String, String>): List<Pair<IntArray, IntArray>> =
        list.map { it.first.codePoints().toArray() to it.second.codePoints().toArray() }

    /** Lowercase letters and digits without accents; Cyrillic/Greek/folded letters mapped to Latin. */
    fun plain(text: IntArray): IntArray {
        val composed = Normalizer.normalize(String(text, 0, text.size), Normalizer.Form.NFC)
        val lowered = PythonText.lower(composed.codePoints().toArray())
        for (i in lowered.indices) {
            if (lowered[i] == 'й'.code) lowered[i] = 'и'.code
        }
        val decomposed = Normalizer.normalize(String(lowered, 0, lowered.size), Normalizer.Form.NFKD)
        val out = ArrayList<Int>(decomposed.length)
        for (cp in decomposed.codePoints().toArray()) {
            val cat = Character.getType(cp)
            if (cat == Character.NON_SPACING_MARK.toInt() || cat == Character.FORMAT.toInt()) continue
            if (!PythonText.isAlphanumeric(cp)) {
                out.add(' '.code)
                continue
            }
            val mapped = CYRILLIC[cp] ?: GREEK[cp] ?: FOLDED[cp]
            if (mapped != null) {
                for (m in mapped) out.add(m)
            } else {
                out.add(cp)
            }
        }
        return IntArray(out.size) { out[it] }
    }

    fun sound(text: IntArray): IntArray = soundFromPlain(plain(text))

    private fun soundFromPlain(plainText: IntArray): IntArray {
        val out = ArrayList<Int>()
        for (part in PythonText.words(plainText)) {
            var w = part
            for ((prefix, repl) in STARTS) {
                if (w.size >= 2 && w[0] == prefix[0] && w[1] == prefix[1]) {
                    w = IntArray(repl.size + w.size - 2).also { nw ->
                        repl.copyInto(nw)
                        w.copyInto(nw, destinationOffset = repl.size, startIndex = 2)
                    }
                }
            }
            for ((target, repl) in GROUPS) w = replaceAll(w, target, repl)
            for (i in 0 until w.size - 1) {
                val next = w[i + 1]
                if (next == 'e'.code || next == 'i'.code || next == 'y'.code) {
                    if (w[i] == 'c'.code) w[i] = 's'.code
                    if (w[i] == 'g'.code) w[i] = 'j'.code
                }
            }
            for ((target, repl) in SINGLES) w = replaceAll(w, target, repl)
            if (w.size > 3 && w[w.lastIndex] == 'e'.code) w = w.copyOf(w.size - 1)
            for (cp in withoutDoubles(w)) out.add(cp)
        }
        return IntArray(out.size) { out[it] }
    }

    fun bones(text: IntArray): IntArray = bonesFromSound(sound(text))

    private fun bonesFromSound(soundText: IntArray): IntArray {
        val filtered = ArrayList<Int>(soundText.size)
        for (cp in soundText) {
            val c = COARSE[cp] ?: cp
            if (c != 'a'.code && c != 'e'.code && c != 'i'.code && c != 'o'.code && c != 'u'.code) {
                filtered.add(c)
            }
        }
        return withoutDoubles(IntArray(filtered.size) { filtered[it] })
    }

    /** 18 letter and phonetic clues, each rounded half-to-even to 3 decimals. */
    fun letterClues(before: IntArray, heard: IntArray, word: IntArray): DoubleArray {
        val plainHeard = plain(heard)
        val plainWord = plain(word)
        val a = plainHeard.filterNotSpace()
        val b = plainWord.filterNotSpace()
        val soundA = soundFromPlain(plainHeard)
        val soundB = soundFromPlain(plainWord)
        val bonesA = bonesFromSound(soundA)
        val bonesB = bonesFromSound(soundB)
        val pairsA = bigrams(soundA)
        val pairsB = bigrams(soundB)
        var intersection = 0
        for (p in pairsA) if (p in pairsB) intersection++
        val union = pairsA.size + pairsB.size - intersection
        var lastBefore = -1
        for (i in before.lastIndex downTo 0) {
            if (!PythonText.isSpace(before[i])) {
                lastBefore = before[i]
                break
            }
        }
        var internalUpperOrDigit = false
        for (i in 1 until word.size) {
            if (Character.isUpperCase(word[i])) {
                internalUpperOrDigit = true
                break
            }
        }
        if (!internalUpperOrDigit) {
            for (cp in word) {
                if (PythonText.isDecimalOrDigit(cp)) {
                    internalUpperOrDigit = true
                    break
                }
            }
        }
        val firstEq = (a.isEmpty() && b.isEmpty()) || (a.isNotEmpty() && b.isNotEmpty() && a[0] == b[0])
        val firstBoneEq = (bonesA.isEmpty() && bonesB.isEmpty()) ||
            (bonesA.isNotEmpty() && bonesB.isNotEmpty() && bonesA[0] == bonesB[0])
        val lastEq = (a.isEmpty() && b.isEmpty()) ||
            (a.isNotEmpty() && b.isNotEmpty() && a[a.lastIndex] == b[b.lastIndex])
        val raw = doubleArrayOf(
            PythonText.ratio(soundA, soundB),
            flag(bonesA.contentEquals(bonesB)),
            PythonText.ratio(bonesA, bonesB),
            PythonText.ratio(a, b),
            intersection.toDouble() / maxOf(1, union).toDouble(),
            flag(firstEq),
            flag(firstBoneEq),
            minOf(a.size, 20).toDouble() / 20.0,
            minOf(b.size, 20).toDouble() / 20.0,
            minOf(PythonText.words(heard).size, 4).toDouble() / 4.0,
            minOf(PythonText.words(word).size, 4).toDouble() / 4.0,
            flag(a.contentEquals(b)),
            flag(heard.isNotEmpty() && Character.isUpperCase(heard[0])),
            flag(word.isNotEmpty() && Character.isUpperCase(word[0])),
            flag(internalUpperOrDigit),
            flag(lastBefore == -1 || lastBefore == '.'.code || lastBefore == '!'.code || lastBefore == '?'.code),
            flag(a.isNotEmpty() && b.isNotEmpty() && (a.startsWith(b) || b.startsWith(a))),
            flag(lastEq),
        )
        for (i in raw.indices) raw[i] = PythonText.round(raw[i], 3)
        return raw
    }

    /** 5 word-frequency clues over Python `\w+` tokens looked up in [table]. */
    fun wordClues(heard: IntArray, word: IntArray, table: WordTable): DoubleArray {
        val h = wordSteps(heard, table)
        val w = wordSteps(word, table)
        val hMin = h.min()
        val hMax = h.max()
        val wMin = w.min()
        val wMax = w.max()
        return doubleArrayOf(
            hMin.toDouble() / 16.0,
            hMax.toDouble() / 16.0,
            wMin.toDouble() / 16.0,
            wMax.toDouble() / 16.0,
            flag(hMin >= 7),
        )
    }

    /** 6 Unigram piece-score clues over lowercase `heard` and `word`, rounded to 4 decimals. */
    fun pieceClues(heardIds: IntArray, wordIds: IntArray, score: (Int) -> Double): DoubleArray {
        val out = DoubleArray(6)
        val inputs = arrayOf(heardIds, wordIds)
        for (g in 0..1) {
            val ids = inputs[g]
            var sum = 0.0
            var min = Double.POSITIVE_INFINITY
            val len: Int
            if (ids.isEmpty()) {
                sum = -20.0
                min = -20.0
                len = 1
            } else {
                for (id in ids) {
                    val s = score(id)
                    sum += s
                    if (s < min) min = s
                }
                len = ids.size
            }
            out[g * 3] = PythonText.round(maxOf(sum, -60.0) / -60.0, 4)
            out[g * 3 + 1] = PythonText.round(maxOf(min, -20.0) / -20.0, 4)
            out[g * 3 + 2] = PythonText.round(minOf(len, 8).toDouble() / 8.0, 4)
        }
        return out
    }

    private fun wordSteps(text: IntArray, table: WordTable): IntArray {
        val lowered = PythonText.lower(text)
        val out = ArrayList<Int>()
        var i = 0
        while (i < lowered.size) {
            while (i < lowered.size && !isWordChar(lowered[i])) i++
            val start = i
            while (i < lowered.size && isWordChar(lowered[i])) i++
            if (i > start) out.add(table.steps(String(lowered, start, i - start)))
        }
        return if (out.isEmpty()) intArrayOf(0) else IntArray(out.size) { out[it] }
    }

    private fun isWordChar(cp: Int): Boolean = PythonText.isAlphanumeric(cp) || cp == '_'.code

    private fun withoutDoubles(text: IntArray): IntArray {
        val out = ArrayList<Int>(text.size)
        var prev = Int.MIN_VALUE
        for (cp in text) {
            if (cp != prev) {
                out.add(cp)
                prev = cp
            }
        }
        return IntArray(out.size) { out[it] }
    }

    private fun replaceAll(src: IntArray, target: IntArray, repl: IntArray): IntArray {
        val out = ArrayList<Int>(src.size)
        var i = 0
        while (i < src.size) {
            var match = i + target.size <= src.size
            if (match) {
                for (k in target.indices) {
                    if (src[i + k] != target[k]) {
                        match = false
                        break
                    }
                }
            }
            if (match) {
                for (r in repl) out.add(r)
                i += target.size
            } else {
                out.add(src[i++])
            }
        }
        return IntArray(out.size) { out[it] }
    }

    private fun bigrams(text: IntArray): HashSet<Long> {
        val set = HashSet<Long>(text.size + 2)
        var prev = '#'.code
        for (cp in text) {
            set.add((prev.toLong() shl 32) or (cp.toLong() and 0xFFFF_FFFFL))
            prev = cp
        }
        set.add((prev.toLong() shl 32) or ('#'.code.toLong() and 0xFFFF_FFFFL))
        return set
    }

    private fun IntArray.filterNotSpace(): IntArray {
        var count = 0
        for (cp in this) if (cp != ' '.code) count++
        val out = IntArray(count)
        var j = 0
        for (cp in this) if (cp != ' '.code) out[j++] = cp
        return out
    }

    private fun IntArray.startsWith(prefix: IntArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) if (this[i] != prefix[i]) return false
        return true
    }

    private fun flag(value: Boolean): Double = if (value) 1.0 else 0.0
}
