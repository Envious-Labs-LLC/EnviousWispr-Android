package com.envi.wispr.cleanup

import java.text.Normalizer
import java.util.Locale

/**
 * Other-language full-name (#5632), ready-dotted "at"/"ät" (#5620), and lost-at-sign (#5643)
 * email passes for the non-English route, matching macOS `neutralSubset` (`b60e49a3be1d`).
 */
internal object NeutralJoinedAddresses {
    private const val KEPT_NAME_MARK = "\u0001"
    private const val LONGEST_ADDRESS = 254

    private val pairs = CleanupReferenceTables.addressWordPairs
    private val atAlt = SpokenIdentifiers.alt(pairs.keys)
    private val dotAlt = SpokenIdentifiers.alt(pairs.values.flatten().toSet())
    private val neutralAddressDotAlt = NeutralLinks.guardedDotAlt(pairs.values.flatten().toSet())
    private val uLabel = "[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}_-]*(?<![_-])"
    private val neutralEmailTlds =
        setOf("com", "org", "io", "co", "dev", "me", "net", "edu", "gov") +
            CleanupReferenceTables.countryCodeTLDs + setOf("br", "it", "ру")
    val neutralDottedTldAlt = SpokenIdentifiers.alt(neutralEmailTlds + CleanupReferenceTables.joinedAddressEndings)
    private val joinedEndingsAlt = CleanupReferenceTables.joinedAddressEndings.joinToString("|")
    private val combiningMarks = Regex("\\p{Mn}+")
    private val previousWordTrim = setOf('.', ',', ';', ':', '!', '?', '"', '(', ')', '\u201C', '\u201D')
    private val longAtWords = pairs.keys.filter { it.length > 2 }

    private val fullNameWord = "\\p{L}[\\p{L}\\p{M}]*(?:['\u2019-]\\p{L}[\\p{L}\\p{M}]*)*"
    private val fullNamePattern = cleaningRegex(
        "(?<![\\p{L}\\p{M}\\p{N}_.@+'\u2019/-])(?<first>$fullNameWord)(?:(?<=[^\\p{L}\\p{M}]\\p{L})\\.)?\\s+(?<last>$fullNameWord)(?<beforeComma>,)?\\s+(?<atw>at(?:\\s+the\\s+rate(?:\\s+of)?)?|$atAlt)(?<comma>,)?\\s+(?<host>(?:$uLabel(?:\\.|\\s+(?:$dotAlt)\\s+)){1,6}(?<tld>$neutralDottedTldAlt))(?![\\p{L}\\p{M}\\p{N}_@-]|\\.[\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE,
    )
    private val neutralJoinedPattern = cleaningRegex(
        "(?<![\\p{L}\\p{M}\\p{N}_.@+'\u2019/-])(?<name>$uLabel(?:(?:\\.|\\s+$neutralAddressDotAlt\\s+)$uLabel){0,5})\\s+(?<atw>at|ät)\\s+(?<host>(?:$uLabel\\.)+(?:$joinedEndingsAlt))(?![\\p{L}\\p{M}\\p{N}_@-]|\\.[\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE,
    )
    private val lostAtPattern = cleaningRegex(
        "(?<![\\p{L}\\p{M}\\p{N}_.@+/:'\u2019\\\\-])$uLabel(?:\\.$uLabel){0,4}\\.(?:$neutralDottedTldAlt)(?![\\p{L}\\p{M}\\p{N}_@-]|\\.[\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE,
    )
    private val germanCuePattern = cleaningRegex(
        "(?<![\\p{L}\\p{N}])(?:an|unter|(?:(?:e-?mail|mail)(?:-?adresse)?|adresse)(?:\\s+(?:ist|lautet))?)\\s*:?\\s*\\z",
        RegexOption.IGNORE_CASE,
    )
    private val hostTailRefusal = cleaningRegex(
        "\\A(?:/|[?#:]\\w|['\u2019]\\w|\\s+slash\\s+\\w|\\s+(?:dot|underscore)\\s+\\w)",
    )
    private val furtherSpokenLabelPattern = cleaningRegex(
        "^\\s+(?:$dotAlt)\\s+[\\p{L}\\p{N}]",
        RegexOption.IGNORE_CASE,
    )
    private val spokenSlashAfterAddressPattern = cleaningRegex(
        "^\\s+(?:${SpokenIdentifiers.alt(NeutralLinks.allSlashWords)})\\s*[\\p{L}\\p{N}]|^\\s*/\\s*[\\p{L}\\p{N}]",
        RegexOption.IGNORE_CASE,
    )
    private val spokenDotPattern = cleaningRegex("\\s+($dotAlt)(?=\\s)", RegexOption.IGNORE_CASE)
    private val spokenDotSeparator = cleaningRegex("\\s+(?:$dotAlt)\\s+", RegexOption.IGNORE_CASE)
    private val neutralDotSeparator = cleaningRegex("\\s+$neutralAddressDotAlt\\s+", RegexOption.IGNORE_CASE)
    private val startsAfterDotPattern = cleaningRegex("(?:(?:^|\\s)(?:$dotAlt)\\s+|\\.)$", RegexOption.IGNORE_CASE)
    private val neutralDashAlt = SpokenIdentifiers.alt(CleanupReferenceTables.neutralDashWords)
    private val startsAfterDashPattern = cleaningRegex(
        "(?:^|\\s)(?:$neutralDashAlt|${SpokenIdentifiers.alt(CleanupReferenceTables.neutralUnderscoreWords)}|${SpokenIdentifiers.alt(CleanupReferenceTables.neutralPlusWords)})\\s+$",
        RegexOption.IGNORE_CASE,
    )
    private val lettersThenDigits = cleaningRegex("\\A\\p{L}+\\d{1,4}\\z")
    private val anyWordChar = cleaningRegex("[\\p{L}\\p{N}]")
    private val versionOrClockName = cleaningRegex("\\A(?:v?\\d+(?:\\.\\d+)*|(?:[a-z]\\.)+[a-z])\\z")

    private val nonEnglishEmailCuePattern: Regex
    private val emailCuePattern: Regex

    init {
        val between = "(?:\\s+[^\\s.!?;:]+)"
        val romanceAndSlavicWriteTo = listOf(
            "(?:escr[ií]b|escrev|escrit|scriv|[ée]cri|mand|env[ií](?!ron)|envo[iy]|invi[ao])\\p{L}*(?:-\\p{L}+)*$between{0,5}?\\s+(?:a|al|ao|para|à|ad)",
            "(?:(?:na|od)?pis|wyśl|wysł|wysył|prześl)\\p{L}*$between{0,5}?\\s+(?:na|do)(?:\\s+adres)?",
        )
        val nonEnglishWriteTo = romanceAndSlavicWriteTo + listOf(
            "(?:schreib|schick)\\p{L}*$between{0,5}?\\s+an",
            "(?:schrij[fv]|stuur|stur)\\p{L}*$between{0,5}?\\s+(?:naar|aan)",
        )
        val allWriteTo = romanceAndSlavicWriteTo + listOf(
            "(?:schreib|schick|send|mail)\\p{L}*$between{0,5}?\\s+an",
            "(?:mail|schrij[fv]|stuur|stur)\\p{L}*$between{0,5}?\\s+(?:naar|aan)",
        )
        val nonEnglishEmailIs =
            "[\\p{L}'\u2019-]*(?:correo|courriel|mejl)[\\p{L}-]*(?:$between{0,4}?\\s+(?:es|é|è|est|ist|is|to|jest|lautet))?" +
                "|[\\p{L}'\u2019-]*mail[\\p{L}-]*$between{0,4}?\\s+(?:es|é|è|est|ist|to|jest|lautet)"
        val emailIs =
            "[\\p{L}'\u2019-]*(?:mail|correo|courriel|mejl)[\\p{L}-]*(?:$between{0,4}?\\s+(?:es|é|è|est|ist|is|to|jest|lautet))?"
        nonEnglishEmailCuePattern =
            cleaningRegex("(?<![\\p{L}\\p{N}-])(?:${(nonEnglishWriteTo + nonEnglishEmailIs).joinToString("|")})\\s*:?\\s*\\z", RegexOption.IGNORE_CASE)
        emailCuePattern =
            cleaningRegex("(?<![\\p{L}\\p{N}-])(?:${(allWriteTo + emailIs).joinToString("|")})\\s*:?\\s*\\z", RegexOption.IGNORE_CASE)
    }

    private val englishCuePattern = cleaningRegex(
        "(?<![\\p{L}\\p{N}])(?:e-?mail(?:\\s+(?:me|to))?|write\\s+to|(?:my|the)\\s+e-?mail\\s+is)\\s*:?\\s*\\z",
        RegexOption.IGNORE_CASE,
    )
    private val verbAfterAddressPattern = cleaningRegex(
        "\\A(?:\\s+[^\\s.!?;:]+){0,3}?\\s+(?:schreib|schick|send|mail|schrijv|stur)\\p{L}*",
        RegexOption.IGNORE_CASE,
    )
    private val websiteWordPattern = cleaningRegex(
        "(?<!\\p{L})(?:sit(?:e|es|io|o)|web\\p{L}*|p[áa]gin\\p{L}*|\\p{L}*seite|page|stron\\p{L}*|url|liens?|enlace|link)(?!\\p{L})",
        RegexOption.IGNORE_CASE,
    )
    private val anNaarAanBefore = cleaningRegex("(?<!\\p{L})(?:an|naar|aan)\\s+\\z", RegexOption.IGNORE_CASE)
    private val spokenLinkBeforePattern = cleaningRegex(
        "(?<![\\p{L}\\p{N}])(?:https?|${SpokenIdentifiers.alt(listOf("slash") + NeutralLinks.allSlashWords)}),?\\s+\\z",
        RegexOption.IGNORE_CASE,
    )

    private fun firstNames(): Set<String> = CleanupResources.firstNames.orEmpty()

    // MARK: - Shared checks used across neutral address passes

    fun startsAfterSpokenDot(text: String, start: Int): Boolean {
        val from = maxOf(0, start - 32)
        return startsAfterDotPattern.containsMatchIn(text.substring(from, start))
    }

    fun startsAfterSpokenDash(text: String, start: Int): Boolean {
        val from = maxOf(0, start - 32)
        return startsAfterDashPattern.containsMatchIn(text.substring(from, start))
    }

    fun hasFurtherSpokenLabel(text: String, end: Int): Boolean {
        val to = minOf(text.length, end + 48)
        return furtherSpokenLabelPattern.containsMatchIn(text.substring(end, to))
    }

    fun neutralEmailFollowedBySlash(text: String, end: Int): Boolean {
        val to = minOf(text.length, end + 40)
        return spokenSlashAfterAddressPattern.containsMatchIn(text.substring(end, to))
    }

    fun refusesJoinedHost(host: String, tail: String): Boolean {
        val first = host.lowercase(Locale.ROOT).substringBefore('.')
        return first == "www" || first.startsWith("therate") || hostTailRefusal.containsMatchIn(tail)
    }

    fun refusesNeutralJoinedHost(host: String, text: String, end: Int): Boolean {
        val tail = text.substring(end, minOf(text.length, end + 30))
        return refusesJoinedHost(host, tail) || neutralEmailFollowedBySlash(text, end) || hasFurtherSpokenLabel(text, end)
    }

    /**
     * Single shared boundary guard for every neutral email pass (including saved-address overrides):
     * never rewrite inside a written URL span, never consume the suffix of a dotted/dashed/underscored/
     * plus-tagged mailbox, and never rewrite a refused host shape.
     */
    fun refusesNeutralCandidate(
        text: String,
        start: Int,
        end: Int,
        urlSpans: List<IntRange>,
        host: String? = null,
    ): Boolean {
        if (urlSpans.any { start <= it.last && it.first < end }) return true
        if (startsAfterSpokenDot(text, start) || startsAfterSpokenDash(text, start)) return true
        if (host != null && refusesNeutralJoinedHost(host, text, end)) return true
        return false
    }

    fun joinsSavedAddress(
        name: String,
        host: String,
        saved: Set<String>,
        text: String,
        start: Int,
        end: Int,
        urlSpans: List<IntRange>,
    ): Boolean =
        saved.isNotEmpty() && "$name@$host".lowercase(Locale.ROOT) in saved &&
            !refusesNeutralCandidate(text, start, end, urlSpans, host)

    fun refusedNames(atWord: String): Set<String> = when (atWord) {
        "arroba" -> CleanupReferenceTables.spanishTalkWords + CleanupReferenceTables.portugueseTalkWords +
            CleanupReferenceTables.portugueseNameRefusedWords
        else -> CleanupReferenceTables.talkWordsByAtWord[atWord].orEmpty()
    }

    fun isRefusedLanguageName(labels: List<String>, atWord: String, dots: List<String>): Boolean {
        if (labels.size != 1) return false
        val name = labels[0].lowercase(Locale.ROOT)
        val lowerAt = atWord.lowercase(Locale.ROOT)
        if (lowerAt != "arroba") return name in CleanupReferenceTables.talkWordsByAtWord[lowerAt].orEmpty()
        if ("ponto" in dots) {
            return name in CleanupReferenceTables.portugueseNameRefusedWords ||
                name in CleanupReferenceTables.portugueseTalkWords
        }
        if (name in CleanupReferenceTables.spanishTalkWords) return true
        if ("punto" in dots) return false
        return name in CleanupReferenceTables.portugueseTalkWords ||
            name in CleanupReferenceTables.portugueseNameRefusedWords
    }

    fun isAddressWord(word: String): Boolean {
        val lower = word.lowercase(Locale.ROOT)
        return ADDRESS_WORD_STEMS.any { it in lower }
    }

    fun germanCueStands(text: String, end: Int): Boolean {
        val from = maxOf(0, end - 40)
        return germanCuePattern.containsMatchIn(text.substring(from, end))
    }

    fun startsUppercase(text: String): Boolean =
        text.isNotEmpty() && Character.isUpperCase(text.codePointAt(0))

    fun isAllDigits(text: String): Boolean {
        if (text.isEmpty()) return false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!Character.isDigit(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    fun isFileOrVersionName(name: String): Boolean {
        val parts = name.split('.')
        if (parts.size > 1 && parts.last() in CleanupReferenceTables.nameRefusedSuffixes) return true
        return name.any { it.isDigit() || it == '.' } && versionOrClockName.matches(name)
    }

    fun joinsAlone(name: String, host: String, ordinary: Boolean): Boolean {
        if (name in CleanupReferenceTables.notMailboxWords || name in CleanupReferenceTables.webVerbs) return false
        return !ordinary || name in CleanupReferenceTables.mailboxWords ||
            name in CleanupReferenceTables.systemMailboxWords ||
            name in CleanupReferenceTables.departmentWords ||
            name in firstNames() ||
            host in CleanupReferenceTables.personalMailHosts
    }

    fun plainLetters(mailbox: String, german: Boolean): String {
        var text = Normalizer.normalize(mailbox, Normalizer.Form.NFC)
        if (german) {
            text = text.replace("ä", "ae").replace("ö", "oe").replace("ü", "ue")
        }
        text = text.replace("ß", "ss").replace("ø", "o").replace("æ", "ae").replace("œ", "oe").replace("ł", "l")
        val folded = Normalizer.normalize(text, Normalizer.Form.NFD).replace(combiningMarks, "")
        return if (folded.all { it.code < 128 }) folded else mailbox
    }

    fun withoutKeptNameMarks(text: String): String =
        if (KEPT_NAME_MARK in text) text.replace(KEPT_NAME_MARK, "") else text

    fun endsFullName(name: String, text: String, matchStart: Int, notAfter: Set<String>): Boolean {
        if (!startsUppercase(name) || '.' in name) return false
        var token = ""
        var end = matchStart
        for (step in 0 until 3) {
            val range = wordEndingBefore(text, end) ?: return false
            token = text.substring(range.first, range.last + 1)
            end = range.first
            if (token.lowercase(Locale.ROOT) !in CleanupReferenceTables.nameParticles) break
        }
        val previous = token.lowercase(Locale.ROOT)
        if (!startsUppercase(token) || !endsWithAlphabetic(token) ||
            previous in notAfter || previous in CleanupReferenceTables.neutralNameRefusedWords
        ) {
            return false
        }
        return !isAddressWord(previous)
    }

    // MARK: - Full-name addresses (#5632)

    private sealed interface FullNameReading {
        data object NotAName : FullNameReading
        data object Refused : FullNameReading
        data class Address(val address: String, val start: Int) : FullNameReading
    }

    fun fullNameAddresses(
        text: String,
        german: Boolean,
        savedAddresses: Set<String>,
        words: OrdinaryEnglishWords? = CleanupResources.ordinaryEnglishWords,
        onlyAtWord: String? = null,
    ): String {
        val matches = fullNamePattern.findAll(text).toList()
        if (matches.isEmpty()) return text
        val urlSpans = NeutralLinks.writtenUrlSpans(text)
        val out = StringBuilder(text.length)
        var copied = 0
        for (m in matches) {
            when (val reading = readFullName(m, text, german, savedAddresses, words, urlSpans, onlyAtWord)) {
                FullNameReading.NotAName -> continue
                FullNameReading.Refused -> {
                    val lastEnd = m.groups["last"]!!.range.last + 1
                    if (lastEnd < copied) continue
                    out.append(text, copied, lastEnd).append(KEPT_NAME_MARK)
                    copied = lastEnd
                }
                is FullNameReading.Address -> {
                    if (reading.start < copied) continue
                    out.append(text, copied, reading.start).append(reading.address)
                    copied = m.range.last + 1
                }
            }
        }
        return out.append(text, copied, text.length).toString()
    }

    private fun readFullName(
        m: MatchResult,
        text: String,
        german: Boolean,
        saved: Set<String>,
        words: OrdinaryEnglishWords?,
        urlSpans: List<IntRange>,
        onlyAtWord: String?,
    ): FullNameReading {
        if (refusesNeutralCandidate(text, m.range.first, m.range.last + 1, urlSpans)) {
            return FullNameReading.NotAName
        }
        val first = m.groups["first"]!!.value
        val last = m.groups["last"]!!.value
        val atWord = m.groups["atw"]!!.value.lowercase(Locale.ROOT)
        if (onlyAtWord != null && atWord != onlyAtWord) return FullNameReading.NotAName
        val namesSet = firstNames()
        fun isOrdinary(word: String): Boolean = words?.contains(word) ?: true
        fun isListed(word: String): Boolean = word.lowercase(Locale.ROOT) in namesSet

        val isCapitalised = startsUppercase(first) && startsUppercase(last)
        if (isInsideName(first) && startsUppercase(last)) {
            val given = givenName(text, m.range.first)
            if (given != null && isListed(given.text)) return FullNameReading.Refused
        }
        val firstLower = first.lowercase(Locale.ROOT)
        val lastLower = last.lowercase(Locale.ROOT)
        val allowFunctionSurname = isCapitalised && isListed(first) &&
            lastLower in CleanupReferenceTables.functionSurnames &&
            firstLower !in CleanupReferenceTables.nameVerbs
        if (first.length <= 1 || last.length <= 1 ||
            lastLower in CleanupReferenceTables.nameParticles ||
            firstLower in CleanupReferenceTables.nameParticles ||
            firstLower in CleanupReferenceTables.neutralPlusWords ||
            (lastLower in CleanupReferenceTables.functionWords && !allowFunctionSurname) ||
            lastLower in CleanupReferenceTables.notMailboxWords ||
            lastLower in CleanupReferenceTables.mailboxWords ||
            firstLower in CleanupReferenceTables.placeWords ||
            '\'' in first || '\u2019' in first ||
            (!isListed(first) && isAllCapitals(first))
        ) {
            return FullNameReading.NotAName
        }

        var start = m.range.first
        val names = mutableListOf(first, last)
        var previous = wordBeforeName(text, start)
        val hasListedFirst = isListed(first) || plainLetters(firstLower, german = false) in namesSet
        val isCuedLowercaseSpanish = !isCapitalised &&
            atWord == "arroba" &&
            firstLower !in refusedNames(atWord) &&
            firstLower !in CleanupReferenceTables.neutralNameRefusedWords &&
            lastLower !in CleanupReferenceTables.neutralNameRefusedWords &&
            lastLower !in refusedNames(atWord) &&
            lastLower !in CleanupReferenceTables.neutralMailboxWords &&
            !isAddressWord(first) && !isAddressWord(last) &&
            hasListedFirst &&
            emailCueStands(text, start, m.range.last + 1)
        if (!isCapitalised && !isCuedLowercaseSpanish) return FullNameReading.NotAName

        val isNameByCapital = firstLower !in refusedNames(atWord) && !isAddressWord(first) &&
            if (atWord in CleanupReferenceTables.atWordsNeverNamingAWebsite) {
                previous?.endsSentence == false
            } else {
                germanCueStands(text, start)
            }
        if (!isCuedLowercaseSpanish && !isListed(first) && !isNameByCapital) return FullNameReading.NotAName

        val prev = previous
        if (prev != null && !prev.isAfterPunctuation && startsUppercase(prev.text) && !isAllCapitals(prev.text)) {
            val prevLower = prev.text.lowercase(Locale.ROOT)
            val isWordOfTheSentence = prev.opensSentence && isOrdinary(prev.text) &&
                (!isListed(prev.text) || prevLower in CleanupReferenceTables.namesAfterCue)
            if (isListed(prev.text) && isListed(first) && !isWordOfTheSentence) {
                start = prev.location
                names.add(0, prev.text)
                previous = wordBeforeName(text, start)
            }
        }
        val hasBeforeComma = m.groups["beforeComma"] != null
        val hasAfterComma = m.groups["comma"] != null
        if (!allowsSpanishPauseComma(atWord, hasBeforeComma, hasAfterComma, text, start, m.range.last + 1)) {
            return FullNameReading.NotAName
        }
        if (start != m.range.first && refusesNeutralCandidate(text, start, m.range.last + 1, urlSpans)) {
            return FullNameReading.NotAName
        }

        val host = fullNameHost(m, text, atWord) ?: return FullNameReading.Refused
        val joined = names.joinToString("").lowercase(Locale.ROOT).filter { it != '\'' && it != '\u2019' }
        val mailbox = plainLetters(joined, german = german)
        val known = savedSpelling(mailbox, host, saved)
        if (known != null) return FullNameReading.Address(known, start)
        return FullNameReading.Address("$mailbox@$host", start)
    }

    private fun fullNameHost(m: MatchResult, text: String, atWord: String): String? {
        val spoken = m.groups["host"]!!.value
        val tld = m.groups["tld"]!!.value.lowercase(Locale.ROOT)
        val sign = if (atWord.startsWith("at ")) "at" else atWord
        val allowedDots = pairs[sign].orEmpty()
        val dots = spokenDotPattern.findAll(spoken).map { it.groupValues[1].lowercase(Locale.ROOT) }.toList()
        if (!dots.all { it in allowedDots }) return null
        val writtenTld = if (tld == "ру") "ru" else tld
        val host = spokenDotSeparator.replace(spoken.dropLast(tld.length), ".").lowercase(Locale.ROOT) + writtenTld
        val firstLabel = host.substringBefore('.')
        if (firstLabel in CleanupReferenceTables.proseHostWords || refusesNeutralJoinedHost(host, text, m.range.last + 1)) {
            return null
        }
        return host
    }

    private fun savedSpelling(mailbox: String, host: String, saved: Set<String>): String? {
        if (saved.isEmpty()) return null
        fun letters(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFD)
                .replace(combiningMarks, "")
                .filter { it != '.' && it != '_' && it != '-' }
        val wanted = letters(mailbox)
        val suffix = "@$host"
        val fitting = saved.filter { it.endsWith(suffix) && letters(it.dropLast(suffix.length)) == wanted }
        return fitting.singleOrNull()
    }

    // MARK: - Joined neutral "at"/"ät" addresses (#5620)

    fun joinedNeutralAddresses(
        text: String,
        german: Boolean,
        savedAddresses: Set<String>,
        words: OrdinaryEnglishWords? = CleanupResources.ordinaryEnglishWords,
    ): String {
        val urlSpans = NeutralLinks.writtenUrlSpans(text)
        return neutralJoinedPattern.replace(text) { m ->
            val atWord = m.groups["atw"]!!.value.lowercase(Locale.ROOT)
            if (!german && atWord != "at") return@replace m.value
            val host = m.groups["host"]!!.value.lowercase(Locale.ROOT)
            val start = m.range.first
            val end = m.range.last + 1
            if (refusesNeutralCandidate(text, start, end, urlSpans, host)) return@replace m.value
            val spoken = m.groups["name"]!!.value
            val name = neutralDotSeparator.replace(spoken, ".").lowercase(Locale.ROOT)
            val address = "$name@$host"
            if (joinsSavedAddress(name, host, savedAddresses, text, start, end, urlSpans)) return@replace address
            if (isHalfNeutralName(m, text, name, german) || isFileOrVersionName(name)) return@replace m.value
            val ordinary = words?.contains(name) ?: true
            if (german) {
                if (name in CleanupReferenceTables.germanFunctionWords || name in CleanupReferenceTables.germanCommandWords) {
                    return@replace m.value
                }
                if (germanCueStands(text, start)) return@replace address
                val previous = wordEndingBefore(text, start)?.let { text.substring(it.first, it.last + 1).lowercase(Locale.ROOT) }.orEmpty()
                if ((!ordinary || name in CleanupReferenceTables.mailboxWords || name in CleanupReferenceTables.systemMailboxWords) &&
                    previous !in CleanupReferenceTables.germanDeterminers
                ) {
                    return@replace address
                }
            }
            if ('.' in name || '_' in name || lettersThenDigits.matches(name)) return@replace address
            val rest = text.substring(end, minOf(text.length, end + 60))
            val alone = wordEndingBefore(text, start) == null && !anyWordChar.containsMatchIn(rest)
            if (alone && name !in CleanupReferenceTables.neutralFunctionWords && joinsAlone(name, host, ordinary)) {
                address
            } else {
                m.value
            }
        }
    }

    private fun isHalfNeutralName(m: MatchResult, text: String, name: String, german: Boolean): Boolean {
        val start = m.range.first
        if (name.codePointCount(0, name.length) == 1 || startsAfterSpokenDot(text, start) || startsAfterSpokenDash(text, start)) {
            return true
        }
        val range = wordEndingBefore(text, start) ?: return false
        val token = text.substring(range.first, range.last + 1)
        val previous = token.lowercase(Locale.ROOT).trim { it in previousWordTrim }
        val functionWords = if (german) CleanupReferenceTables.germanFunctionWords else CleanupReferenceTables.neutralFunctionWords
        if (!previous.any { it.isLetterOrDigit() }) return false
        if (previous in CleanupReferenceTables.symbolWords || isAllDigits(previous) ||
            (previous.codePointCount(0, previous.length) == 1 && previous !in functionWords)
        ) {
            return true
        }
        val lastChar = token.lastOrNull() ?: return false
        if (lastChar in ".!?:;,\u2013\u2014") return false
        if (!german) return false
        val matchedName = m.groups["name"]!!.value
        return endsFullName(matchedName, text, start, CleanupReferenceTables.germanWordsBeforeName) ||
            (previous !in functionWords && previous != "lautet" && germanCueStands(text, range.first))
    }

    // MARK: - Lost-at-sign addresses (#5643)

    private enum class MailService { MAIL_ONLY, PORTAL }

    private data class LostAtReading(val name: String, val host: String, val isDot: Boolean) {
        val isOneWord: Boolean get() = name.none { it == '.' || it == '-' || it == '_' }
    }

    fun lostAtSignAddresses(
        text: String,
        german: Boolean,
        savedAddresses: Set<String>,
        words: OrdinaryEnglishWords? = CleanupResources.ordinaryEnglishWords,
        english: Boolean = false,
    ): String {
        val urlSpans = NeutralLinks.writtenUrlSpans(text)
        return lostAtPattern.replace(text) { m ->
            val token = m.value.lowercase(Locale.ROOT)
            if (token.toByteArray(Charsets.UTF_8).size > LONGEST_ADDRESS) return@replace m.value
            val readings = buildList {
                for (idx in token.indices) {
                    val ch = token[idx]
                    if (ch == '.' || ch == '-') {
                        val host = token.substring(idx + 1)
                        if ('.' in host) add(LostAtReading(token.substring(0, idx), host, ch == '.'))
                    }
                }
            }
            val start = m.range.first
            val end = m.range.last + 1
            if (readings.isEmpty() || refusesNeutralCandidate(text, start, end, urlSpans, token) ||
                startsInsideSpokenLink(text, start) || followsLongAtWord(text, start) ||
                longAtWords.any { it in token }
            ) {
                return@replace m.value
            }
            val isSurname = followsFirstName(text, start)
            val nonEnglishCued = emailCueStands(text, start, end, nonEnglishOnly = true)
            val isCued = if (english) {
                nonEnglishCued || englishEmailCueStands(text, start)
            } else {
                emailCueStands(text, start, end)
            }

            for (reading in readings) {
                if (isSurname && reading.isOneWord) continue
                val mailbox = plainLetters(reading.name, german = german)
                val candidates = listOf(
                    "${reading.name}@${reading.host}",
                    "$mailbox@${reading.host}",
                    "${plainLetters(reading.name, german = false)}@${plainLetters(reading.host, german = false)}",
                )
                val known = candidates.firstOrNull { it in savedAddresses }
                val isEverydayWord = reading.name in CleanupReferenceTables.neutralMailboxWords ||
                    reading.name in CleanupReferenceTables.serviceHostWords
                if (known != null && (isCued || !isEverydayWord)) return@replace known
            }

            val serviceMatch = mailServiceReading(readings)
            val found: LostAtReading? = if (serviceMatch != null) {
                val (reading, service) = serviceMatch
                if (isMailbox(reading, service, isCued, words)) reading else null
            } else if (if (english) nonEnglishCued else isCued) {
                companyReading(readings)
            } else {
                null
            }
            if (found == null || (isSurname && found.isOneWord)) return@replace m.value
            "${plainLetters(found.name, german = german)}@${found.host}"
        }
    }

    private fun mailServiceReading(readings: List<LostAtReading>): Pair<LostAtReading, MailService>? {
        for (reading in readings) {
            val service = mailService(reading.host)
            if (service != null) return reading to service
        }
        return null
    }

    private fun mailService(host: String): MailService? {
        val labels = host.split('.')
        val isNational = labels.size == 2 || (labels.size == 3 && labels[1] in setOf("co", "com"))
        return when (labels.firstOrNull()) {
            "gmail", "googlemail", "icloud", "ymail", "protonmail" ->
                if (host == "${labels[0]}.com") MailService.MAIL_ONLY else null
            "hotmail", "outlook" -> if (isNational) MailService.MAIL_ONLY else null
            "yahoo", "live", "gmx" -> if (isNational) MailService.PORTAL else null
            "mail" -> null
            else -> if (host in CleanupReferenceTables.personalMailHosts) MailService.PORTAL else null
        }
    }

    private fun isMailbox(
        reading: LostAtReading,
        service: MailService,
        isCued: Boolean,
        words: OrdinaryEnglishWords?,
    ): Boolean {
        val parts = reading.name.split('.', '-', '_').filter { it.isNotEmpty() }
        if (parts.any { it in CleanupReferenceTables.serviceHostWords } || isFileOrVersionName(reading.name)) {
            return false
        }
        if (isCued || startsWithFirstName(reading.name)) return true
        return when (service) {
            MailService.PORTAL -> false
            MailService.MAIL_ONLY -> !reading.isOneWord ||
                (reading.name.length > 2 && reading.name !in CleanupReferenceTables.neutralMailboxWords &&
                    words?.contains(reading.name) == false)
        }
    }

    private fun companyReading(readings: List<LostAtReading>): LostAtReading? {
        val shortest = readings.filter { reading ->
            val labels = reading.host.split('.')
            val isLong = labels.takeLast(2).joinToString(".") in CleanupReferenceTables.twoLabelEndings
            labels.size == if (isLong) 3 else 2
        }
        val reading = shortest.firstOrNull { it.isDot } ?: shortest.firstOrNull() ?: return null
        if (reading.host == "mail.com") return null
        if (reading.name in CleanupReferenceTables.neutralMailboxWords) return reading
        val parts = reading.name.split('.').filter { it.isNotEmpty() }
        if (!startsWithFirstName(reading.name) || parts.any { it in CleanupReferenceTables.serviceHostWords }) {
            return null
        }
        if (reading.isDot) {
            return if (parts.size in 2..3 && !isFileOrVersionName(reading.name)) reading else null
        }
        val next = reading.host.takeWhile { it != '.' && it != '-' }
        return if (reading.isOneWord && next !in firstNames()) reading else null
    }

    private fun startsWithFirstName(name: String): Boolean {
        val first = name.takeWhile { it.isLetter() }
        val names = firstNames()
        return first in names || plainLetters(first, german = false) in names
    }

    private fun followsFirstName(text: String, start: Int): Boolean {
        val word = wordBeforeName(text, start) ?: return false
        if (word.isAfterPunctuation) return false
        return startsUppercase(word.text) && word.text.lowercase(Locale.ROOT) in firstNames()
    }

    private fun followsLongAtWord(text: String, start: Int): Boolean {
        val range = wordEndingBefore(text, start) ?: return false
        return text.substring(range.first, range.last + 1).lowercase(Locale.ROOT) in longAtWords
    }

    private fun startsInsideSpokenLink(text: String, start: Int): Boolean {
        val from = maxOf(0, start - 24)
        return spokenLinkBeforePattern.containsMatchIn(text.substring(from, start))
    }

    private val spanishMailNounCuePattern = cleaningRegex(
        "\\p{L}*(?:mail|adres|correo)\\p{L}*",
        RegexOption.IGNORE_CASE,
    )

    fun hasExplicitEmailCue(text: String, start: Int, end: Int): Boolean =
        emailCueStands(text, start, end)

    fun isSpanishTalkWord(word: String): Boolean =
        word.lowercase(Locale.ROOT) in CleanupReferenceTables.spanishTalkWords

    fun allowsSpanishPauseComma(
        atWord: String,
        hasBeforeComma: Boolean,
        hasAfterComma: Boolean,
        text: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (hasBeforeComma && hasAfterComma) return false
        if (!hasBeforeComma && !hasAfterComma) return true
        return atWord.equals("arroba", ignoreCase = true) && emailCueStands(text, start, end)
    }

    fun hasSpanishEmailCue(text: String, start: Int, end: Int): Boolean =
        emailCueStands(text, start, end) || hasSpanishMailNounCue(text, start)

    /**
     * On the `Unknown` (`neutral = false`) route, allow written-domain Spanish `"arroba"`
     * matches when a Spanish signal is present (spoken mailbox dot, non-ASCII letters, explicit
     * mail-noun cue, or single-label mailbox after a write-to cue), preserving the Mac parity
     * `"en"` control `"Escribe a juan.perez arroba gmail.com"` (`current-mac-features.jsonl:1833`).
     */
    fun allowsSpanishUnknownWrittenDomain(
        text: String,
        start: Int,
        end: Int,
        nameLabels: List<String>,
        allDots: List<String>,
        ascii: Boolean,
    ): Boolean {
        if (allDots.isNotEmpty() || !ascii || hasSpanishMailNounCue(text, start)) return true
        return nameLabels.size == 1 && emailCueStands(text, start, end)
    }

    private fun hasSpanishMailNounCue(text: String, start: Int): Boolean {
        val from = maxOf(0, start - 48)
        val before = text.substring(from, start)
        return spanishMailNounCuePattern.containsMatchIn(before) && !websiteWordPattern.containsMatchIn(before)
    }

    private fun englishEmailCueStands(text: String, start: Int): Boolean {
        val from = maxOf(0, start - 32)
        return englishCuePattern.containsMatchIn(text.substring(from, start))
    }

    private fun emailCueStands(
        text: String,
        start: Int,
        end: Int,
        nonEnglishOnly: Boolean = false,
    ): Boolean {
        val from = maxOf(0, start - 90)
        val before = text.substring(from, start)
        val pattern = if (nonEnglishOnly) nonEnglishEmailCuePattern else emailCuePattern
        val cue = pattern.find(before)?.value
        if (cue != null) return !websiteWordPattern.containsMatchIn(cue)
        if (!anNaarAanBefore.containsMatchIn(before)) return false
        val after = text.substring(end, minOf(text.length, end + 60))
        return verbAfterAddressPattern.containsMatchIn(after)
    }

    // MARK: - Word-boundary helpers

    private data class WordBeforeName(
        val text: String,
        val location: Int,
        val opensSentence: Boolean,
        val isAfterPunctuation: Boolean,
        val endsSentence: Boolean,
    )

    private fun isInsideName(word: String): Boolean =
        word.trim('.').length == 1 || word.lowercase(Locale.ROOT) in CleanupReferenceTables.nameParticles

    private fun givenName(text: String, before: Int): WordBeforeName? {
        var word = wordBeforeName(text, before)
        for (step in 0 until 2) {
            val inside = word ?: break
            if (!isInsideName(inside.text)) break
            word = wordBeforeName(text, inside.location)
        }
        val found = word ?: return null
        return if (!found.isAfterPunctuation && startsUppercase(found.text)) found else null
    }

    private fun wordBeforeName(text: String, start: Int): WordBeforeName? {
        val range = wordEndingBefore(text, start) ?: return null
        val token = text.substring(range.first, range.last + 1)
        val earlier = wordEndingBefore(text, range.first)?.let { text.substring(it.first, it.last + 1) }
        val opensSentence = earlier?.lastOrNull()?.let { it in ".!?:" } ?: true
        val isAfterPunctuation = !endsWithAlphabetic(token)
        val endsSentence = token.lastOrNull()?.let { it in ".!?" } ?: true
        return WordBeforeName(token, range.first, opensSentence, isAfterPunctuation, endsSentence)
    }

    private fun wordEndingBefore(text: String, end: Int): IntRange? {
        var upper = end
        while (upper > 0 && text[upper - 1].isWhitespace()) upper--
        var lower = upper
        while (lower > 0 && !text[lower - 1].isWhitespace()) lower--
        return if (upper > lower) lower until upper else null
    }

    private fun endsWithAlphabetic(text: String): Boolean =
        text.isNotEmpty() && Character.isAlphabetic(text.codePointBefore(text.length))

    private fun isAllCapitals(word: String): Boolean =
        word.length > 1 && word == word.uppercase(Locale.ROOT)

    private val ADDRESS_WORD_STEMS = listOf("mail", "adres", "indiriz", "corre", "conta", "konta", "почт", "пошт")
}
