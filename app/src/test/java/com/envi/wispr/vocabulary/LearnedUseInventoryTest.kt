package com.envi.wispr.vocabulary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Product Outcome (#594): a judged fix whose corrected side is a My Words spelling is learned, like the macOS learned alias. One
 * invariant ties a learned pair to My Words: its replacement is text My Words leaves exactly as it is.
 */
class LearnedUseInventoryTest {
    private val sersha = CustomTerm(spelling = "Sersha", aliases = listOf("Sersa", "Searsha"))
    private val terms = listOf(sersha)
    private val matcher = StructuredTermRestorer.compile(terms)

    @Test
    fun aFixToAMyWordsSpellingMayBeSaved() {
        assertNull(learnedSaveRefusal("Sasha", "Sersha", terms))
        assertEquals("Sersha", learnedReplacementSpelling("sersha", terms))
    }

    /** Review r1 #2, r4 #2: as on macOS, only a word's own spelling is a target; an alias or fuzzy near-miss is refused. */
    @Test
    fun aFixToAnAliasOrNearMissIsRefused() {
        assertEquals("Searsha", learnedReplacementSpelling("Searsha", terms))
        assertEquals("claimed_by_vocabulary_term", learnedSaveRefusal("Sasha", "Searsha", terms))
        val kube = listOf(CustomTerm(spelling = "Kubernetes"))
        assertEquals("claimed_by_vocabulary_term", learnedSaveRefusal("cube nettis", "kuberntes", kube))
    }

    @Test
    fun anOrdinaryFixOutsideMyWordsIsStillSaved() {
        assertNull(learnedSaveRefusal("basil", "Bazel", terms))
        assertEquals("Bazel", learnedReplacementSpelling("Bazel", terms))
    }

    @Test
    fun aHeardSpellingMyWordsOwnsIsNeverSaved() {
        assertEquals("heard_form_in_vocabulary", learnedSaveRefusal("Sersa", "Sersha", terms))
        assertEquals("heard_form_in_vocabulary", learnedSaveRefusal("sersha", "Sasha", terms))
    }

    /** Review r3 #3, r4 #4: a spelling another word's alias wins over is not a target. */
    @Test
    fun aSpellingAnotherWordsAliasWinsOverIsRefused() {
        val ny = listOf(CustomTerm(spelling = "NY"), CustomTerm(spelling = "New York", aliases = listOf("ny")))
        assertEquals("New York", StructuredTermRestorer.compile(ny).restore("NY"))
        assertEquals("replacement_rewritten_by_vocabulary", learnedSaveRefusal("Nye", "NY", ny))
    }

    /** Review r2 #4: a replacement longer than the checker accepts is not saved. */
    @Test
    fun aReplacementTheCheckerWouldRefuseIsNotSaved() {
        val long = "S" + "e".repeat(LEARNED_CHECKER_MAX_WORD)
        assertEquals("replacement_too_long_for_checker", learnedSaveRefusal("Sasha", long, terms))
    }

    /** Review r1 #1, r2 #2-#3, r3 #1-#2 and #4: a pair My Words no longer leaves as it is gets forgotten. */
    @Test
    fun aPairIsForgottenWhenMyWordsWouldRewriteItsReplacement() {
        val toWord = LearnedDictionaryPair("h1", "r1", "to-word", "Sasha", "Sersha")
        val ordinary = LearnedDictionaryPair("h2", "r2", "ordinary", "basil", "Bazel")
        val toAlias = LearnedDictionaryPair("h3", "r3", "to-alias", "Sash", "Searsha")
        val dismissed = LearnedDictionaryPair("h4", "r4", "dismissed", null, null)
        val pairs = listOf(toWord, ordinary, toAlias, dismissed)
        fun brokenBy(vararg words: CustomTerm) = learnedPairsBrokenBy(StructuredTermRestorer.compile(words.toList()), pairs)

        assertEquals("unchanged: only the old alias pair", listOf("to-alias"), brokenBy(sersha))
        assertEquals("renamed, old kept as alias", listOf("to-word", "to-alias"), brokenBy(CustomTerm("Saoirse", listOf("Sersha", "Searsha"))))
        assertEquals("case-only edit", listOf("to-word", "to-alias"), brokenBy(CustomTerm("SERSHA")))
        assertEquals("a plain word became an alias", listOf("ordinary", "to-alias"), brokenBy(sersha, CustomTerm("Bazel Build", listOf("Bazel"))))
        assertEquals("removed word", listOf("to-word"),
            learnedPairsBrokenBy(StructuredTermRestorer.compile(emptyList()), pairs, setOf("Sersha")))
    }

    /** Review r6 #1, r7 #1: only a spelling an entry lost counts, by entry; an equivalent alias elsewhere never does. */
    @Test
    fun spellingsAreRemovedPerEntryAndExactly() {
        val cafe = CustomTermRecord(1, CustomTerm("Caf\u00e9"), 0, 0)
        val shop = CustomTermRecord(2, CustomTerm("Coffee Shop", listOf("Cafe\u0301")), 0, 0)
        assertEquals("delete Caf\u00e9", setOf("Caf\u00e9"), learnedSpellingsRemovedFromEntries(listOf(cafe, shop), listOf(shop)))
        assertEquals("delete Coffee Shop", setOf("Coffee Shop"), learnedSpellingsRemovedFromEntries(listOf(cafe, shop), listOf(cafe)))
        assertEquals("unchanged", emptySet<String>(), learnedSpellingsRemovedFromEntries(listOf(cafe, shop), listOf(cafe, shop)))
        val pair = LearnedDictionaryPair("h", "r", "cafe", "caffay", "Caf\u00e9")
        val keepsCafe = StructuredTermRestorer.compile(listOf(cafe.term))
        assertEquals("deleting Coffee Shop keeps Caf\u00e9's fix", emptyList<String>(),
            learnedPairsBrokenBy(keepsCafe, listOf(pair), setOf("Coffee Shop")))
    }

    @Test
    fun aSavedFixToAMyWordsSpellingIsProposedForTheChecker() {
        val inventory = inventory(LearnedDictionaryPair("h", "r", "lesson", "Sasha", "Sersha"))
        assertEquals("Ask Sersha about the deck.", inventory.propose("Ask Sasha about the deck.")?.text)
    }

    @Test
    fun aPairThatPointsAtAnAliasIsNeverProposed() {
        val inventory = inventory(LearnedDictionaryPair("h", "r", "lesson", "Sasha", "Searsha"))
        assertNull(inventory.propose("Ask Sasha about the deck."))
    }

    @Test
    fun aPairWhoseHeardSideMyWordsNowOwnsIsNeverProposed() {
        val inventory = inventory(LearnedDictionaryPair("h", "r", "lesson", "Sersa", "Sersha"))
        assertNull(inventory.propose("Ask Sersa about the deck."))
    }

    @Test
    fun textMyWordsAlreadyClaimsIsLeftToMyWords() {
        val inventory = inventory(LearnedDictionaryPair("h", "r", "lesson", "Sasha", "Sersha"))
        assertNull(inventory.propose("Ask Sasha and Searsha about the deck."))
    }

    private fun inventory(pair: LearnedDictionaryPair) =
        LearnedUseInventory(1L, listOf(pair), matcher, learnedExactForms(terms))
}
