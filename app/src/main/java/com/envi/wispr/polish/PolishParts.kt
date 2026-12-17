package com.envi.wispr.polish

import com.envi.wispr.cleanup.PolishPipeline
import com.envi.wispr.cleanup.TextSafety
import java.text.BreakIterator
import java.util.Locale

/**
 * Long local polish in sentence-bounded parts inside one request's time budget (#641). Every word of the input is in
 * exactly one part, and a part that was refused or never run keeps its cleaned words, so nothing is dropped. Pure: the
 * caller owns the engine, the deadline and the log.
 */
internal object PolishParts {
    /** [separator] is the input's own whitespace after this part (empty where there was none). */
    data class Part(val text: String, val separator: String)

    sealed interface Answer {
        data class Accepted(val text: String) : Answer
        /** [why] names a rule and counts only, never words. */
        data class Refused(val why: String) : Answer
        data class Failed(val reason: PolishReason) : Answer
    }

    sealed interface Result {
        /** [timedOut]: a later part ran out of time, so the caller must not reuse the engine (#75). */
        data class Text(val text: String, val accepted: Int, val timedOut: Boolean = false) : Result
        data class Failed(val reason: PolishReason) : Result
    }

    /**
     * How text is cut, in characters. Text up to [whole] is one part. In longer text, sentences are packed up to [target];
     * [most] is the limit: a longer single sentence is cut between words.
     */
    data class Size(val whole: Int, val target: Int, val most: Int)

    /** Chosen per model on rented phones (#641). The output cap still leaves 888 tokens at 1,000 characters. */
    val S1_SIZE = Size(whole = 600, target = 600, most = 1_000)

    /**
     * Smaller: EG-1 Micro runs on the processor alone, where a slower phone has time for about 500 characters in all. Up to
     * that, one part is faster and keeps its paragraphs. A sentence up to 700 is never cut, because EG-1 Micro finishes a
     * sentence that was cut short with words of its own.
     */
    val EG1_SIZE = Size(whole = 500, target = 250, most = 700)

    /** A shorter part than this joins its neighbour where both fit in [Size.most]. */
    private const val MIN_CHARS = 100
    private const val FIT_MARGIN = 1.25

    private val correction = Regex(
        "^(?:(?:um+|uh+)[,\\s]+)?(?:sorry|actually|no|wait|i mean|scratch that|correction|rather|make that|instead|never ?mind|or rather)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val listLine = Regex("^\\s*(?:[-*•]|\\d+[.)])\\s")

    fun split(text: String, model: LocalPolishModel): List<Part> = split(
        text,
        when (model) {
            LocalPolishModel.S1_MINI -> S1_SIZE
            LocalPolishModel.EG1_MICRO -> EG1_SIZE
        },
    )

    fun split(text: String, size: Size): List<Part> {
        if (text.length <= size.whole) return listOf(Part(text, ""))
        val parts = mutableListOf<Part>()
        var start = 0
        var end = 0
        fun length(to: Int) = text.substring(start, to).trimEnd().length
        fun flush(at: Int) {
            if (at == start) return
            val slice = text.substring(start, at)
            val body = slice.trimEnd()
            parts += Part(body, slice.substring(body.length))
            start = at
            end = at
        }
        var previousSentenceStart = 0
        for (next in sentenceEnds(text)) {
            val sentenceStart = end
            val isCorrection = correction.containsMatchIn(text.substring(sentenceStart, next).trimStart())
            val staysWithPrevious = isCorrection || length(end) < MIN_CHARS || text.length - end < MIN_CHARS
            if (end > start && length(next) > if (staysWithPrevious) size.most else size.target) {
                // A correction takes the sentence it corrects along when the two fit in a part of their own.
                val keepPair = isCorrection && previousSentenceStart > start &&
                    text.substring(previousSentenceStart, next).trimEnd().length <= size.most
                flush(if (keepPair) previousSentenceStart else sentenceStart)
            }
            while (length(next) > size.most) flush(cut(text, start, size.most))
            end = next
            previousSentenceStart = sentenceStart
        }
        flush(text.length)
        return parts
    }

    /**
     * Runs the parts in order. The first always runs with the whole [budgetMs]; a later one runs only when this take's own
     * measured speed says it fits in what is left. If one still runs out of time, the parts already accepted are kept.
     */
    fun polish(
        parts: List<Part>,
        budgetMs: Long,
        nowMs: () -> Long,
        stop: () -> Boolean,
        progress: (accepted: Int) -> Unit,
        generate: (part: String, remainingMs: Long) -> Answer,
    ): Result {
        val startedAt = nowMs()
        val answers = arrayOfNulls<String>(parts.size)
        var accepted = 0
        var charsRun = 0
        var timedOut = false
        progress(0)
        for ((index, part) in parts.withIndex()) {
            // The pipeline already judged a whole take; a short leftover part is held to the same rule (#2).
            if (parts.size > 1 && PolishPipeline.tooShortForPolish(part.text)) continue
            val elapsed = nowMs() - startedAt
            val remaining = budgetMs - elapsed
            if (charsRun > 0 && (stop() || elapsed.toDouble() / charsRun * part.text.length * FIT_MARGIN > remaining)) break
            when (val answer = generate(part.text, remaining.coerceAtLeast(1L))) {
                is Answer.Accepted -> if (parts.size == 1 || !addsLoneListItem(part.text, answer.text)) {
                    answers[index] = answer.text; accepted++; progress(accepted)
                }
                is Answer.Refused -> Unit
                is Answer.Failed -> {
                    if (accepted == 0 || answer.reason != PolishReason.LOCAL_TIMEOUT) return Result.Failed(answer.reason)
                    timedOut = true
                    break
                }
            }
            charsRun += part.text.length
        }
        return if (accepted == 0) Result.Failed(PolishReason.OUTPUT_REJECTED) else Result.Text(join(parts, answers.asList()), accepted, timedOut)
    }

    /** Whether one answer may replace [part]. [end] is null when the engine reported nothing about how it stopped. */
    fun judge(part: String, answer: String, end: GenerationEnd?): Answer = when {
        answer.isBlank() -> Answer.Refused("blank output")
        end?.cutOff == true -> Answer.Refused("cut off at ${end.generatedTokens} tokens")
        else -> TextSafety.refusal(part, answer)?.let(Answer::Refused) ?: Answer.Accepted(answer)
    }

    /** A part sees "First," without the rest of the list, or a "first" that starts none, and answers with one bullet. */
    private fun addsLoneListItem(part: String, answer: String): Boolean =
        answer.lineSequence().count(listLine::containsMatchIn) == 1 && part.lineSequence().none(listLine::containsMatchIn)

    private fun join(parts: List<Part>, answers: List<String?>): String = buildString {
        for ((index, part) in parts.withIndex()) {
            val text = answers[index] ?: part.text
            append(text)
            if (index == parts.lastIndex) break
            val next = answers[index + 1] ?: parts[index + 1].text
            val besideList = listLine.containsMatchIn(text.substringAfterLast('\n')) || listLine.containsMatchIn(next.substringBefore('\n'))
            append(if (besideList && "\n\n" !in part.separator) "\n\n" else part.separator)
        }
    }

    private fun sentenceEnds(text: String): List<Int> {
        val breaks = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(text) }
        breaks.first()
        return generateSequence { breaks.next().takeIf { it != BreakIterator.DONE } }.toList()
    }

    /** Where to cut a sentence longer than [most]: after a space, else at a word boundary, else between characters. */
    private fun cut(text: String, start: Int, most: Int): Int {
        val limit = start + most
        val space = (limit - 1 downTo start + 1).firstOrNull { text[it].isWhitespace() }
        if (space != null) return space + 1
        for (breaks in listOf(BreakIterator.getWordInstance(Locale.ROOT), BreakIterator.getCharacterInstance(Locale.ROOT))) {
            breaks.setText(text)
            val at = breaks.preceding(limit + 1)
            if (at > start) return at
        }
        return limit
    }
}
