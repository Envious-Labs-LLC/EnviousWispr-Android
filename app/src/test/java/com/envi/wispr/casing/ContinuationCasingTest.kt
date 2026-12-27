package com.envi.wispr.casing

import com.envi.wispr.casing.ContinuationCasing.Outcome
import com.envi.wispr.cleanup.DetectedLanguage
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome. When a row fails, a user who continues a sentence sees a stray capital, or worse, a
 * person's name in lowercase.
 *
 * The word lists and the model are the shipped files, read from the source assets.
 */
class ContinuationCasingTest {

    private val shipped = CasingResources(::asset)

    private fun decide(
        language: String,
        left: String,
        dictation: String,
        spellings: Collection<String> = emptyList(),
    ) = ContinuationCasing.decide(left, dictation, spellings, { DetectedLanguage(language, 1f) }, shipped)

    /**
     * Modelled on the Windows app's rows (`SeamCasingOracleTests.cs`), with the text each must insert. This
     * app asks for more certainty, so it keeps German "Arbeiten gehen", which Windows lowers.
     */
    @Test
    fun everyLanguageLowersAnOrdinaryWordAndKeepsWhatMustStay() {
        val rows = listOf(
            Row("en", "Can you ", "Ask them to send it?", "ask them to send it?", Outcome.LOWERED),
            Row("en", "I need to speak with ", "Mark today.", "Mark today.", Outcome.CONTEXT),
            Row("en", "Tomorrow is ", "Monday morning.", "Monday morning.", Outcome.ENGLISH),
            Row("en", "And ", "I think so.", "I think so.", Outcome.ENGLISH),
            Row("en", "He knows ", "I’d’ve helped if I could.", "I’d’ve helped if I could.", Outcome.ENGLISH),
            Row("en", "They lifted the ", "I-beam today.", "I-beam today.", Outcome.ENGLISH),
            Row("en", "Use ", "GitHub today.", "GitHub today.", Outcome.MIXED_CASE),
            Row("en", "Version ", "V2 works.", "V2 works.", Outcome.DIGIT),
            Row("de", "Siehst du ", "Sie dort?", "Sie dort?", Outcome.POLITE),
            Row("de", "Das ist das ", "Haus am See.", "Haus am See.", Outcome.UNKNOWN_WORD),
            Row("de", "Das ist das ", "Essen heute.", "Essen heute.", Outcome.CONTEXT),
            Row("de", "Ich muss jetzt ", "Arbeiten gehen.", "Arbeiten gehen.", Outcome.CONTEXT),
            Row("de", "Ich komme ", "Später nach Hause.", "später nach Hause.", Outcome.LOWERED),
            Row("sv", "Har ", "Ni sett detta?", "Ni sett detta?", Outcome.POLITE),
            Row("sv", "Vi ska ", "Gå hem nu.", "gå hem nu.", Outcome.LOWERED),
            Row("nl", "Ik wil graag ", "IJs eten.", "ijs eten.", Outcome.LOWERED),
            Row("nl", "We varen over het ", "IJ naar Amsterdam.", "IJ naar Amsterdam.", Outcome.MIXED_CASE),
            Row("nl", "Dat is ", "Mijn fiets.", "mijn fiets.", Outcome.LOWERED),
            Row("nl", "Van de ", "USA.", "USA.", Outcome.MIXED_CASE),
            Row("tr", "Yarın ", "Işıkları kapat.", "ışıkları kapat.", Outcome.LOWERED),
            Row("tr", "Bu ", "İnsan iyi.", "insan iyi.", Outcome.LOWERED),
            Row("fr", "Nous devons ", "Aller vite.", "aller vite.", Outcome.LOWERED),
            Row("it", "Dobbiamo ", "Andare via.", "andare via.", Outcome.LOWERED),
            Row("es", "Tenemos que ", "Ir hoy.", "ir hoy.", Outcome.LOWERED),
            Row("pt", "Eu quero ", "Fazer isso hoje.", "fazer isso hoje.", Outcome.LOWERED),
            Row("da", "Han bor ", "I København.", "i København.", Outcome.LOWERED),
            Row("fi", "Haluan ", "Mennä kotiin.", "mennä kotiin.", Outcome.LOWERED),
            Row("ru", "Мне нужно ", "Сделать это.", "сделать это.", Outcome.LOWERED),
        )
        for (row in rows) {
            val answer = decide(row.language, row.left, row.dictation)
            assertEquals("${row.language}: ${row.left}|${row.dictation}", row.inserted to row.outcome, answer.text to answer.outcome)
        }
        assertEquals("a language without a row", ContinuationCasing.LANGUAGES, rows.map { it.language }.toSet())
    }

    @Test
    fun theWordTheUserReportedIsLowered() {
        assertEquals("call me later.", decide("en", "and maybe ", "Call me later.").text)
    }

    @Test
    fun joinedWordsAreKnownByTheirParts() {
        assertEquals("don't call.", decide("en", "please ", "Don't call.").text)
        assertEquals("don’t call.", decide("en", "please ", "Don’t call.").text)
        assertEquals("I’m late.", decide("en", "he knows ", "I’m late.").text)
        assertEquals("Steve's house.", decide("en", "I can't wait to go to ", "Steve's house.").text)
        assertEquals("l'homme est là.", decide("fr", "je crois que ", "L'homme est là.").text)
    }

    @Test
    fun englishMonthAndDayCompoundsAndPossessivesKeepTheirCapital() {
        val rows = listOf(
            Row("en", "we are using ", "May-based figures now.", "May-based figures now.", Outcome.ENGLISH),
            Row("en", "please finish ", "May-related tasks soon.", "May-related tasks soon.", Outcome.ENGLISH),
            Row("en", "we have ", "May-only pricing now.", "May-only pricing now.", Outcome.ENGLISH),
            Row("en", "the deadline is ", "March-end for everyone.", "March-end for everyone.", Outcome.ENGLISH),
            Row("en", "they planned ", "August-only releases this year.", "August-only releases this year.", Outcome.ENGLISH),
            Row("en", "it is ", "May-to-date growth.", "May-to-date growth.", Outcome.ENGLISH),
            Row("en", "we had a ", "Monday-morning standup.", "Monday-morning standup.", Outcome.ENGLISH),
            Row("en", "we are using ", "June-based targets.", "June-based targets.", Outcome.ENGLISH),
            Row("en", "we reviewed ", "May's revenue yesterday.", "May's revenue yesterday.", Outcome.ENGLISH),
            Row("en", "we are using ", "May’s data is ready.", "May’s data is ready.", Outcome.ENGLISH),
            Row("en", "we missed ", "March's deadline again.", "March's deadline again.", Outcome.ENGLISH),
            Row("en", "we are using ", "March’s release went live.", "March’s release went live.", Outcome.ENGLISH),
            Row("en", "we reviewed ", "August's numbers today.", "August's numbers today.", Outcome.ENGLISH),
            Row("en", "we reviewed ", "August’s numbers today.", "August’s numbers today.", Outcome.ENGLISH),
            Row("en", "we need ", "Monday's notes please.", "Monday's notes please.", Outcome.ENGLISH),
            Row("en", "we think ", "May'll be busy this year.", "May'll be busy this year.", Outcome.ENGLISH),
            Row("en", "we think ", "March'll be busy.", "March'll be busy.", Outcome.ENGLISH),
            Row("en", "we think ", "August'd be better.", "August'd be better.", Outcome.ENGLISH),
            Row("en", "it is ", "May's-worth of work.", "May's-worth of work.", Outcome.ENGLISH),
            Row("en", "we use ", "May-based, verified data.", "May-based, verified data.", Outcome.ENGLISH),
            Row("en", "it was ", "May’s.", "May’s.", Outcome.ENGLISH),
        )
        for (row in rows) {
            val answer = decide(row.language, row.left, row.dictation)
            assertEquals("${row.language}: ${row.left}|${row.dictation}", row.inserted to row.outcome, answer.text to answer.outcome)
        }
    }

    @Test
    fun prefixLookalikesOrdinaryCompoundsAndNonEnglishMonthsStillLower() {
        val rows = listOf(
            Row("en", "and ", "Maybe we can go.", "maybe we can go.", Outcome.LOWERED),
            Row("en", "we heard ", "Mayhem broke out.", "mayhem broke out.", Outcome.LOWERED),
            Row("en", "they are ", "Marching down the road.", "marching down the road.", Outcome.LOWERED),
            Row("en", "they ", "Marched all morning.", "marched all morning.", Outcome.LOWERED),
            Row("en", "I ", "Don't do that.", "don't do that.", Outcome.LOWERED),
            Row("en", "and ", "Can't wait anymore.", "can't wait anymore.", Outcome.LOWERED),
            Row("en", "so ", "He'd like that.", "he'd like that.", Outcome.LOWERED),
            Row("en", "and ", "It'll work fine.", "it'll work fine.", Outcome.LOWERED),
            Row("en", "please ", "Check-in at the desk.", "check-in at the desk.", Outcome.LOWERED),
            Row("en", "we have ", "Built-in support here.", "built-in support here.", Outcome.LOWERED),
            Row("en", "we use ", "In-app settings here.", "in-app settings here.", Outcome.LOWERED),
            Row("en", "and ", "Long-term plans work.", "long-term plans work.", Outcome.LOWERED),
            Row("en", "we built ", "Cross-platform code works.", "cross-platform code works.", Outcome.LOWERED),
            Row("en", "we do ", "Day-to-day work continues.", "day-to-day work continues.", Outcome.LOWERED),
            Row("en", "it is ", "Well-known behavior.", "well-known behavior.", Outcome.LOWERED),
            Row("da", "det gælder i ", "August-september hvert år.", "august-september hvert år.", Outcome.LOWERED),
            Row("sv", "det händer i ", "April-maj varje år.", "april-maj varje år.", Outcome.LOWERED),
        )
        for (row in rows) {
            val answer = decide(row.language, row.left, row.dictation)
            assertEquals("${row.language}: ${row.left}|${row.dictation}", row.inserted to row.outcome, answer.text to answer.outcome)
        }
    }

    @Test
    fun wordsTheUserWritesTheirWayKeepTheirCapital() {
        val spellings = listOf("Call", "The Who", "Store")
        assertEquals(Outcome.DICTIONARY, decide("en", "and maybe ", "Call me later.", spellings).outcome)
        assertEquals(Outcome.DICTIONARY, decide("en", "we went to see ", "The Who, again.", spellings).outcome)
        assertEquals("the whole band.", decide("en", "we went to see ", "The whole band.", spellings).text)
        assertEquals("storefront windows.", decide("en", "we looked at ", "Storefront windows.", listOf("Store")).text)
    }

    /** 34 names that are ordinary words or places, as a dictated second thought opens; 26 is the approved floor. */
    @Test
    fun namesThatAreAlsoWordsMostlyKeepTheirCapital() {
        val names = """
            I mentioned it and |Mark said he would be late.
            we spoke and |Grace agreed to help.
            the note said |Bill has the keys.
            I heard |Rose is moving out.
            she told me |Frank called twice.
            he asked whether |Hope was coming along.
            we agreed |Sue would handle it.
            the ticket says |Slack is down again.
            turns out |Google changed the API.
            apparently |Apple shipped it early.
            I read that |Amazon raised prices.
            he said |Tesla recalled the batch.
            I heard |Grant is leaving the team.
            she said |Lily will be late.
            apparently |Olive has the files.
            he told me |Ted approved it.
            we switched and |Linear is much faster.
            I spoke and |Amber sent the design.
            we heard |Baker is retiring.
            I think |Bishop already knows.
            she said |Dawn is handling it.
            apparently |Holly sent it already.
            I heard |Hunter moved to Denver.
            he said |Nick is running late.
            she told me |Pearl called earlier.
            I heard |Ruby got the job.
            apparently |Rust is faster here.
            I read that |Angular dropped support.
            he said |Notion is down.
            I keep notes and |Obsidian syncs them.
            we moved to |Phoenix last spring.
            she works and |Oracle pays well.
            I can't wait to go to |Steve's house.
            we are flying to |Chicago on Friday.
        """.trimIndent().lines().map { it.substringBefore('|') to it.substringAfter('|') }
        val lowered = names.filter { (left, dictation) -> decide("en", left, dictation).outcome == Outcome.LOWERED }
        assertEquals(34, names.size)
        assertTrue("lowered: ${lowered.map { it.second.substringBefore(' ') }}", names.size - lowered.size >= 26)
    }

    // ---- Which language it is ----

    /** [together] is what the field's text and the dictation were recognised as, [alone] the dictation by itself. */
    private fun decideHearing(together: DetectedLanguage?, alone: DetectedLanguage?): ContinuationCasing.Answer {
        val heard = { text: String -> if (text == "and maybe Call me later.") together else alone }
        return ContinuationCasing.decide("and maybe ", "Call me later.", emptyList(), heard, shipped)
    }

    @Test
    fun theTextInTheFieldNamesTheLanguageOfAShortDictation() {
        val english = DetectedLanguage("en", 0.5f)
        for (alone in listOf(null, DetectedLanguage("en", 0.99f), DetectedLanguage("de", 0.89f))) {
            assertEquals("alone: $alone", "call me later.", decideHearing(english, alone).text)
        }
    }

    @Test
    fun anUncertainAConflictingOrAnUnsupportedLanguageKeepsTheCapital() {
        val rows = listOf(
            null to null,
            null to DetectedLanguage("en", 0.99f),
            DetectedLanguage("en", 0.49f) to DetectedLanguage("en", 0.99f),
            DetectedLanguage("en", 0.99f) to DetectedLanguage("de", 0.9f),
            DetectedLanguage("pl", 0.99f) to DetectedLanguage("pl", 0.99f),
            DetectedLanguage("und", 1f) to null,
        )
        for ((together, alone) in rows) {
            val answer = decideHearing(together, alone)
            assertEquals("$together, $alone", "Call me later." to Outcome.LANGUAGE, answer.text to answer.outcome)
        }
    }

    @Test
    fun bcp47RegionAndCaseVariantsReduceBeforeLanguageLookup() {
        val cases = listOf(
            Triple("pt-BR", "Eu quero ", "Fazer isso hoje.") to "fazer isso hoje.",
            Triple("EN_GB", "Can you ", "Ask them to send it?") to "ask them to send it?",
            Triple("de-AT", "Ich komme ", "Später nach Hause.") to "später nach Hause.",
            Triple("FR", "Nous devons ", "Aller vite.") to "aller vite.",
            Triple("IT-IT", "Dobbiamo ", "Andare via.") to "andare via.",
        )
        for ((input, expected) in cases) {
            val (tag, left, dictation) = input
            val answer = decide(tag, left, dictation)
            assertEquals("$tag: $left|$dictation", expected to Outcome.LOWERED, answer.text to answer.outcome)
        }
        val ruLatn = decide("ru-Latn", "eto ", "Privet mir.")
        assertEquals("Privet mir." to Outcome.UNKNOWN_WORD, ruLatn.text to ruLatn.outcome)
    }

    @Test
    fun italianArticulatedPrepositionsLowerWhenInContext() {
        assertEquals("all'inizio del giorno.", decide("it", "siamo ", "All'inizio del giorno.").text)
        assertEquals("dell'ufficio oggi.", decide("it", "parliamo ", "Dell'ufficio oggi.").text)
    }

    private data class Row(val language: String, val left: String, val dictation: String, val inserted: String, val outcome: Outcome)
}

/** A bundled file of `app/src/main/assets/casing`, which the test classpath carries. */
internal fun asset(name: String): ByteBuffer =
    ByteBuffer.wrap(checkNotNull(ContinuationCasingTest::class.java.getResourceAsStream("/casing/$name")) { name }.use { it.readBytes() })
