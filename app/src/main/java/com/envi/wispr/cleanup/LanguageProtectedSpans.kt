package com.envi.wispr.cleanup

import java.util.Locale

/** Half-open UTF-16 range `[start, end)` into a [LanguageTextSnapshot]. */
internal data class Utf16Range(val start: Int, val end: Int) {
    val length: Int get() = end - start
    val isEmpty: Boolean get() = start >= end

    fun intersects(other: Utf16Range): Boolean = start < other.end && other.start < end
    fun contains(other: Utf16Range): Boolean = start <= other.start && other.end <= end
}

internal data class LanguageProtectedSpan(
    val range: Utf16Range,
    val kind: Kind,
) {
    enum class Kind {
        NUMBER,
        ADDRESS,
        MONEY,
        MEASUREMENT,
    }
}

/**
 * Finds already-written spans (numbers, addresses, money, measurements) in one immutable snapshot
 * so language passes never corrupt written text (#1677), ported from macOS `LanguageProtectedSpans.swift`.
 */
internal object LanguageProtectedSpans {
    internal data class Chunk(
        val range: Utf16Range,
        val text: String,
        val hasDecimalDigit: Boolean,
        val gapAfterIsHorizontal: Boolean,
    )

    internal data class SplitWord(
        val leading: String,
        val core: String,
        val trailing: String,
        val leadingUtf16: Int,
        val trailingUtf16: Int,
    )

    const val DEFAULT_OPENING_PUNCTUATION = "([{\"'«„“‘"
    const val DEFAULT_CLOSING_PUNCTUATION = ".,;:!?)]}\"'»”’“‘"

    private val currencies: Set<String> = setOf(
        "€", "$", "£", "¥", "₹", "₽", "₩", "₺", "₪", "₫", "฿", "eur", "usd", "gbp", "chf", "jpy",
        "cny", "inr", "euro", "euros", "dollar", "cent", "franken", "rappen", "pfund",
        "brl", "mxn", "ars", "cop", "clp", "dollars", "dólar", "dólares", "dollaro", "dollari",
        "real", "reais", "peso", "pesos", "franc", "francs", "franchi", "livre", "livres",
        "libra", "libras", "sterline", "centime", "centimes", "céntimo", "céntimos", "centesimi",
        "centavo", "centavos", "cêntimo", "cêntimos",
        "pln", "zł", "złoty", "złote", "złotych", "grosz", "grosze", "groszy",
        "sek", "kr", "krona", "kronor", "öre", "uah", "грн", "₴", "гривня", "гривні", "гривень",
        "копійка", "копійки", "копійок",
    )

    private val temperatureAndPercentUnits: Set<String> = buildSet {
        addAll(listOf("‰", "°", "°c", "°f", "grad"))
        for ((word, symbol) in LanguageNumberData.GermanNumberStyle.unitSymbols) {
            add(LanguageNumberGrammar.fold(word))
            add(LanguageNumberGrammar.fold(symbol))
        }
    }

    private val otherUnits: Set<String> = setOf(
        "uhr", "km", "m", "cm", "mm", "kg", "g", "mg",
        "t", "l", "ml", "h", "min", "s", "ms", "sek", "std", "kb", "mb", "gb", "tb", "hz", "khz",
        "mhz", "ghz", "w", "kw", "kwh", "v", "meter", "kilometer", "zentimeter", "millimeter",
        "kilogramm", "gramm", "liter", "minute", "minuten", "sekunde", "sekunden", "stunde",
        "stunden", "tag", "tage", "tagen", "woche", "wochen", "monat", "monate", "monaten", "jahr",
        "jahre", "jahren",
        "minutes", "minuto", "minutos", "minuti", "seconde", "secondes", "segundo", "segundos",
        "secondo", "secondi",
        "minuut", "seconden", "uren", "dag", "dagen", "week", "weken", "maand", "maanden", "jaar",
        "jaren",
    )

    private val units: Set<String> = temperatureAndPercentUnits + otherUnits

    fun collect(snapshot: LanguageTextSnapshot): List<LanguageProtectedSpan> {
        val chunks = snapshot.chunks
        val kinds = arrayOfNulls<LanguageProtectedSpan.Kind>(chunks.size)
        for (i in chunks.indices) {
            val chunk = chunks[i]
            if (isAddress(chunk.text)) {
                kinds[i] = LanguageProtectedSpan.Kind.ADDRESS
            } else if (chunk.hasDecimalDigit) {
                kinds[i] = LanguageProtectedSpan.Kind.NUMBER
            }
        }
        for (i in chunks.indices) {
            if (kinds[i] != LanguageProtectedSpan.Kind.NUMBER) continue
            if (i + 1 < chunks.size && kinds[i + 1] == null && chunks[i].gapAfterIsHorizontal) {
                val word = core(chunks[i + 1].text)
                if (word in currencies) {
                    kinds[i + 1] = LanguageProtectedSpan.Kind.MONEY
                } else if (word in units) {
                    kinds[i + 1] = LanguageProtectedSpan.Kind.MEASUREMENT
                }
            }
            if (i > 0 && kinds[i - 1] == null && chunks[i - 1].gapAfterIsHorizontal &&
                core(chunks[i - 1].text) in currencies
            ) {
                kinds[i - 1] = LanguageProtectedSpan.Kind.MONEY
            }
        }
        return buildList {
            for (i in chunks.indices) {
                val kind = kinds[i] ?: continue
                add(LanguageProtectedSpan(chunks[i].range, kind))
            }
        }
    }

    fun firstIntersecting(range: Utf16Range, spans: List<LanguageProtectedSpan>): LanguageProtectedSpan? =
        spans.firstOrNull { it.range.intersects(range) }

    fun chunks(text: String): List<Chunk> {
        val result = ArrayList<Chunk>()
        var i = 0
        var start = -1
        var digit = false
        var sawLineBreak = false

        fun close(end: Int) {
            if (start < 0) return
            result += Chunk(
                range = Utf16Range(start, end),
                text = text.substring(start, end),
                hasDecimalDigit = digit,
                gapAfterIsHorizontal = true,
            )
            start = -1
            digit = false
            sawLineBreak = false
        }

        while (i < text.length) {
            val cp = text.codePointAt(i)
            val step = Character.charCount(cp)
            if (isUnicodeWhiteSpace(cp)) {
                close(i)
                if (isLineBreak(cp) && result.isNotEmpty()) sawLineBreak = true
            } else {
                if (start < 0) {
                    start = i
                    if (sawLineBreak) {
                        val last = result.lastIndex
                        result[last] = result[last].copy(gapAfterIsHorizontal = false)
                    }
                    sawLineBreak = false
                }
                if (isDecimalDigit(cp)) digit = true
            }
            i += step
        }
        close(text.length)
        return result
    }

    fun splitEdgePunctuation(
        text: String,
        openingChars: String = DEFAULT_OPENING_PUNCTUATION,
        closingChars: String = DEFAULT_CLOSING_PUNCTUATION,
    ): SplitWord {
        var lead = 0
        while (lead < text.length) {
            val cp = text.codePointAt(lead)
            if (cp > 0xFFFF || cp.toChar() !in openingChars) break
            lead += Character.charCount(cp)
        }
        var end = text.length
        while (end > lead) {
            val cp = text.codePointBefore(end)
            if (cp > 0xFFFF || cp.toChar() !in closingChars) break
            end -= Character.charCount(cp)
        }
        return SplitWord(
            leading = text.substring(0, lead),
            core = text.substring(lead, end),
            trailing = text.substring(end),
            leadingUtf16 = lead,
            trailingUtf16 = text.length - end,
        )
    }

    fun isCurrencyUnit(chunk: String): Boolean = core(chunk) in currencies

    fun isMeasurementOrCurrencyUnit(chunk: String): Boolean {
        val word = core(chunk)
        return word in units || word in currencies
    }

    fun isTemperatureOrPercentUnit(chunk: String): Boolean = core(chunk) in temperatureAndPercentUnits

    internal fun isUnicodeWhiteSpace(cp: Int): Boolean =
        cp == 0x0020 || cp in 0x0009..0x000D || cp == 0x0085 || cp == 0x00A0 ||
            cp == 0x1680 || cp in 0x2000..0x200A || cp == 0x2028 || cp == 0x2029 ||
            cp == 0x202F || cp == 0x205F || cp == 0x3000

    internal fun isLineBreak(cp: Int): Boolean =
        cp == 0x0A || cp == 0x0B || cp == 0x0C || cp == 0x0D || cp == 0x85 || cp == 0x2028 || cp == 0x2029

    internal fun isDecimalDigit(cp: Int): Boolean =
        Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()

    internal fun isNumericCodePoint(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }

    private fun isAddress(chunk: String): Boolean {
        if ('@' in chunk || "://" in chunk) return true
        val lowered = chunk.lowercase(Locale.ROOT)
        if (lowered.startsWith("mailto:") || lowered.startsWith("www.")) return true
        return isDottedHost(chunk)
    }

    private fun isDottedHost(chunk: String): Boolean {
        var start = 0
        while (start < chunk.length) {
            val cp = chunk.codePointAt(start)
            if (Character.isLetter(cp) || isNumericCodePoint(cp)) break
            start += Character.charCount(cp)
        }
        var end = chunk.length
        while (end > start) {
            val cp = chunk.codePointBefore(end)
            if (Character.isLetter(cp) || isNumericCodePoint(cp)) break
            end -= Character.charCount(cp)
        }
        if (start >= end) return false
        val body = chunk.substring(start, end)
        val slashIdx = body.indexOf('/')
        val colonIdx = body.indexOf(':')
        val hostEnd = listOf(slashIdx, colonIdx).filter { it >= 0 }.minOrNull() ?: body.length
        val host = body.substring(0, hostEnd)
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { it.isEmpty() }) return false
        for (label in labels) {
            var i = 0
            while (i < label.length) {
                val cp = label.codePointAt(i)
                if (!Character.isLetter(cp) && !isNumericCodePoint(cp) && cp != '-'.code) return false
                i += Character.charCount(cp)
            }
        }
        val last = labels.last()
        if (last.codePointCount(0, last.length) < 2) return false
        val folded = last.lowercase(Locale.ROOT)
        val encodedLabel = folded.startsWith("xn--") && folded.length > 4 &&
            folded.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        if (encodedLabel) return true
        var i = 0
        while (i < last.length) {
            val cp = last.codePointAt(i)
            if (!Character.isLetter(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun core(chunk: String): String =
        splitEdgePunctuation(
            chunk.lowercase(Locale.ROOT),
            openingChars = DEFAULT_OPENING_PUNCTUATION,
            closingChars = ".,;:!?)]}\"'»“”’",
        ).core
}
