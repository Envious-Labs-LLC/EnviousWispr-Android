package com.envi.wispr.snippets

import java.io.InputStream

/** Import only the selected snippets. The current command word and existing entries belong to this phone. */
internal data class SnippetImport(
    val before: List<Snippet>,
    val candidates: List<Snippet>,
    val alreadySaved: List<Snippet>,
    val skippedLines: Int,
    val ambiguousInput: String? = null,
    val readAs: SnippetFormat = SnippetFormat.AUTO,
    /** Candidates that take the place of an untouched built-in example with the same trigger. */
    val replacesExample: Set<String> = emptySet(),
) {
    fun commit(current: SnippetLibrary, selected: Set<String>): SnippetLibrary {
        require(current.snippets == before) { "Your snippets changed. Review the import again." }
        val chosen = candidates.filter { it.id in selected }
        val words = chosen.mapTo(mutableSetOf()) { it.words }
        val kept = current.snippets.filterNot { it.isUneditedExample() && it.words in words }
        return current.copy(snippets = chosen + kept).also(SnippetTransfer::validateLibrary)
    }
}

internal enum class SnippetFormat { AUTO, LIST, CSV, JSON }
internal object SnippetTransfer {
    private const val TEXT_LIMIT = 16 * 1024 * 1024
    private const val EXPORT_LIMIT = 64 * 1024 * 1024
    private const val CANDIDATE_LIMIT = 5_000
    private val separators = Regex("\\t|=>|->|→|=")
    private val quotes = mapOf('"' to '"', '\'' to '\'', '“' to '”', '‘' to '’')

    private fun entrySize(item: Snippet): Int {
        val trigger = item.trigger.codePointCount(0, item.trigger.length)
        val body = item.expansion.codePointCount(0, item.expansion.length)
        require(item.words.isNotEmpty() && item.expansion.isNotBlank()) { "Enter a spoken trigger and text to insert." }
        require(trigger <= 512 && body <= 20_000) { "Use up to 512 characters for the trigger and 20,000 for the text." }
        return trigger + body
    }

    fun validateLibrary(library: SnippetLibrary) {
        require(library.snippets.size <= CANDIDATE_LIMIT) { "A snippet library can hold up to 5,000 entries." }
        require(library.snippets.sumOf(::entrySize) <= 4_000_000) { "This snippet library is too large." }
    }

    fun read(input: InputStream, format: SnippetFormat): String {
        val limit = if (format == SnippetFormat.JSON || format == SnippetFormat.AUTO) EXPORT_LIMIT else TEXT_LIMIT
        val bytes = input.readNBytes(limit + 1)
        require(bytes.size <= limit) { "This file is too large." }
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    }

    fun preview(input: String, format: SnippetFormat, current: SnippetLibrary): SnippetImport {
        val text = input.removePrefix("\uFEFF")
        val detected = if (format == SnippetFormat.AUTO) detect(text) else format
        val ambiguous = detected == SnippetFormat.AUTO
        val chosen = if (ambiguous) SnippetFormat.LIST else detected
        val limit = if (chosen == SnippetFormat.JSON) EXPORT_LIMIT else TEXT_LIMIT
        require(text.length <= limit && text.toByteArray().size <= limit) { "This file is too large." }
        val candidates = mutableListOf<Snippet>()
        val existing = mutableListOf<Snippet>()
        // An untouched built-in example never blocks the user's own snippet with the same trigger.
        val examples = current.snippets.filter { it.isUneditedExample() }.associate { it.words to it.expansion }
        val keys = current.snippets.filterNot { it.isUneditedExample() }.mapTo(mutableSetOf()) { it.words }
        var skipped = 0
        var scalars = 0
        fun row(trigger: String, expansion: String) {
            if (trigger.isBlank() || expansion.isBlank()) { skipped++; return }
            val item = newSnippet(trigger, expansion)
            scalars += entrySize(item)
            require(scalars <= 4_000_000) { "This snippet import is too large." }
            require(candidates.size + existing.size < CANDIDATE_LIMIT) { "Import up to 5,000 snippets at once." }
            // Text identical to an untouched example is already included; the example keeps its badge.
            if (examples[item.words] == item.expansion) existing += item
            else if (keys.add(item.words)) candidates += item else existing += item
        }
        when (chosen) {
            SnippetFormat.JSON -> backup(text).snippets.forEach { row(it.trigger, it.expansion) }
            SnippetFormat.CSV -> {
                var first = true
                var named: CsvHeader? = null
                scanCsv(text) { fields ->
                    if (first) {
                        first = false
                        named = csvHeader(fields)
                        if (named != null) return@scanCsv
                    }
                    val columns = named
                    val triggerAt = columns?.trigger ?: 0
                    val textAt = columns?.text ?: 1
                    val width = columns?.width ?: 2
                    when {
                        fields.size <= width -> row(fields.getOrNull(triggerAt).orEmpty(), fields.getOrNull(textAt).orEmpty())
                        // An unquoted comma in the last column belongs to the text, not to a new column.
                        textAt == width - 1 -> row(fields[triggerAt], fields.subList(textAt, fields.size).joinToString(","))
                        else -> skipped++
                    }
                }
            }
            SnippetFormat.LIST -> {
                var first = true
                for (line in text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
                    val pair = splitLine(line)
                    if (pair == null) skipped++
                    else if (!(first && header(pair.first, pair.second))) row(pair.first, pair.second.replace("\\n", "\n"))
                    first = false
                }
            }
            SnippetFormat.AUTO -> error("Format must be resolved before import")
        }
        require(candidates.isNotEmpty() || existing.isNotEmpty()) { "No snippets found. Use a trigger and text on each row." }
        val replaces = candidates.filter { it.words in examples.keys }.mapTo(mutableSetOf()) { it.id }
        return SnippetImport(current.snippets, candidates, existing, skipped, if (ambiguous) text else null, chosen, replaces)
    }

    private val triggerNames = setOf("trigger", "name", "snippet")
    private val textNames = setOf("text", "expansion")

    private fun header(left: String, right: String): Boolean =
        left.trim().lowercase() in triggerNames && right.trim().lowercase() in textNames

    private const val DAMAGED_BACKUP = "This looks like a snippet backup, but it is damaged or incomplete."
    private val backupKey = Regex("^\\s*\\{\\s*\"(version|keyword|snippets)\"\\s*:")

    private fun backup(text: String): SnippetLibrary =
        try { SnippetSerializer.decode(text) } catch (e: org.json.JSONException) { throw IllegalArgumentException(DAMAGED_BACKUP, e) }

    private class CsvHeader(val trigger: Int, val text: Int, val width: Int)

    /**
     * A first row naming a trigger column and a text column, in either order. Away from the first two
     * columns only the unmistakable names count, so a row such as "form fields,Name,Text" stays a snippet.
     */
    private fun csvHeader(fields: List<String>): CsvHeader? {
        val names = fields.map { it.trim().lowercase() }
        val trigger = names.indexOfFirst { it in triggerNames }
        val text = names.indexOfFirst { it in textNames }
        if (trigger < 0 || text < 0) return null
        val plain = setOf(trigger, text) == setOf(0, 1)
        val unmistakable = names[trigger] == "trigger" || names[text] == "expansion"
        return if (plain || unmistakable) CsvHeader(trigger, text, fields.size) else null
    }

    private fun detect(text: String): SnippetFormat {
        if (backupKey.containsMatchIn(text)) {
            require(runCatching { org.json.JSONObject(text) }.isSuccess) { DAMAGED_BACKUP }
            return SnippetFormat.JSON
        }
        if (text.trimStart().startsWith("{") && runCatching { org.json.JSONObject(text) }.isSuccess) return SnippetFormat.JSON
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
        val firstLine = lines.firstOrNull().orEmpty()
        val firstJoin = quotedJoin(firstLine)
        if (firstLine.startsWith('"') && firstJoin != null && firstJoin.value != ",") return SnippetFormat.LIST
        var ambiguous = false
        for (line in lines) {
            val leading = quotedJoin(line)
            if (line.startsWith('"') && (leading == null || leading.value == ",")) return SnippetFormat.CSV
            val quotedComma = line.indexOf(",\"")
            val explicit = separators.find(line)
            if (quotedComma >= 0 && (explicit == null || explicit.range.first >= quotedComma)) return SnippetFormat.CSV
            if (',' in line && explicit != null) ambiguous = true
        }
        var csvHeader = false
        try {
            scanCsv(firstLine) { record ->
                csvHeader = csvHeader(record) != null
            }
        } catch (_: IllegalArgumentException) {
            // An incomplete first line does not establish a CSV header.
        }
        if (csvHeader) return SnippetFormat.CSV
        return if (ambiguous) SnippetFormat.AUTO else SnippetFormat.LIST
    }

    private data class QuotedJoin(val triggerEnd: Int, val expansionStart: Int, val value: String)

    /** A delimiter immediately after the closing quote owns the split, even if the trigger contains one. */
    private fun quotedJoin(line: String): QuotedJoin? {
        val closer = quotes[line.firstOrNull()] ?: return null
        var offset = 1
        while (offset < line.length) {
            val close = line.indexOf(closer, offset)
            if (close < 0) return null
            if (line.getOrNull(close + 1) == closer) {
                offset = close + 2
                continue
            }
            var start = close + 1
            while (line.getOrNull(start) == ' ') start++
            val delimiter = listOf("=>", "->", "\t", "→", "=", ",", ":").firstOrNull {
                line.startsWith(it, start) && !(it == ":" && line.startsWith("://", start))
            } ?: return null
            return QuotedJoin(close + 1, start + delimiter.length, delimiter)
        }
        return null
    }

    private fun unquote(input: String): String {
        val s = input.trim()
        return if (s.length >= 2 && quotes[s.first()] == s.last()) s.substring(1, s.lastIndex) else s
    }

    /**
     * Each web address runs from its scheme to the next space. One pass over the line, so a long pasted
     * snippet costs nothing extra.
     */
    private fun webAddresses(line: String): List<IntRange> {
        val found = mutableListOf<IntRange>()
        var at = line.indexOf("://")
        while (at >= 0) {
            var start = at
            while (start > 0 && line[start - 1].let { it.isLetterOrDigit() || it in "+.-" }) start--
            var end = at + 3
            while (end < line.length && !line[end].isWhitespace()) end++
            // A trigger that is itself a web address ends at its separator ("https://a.b: home"); an address
            // after the trigger keeps every character, such as the = in "search: https://a.b/?q=".
            val trigger = start == 0 && end > at + 3 && line[end - 1] in ":,=" && line.substring(end).isNotBlank()
            val last = if (trigger) end - 2 else end - 1
            if (start < at) found += start..last
            at = line.indexOf("://", end)
        }
        return found
    }

    private fun splitLine(line: String): Pair<String, String>? {
        quotedJoin(line)?.let { return unquote(line.substring(0, it.triggerEnd)) to unquote(line.substring(it.expansionStart)) }
        // A web address keeps its own =, : and , characters: a separator inside one never splits the line.
        val urls = webAddresses(line)
        // A trigger that is a web address splits at the separator right after it; the rest is all text.
        urls.firstOrNull()?.takeIf { it.first == 0 && line.getOrNull(it.last + 1)?.let { c -> c in ":,=" } == true }?.let {
            return line.substring(0, it.last + 1) to unquote(line.substring(it.last + 2))
        }
        fun first(pattern: Regex) = pattern.findAll(line).firstOrNull { sep -> urls.none { sep.range.first in it } }
        // Between a comma and a colon the earlier one splits, so "signature: Best, Sam" keeps "Best, Sam".
        val sep = first(separators) ?: listOfNotNull(first(Regex(",")), first(Regex(":(?!//)"))).minByOrNull { it.range.first } ?: return null
        return unquote(line.substring(0, sep.range.first)) to unquote(line.substring(sep.range.last + 1))
    }

    private fun scanCsv(text: String, accept: (List<String>) -> Unit) {
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var closed = false
        var index = 0
        fun endField() { fields += field.toString(); field.clear(); closed = false }
        fun endRow() { endField(); accept(fields); fields.clear() }
        while (index < text.length) {
            val c = text[index++]
            if (quoted) {
                if (c != '"') field.append(c)
                else if (text.getOrNull(index) == '"') { field.append('"'); index++ }
                else { quoted = false; closed = true }
            } else when (c) {
                ',' -> endField()
                '\n', '\r' -> {
                    if (c == '\r' && text.getOrNull(index) == '\n') index++
                    if (field.isNotEmpty() || fields.isNotEmpty() || closed) endRow()
                }
                '"' -> { require(!closed) { "Invalid quoted CSV field." }; if (field.isEmpty()) quoted = true else field.append(c) }
                else -> { require(!closed) { "Unexpected text after a quoted CSV field." }; field.append(c) }
            }
        }
        require(!quoted) { "A quoted CSV field is unfinished." }
        if (field.isNotEmpty() || fields.isNotEmpty() || closed) endRow()
    }
}
