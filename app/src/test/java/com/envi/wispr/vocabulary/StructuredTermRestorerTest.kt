package com.envi.wispr.vocabulary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredTermRestorerTest {
    @Test fun exactMultiWordAliasUsesPreferredSpelling() {
        val words = listOf(CustomTerm("Visual Studio Code", aliases = listOf("vs code")))
        assertEquals("I opened Visual Studio Code", restore("I opened vs code", words))
    }

    @Test fun exactSingleAliasAndCanonicalSelfEntryFixCasing() {
        val words = listOf(
            CustomTerm("ChatGPT", aliases = listOf("chatgpt")),
            CustomTerm("iPhone"),
        )
        assertEquals("ChatGPT works on iPhone", restore("chatgpt works on iphone", words))
    }

    @Test fun fuzzyAliasAndCanonicalFallbackAreIndependent() {
        val aliasInput = "coobernettie"
        assertTrue(StructuredTermRestorer.score(aliasInput, "coobernetties") >= StructuredTermRestorer.DEFAULT_THRESHOLD)
        assertTrue(StructuredTermRestorer.score(aliasInput, "kubernetes") < StructuredTermRestorer.DEFAULT_THRESHOLD)
        assertEquals(
            "Kubernetes",
            restore(aliasInput, listOf(CustomTerm("Kubernetes", aliases = listOf("coobernetties")))),
        )
        assertEquals(
            "Kubernetes",
            restore("kuberntes", listOf(CustomTerm("Kubernetes"))),
        )
    }

    @Test fun shortAndDistantWordsAreNotGuessed() {
        assertEquals("use apt to install", restore("use apt to install", listOf(CustomTerm("API"))))
        assertEquals("I like bananas", restore("I like bananas", listOf(CustomTerm("Kubernetes"))))
        assertEquals("gi", restore("gi", listOf(CustomTerm("Go"))))
    }

    @Test fun nearTiedCandidatesAreRejected() {
        val words = listOf(CustomTerm("Kubernetes"), CustomTerm("Kubernotes"))
        assertEquals("kuberntes works", restore("kuberntes works", words))
    }

    @Test fun looseAcceptsWhatDefaultAndStrictReject() {
        val input = "kaberntes"
        assertEquals("Kubernetes", restore(input, listOf(CustomTerm("Kubernetes", minSimilarityOverride = 0.72))))
        assertEquals(input, restore(input, listOf(CustomTerm("Kubernetes"))))
        assertEquals(input, restore(input, listOf(CustomTerm("Kubernetes", minSimilarityOverride = 0.92))))
        assertEquals("Kubernetes", restore("kubernetes", listOf(CustomTerm("Kubernetes", minSimilarityOverride = 0.92))))
    }

    @Test fun compoundPassHandlesOneToThreeTokensAndStopsAtPunctuation() {
        val words = listOf(CustomTerm("ChatGPT"), CustomTerm("OpenAI"))
        assertEquals("I used ChatGPT with OpenAI", restore("I used chat gpt with open a i", words))
        assertEquals("Open. A I", restore("Open. A I", words))
        assertEquals("one two three four", restore("one two three four", listOf(CustomTerm("OneTwoThreeFour"))))
    }

    @Test fun punctuationAndWhitespaceOutsideMatchesArePreserved() {
        val words = listOf(CustomTerm("ChatGPT", aliases = listOf("chatgpt")))
        assertEquals("(ChatGPT),  works!", restore("(chatgpt),  works!", words))
    }

    @Test fun gluedDomainSuffixSurvivesExactAndFuzzyCorrection() {
        val words = listOf(CustomTerm("EnviousWispr", aliases = listOf("Enviousvisper")))
        assertEquals("EnviousWispr.com", restore("Enviousvisper.com", words))
        assertEquals("EnviousWispr.co.uk", restore("Enviousvispr.co.uk", words))
        assertEquals("unrelated.com", restore("unrelated.com", words))
    }

    @Test fun domainCanonicalDoesNotDuplicateOrAppendSuffix() {
        val words = listOf(CustomTerm("GitHub.com", aliases = listOf("githab")))
        assertEquals("GitHub.com", restore("githab.org", words))
    }

    @Test fun numericAndVersionSuffixesAreNotPeeled() {
        val words = listOf(CustomTerm("VersionOne", aliases = listOf("v1")))
        assertEquals(
            "v1.2 v1.2beta v1.2.3rc1 192.168.1.2",
            restore("v1.2 v1.2beta v1.2.3rc1 192.168.1.2", words),
        )
    }

    @Test fun exactReplacementsCannotCascadeIntoAnotherTerm() {
        val words = listOf(
            CustomTerm("Alpha", aliases = listOf("x")),
            CustomTerm("Beta", aliases = listOf("Alpha")),
        )
        assertEquals("Alpha Beta", restore("x Alpha", words))
    }

    @Test fun longestExactMultiWordMatchWinsAndIsProtected() {
        val words = listOf(
            CustomTerm("Alpha Beta Gamma", aliases = listOf("alpha beta gamma")),
            CustomTerm("Wrong", aliases = listOf("beta gamma", "gamma")),
        )
        assertEquals("Alpha Beta Gamma", restore("alpha beta gamma", words))
        assertEquals("Alpha Beta Gamma.com", restore("Alpha Beta Gamma.com", words))
    }

    @Test fun correctCompoundOwnerDeclinesSoOrdinaryAliasCanWinLikeMac() {
        val words = listOf(
            CustomTerm("Annie"),
            CustomTerm("Anika", aliases = listOf("Annie")),
        )
        assertEquals("Anika", restore("Annie", words))
    }

    @Test fun duplicateCanonicalsKeepAllAliasesAndLaterAliasAuthority() {
        val words = listOf(
            CustomTerm("Brand", aliases = listOf("first sound")),
            CustomTerm("Brand", aliases = listOf("second sound")),
        )
        assertEquals("Brand Brand", restore("first sound second sound", words))
    }

    @Test fun fuzzyPeeledAlreadyCorrectSpanIsProtectedFromShorterAliases() {
        val words = listOf(
            CustomTerm("Alpha Beta Gamma", aliases = listOf("Alfa Beta Gamma")),
            CustomTerm("Wrong", aliases = listOf("gamma")),
        )
        assertEquals("Alpha Beta Gamma.com", restore("Alpha Beta Gamma.com", words))
    }

    @Test fun multiWordFuzzyDoesNotUseSingleWordLengthRatioGate() {
        val words = listOf(CustomTerm("Result", aliases = listOf("a beta"), minSimilarityOverride = 0.0))
        assertEquals("Result", restore("alphabet soup", words))
    }

    @Test fun expandedMacDomainSuffixSetAvoidsDuplicateReattachment() {
        val words = listOf(CustomTerm("GitHub.travel", aliases = listOf("githab")))
        assertEquals("GitHub.travel", restore("githab.org", words))
    }

    @Test fun dotBearingExactCompoundCanFixCanonicalCasing() {
        val words = listOf(CustomTerm("D3.js"))
        assertEquals("D3.js", restore("d3.js", words))
    }

    @Test fun exactAliasesRetainArbitraryInternalPunctuation() {
        val terms = listOf(
            CustomTerm("support@example.com", aliases = listOf("help@example.com")),
            CustomTerm("snake_case", aliases = listOf("snake_casee")),
        )
        assertEquals(
            "support@example.com snake_case",
            restore("help@example.com snake_casee", terms),
        )
    }

    @Test fun internalApostrophesAndHyphensRemainPartOfOneToken() {
        val words = listOf(
            CustomTerm("O'Reilly", aliases = listOf("o'reily")),
            CustomTerm("S1-mini", aliases = listOf("s1-miny")),
        )
        assertEquals("O'Reilly and S1-mini", restore("o'reily and s1-miny", words))
    }

    @Test fun noSpacePassKeepsItsFirstOwnerAndPriorityDoesNotMatter() {
        val alpha = CustomTerm("Alpha", aliases = listOf("shared"), priority = 100)
        val beta = CustomTerm("Beta", aliases = listOf("shared"), priority = -100)
        assertEquals("Alpha", restore("shared", listOf(alpha, beta)))
        assertEquals("Alpha", restore("shared", listOf(alpha.copy(priority = -100), beta.copy(priority = 100))))
    }

    @Test fun fourTokenAliasUsesOrdinaryMultiWordAuthority() {
        val term = CustomTerm("Editor", aliases = listOf("the visual studio code"))
        assertEquals("Editor", restore("the visual studio code", listOf(term)))
    }

    @Test fun shortAliasUsesOrdinaryLastWriterAuthority() {
        val words = listOf(
            CustomTerm("Alpha", aliases = listOf("ny")),
            CustomTerm("Beta", aliases = listOf("ny")),
        )
        assertEquals("Beta", restore("ny", words))
    }

    @Test fun ordinaryCanonicalSelfEntryYieldsToAlias() {
        val words = listOf(
            CustomTerm("Alpha", aliases = listOf("ny")),
            CustomTerm("NY"),
        )
        assertEquals("Alpha", restore("ny", words))
    }

    @Test fun noSpaceCanonicalOverwritesAliasOwner() {
        val words = listOf(
            CustomTerm("Alpha", aliases = listOf("react native")),
            CustomTerm("React Native"),
        )
        assertEquals("React Native", restore("react native", words))
    }

    @Test fun fuzzyMultiWordAliasCorrects() {
        val term = CustomTerm("Release", aliases = listOf("teams have shipped"))
        assertEquals("Release", restore("teams have ship", listOf(term)))
    }

    @Test fun stopwordPenaltyRejectsMarginalMultiWordMatch() {
        val guarded = CustomTerm("Release", aliases = listOf("and we shipped"))
        val control = CustomTerm("Release", aliases = listOf("teams have shipped"))
        assertEquals("and we ship", restore("and we ship", listOf(guarded)))
        assertEquals("Release", restore("teams have ship", listOf(control)))
    }

    @Test fun forceAndCaseFlagsCharacterizeCurrentMacRuntimeAsMetadataOnly() {
        val term = CustomTerm(
            "APIKey",
            aliases = listOf("API key"),
            forceReplace = true,
            caseSensitive = true,
        )
        assertEquals("APIKey APIKey", restore("api key API key", listOf(term)))
        assertEquals("apt", restore("apt", listOf(CustomTerm("API", forceReplace = true))))
    }

    @Test fun reservedEmojiTriggerWordsAreNeverConsumed() {
        val words = listOf(
            CustomTerm("Replacement", aliases = listOf("emoji")),
            CustomTerm("Wrong Phrase", aliases = listOf("thumbs up emoji")),
        )
        assertEquals("thumbs up emoji", restore("thumbs up emoji", words))
        assertEquals("emoji.com", restore("emoji.com", words))
    }

    @Test fun matcherIsIdempotent() {
        val matcher = StructuredTermRestorer.compile(
            listOf(CustomTerm("EnviousWispr", aliases = listOf("envious whisper"))),
        )
        val once = matcher.restore("envious whisper works")
        assertEquals(once, matcher.restore(once))
    }

    @Test(timeout = 5_000L)
    fun maximumSupportedFuzzyPoolsCompileAndRestoreWithinBudget() {
        val terms = (0 until 2_000).map { index ->
            CustomTerm(
                spelling = if (index == 1_999) "CanonicalWinner" else "Term%04dZZZ".format(index),
                aliases = listOf(
                    if (index == 1_999) "Supercalifragilistic" else "NoiseAlias%04dABC".format(index),
                ),
            )
        }

        val matcher = StructuredTermRestorer.compile(terms)

        assertEquals("CanonicalWinner", matcher.restore("Supercalifragilistix"))
        assertEquals("CanonicalWinner", matcher.restore("CanonicalWinnet"))
    }

    @Test fun scoringMatchesMacWeightingShape() {
        assertEquals(1.0, StructuredTermRestorer.score("hello", "hello"), 0.001)
        assertEquals(
            0.8894117647058823,
            StructuredTermRestorer.score("kuberntes", "kubernetes"),
            1e-12,
        )
        assertTrue(StructuredTermRestorer.score("kuberntes", "kubernetes") >= StructuredTermRestorer.DEFAULT_THRESHOLD)
        assertTrue(StructuredTermRestorer.score("banana", "kubernetes") < StructuredTermRestorer.DEFAULT_THRESHOLD)
    }

    // S26 build 363, take 08a500c9: lowercase entries turned the heard names "Anand" and "Parvati" lowercase.
    @Test fun lowercaseEntriesKeepTheHeardCapitalsWhileAMixedCaseEntryStillWins() {
        val words = listOf(
            CustomTerm("anand"),
            CustomTerm("parvati"),
            CustomTerm("Arvind", aliases = listOf("irvind")),
        )
        assertEquals(
            "my brother's name is Anand, my sister's name is Parvati and my dad's name is Arvind",
            restore("my brother's name is Anand, my sister's name is Parvati and my dad's name is Irvind", words),
        )
    }

    @Test fun lowercaseEntryStillSpellsTheWordAndKeepsAHeardCapitalFirstLetter() {
        val words = listOf(CustomTerm("parvati"), CustomTerm("arvind", aliases = listOf("irvind")))
        assertEquals("Parvati and Arvind", restore("Parvathi and Irvind", words))
        assertEquals("ask parvati and arvind", restore("ask parvathi and irvind", words))
        assertEquals("ANAND called", restore("ANAND called", listOf(CustomTerm("anand"))))
    }

    @Test fun anEntryWithItsOwnCapitalsAlwaysWins() {
        assertEquals(
            "WisprEyes is on",
            restore("Whisper eyes is on", listOf(CustomTerm("WisprEyes", aliases = listOf("whisper eyes")))),
        )
        assertEquals("WisprEyes works", restore("Wispreyes works", listOf(CustomTerm("WisprEyes"))))
        assertEquals("eBay sells", restore("Ebay sells", listOf(CustomTerm("eBay"))))
    }

    @Test fun lowercaseMultiWordAndCompoundEntriesKeepHeardCapitals() {
        assertEquals("Hi Parvati Devi", restore("Hi Parvati Devi", listOf(CustomTerm("parvati devi"))))
        assertEquals("Hi Parvatidevi", restore("Hi Parvati devi", listOf(CustomTerm("parvatidevi"))))
    }

    @Test fun aPeeledDomainSuffixDoesNotDecideTheNamesCapitals() {
        val words = listOf(CustomTerm("arvind", aliases = listOf("irvind")))
        assertEquals("Arvind.COM", restore("Irvind.COM", words))
        assertEquals("arvind.COM", restore("irvind.COM", words))
    }

    @Test fun onlyATrueCaseDifferenceKeepsTheHeardLetters() {
        assertEquals("ılık", restore("ilik", listOf(CustomTerm("ılık", aliases = listOf("ilik")))))
        assertEquals("ǅuro", restore("ǆuro", listOf(CustomTerm("ǅuro", aliases = listOf("ǆuro")))))
        assertEquals("ǅuro", StructuredTermRestorer.fitHeardCase("ǅuro", "ǆuro"))
        assertEquals("İstanbul", StructuredTermRestorer.fitHeardCase("İstanbul", "istanbul"))
        assertEquals("\uD801\uDC00abc", StructuredTermRestorer.fitHeardCase("\uD801\uDC28abc", "\uD801\uDC00abc"))
        assertEquals("\uD801\uDC00bc", StructuredTermRestorer.fitHeardCase("\uD801\uDC00xc", "\uD801\uDC28bc"))
    }

    @Test fun eachHeardWordKeepsItsCapitalWhenTheWordsPairUp() {
        assertEquals(
            "Hi Parvati Devi",
            restore("Hi Parvathi Devi", listOf(CustomTerm("parvati devi", aliases = listOf("parvathi devi")))),
        )
        assertEquals("O'Brien", StructuredTermRestorer.fitHeardCase("O’Brien", "o'brien"))
        assertEquals("Obrien", StructuredTermRestorer.fitHeardCase("O'Brien", "obrien"))
    }

    @Test fun theMatchersOwnFoldDecidesACaseOnlyMatch() {
        assertEquals("ΟΔΥΣΣΕΑΣ", restore("ΟΔΥΣΣΕΑΣ", listOf(CustomTerm("οδυσσεας"))))
        assertEquals("İpek ΟΔΥΣΣΕΑΣ", StructuredTermRestorer.fitHeardCase("İpek ΟΔΥΣΣΕΑΣ", "ipek οδυσσεας"))
        assertEquals("Ame\u0301lia Devi", StructuredTermRestorer.fitHeardCase("Ame\u0301liah Devi", "ame\u0301lia devi"))
        assertEquals("3D Printer", StructuredTermRestorer.fitHeardCase("3D Printr", "3d printer"))
        assertEquals("Jean-Luc Oneill", StructuredTermRestorer.fitHeardCase("Jean-Luc Oneil", "jean-luc oneill"))
        assertEquals("Anand", restore("2 Anand", listOf(CustomTerm("anand", aliases = listOf("2 anand")))))
        assertEquals("Parvati\u00A0Devi", StructuredTermRestorer.fitHeardCase("Parvathi Devi", "parvati\u00A0devi"))
        assertEquals("Barnes & Noble", StructuredTermRestorer.fitHeardCase("Barnes Noble", "barnes & noble"))
    }

    @Test fun theHeardAndEntryWordsLineUpInOrder() {
        val fit = { heard: String, entry: String -> StructuredTermRestorer.fitHeardCase(heard, entry) }
        assertEquals("New York", fit("New York City", "new york"))
        assertEquals("Example.docs.com", fit("Wiki.Example.com", "example.docs.com"))
        assertEquals("www.Example.COM", fit("Example.COM", "www.example.com"))
        assertEquals("iPhone Pro", fit("iPhone Proo", "iphone pro"))
        assertEquals("Anand Parvati", fit("Anand Parvathi", "anand parvati"))
        assertEquals("Jean-luc Oneill", fit("Jeanluc O’Neil", "jean-luc oneill"))
        assertEquals("Maryjane", fit("Mary Jane", "maryjane"))
        assertEquals("John Maryjane", fit("John Mary Jane", "john maryjane"))
        assertEquals("San francisco", fit("Sanfrancisco", "san francisco"))
        assertEquals("da Vinci", fit("Vincy", "da vinci"))
        assertEquals("Sara sahara", fit("Saria sarah", "sara sahara"))
        assertEquals("Lake Saint Louis", fit("Lake St Louis", "lake saint louis"))
        assertEquals("2Pac", fit("2 Pac", "2pac"))
        assertEquals("Hello", StructuredTermRestorer.fitHeardCase("Good morning", "hello"))
    }

    @Test fun aSentenceOpeningCapitalStaysOnTheWordThatNowOpensIt() {
        val words = listOf(CustomTerm("good morning", aliases = listOf("morning")), CustomTerm("da vinci", aliases = listOf("vincy")))
        assertEquals("Good Morning! I read about da Vinci.", restore("Morning! I read about Vincy.", words))
        assertEquals("\"Da Vinci\" again", restore("\"Vincy\" again", words))
        assertEquals("He yelled “Stop!” Da Vinci kept walking.", restore("He yelled “Stop!” Vincy kept walking.", words))
        assertEquals("“Stop!” said da Vinci.", restore("“Stop!” said Vincy.", words))
        assertEquals("Dr. da Vinci will see you. Da Vinci is late.", restore("Dr. Vincy will see you. Vincy is late.", words))
        assertEquals("I met Prof. da Vinci.", restore("I met prof. Vincy.", words + CustomTerm("Prof", aliases = listOf("prof"))))
        assertEquals("Bring cups, etc. Da Vinci can help.", restore("Bring cups, etc. Vincy can help.", words))
        assertEquals("I met L. da Vinci yesterday.", restore("I met L. Vincy yesterday.", words))
    }

    @Test fun easternEuropeanCcTldsRecognizedAsDomainShapedWithoutDuplicateSuffix() {
        val tlds = listOf("cz", "sk", "hu", "hr", "si", "bg", "ro", "ee", "lt", "lv", "ua")
        for (tld in tlds) {
            val term = CustomTerm("Firma.$tld", aliases = listOf("firmma"))
            assertEquals("tld=$tld", "Firma.$tld", restore("firmma.com", listOf(term)))
            val bare = CustomTerm("Firma", aliases = listOf("firmma"))
            assertEquals("peel tld=$tld", "Firma.$tld", restore("firmma.$tld", listOf(bare)))
        }
    }

    @Test fun structuredTermRestorerKnownDomainSuffixesCoversAllCleanupCountryCodeTlds() {
        val missing = com.envi.wispr.cleanup.CleanupReferenceTables.countryCodeTLDs -
            StructuredTermRestorer.knownDomainSuffixes
        assertEquals("ccTLDs missing from StructuredTermRestorer.knownDomainSuffixes", emptySet<String>(), missing)
    }

    private fun restore(text: String, terms: List<CustomTerm>): String =
        StructuredTermRestorer.restore(text, terms)
}
