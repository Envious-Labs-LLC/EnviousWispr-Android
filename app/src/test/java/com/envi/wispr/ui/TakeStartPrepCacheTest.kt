package com.envi.wispr.ui

import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.providers.PolicyRead
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.telemetry.TakeFacts
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.StructuredTermRestorer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies the warm-take matcher cache in [TakeStartPreparer] and the built-in vocabulary merge cache in
 * [SessionPreferencesSource]: cache hit across separate callable-reference sites, invalidation on term or
 * in-place list mutation, and full bypass for custom injected matcher lambdas.
 */
class TakeStartPrepCacheTest {
    private object SeparateReferenceSite {
        val compile: (List<CustomTerm>) -> StructuredTermRestorer.Matcher = StructuredTermRestorer::compile
    }

    private val scopes = mutableListOf<CoroutineScope>()
    private val ticks = AtomicLong()

    @Before
    fun setUp() {
        TakeStartPreparer.clearMatcherCacheForTest()
        SessionPreferencesSource.clearBuiltinTermsCacheForTest()
        ticks.set(0L)
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        scopes.clear()
        TakeStartPreparer.clearMatcherCacheForTest()
        SessionPreferencesSource.clearBuiltinTermsCacheForTest()
    }

    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun sourceFor(terms: List<CustomTerm>): SessionPreferencesSource {
        val scope = newScope()
        return SessionPreferencesSource(
            preferenceStates = MutableStateFlow(AppPreferencesState()),
            terms = MutableStateFlow(terms),
            migrateLegacyTerms = {},
            log = DictationSessionRig.FakeLog(),
        ).also { it.start(scope) }
    }

    private fun preparerFor(
        source: SessionPreferencesSource,
        compileMatcher: (List<CustomTerm>) -> StructuredTermRestorer.Matcher = SeparateReferenceSite.compile,
        loadPolicy: suspend () -> PolicyRead = { PolicyRead.Fresh(PolishPolicy.Off) },
    ): TakeStartPreparer = TakeStartPreparer(
        preferences = source,
        answerBoundMs = 2_000L,
        preparationBoundMs = 2_000L,
        compileMatcher = compileMatcher,
        loadPolicy = loadPolicy,
        lastReadPolicy = { null },
        clock = { 0L },
        scope = newScope(),
        log = DictationSessionRig.FakeLog(),
    )

    private fun facts() = TakeFacts("0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d", TriggerSource.APP)

    @Test
    fun defaultCompileMatcherHitsCacheAcrossSeparateReferenceSites() = runBlocking {
        val term = CustomTerm(spelling = "EnviousCache", aliases = listOf("envious cash"))
        val firstPublished = mutableListOf<List<Job>>()
        val secondPublished = mutableListOf<List<Job>>()
        val firstFacts = facts()
        val secondFacts = facts()

        val first = preparerFor(sourceFor(listOf(term))).prepare(
            takeId = firstFacts.takeId,
            facts = firstFacts,
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = { firstPublished += it },
            stillStarting = { true },
        )
        val second = preparerFor(sourceFor(listOf(term.copy(aliases = listOf("envious cash"))))).prepare(
            takeId = secondFacts.takeId,
            facts = secondFacts,
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = { secondPublished += it },
            stillStarting = { true },
        )

        val firstMatcher = (first.matcher as Prepared.Ready).value
        val secondMatcher = (second.matcher as Prepared.Ready).value
        assertSame("identical terms from a separate reference site should reuse cached Matcher", firstMatcher, secondMatcher)
        assertEquals("EnviousCache", secondMatcher.restore("envious cash"))
        assertEquals(listOf(1, 2), firstPublished.map { it.size })
        assertEquals("cache hit should publish only the policy job", listOf(1), secondPublished.map { it.size })
        assertEquals(listOf(1L, 2L, 3L), listOf(firstFacts.settingsAnswerMs, firstFacts.matcherReadyMs, firstFacts.policyLoadedMs))
        assertEquals(listOf(4L, 5L, 6L), listOf(secondFacts.settingsAnswerMs, secondFacts.matcherReadyMs, secondFacts.policyLoadedMs))
    }

    @Test
    fun changingTermsInvalidatesMatcherCache() = runBlocking {
        val alpha = CustomTerm(spelling = "AlphaTerm", aliases = listOf("solar wind"))
        val beta = CustomTerm(spelling = "BetaTerm", aliases = listOf("cobalt sky"))
        val alphaEdited = CustomTerm(spelling = "AlphaTerm", aliases = listOf("lunar tide"))

        suspend fun compile(terms: List<CustomTerm>): StructuredTermRestorer.Matcher {
            val prepared = preparerFor(sourceFor(terms)).prepare(
                takeId = facts().takeId,
                facts = facts(),
                admission = null,
                sinceAccepted = { ticks.incrementAndGet() },
                jobs = {},
                stillStarting = { true },
            )
            return (prepared.matcher as Prepared.Ready).value
        }

        val m1 = compile(listOf(alpha))
        val m2 = compile(listOf(alpha, beta))
        val m3 = compile(listOf(alphaEdited, beta))
        val m4 = compile(emptyList())

        assertNotSame(m1, m2)
        assertNotSame(m2, m3)
        assertNotSame(m3, m4)
        assertEquals("AlphaTerm", m1.restore("solar wind"))
        assertEquals("BetaTerm", m2.restore("cobalt sky"))
        assertEquals("AlphaTerm", m3.restore("lunar tide"))
        assertEquals("solar wind", m3.restore("solar wind"))
        assertEquals("cobalt sky", m4.restore("cobalt sky"))
    }

    @Test
    fun mutatingCallerListOrAliasesInPlaceInvalidatesMatcherCache() = runBlocking {
        val aliases = mutableListOf("first alias")
        val mutableTerms = mutableListOf(CustomTerm(spelling = "MutableBrand", aliases = aliases))

        suspend fun prepareWithLiveList(): StructuredTermRestorer.Matcher {
            val prepared = preparerFor(sourceFor(mutableTerms)).prepare(
                takeId = facts().takeId,
                facts = facts(),
                admission = null,
                sinceAccepted = { ticks.incrementAndGet() },
                jobs = {},
                stillStarting = { true },
            )
            return (prepared.matcher as Prepared.Ready).value
        }

        val first = prepareWithLiveList()
        assertEquals("MutableBrand", first.restore("first alias"))

        aliases[0] = "second alias"
        val afterAliasMutation = prepareWithLiveList()
        assertNotSame(first, afterAliasMutation)
        assertEquals("MutableBrand", afterAliasMutation.restore("second alias"))

        mutableTerms += CustomTerm(spelling = "SecondBrand", aliases = listOf("second brand"))
        val afterListMutation = prepareWithLiveList()
        assertNotSame(afterAliasMutation, afterListMutation)
        assertEquals("SecondBrand", afterListMutation.restore("second brand"))
    }

    @Test
    fun customCompileMatcherBypassNeverReadsOrPoisonsCache() = runBlocking {
        val term = CustomTerm(spelling = "DefaultBrand", aliases = listOf("default brand"))
        val warmFirst = (preparerFor(sourceFor(listOf(term))).prepare(
            takeId = facts().takeId,
            facts = facts(),
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = {},
            stillStarting = { true },
        ).matcher as Prepared.Ready).value

        val calls = AtomicInteger()
        val sentinel = StructuredTermRestorer.compile(emptyList())
        val countingPreparer = preparerFor(
            source = sourceFor(listOf(term)),
            compileMatcher = {
                calls.incrementAndGet()
                sentinel
            },
        )
        val firstInjected = (countingPreparer.prepare(
            takeId = facts().takeId,
            facts = facts(),
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = {},
            stillStarting = { true },
        ).matcher as Prepared.Ready).value
        val secondInjected = (countingPreparer.prepare(
            takeId = facts().takeId,
            facts = facts(),
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = {},
            stillStarting = { true },
        ).matcher as Prepared.Ready).value

        assertEquals(2, calls.get())
        assertSame(sentinel, firstInjected)
        assertSame(sentinel, secondInjected)
        assertNotSame(warmFirst, firstInjected)

        val failingPreparer = preparerFor(
            source = sourceFor(listOf(term)),
            compileMatcher = { error("injected compile failure") },
        )
        val failed = failingPreparer.prepare(
            takeId = facts().takeId,
            facts = facts(),
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = {},
            stillStarting = { true },
        )
        assertEquals(Prepared.Failed(DictationSessionCoordinator.KIND_ERROR), failed.matcher)

        val warmAfter = (preparerFor(sourceFor(listOf(term))).prepare(
            takeId = facts().takeId,
            facts = facts(),
            admission = null,
            sinceAccepted = { ticks.incrementAndGet() },
            jobs = {},
            stillStarting = { true },
        ).matcher as Prepared.Ready).value
        assertSame("custom injectors must neither read nor overwrite the default cache", warmFirst, warmAfter)
    }

    @Test
    fun builtinVocabularyCacheHitsInvalidatesAndProtectsAgainstMutation() = runBlocking {
        val userA = CustomTerm(spelling = "EnviousCustom", aliases = listOf("envious custom"))
        val first = SessionPreferencesSource.withUserTermsCached(listOf(userA))
        val second = SessionPreferencesSource.withUserTermsCached(listOf(userA.copy(aliases = listOf("envious custom"))))
        assertSame(first, second)

        val start1 = sourceFor(listOf(userA)).awaitAnswers(2_000L)
        val start2 = sourceFor(listOf(userA.copy(aliases = listOf("envious custom")))).awaitAnswers(2_000L)
        assertSame(first, start1.terms.structuredTerms)
        assertSame(first, start2.terms.structuredTerms)

        val overrideBuiltin = CustomTerm(spelling = "macOS", aliases = listOf("mac custom"))
        val changed = SessionPreferencesSource.withUserTermsCached(listOf(userA, overrideBuiltin))
        assertNotSame(first, changed)
        assertEquals(1, changed.count { it.spelling.equals("macOS", ignoreCase = true) })
        assertEquals(listOf("mac custom"), changed.last { it.spelling == "macOS" }.aliases)

        val aliases = mutableListOf("before")
        val mutable = mutableListOf(CustomTerm(spelling = "LiveWord", aliases = aliases))
        val snap1 = SessionPreferencesSource.withUserTermsCached(mutable)
        aliases[0] = "after"
        val snap2 = SessionPreferencesSource.withUserTermsCached(mutable)
        assertNotSame(snap1, snap2)
        assertEquals(listOf("after"), snap2.last { it.spelling == "LiveWord" }.aliases)

        mutable.clear()
        val snap3 = SessionPreferencesSource.withUserTermsCached(mutable)
        assertNotSame(snap2, snap3)
        assertFalse(snap3.any { it.spelling == "LiveWord" })
        assertTrue(snap3.any { it.spelling == "EnviousWispr" })
    }
}
