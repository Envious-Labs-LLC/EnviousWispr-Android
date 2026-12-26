package com.envi.wispr.dictionary

/**
 * Exact Kotlin port of `DictionaryJudgeInput.swift` / `scripts/dictionary-judge/reference.py`
 * (`dj-1`, #5673).
 *
 * Piece sequence (truncated to [LENGTH] = 96, padded with [PADDING] = 1 for ONNX):
 * `<s> left << heard >> right </s> word </s> h_e_a_r_d </s> w_o_r_d </s>`
 */
internal class DictionaryJudgeInput(
    /** Unpadded piece IDs, length in `0..96`. */
    val ids: IntArray,
    /** Half-open `[placeStart, placeEnd)` span of `heard` in [ids]. */
    val placeStart: Int,
    val placeEnd: Int,
    /** Half-open `[nameStart, nameEnd)` span of `word` in [ids]. */
    val nameStart: Int,
    val nameEnd: Int,
    /** Exact 29 numeric clues (`18` letter + `5` word + `6` piece). */
    val num: DoubleArray,
) {
    /**
     * Ready-to-feed ONNX Runtime tensor backing arrays for `a.onnx` / `b1.onnx`.
     * CRITICAL: `ids` is `LongArray` (`INT64 [1, 96]`), matching `onnx8.py` exports!
     */
    internal class OnnxTensors(
        val ids: LongArray,
        val mask: FloatArray,
        val place: FloatArray,
        val name: FloatArray,
        val num: FloatArray,
    )

    fun toOnnxTensors(): OnnxTensors {
        val paddedIds = LongArray(LENGTH) { PADDING.toLong() }
        val mask = FloatArray(LENGTH)
        val place = FloatArray(LENGTH)
        val name = FloatArray(LENGTH)
        for (i in ids.indices) {
            paddedIds[i] = ids[i].toLong()
            mask[i] = 1.0f
            if (i in placeStart until placeEnd) place[i] = 1.0f
            if (i in nameStart until nameEnd) name[i] = 1.0f
        }
        val numFloat = FloatArray(NUMBER_COUNT) { num[it].toFloat() }
        return OnnxTensors(paddedIds, mask, place, name, numFloat)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DictionaryJudgeInput) return false
        return ids.contentEquals(other.ids) &&
            placeStart == other.placeStart && placeEnd == other.placeEnd &&
            nameStart == other.nameStart && nameEnd == other.nameEnd &&
            num.contentEquals(other.num)
    }

    override fun hashCode(): Int {
        var h = ids.contentHashCode()
        h = 31 * h + placeStart
        h = 31 * h + placeEnd
        h = 31 * h + nameStart
        h = 31 * h + nameEnd
        h = 31 * h + num.contentHashCode()
        return h
    }

    companion object {
        const val LENGTH = 96
        const val NUMBER_COUNT = 18 + 5 + 6
        const val BEGIN = 0
        const val PADDING = 1
        const val END = 2
        private val OPENING = intArrayOf(4194, 13081) // " <<"
        private val CLOSING = intArrayOf(969, 2656, 6) // ">> "
        private const val CONTEXT_SCALARS = 600
        private const val WORD_PIECES = 24

        /** Shipped raw-logit cutoffs (`DictionaryJudge.swift:16-18`). Never softmax across heads. */
        const val LEARN_CUTOFF = 3.3652
        const val LEARN_WEAK_CUTOFF = 5.5
        const val MEANT_CUTOFF = 1.3311
        const val REVISION = "dj-1"

        /**
         * Builds the model input from code-point indices `[heardStartCp, heardEndCp)` within
         * `[contextStartCp, contextEndCp)` of [sentence].
         */
        fun build(
            sentence: String,
            heardStartCp: Int,
            heardEndCp: Int,
            word: String,
            tokenizer: UnigramTokenizer,
            words: WordTable,
            contextStartCp: Int = 0,
            contextEndCp: Int = -1,
        ): DictionaryJudgeInput {
            val allScalars = sentence.codePoints().toArray()
            val ctxEnd = if (contextEndCp < 0) allScalars.size else contextEndCp
            require(
                contextStartCp in 0..heardStartCp &&
                    heardStartCp <= heardEndCp &&
                    heardEndCp <= ctxEnd &&
                    ctxEnd <= allScalars.size,
            ) {
                "Invalid code-point span: ctx=[$contextStartCp,$ctxEnd) heard=[$heardStartCp,$heardEndCp) len=${allScalars.size}"
            }
            val before = allScalars.copyOfRange(contextStartCp, heardStartCp)
            val heardText = allScalars.copyOfRange(heardStartCp, heardEndCp)
            val after = allScalars.copyOfRange(heardEndCp, ctxEnd)
            val wordScalars = word.codePoints().toArray()

            fun pieces(scalars: IntArray, from: Int = 0, to: Int = scalars.size): IntArray =
                if (from >= to) {
                    IntArray(0)
                } else {
                    tokenizer.encodePieces(String(scalars, from, to - from), splitsOnlyAtSpaces = true)
                }

            fun spelled(scalars: IntArray): IntArray {
                val limit = minOf(WORD_PIECES, scalars.size)
                if (limit == 0) return IntArray(0)
                val sb = StringBuilder(limit * 2)
                for (i in 0 until limit) {
                    if (i > 0) sb.append(' ')
                    val cp = if (scalars[i] == ' '.code) '_'.code else scalars[i]
                    sb.appendCodePoint(cp)
                }
                return tokenizer.encodePieces(sb.toString(), splitsOnlyAtSpaces = true)
            }

            var leftEnd = before.size
            while (leftEnd > 0 && PythonText.isSpace(before[leftEnd - 1])) leftEnd--
            val leftStart = maxOf(0, leftEnd - CONTEXT_SCALARS)
            var left = pieces(before, leftStart, leftEnd)

            var rightStart = 0
            while (rightStart < after.size && PythonText.isSpace(after[rightStart])) rightStart++
            val rightEnd = minOf(after.size, rightStart + CONTEXT_SCALARS)
            var right = pieces(after, rightStart, rightEnd)

            val heardAll = pieces(heardText)
            val heard = if (heardAll.size > WORD_PIECES) heardAll.copyOf(WORD_PIECES) else heardAll
            val shownAll = pieces(wordScalars)
            val shown = if (shownAll.size > WORD_PIECES) shownAll.copyOf(WORD_PIECES) else shownAll

            val spHeard = spelled(heardText)
            val spWord = spelled(wordScalars)
            var letters = IntArray(spHeard.size + 1 + spWord.size + 1).also { out ->
                spHeard.copyInto(out)
                out[spHeard.size] = END
                spWord.copyInto(out, destinationOffset = spHeard.size + 1)
                out[out.lastIndex] = END
            }

            var room = LENGTH - 3 - OPENING.size - CLOSING.size - heard.size - shown.size - letters.size
            if (room < 0) {
                letters = letters.copyOf(maxOf(0, letters.size + room))
                room = 0
            }
            if (left.size + right.size > room) {
                val kept = minOf(left.size, maxOf(room / 2, room - right.size))
                left = left.copyOfRange(left.size - kept, left.size)
                right = right.copyOf(room - kept)
            }

            val totalUnclipped = 1 + left.size + OPENING.size + heard.size + CLOSING.size +
                right.size + 1 + shown.size + 1 + letters.size
            val assembled = IntArray(totalUnclipped)
            var pos = 0
            assembled[pos++] = BEGIN
            left.copyInto(assembled, pos); pos += left.size
            OPENING.copyInto(assembled, pos); pos += OPENING.size
            val placeStart = pos
            heard.copyInto(assembled, pos); pos += heard.size
            val placeEnd = pos
            CLOSING.copyInto(assembled, pos); pos += CLOSING.size
            right.copyInto(assembled, pos); pos += right.size
            assembled[pos++] = END
            val nameStart = pos
            shown.copyInto(assembled, pos); pos += shown.size
            val nameEnd = pos
            assembled[pos++] = END
            letters.copyInto(assembled, pos)
            val ids = if (assembled.size > LENGTH) assembled.copyOf(LENGTH) else assembled

            val letterNums = DictionaryClues.letterClues(before, heardText, wordScalars)
            val wordNums = DictionaryClues.wordClues(heardText, wordScalars, words)
            val pieceNums = DictionaryClues.pieceClues(
                heardIds = pieces(PythonText.lower(heardText)),
                wordIds = pieces(PythonText.lower(wordScalars)),
                score = tokenizer::score,
            )
            val num = DoubleArray(NUMBER_COUNT).also { out ->
                letterNums.copyInto(out, 0)
                wordNums.copyInto(out, 18)
                pieceNums.copyInto(out, 23)
            }
            return DictionaryJudgeInput(ids, placeStart, placeEnd, nameStart, nameEnd, num)
        }

        /** Convenience bridge for Android callers holding UTF-16 `String` offsets (`IntRange`). */
        fun buildFromUtf16(
            sentence: String,
            heardStartUtf16: Int,
            heardEndUtf16: Int,
            word: String,
            tokenizer: UnigramTokenizer,
            words: WordTable,
            contextStartUtf16: Int = 0,
            contextEndUtf16: Int = sentence.length,
        ): DictionaryJudgeInput {
            require(
                contextStartUtf16 in 0..heardStartUtf16 &&
                    heardStartUtf16 <= heardEndUtf16 &&
                    heardEndUtf16 <= contextEndUtf16 &&
                    contextEndUtf16 <= sentence.length,
            ) {
                "Invalid UTF-16 span: ctx=[$contextStartUtf16,$contextEndUtf16) heard=[$heardStartUtf16,$heardEndUtf16) len=${sentence.length}"
            }
            require(
                !isMidSurrogate(sentence, contextStartUtf16) &&
                    !isMidSurrogate(sentence, heardStartUtf16) &&
                    !isMidSurrogate(sentence, heardEndUtf16) &&
                    !isMidSurrogate(sentence, contextEndUtf16),
            ) {
                "UTF-16 index splits a surrogate pair"
            }
            return build(
                sentence = sentence,
                heardStartCp = sentence.codePointCount(0, heardStartUtf16),
                heardEndCp = sentence.codePointCount(0, heardEndUtf16),
                word = word,
                tokenizer = tokenizer,
                words = words,
                contextStartCp = sentence.codePointCount(0, contextStartUtf16),
                contextEndCp = sentence.codePointCount(0, contextEndUtf16),
            )
        }

        private fun isMidSurrogate(text: String, index: Int): Boolean =
            index in 1 until text.length &&
                Character.isLowSurrogate(text[index]) &&
                Character.isHighSurrogate(text[index - 1])
    }
}
