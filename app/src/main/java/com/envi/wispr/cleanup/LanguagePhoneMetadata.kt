package com.envi.wispr.cleanup

import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure-Kotlin international and domestic phone-number metadata validator/formatter over the
 * bundled libphonenumber v9.0.40 `phone-number-metadata.json` (#1677), matching macOS
 * `LanguagePhoneMetadata.swift`.
 *
 * Contract:
 * - Input is strictly ASCII digits only (2..15 digits); no letters or signs ever reach metadata.
 * - Never adds, drops, or alters a digit (`Invalid.DIGITS_CHANGED` if stripping a trunk prefix
 *   or formatting would alter digits).
 * - International formatting uses spaces (hyphens replaced with spaces, DIN 5008 style);
 *   shared calling codes (`+1`, `+44`, `+7`, `+61`) validate across all territories sharing the
 *   code and format via `mainCountryForCode`.
 * - Domestic `national(digits, region)` validates and formats strictly for the named 2-letter
 *   ISO 3166 region verbatim (including `$NP`/`$FG` prefix rules, brackets, and hyphens).
 * - Missing or corrupt metadata transitions cleanly to `Unavailable`; thread-safe with lazy
 *   regex caching and startup probe on `+4930123456`.
 */
internal class LanguagePhoneMetadata(
    private val loadMetadata: () -> ByteArray?,
) {
    internal data class International(
        val countryCode: String,
        val nationalNumber: String,
        val formatted: String,
    )

    internal enum class Invalid {
        NOT_DIGITS,
        NOT_A_NUMBER,
        DIGITS_CHANGED,
    }

    internal sealed interface Answer {
        data class Valid(val number: International) : Answer
        data class Refused(val reason: Invalid) : Answer
        data class Unavailable(val reason: String) : Answer
    }

    internal sealed interface NationalAnswer {
        data class Valid(val formatted: String) : NationalAnswer
        data class Refused(val reason: Invalid) : NationalAnswer
        data class Unavailable(val reason: String) : NationalAnswer
    }

    private data class NumberFormat(
        val pattern: String,
        val format: String,
        val intlFormat: String?,
        val leadingDigits: List<String>,
        val nationalPrefixFormattingRule: String?,
    )

    private data class Territory(
        val id: String,
        val countryCode: String,
        val isMainCountryForCode: Boolean,
        val leadingDigits: String?,
        val nationalPrefix: String?,
        val nationalPrefixForParsing: String?,
        val nationalPrefixTransformRule: String?,
        val nationalPrefixFormattingRule: String?,
        val generalDescPattern: String?,
        val typePatterns: List<String>,
        val formats: List<NumberFormat>,
    )

    private class Loaded(
        val byCallingCode: Map<String, List<Territory>>,
        val byRegionId: Map<String, Territory>,
        val callingCodes: Set<String>,
    ) {
        private val fullCache = ConcurrentHashMap<String, Regex>()
        private val prefixCache = ConcurrentHashMap<String, Regex>()

        fun fullMatch(pattern: String, input: String): Boolean =
            fullCache.computeIfAbsent(pattern) { Regex("^(?:$it)$") }.matches(input)

        fun fullMatchResult(pattern: String, input: String): MatchResult? =
            fullCache.computeIfAbsent(pattern) { Regex("^(?:$it)$") }.matchEntire(input)

        fun prefixMatch(pattern: String, input: String): MatchResult? =
            prefixCache.computeIfAbsent(pattern) { Regex("^(?:$it)") }.find(input)
    }

    private sealed interface State {
        data object Unloaded : State
        data class Ready(val loaded: Loaded) : State
        data class Failed(val reason: String) : State
    }

    private val lock = Any()
    @Volatile private var state: State = State.Unloaded

    fun international(digits: String): Answer {
        if (digits.length !in 2..MAX_DIGITS || digits.any { it !in '0'..'9' }) {
            return Answer.Refused(Invalid.NOT_DIGITS)
        }
        return when (val loaded = ensureLoaded()) {
            is State.Ready -> answerInternational(digits, loaded.loaded)
            is State.Failed -> Answer.Unavailable(loaded.reason)
            State.Unloaded -> Answer.Unavailable("phone metadata unavailable")
        }
    }

    fun national(digits: String, region: String): NationalAnswer {
        if (digits.length !in 2..MAX_DIGITS || digits.any { it !in '0'..'9' } ||
            region.length != 2 || region.any { it !in 'A'..'Z' }
        ) {
            return NationalAnswer.Refused(Invalid.NOT_DIGITS)
        }
        return when (val loaded = ensureLoaded()) {
            is State.Ready -> answerNational(digits, region, loaded.loaded)
            is State.Failed -> NationalAnswer.Unavailable(loaded.reason)
            State.Unloaded -> NationalAnswer.Unavailable("phone metadata unavailable")
        }
    }

    fun isAssignedCallingCode(digits: String): Boolean? {
        if (digits.length !in 1..3 || digits.any { it !in '0'..'9' }) return false
        return when (val loaded = ensureLoaded()) {
            is State.Ready -> digits in loaded.loaded.callingCodes
            is State.Failed -> null
            State.Unloaded -> null
        }
    }

    private fun ensureLoaded(): State {
        val current = state
        if (current !is State.Unloaded) return current
        synchronized(lock) {
            val rechecked = state
            if (rechecked !is State.Unloaded) return rechecked
            val next = load()
            state = next
            return next
        }
    }

    private fun load(): State {
        val bytes = try {
            loadMetadata()
        } catch (e: Exception) {
            return State.Failed("phone metadata not loaded: ${e.javaClass.simpleName}")
        } ?: return State.Failed("phone metadata not loaded: missing")

        val loaded = try {
            parseMetadata(bytes)
        } catch (_: Exception) {
            return State.Failed("phone metadata did not decode")
        }
        if (answerInternational("4930123456", loaded) !is Answer.Valid) {
            return State.Failed("phone metadata did not decode")
        }
        return State.Ready(loaded)
    }

    private fun parseMetadata(bytes: ByteArray): Loaded {
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        val terrArray = root.getValue("phoneNumberMetadata").jsonObject
            .getValue("territories").jsonObject
            .getValue("territory").jsonArray

        val byCallingCode = LinkedHashMap<String, MutableList<Territory>>()
        val byRegionId = LinkedHashMap<String, Territory>()
        for (item in terrArray) {
            val obj = item.jsonObject
            val id = obj.stringOrNull("id") ?: continue
            val cc = obj.stringOrNull("countryCode") ?: continue
            val generalDesc = obj["generalDesc"]?.let { it as? JsonObject }?.stringOrNull("nationalNumberPattern")?.stripWs()
            val typePatterns = VALID_NUMBER_TYPES.mapNotNull { key ->
                (obj[key] as? JsonObject)?.stringOrNull("nationalNumberPattern")?.stripWs()
            }
            val rawFormats = (obj["availableFormats"] as? JsonObject)?.get("numberFormat")
            val formats = asObjectList(rawFormats).mapNotNull { fmt ->
                val pattern = fmt.stringOrNull("pattern")?.stripWs() ?: return@mapNotNull null
                val format = fmt.stringOrNull("format") ?: return@mapNotNull null
                NumberFormat(
                    pattern = pattern,
                    format = format,
                    intlFormat = fmt.stringOrNull("intlFormat"),
                    leadingDigits = asStringList(fmt["leadingDigits"]).map { it.stripWs() },
                    nationalPrefixFormattingRule = fmt.stringOrNull("nationalPrefixFormattingRule"),
                )
            }
            val territory = Territory(
                id = id,
                countryCode = cc,
                isMainCountryForCode = obj.stringOrNull("mainCountryForCode") == "true",
                leadingDigits = obj.stringOrNull("leadingDigits")?.stripWs(),
                nationalPrefix = obj.stringOrNull("nationalPrefix"),
                nationalPrefixForParsing = obj.stringOrNull("nationalPrefixForParsing")?.stripWs(),
                nationalPrefixTransformRule = obj.stringOrNull("nationalPrefixTransformRule"),
                nationalPrefixFormattingRule = obj.stringOrNull("nationalPrefixFormattingRule"),
                generalDescPattern = generalDesc,
                typePatterns = typePatterns,
                formats = formats,
            )
            byCallingCode.getOrPut(cc) { ArrayList() }.add(territory)
            if (id.length == 2 && id.all { it in 'A'..'Z' }) {
                byRegionId[id] = territory
            }
        }
        return Loaded(
            byCallingCode = byCallingCode,
            byRegionId = byRegionId,
            callingCodes = byCallingCode.keys,
        )
    }

    private fun answerInternational(digits: String, loaded: Loaded): Answer {
        val cc = (1..3).firstOrNull { len -> len < digits.length && digits.substring(0, len) in loaded.byCallingCode }
            ?.let { digits.substring(0, it) }
            ?: return Answer.Refused(Invalid.NOT_A_NUMBER)
        val rawNsn = digits.substring(cc.length)
        val group = loaded.byCallingCode[cc] ?: return Answer.Refused(Invalid.NOT_A_NUMBER)
        val main = group.firstOrNull { it.isMainCountryForCode } ?: group[0]
        val ordered = orderCandidates(group, rawNsn, loaded)

        val matched = ordered.firstOrNull { matchesTerritory(it, rawNsn, loaded) }
        if (matched != null) {
            val fmtTerritory = if (group.size > 1) main else matched
            val formattedNsn = formatNumber(fmtTerritory, rawNsn, international = true, loaded = loaded)
            val spaced = "+$cc ${formattedNsn.replace('-', ' ').replace('.', ' ')}"
            val validChars = spaced.all { it in '0'..'9' || it == ' ' || it == '+' }
            if (!validChars || spaced.filter { it in '0'..'9' } != digits) {
                return Answer.Refused(Invalid.DIGITS_CHANGED)
            }
            return Answer.Valid(International(countryCode = cc, nationalNumber = rawNsn, formatted = spaced))
        }

        // If stripping a national trunk prefix makes the number parseable (e.g. UK `4402070313000`),
        // report `DIGITS_CHANGED` rather than silently dropping the trunk zero.
        for (territory in ordered) {
            val (stripped, changed) = stripNationalPrefix(territory, rawNsn, loaded)
            if (changed && stripped != rawNsn && matchesTerritory(territory, stripped, loaded)) {
                return Answer.Refused(Invalid.DIGITS_CHANGED)
            }
        }
        return Answer.Refused(Invalid.NOT_A_NUMBER)
    }

    private fun answerNational(digits: String, region: String, loaded: Loaded): NationalAnswer {
        val territory = loaded.byRegionId[region] ?: return NationalAnswer.Refused(Invalid.NOT_A_NUMBER)
        val (stripped, changed) = stripNationalPrefix(territory, digits, loaded)
        val nsn = when {
            matchesTerritory(territory, stripped, loaded) -> stripped
            changed && matchesTerritory(territory, digits, loaded) -> digits
            else -> return NationalAnswer.Refused(Invalid.NOT_A_NUMBER)
        }
        val formatted = formatNumber(territory, nsn, international = false, loaded = loaded)
        val validChars = formatted.all { it in '0'..'9' || it == ' ' || it == '-' || it == '.' || it == '(' || it == ')' }
        if (!validChars || formatted.filter { it in '0'..'9' } != digits) {
            return NationalAnswer.Refused(Invalid.DIGITS_CHANGED)
        }
        return NationalAnswer.Valid(formatted)
    }

    private fun orderCandidates(group: List<Territory>, nsn: String, loaded: Loaded): List<Territory> {
        if (group.size == 1) return group
        val leadingMatched = group.filter { it.leadingDigits != null && loaded.prefixMatch(it.leadingDigits, nsn) != null }
        val rest = group.filter { it !in leadingMatched }
        return leadingMatched + rest
    }

    private fun matchesTerritory(territory: Territory, nsn: String, loaded: Loaded): Boolean {
        val general = territory.generalDescPattern ?: return false
        if (!loaded.fullMatch(general, nsn)) return false
        return territory.typePatterns.any { loaded.fullMatch(it, nsn) }
    }

    private fun stripNationalPrefix(territory: Territory, digits: String, loaded: Loaded): Pair<String, Boolean> {
        val npPattern = territory.nationalPrefixForParsing ?: territory.nationalPrefix ?: return digits to false
        val match = loaded.prefixMatch(npPattern, digits) ?: return digits to false
        val endIdx = match.range.last + 1
        val transform = territory.nationalPrefixTransformRule
        val transformed = if (transform != null && match.groups.size > 1 && match.groups[1] != null) {
            var expanded: String = transform
            for (gi in match.groupValues.lastIndex downTo 1) {
                expanded = expanded.replace("\$$gi", match.groups[gi]?.value.orEmpty())
            }
            expanded + digits.substring(endIdx)
        } else {
            digits.substring(endIdx)
        }
        return transformed to true
    }

    private fun formatsFor(territory: Territory, loaded: Loaded): List<NumberFormat> {
        if (territory.formats.isNotEmpty()) return territory.formats
        val group = loaded.byCallingCode[territory.countryCode].orEmpty()
        return group.firstOrNull { it.isMainCountryForCode }?.formats.orEmpty()
    }

    private fun formatNumber(
        territory: Territory,
        nsn: String,
        international: Boolean,
        loaded: Loaded,
    ): String {
        for (fmt in formatsFor(territory, loaded)) {
            if (fmt.leadingDigits.isNotEmpty() && loaded.prefixMatch(fmt.leadingDigits.last(), nsn) == null) {
                continue
            }
            val match = loaded.fullMatchResult(fmt.pattern, nsn) ?: continue
            var rule = if (international) {
                val intl = fmt.intlFormat ?: fmt.format
                if (intl == "NA") continue
                intl
            } else {
                val npRule = fmt.nationalPrefixFormattingRule ?: territory.nationalPrefixFormattingRule
                val np = territory.nationalPrefix
                if (npRule != null && !np.isNullOrEmpty()) {
                    val expanded = npRule.replace("\$NP", np).replace("\$FG", "\$1")
                    fmt.format.replaceFirst("\$1", expanded)
                } else {
                    fmt.format
                }
            }
            for (gi in match.groupValues.lastIndex downTo 1) {
                rule = rule.replace("\$$gi", match.groupValues[gi])
            }
            return rule
        }
        return nsn
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.content

    private fun asStringList(element: JsonElement?): List<String> = when (element) {
        is JsonPrimitive -> listOf(element.content)
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.content }
        else -> emptyList()
    }

    private fun asObjectList(element: JsonElement?): List<JsonObject> = when (element) {
        is JsonObject -> listOf(element)
        is JsonArray -> element.mapNotNull { it as? JsonObject }
        else -> emptyList()
    }

    private fun String.stripWs(): String = filterNot { it.isWhitespace() }

    companion object {
        const val MAX_DIGITS = 15
        private val VALID_NUMBER_TYPES = listOf(
            "fixedLine", "mobile", "tollFree", "premiumRate", "sharedCost",
            "voip", "personalNumber", "pager", "uan", "voicemail",
        )

        val shared: LanguagePhoneMetadata = LanguagePhoneMetadata {
            CleanupResources.readPhoneMetadataBytes()
        }
    }
}
