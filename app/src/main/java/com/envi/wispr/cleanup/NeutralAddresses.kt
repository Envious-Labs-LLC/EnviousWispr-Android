package com.envi.wispr.cleanup

import java.util.Locale

/** Address wording is licensed by a paired at/dot table, never by the device region. */
internal object NeutralAddresses {
    private val pairs = CleanupReferenceTables.addressWordPairs
    private val atAlt = SpokenIdentifiers.alt(pairs.keys)
    private val dotAlt = SpokenIdentifiers.alt(pairs.values.flatten().toSet())
    private val foreignDash = SpokenIdentifiers.alt(CleanupReferenceTables.neutralDashWords)
    private val emailTlds = setOf("com", "org", "io", "co", "dev", "me", "net", "edu", "gov") + CleanupReferenceTables.countryCodeTLDs
    private val neutralEmailTlds = emailTlds + setOf("br", "it", "ру")
    private val lowRiskTlds = setOf("com", "org", "io", "co", "dev", "me", "net")
    private val cue = cleaningRegex("\\p{L}*(?:mail|adres|correo)\\p{L}*|(?:^|[^\\p{L}])(?:napisz|wyślij|bericht)(?:[^\\p{L}]|$)", RegexOption.IGNORE_CASE)
    private val italianCueAlt = SpokenIdentifiers.alt(CleanupReferenceTables.italianGluedEmailCueWords)
    private val newCue = cleaningRegex("\\p{L}*(?:indirizzo|endereço|mensagem|адрес|письм|почт)\\p{L}*|(?:^|[^\\p{L}])(?:$italianCueAlt)(?:[^\\p{L}]|$)", RegexOption.IGNORE_CASE)
    private val portugueseCue = cleaningRegex("\\p{L}*(?:endereço|mensagem)\\p{L}*", RegexOption.IGNORE_CASE)
    private val neutralDot = NeutralLinks.guardedDotAlt(pairs.values.flatten().toSet())
    private val dots = cleaningRegex("\\s+($dotAlt)(?=\\s)", RegexOption.IGNORE_CASE)
    private val sep = "(?:\\.|\\s+$neutralDot\\s+|\\s+(?:$foreignDash)\\s+)"
    private val label = "[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}_-]*(?<![_-])"
    private val compoundNameRegex = cleaningRegex("^$label(?:\\.$label){1,5}$")

    fun inUnfinishedLink(text: String, start: Int): Boolean = NeutralLinks.startsEarlier(text, start)

    private val englishContinuation = cleaningRegex("^\\s+(?:question\\s+mark|equals|ampersand|hash|pound|percent|tilde|underscore|colon|dot|dash|hyphen|slash)\\b", RegexOption.IGNORE_CASE)
    private fun englishContinues(text: String, end: Int): Boolean = englishContinuation.containsMatchIn(text.substring(end, minOf(text.length, end + 64)))
    private fun startsAfterDot(text: String, start: Int): Boolean = NeutralJoinedAddresses.startsAfterSpokenDot(text, start)
    private fun startsInside(text: String, start: Int): Boolean =
        NeutralJoinedAddresses.startsAfterSpokenDot(text, start) || NeutralJoinedAddresses.startsAfterSpokenDash(text, start)
    private fun render(raw: String): String =
        if (!raw.any(Char::isWhitespace)) raw
        else raw.replace(cleaningRegex("\\s+(?:$foreignDash)\\s+", RegexOption.IGNORE_CASE), "-")
            .replace(cleaningRegex("\\s+$neutralDot\\s+", RegexOption.IGNORE_CASE), ".")

    fun normalize(
        input: String,
        neutral: Boolean,
        german: Boolean = false,
        savedAddresses: Set<String> = emptySet(),
    ): String {
        val saved = savedAddresses.map { it.lowercase(Locale.ROOT) }.toSet()
        if (!neutral) {
            var text = NeutralJoinedAddresses.fullNameAddresses(
                input,
                german = false,
                savedAddresses = saved,
                onlyAtWord = "arroba",
            )
            text = emails(text, neutral = false, savedAddresses = emptySet())
            text = unicodeEmails(text, savedAddresses = saved, spanishUnknownOnly = true)
            text = gluedEmails(text, savedAddresses = saved, spanishUnknownOnly = true)
            text = NeutralJoinedAddresses.withoutKeptNameMarks(text)
            text = urls(text, neutral = false)
            return NeutralJoinedAddresses.lostAtSignAddresses(
                text,
                german = false,
                savedAddresses = saved,
                english = true,
            )
        }
        var text = NeutralJoinedAddresses.fullNameAddresses(input, german = german, savedAddresses = saved)
        text = emails(text, neutral = true, savedAddresses = saved)
        text = unicodeEmails(text, savedAddresses = saved)
        text = gluedEmails(text, savedAddresses = saved)
        text = NeutralJoinedAddresses.joinedNeutralAddresses(text, german = german, savedAddresses = saved)
        text = NeutralJoinedAddresses.withoutKeptNameMarks(text)
        text = NeutralLinks.normalizeSchemes(text)
        text = NeutralJoinedAddresses.lostAtSignAddresses(text, german = german, savedAddresses = saved)
        return NeutralLinks.normalizeRest(text)
    }

    private fun refusedNeutralName(labels: List<String>, at: String, foundDots: List<String>): Boolean {
        if (labels.size != 1) return false
        if (labels.single().lowercase(Locale.ROOT) in CleanupReferenceTables.neutralNameRefusedWords) return true
        return NeutralJoinedAddresses.isRefusedLanguageName(labels, at, foundDots)
    }

    private fun furtherLabel(text: String, m: MatchResult): Boolean =
        NeutralJoinedAddresses.hasFurtherSpokenLabel(text, m.range.last + 1)

    private fun followedBySlash(text: String, m: MatchResult): Boolean =
        NeutralJoinedAddresses.neutralEmailFollowedBySlash(text, m.range.last + 1)

    private fun tldAllowed(tld: String, before: String): Boolean = when (tld.lowercase(Locale.ROOT)) {
        "it" -> !cleaningRegex("(?:^|\\s)dot\\s+$", RegexOption.IGNORE_CASE).containsMatchIn(before)
        "ру" -> cleaningRegex("(?:^|\\s)точка\\s+$", RegexOption.IGNORE_CASE).containsMatchIn(before)
        else -> true
    }

    private fun writtenTld(tld: String) = if (tld.equals("ру", true)) "ru" else tld

    private fun emails(input: String, neutral: Boolean, savedAddresses: Set<String>): String {
        val dot = if (neutral) neutralDot else "(?:$dotAlt)"
        val separator = "(?:\\.|\\s+$dot\\s+)"
        val endings = if (neutral) neutralEmailTlds else emailTlds
        val urlSpans = if (neutral) NeutralLinks.writtenUrlSpans(input) else emptyList()
        val re = cleaningRegex("(?<![\\w.@])(?<name>[a-z][a-z0-9_]*(?:$separator[a-z0-9_]+){0,5})\\s+(?<at>$atAlt)\\s+(?<dom>[a-z][a-z0-9-]*(?:$separator[a-z0-9][a-z0-9-]*){0,5})$separator(?<tld>${SpokenIdentifiers.alt(endings)})\\b(?!\\.[a-z0-9])", RegexOption.IGNORE_CASE)
        return re.replace(input) { m ->
            val at = m.groups["at"]!!.value.lowercase(Locale.ROOT)
            val name = m.groups["name"]!!.value
            val domain = m.groups["dom"]!!.value
            val tld = m.groups["tld"]!!.value
            val allDots = dots.findAll(" ${m.value} ").map { it.groupValues[1].lowercase(Locale.ROOT) }.toList()
            val domainHalf = input.substring(m.groups["at"]!!.range.last + 1, m.range.last + 1)
            val domainDots = dots.findAll(" $domainHalf ").toList()
            if (neutral && NeutralJoinedAddresses.refusesNeutralCandidate(input, m.range.first, m.range.last + 1, urlSpans)) {
                return@replace m.value
            }
            if (startsAfterDot(input, m.range.first) || domainDots.isEmpty() || !allDots.all { it in pairs.getValue(at) }) {
                return@replace m.value
            }
            val nameLabels = name.split(cleaningRegex(separator, RegexOption.IGNORE_CASE))
            val domainLabels = domain.split(cleaningRegex(separator, RegexOption.IGNORE_CASE))
            val writtenName = nameLabels.joinToString(".")
            val writtenDomain = (domainLabels + writtenTld(tld)).joinToString(".")
            if (neutral && NeutralJoinedAddresses.joinsSavedAddress(writtenName, writtenDomain, savedAddresses, input, m.range.first, m.range.last + 1, urlSpans)) {
                return@replace "$writtenName@$writtenDomain"
            }
            val before = input.substring(maxOf(0, m.range.first - 24), m.range.first)
            val emailCue = cleaningRegex("\\be-?mail(?:\\s+me)?(?:\\s+at)?\\s+$", RegexOption.IGNORE_CASE).containsMatchIn(before)
            val beforeTld = input.substring(m.range.first, m.groups["tld"]!!.range.first)
            val file = nameLabels.size > 1 && nameLabels.last().lowercase(Locale.ROOT) in CleanupReferenceTables.dottedNameRefusedSuffixes
            val prose = at == "at" && allDots.all { it == "dot" } && domainLabels.first().lowercase(Locale.ROOT) in CleanupReferenceTables.englishProseDomainWords
            if ((neutral && startsInside(input, m.range.first)) ||
                (neutral && refusedNeutralName(nameLabels, at, allDots)) ||
                (neutral && !tldAllowed(tld, beforeTld)) ||
                (at == "at" && nameLabels.size == 1 && domainLabels.size > 1 && !emailCue) ||
                (neutral && at == "at" && nameLabels.size == 1 && "dot" in allDots) ||
                furtherLabel(input, m) ||
                (neutral && followedBySlash(input, m)) ||
                file || prose
            ) {
                m.value
            } else {
                "$writtenName@$writtenDomain"
            }
        }
    }

    private fun unicodeEmails(
        text: String,
        savedAddresses: Set<String>,
        spanishUnknownOnly: Boolean = false,
    ): String {
        val urlSpans = NeutralLinks.writtenUrlSpans(text)
        val re = cleaningRegex("(?<![\\p{L}\\p{M}\\p{N}_.@-])(?<name>$label(?:$sep$label){0,5})(?<beforeComma>,)?\\s+(?<at>$atAlt)(?<comma>,)?\\s+(?<dom>$label(?:$sep$label){0,5})$sep(?<tld>${NeutralJoinedAddresses.neutralDottedTldAlt})(?![\\p{L}\\p{M}\\p{N}_-]|\\.[\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        return re.replace(text) { m ->
            val at = m.groups["at"]!!.value.lowercase(Locale.ROOT)
            if (spanishUnknownOnly && at != "arroba") return@replace m.value
            val rawName = m.groups["name"]!!.value
            val rawDomain = m.groups["dom"]!!.value
            val tld = m.groups["tld"]!!.value
            val renderedName = render(rawName)
            val renderedHost = "${render(rawDomain)}.${writtenTld(tld)}"
            if (NeutralJoinedAddresses.refusesNeutralCandidate(text, m.range.first, m.range.last + 1, urlSpans)) {
                return@replace m.value
            }
            if (NeutralJoinedAddresses.joinsSavedAddress(renderedName, renderedHost, savedAddresses, text, m.range.first, m.range.last + 1, urlSpans)) {
                return@replace "$renderedName@$renderedHost"
            }
            val allDots = dots.findAll(" ${m.value} ").map { it.groupValues[1].lowercase(Locale.ROOT) }.toList()
            if (!allDots.all { it in pairs.getValue(at) }) return@replace m.value
            val domainHalf = text.substring(m.groups["at"]!!.range.last + 1, m.range.last + 1)
            val domainSpoken = dots.containsMatchIn(" $domainHalf ")
            val hasBeforeComma = m.groups["beforeComma"] != null
            val hasAfterComma = m.groups["comma"] != null
            val hasPauseComma = hasBeforeComma || hasAfterComma
            if (at == "at" && (allDots.isEmpty() || allDots.any { it != "punkt" } || !domainSpoken)) {
                return@replace m.value
            }
            val spokenDash = cleaningRegex("\\s+(?:$foreignDash)\\s+", RegexOption.IGNORE_CASE).containsMatchIn(m.value)
            val ascii = (m.value.dropLast(tld.length) + writtenTld(tld)).all { it.code < 128 }
            if (ascii && domainSpoken && !spokenDash && !hasPauseComma) return@replace m.value

            val beforeTld = text.substring(m.range.first, m.groups["tld"]!!.range.first)
            val joinsUnlessRefused = !domainSpoken && beforeTld.endsWith(".") &&
                at in CleanupReferenceTables.atWordsNeverNamingAWebsite &&
                !NeutralJoinedAddresses.refusesNeutralJoinedHost(renderedHost, text, m.range.last + 1)
            if (!joinsUnlessRefused && tld.lowercase(Locale.ROOT) !in neutralEmailTlds) return@replace m.value

            val before = text.substring(maxOf(0, m.range.first - 48), m.range.first)
            val nameLabels = rawName.split(cleaningRegex(sep, RegexOption.IGNORE_CASE))
            if (spanishUnknownOnly && !domainSpoken && !hasPauseComma &&
                !NeutralJoinedAddresses.allowsSpanishUnknownWrittenDomain(
                    text = text,
                    start = m.range.first,
                    end = m.range.last + 1,
                    nameLabels = nameLabels,
                    allDots = allDots,
                    ascii = ascii,
                )
            ) {
                return@replace m.value
            }
            if (!domainSpoken && !joinsUnlessRefused) {
                val compound = nameLabels.size > 1 || '-' in rawName
                val ownCue = when (at) {
                    "arroba" -> NeutralJoinedAddresses.hasSpanishEmailCue(text, m.range.first, m.range.last + 1)
                    "chiocciola", "собака", "sobaka" -> newCue.containsMatchIn(before)
                    else -> false
                }
                if (!(compound || cue.containsMatchIn(before) || ownCue)) return@replace m.value
            }
            val polishCommaAllowed = at in setOf("małpa", "malpa") && !hasBeforeComma && cue.containsMatchIn(before)
            if (hasPauseComma && !polishCommaAllowed &&
                !NeutralJoinedAddresses.allowsSpanishPauseComma(
                    atWord = at,
                    hasBeforeComma = hasBeforeComma,
                    hasAfterComma = hasAfterComma,
                    text = text,
                    start = m.range.first,
                    end = m.range.last + 1,
                )
            ) {
                return@replace m.value
            }
            if (furtherLabel(text, m) || followedBySlash(text, m)) return@replace m.value
            if (joinsUnlessRefused) {
                val isTail = nameLabels.size == 1 &&
                    (renderedName.codePointCount(0, renderedName.length) == 1 || NeutralJoinedAddresses.isAllDigits(renderedName))
                if (isTail || NeutralJoinedAddresses.endsFullName(rawName, text, m.range.first, NeutralJoinedAddresses.refusedNames(at))) {
                    return@replace m.value
                }
            }
            if (refusedNeutralName(nameLabels, at, allDots)) return@replace m.value
            val portugueseMissing = at == "arroba" && nameLabels.size == 1 &&
                nameLabels.single().lowercase(Locale.ROOT) in CleanupReferenceTables.portugueseNameRefusedWords &&
                portugueseCue.containsMatchIn(before)
            val innerTld = rawDomain.split(cleaningRegex(sep, RegexOption.IGNORE_CASE)).any { it.equals("ру", true) }
            val file = nameLabels.size > 1 && nameLabels.last().lowercase(Locale.ROOT) in CleanupReferenceTables.dottedNameRefusedSuffixes
            if (portugueseMissing || !tldAllowed(tld, beforeTld) || innerTld || file) m.value
            else "$renderedName@$renderedHost"
        }
    }

    private fun gluedEmails(
        input: String,
        savedAddresses: Set<String>,
        spanishUnknownOnly: Boolean = false,
    ): String {
        val domain = "(?<dom>$label(?:\\.$label){0,5})"
        val dutchDomain = "(?<dom>$label(?:\\.$label)*)"
        val end = "\\.(?<tld>${SpokenIdentifiers.alt(neutralEmailTlds)})(?![\\p{L}\\p{M}\\p{N}_-]|\\.[\\p{L}\\p{N}])"
        val begin = "(?<![\\p{L}\\p{M}\\p{N}_.@-])"
        val dotted = "$label(?:\\.$label){0,5}"

        var text = input
        if (!spanishUnknownOnly) {
            // 1. Dutch glued `apenstaartje`/`apestaartje` (keeps exact #3226 contract).
            val dutchUrlSpans = NeutralLinks.writtenUrlSpans(input)
            val dutchPattern = cleaningRegex(
                "$begin(?<name>[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}_.-]{0,63}?)(?<at>apenstaartje|apestaartje)(?<gap>\\s?)$dutchDomain\\.(?<tld>${SpokenIdentifiers.alt(emailTlds)})(?![\\p{L}\\p{M}\\p{N}_-]|\\.[\\p{L}\\p{N}])",
                RegexOption.IGNORE_CASE,
            )
            text = dutchPattern.replace(input) { m ->
                val name = m.groups["name"]!!.value
                val dom = m.groups["dom"]!!.value
                val before = input.substring(maxOf(0, m.range.first - 48), m.range.first)
                val pluralS = m.groups["gap"]!!.value.isEmpty() && dom.lowercase(Locale.ROOT).startsWith("s")
                if (NeutralJoinedAddresses.refusesNeutralCandidate(input, m.range.first, m.range.last + 1, dutchUrlSpans) ||
                    name.isEmpty() || name.endsWith('.') || name.endsWith('-') ||
                    name.lowercase(Locale.ROOT) in CleanupReferenceTables.neutralNameRefusedWords ||
                    pluralS || !cue.containsMatchIn(before) || followedBySlash(input, m)
                ) {
                    m.value
                } else {
                    "$name@$dom.${m.groups["tld"]!!.value}"
                }
            }

            // 2. Italian `chiocciola` glued on one side (no cue needed) or both (cue needed).
            text = applyGluedAtWord(
                text = text,
                pattern = "$begin(?<name>[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}_.-]{0,63}?)(?<before>[ \\t]|(?<![cC]))(?<atw>chiocciola)(?<after>\\s?)$domain$end",
                refused = CleanupReferenceTables.talkWordsByAtWord["chiocciola"].orEmpty(),
                hasSideGroups = true,
                savedAddresses = savedAddresses,
            )

            // 3. Czech `zavináč` glued on one side or both (needs no cue).
            text = applyGluedAtWord(
                text = text,
                pattern = "$begin(?<name>[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}_.-]{1,63}?)(?:(?<atw>zavináč)[ \\t]?|[ \\t](?<atw2>zavináč))$domain\\.(?<tld>${NeutralJoinedAddresses.neutralDottedTldAlt})(?![\\p{L}\\p{M}\\p{N}_-]|\\.[\\p{L}\\p{N}])",
                refused = CleanupReferenceTables.talkWordsByAtWord["zavináč"].orEmpty(),
                needsCue = false,
                hasAtw2Group = true,
                savedAddresses = savedAddresses,
            )
        }

        // 4. Portuguese/Spanish separate name + `arroba` glued to host.
        text = applyGluedAtWord(
            text = text,
            pattern = "$begin(?<name>$dotted)\\s+(?<atw>arroba)$domain$end",
            refused = CleanupReferenceTables.portugueseNameRefusedWords,
            pluralS = true,
            refusedOnlyAfter = portugueseCue,
            savedAddresses = savedAddresses,
        )

        if (!spanishUnknownOnly) {
            // 5. Russian dotted `собака`.
            text = applyGluedAtWord(
                text = text,
                pattern = "$begin(?<name>$dotted)\\.(?<atw>собака)\\.$domain$end",
                refused = CleanupReferenceTables.russianNameRefusedWords,
                savedAddresses = savedAddresses,
            )

            // 6. Polish `małpa`/`malpa` and Latin `sobaka` glued to a dotted name (#1677).
            val additionalGlued = listOf(
                listOf("małpa", "malpa") to emptySet(),
                listOf("sobaka") to CleanupReferenceTables.russianNameRefusedWords,
            )
            for ((words, refused) in additionalGlued) {
                text = applyGluedAtWord(
                    text = text,
                    pattern = "$begin(?<name>[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}_.-]{0,63}?)(?<atw>${SpokenIdentifiers.alt(words)})(?:\\.|[ \\t]+)$domain$end",
                    refused = refused,
                    requireCompoundName = true,
                    savedAddresses = savedAddresses,
                )
            }
        }
        return text
    }

    private fun applyGluedAtWord(
        text: String,
        pattern: String,
        refused: Set<String>,
        pluralS: Boolean = false,
        refusedOnlyAfter: Regex? = null,
        requireCompoundName: Boolean = false,
        needsCue: Boolean = true,
        hasSideGroups: Boolean = false,
        hasAtw2Group: Boolean = false,
        savedAddresses: Set<String>,
    ): String {
        val urlSpans = NeutralLinks.writtenUrlSpans(text)
        val re = cleaningRegex(pattern, RegexOption.IGNORE_CASE)
        return re.replace(text) { m ->
            val name = m.groups["name"]!!.value
            val dom = m.groups["dom"]!!.value
            val tld = m.groups["tld"]!!.value
            val host = "$dom.${writtenTld(tld)}"
            val start = m.range.first
            val end = m.range.last + 1
            if (NeutralJoinedAddresses.refusesNeutralCandidate(text, start, end, urlSpans)) {
                return@replace m.value
            }
            if (NeutralJoinedAddresses.joinsSavedAddress(name, host, savedAddresses, text, start, end, urlSpans)) {
                return@replace "$name@$host"
            }
            val oneSideGlued = if (hasSideGroups) {
                val beforeGroup = m.groups["before"]?.value
                val afterGroup = m.groups["after"]?.value
                beforeGroup != null && afterGroup != null && (beforeGroup.isEmpty() != afterGroup.isEmpty())
            } else {
                false
            }
            val cueRequired = needsCue && !oneSideGlued
            if (!cueRequired) {
                if (NeutralJoinedAddresses.refusesNeutralJoinedHost(host, text, end)) return@replace m.value
                val labels = name.split('.')
                if (labels.size > 1 && labels.last().lowercase(Locale.ROOT) in CleanupReferenceTables.dottedNameRefusedSuffixes) {
                    return@replace m.value
                }
            }
            if (requireCompoundName) {
                val labels = name.split('.')
                if (!compoundNameRegex.matches(name) ||
                    labels.last().lowercase(Locale.ROOT) in CleanupReferenceTables.dottedNameRefusedSuffixes
                ) {
                    return@replace m.value
                }
            }
            val atWord = (m.groups["atw"]?.value ?: (if (hasAtw2Group) m.groups["atw2"]?.value else null) ?: "").lowercase(Locale.ROOT)
            if (name.isEmpty() || name.endsWith('.') || name.endsWith('-') ||
                name.lowercase(Locale.ROOT) in CleanupReferenceTables.neutralNameRefusedWords ||
                NeutralJoinedAddresses.endsFullName(name, text, start, NeutralJoinedAddresses.refusedNames(atWord))
            ) {
                return@replace m.value
            }
            val before = text.substring(maxOf(0, start - 48), start)
            if (atWord == "arroba" && NeutralJoinedAddresses.isSpanishTalkWord(name)) {
                return@replace m.value
            }
            if (name.lowercase(Locale.ROOT) in refused && (refusedOnlyAfter == null || refusedOnlyAfter.containsMatchIn(before))) {
                return@replace m.value
            }
            if (pluralS && dom.startsWith("s", ignoreCase = true) &&
                !NeutralJoinedAddresses.hasExplicitEmailCue(text, start, end)
            ) {
                return@replace m.value
            }
            if (!tldAllowed(tld, ".") || dom.split('.').any { it.equals("ру", true) }) return@replace m.value
            val hasCue = if (atWord == "arroba") {
                NeutralJoinedAddresses.hasSpanishEmailCue(text, start, end) || portugueseCue.containsMatchIn(before)
            } else {
                cue.containsMatchIn(before) || newCue.containsMatchIn(before)
            }
            if ((cueRequired && !hasCue) ||
                followedBySlash(text, m) || startsInside(text, start) || furtherLabel(text, m)
            ) {
                return@replace m.value
            }
            "$name@$host"
        }
    }

    private data class Words(val dots: String, val slash: String, val colon: String, val glueSlash: Boolean = false)
    private val urlWords = listOf(Words("dot", "(?:forward\\s+)?slash", "colon"))

    private fun urls(input: String, neutral: Boolean): String {
        var text = input
        val urlLabel = if (neutral) label else "[a-z0-9](?:[a-z0-9-]*[a-z0-9])?"
        for (words in if (neutral) urlWords else urlWords.take(1)) {
            val separator = "(?:\\.|\\s+(?:${words.dots})\\s+)"
            val ends = lowRiskTlds + CleanupReferenceTables.countryCodeTLDs + if (neutral) setOf("ai", "app", "xyz", "br", "it", "ру") else emptySet()
            val prefix = "(?:(?<protocol>https?)\\s+(?:${words.colon}|:)\\s+(?:${words.slash})\\s+(?:${words.slash})\\s+)?"
            val www = if (neutral) "(?:www|w\\s+w\\s+w|wu\\s+wu\\s+wu|uve\\s+doble\\s+uve\\s+doble\\s+uve\\s+doble|triple\\s+w|we\\s+we\\s+we|вэ\\s+вэ\\s+вэ|dáblio\\s+dáblio\\s+dáblio|vu\\s+vu\\s+vu)" else "www"
            val host = "(?<host>(?:$www|$urlLabel)(?:$separator$urlLabel){0,5})$separator(?<tld>${SpokenIdentifiers.alt(ends)})"
            val slashSep = if (words.glueSlash) "\\s+(?:${words.slash})\\s*" else "\\s+(?:${words.slash})\\s+"
            val path = "(?<path>(?:$slashSep$urlLabel){0,8})"
            val re = cleaningRegex("(?<![\\w.@/-])$prefix$host$path(?![\\p{L}\\p{M}\\p{N}_-]|\\.[\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
            text = re.replace(text) { m ->
                val hostRaw = if (neutral && !m.groups["host"]!!.value.substringBefore('.').substringBefore(' ').equals("www", true)) m.groups["host"]!!.value.replace(cleaningRegex("^$www", RegexOption.IGNORE_CASE), "www") else m.groups["host"]!!.value
                val labels = hostRaw.split(cleaningRegex(separator, RegexOption.IGNORE_CASE))
                val ending = m.groups["tld"]!!.value.lowercase(Locale.ROOT)
                val before = text.substring(maxOf(0, m.range.first - 48), m.range.first)
                val spoken = cleaningRegex("\\s+(?:${words.dots})\\s+", RegexOption.IGNORE_CASE).containsMatchIn(m.value)
                val badStart = startsInside(text, m.range.first) || cleaningRegex("(?:slash|barra|ukośnik|schrägstrich)\\s+$", RegexOption.IGNORE_CASE).containsMatchIn(before)
                val mixedEnding = !neutral && spoken && text.getOrNull(m.groups["tld"]!!.range.first - 1) == '.'
                val badHost = mixedEnding || !neutral && spoken && ((labels.size == 1 && ending !in lowRiskTlds) || (labels.size == 1 && labels[0].length > 1 && labels[0].lowercase(Locale.ROOT) in CleanupReferenceTables.englishProseDomainWords))
                if (badStart || badHost || englishContinues(text, m.range.last + 1)) m.value
                else {
                    val hostWritten = labels.joinToString(".").let { if (labels.size > 1 && labels.first().equals("W", true)) "www." + labels.drop(1).joinToString(".") else it }
                    val protocol = m.groups["protocol"]?.value?.lowercase(Locale.ROOT)?.plus("://") ?: ""
                    val pathWritten = m.groups["path"]!!.value.replace(cleaningRegex(slashSep, RegexOption.IGNORE_CASE), "/")
                    protocol + hostWritten + "." + (if (ending == "ру") "ru" else m.groups["tld"]!!.value) + pathWritten
                }
            }
        }
        return text
    }
}
