package com.envi.wispr.cleanup

import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: every dictation compiles dozens of cleanup patterns; caching keeps behavior
 * identical across Unicode and option flags while staying bounded and safe across threads.
 */
class CleaningRegexCacheTest {
    private val unicodeClassFlag: Int = try {
        Pattern.compile("", Pattern.UNICODE_CHARACTER_CLASS)
        Pattern.UNICODE_CHARACTER_CLASS
    } catch (_: IllegalArgumentException) {
        0
    }

    private fun uncached(pattern: String, option: RegexOption? = null): Regex {
        val flags = unicodeClassFlag or (option?.value ?: 0) or
            if (option == RegexOption.IGNORE_CASE) Pattern.UNICODE_CASE else 0
        return Pattern.compile(pattern, flags).toRegex()
    }

    @Test fun repeatedCallsWithSamePatternAndOptionReuseCachedInstance() {
        val pattern = "ew_cache_hit_\\p{L}+"
        val first = cleaningRegex(pattern)
        val second = cleaningRegex(pattern)
        assertSame(first, second)

        val ignoreCaseFirst = cleaningRegex(pattern, RegexOption.IGNORE_CASE)
        val ignoreCaseSecond = cleaningRegex(pattern, RegexOption.IGNORE_CASE)
        assertSame(ignoreCaseFirst, ignoreCaseSecond)
        assertNotSame(first, ignoreCaseFirst)
    }

    @Test fun cacheRetains512EntriesAndEvictsLeastRecentlyUsedEntry() {
        val retained = (0 until 512).map { index ->
            cleaningRegex("ew_cache_lru_$index")
        }
        // Re-reading in insertion order checks every slot hits and keeps slot 0 at the front,
        // then touching slot 0 promotes it so slot 1 becomes least recently used (proves LRU, not FIFO).
        for (index in 0 until 512) {
            assertSame("expected slot $index to stay cached", retained[index], cleaningRegex("ew_cache_lru_$index"))
        }
        assertSame("expected slot 0 touch to hit", retained[0], cleaningRegex("ew_cache_lru_0"))

        val added = cleaningRegex("ew_cache_lru_512")
        assertSame("expected touched slot 0 to survive eviction", retained[0], cleaningRegex("ew_cache_lru_0"))
        for (index in 2 until 512) {
            assertSame("expected slot $index to survive eviction", retained[index], cleaningRegex("ew_cache_lru_$index"))
        }
        assertSame(added, cleaningRegex("ew_cache_lru_512"))

        // Slot 1 should have been evicted when slot 512 filled past the 512-entry bound.
        val recompiled = cleaningRegex("ew_cache_lru_1")
        assertNotSame(retained[1], recompiled)
        assertSame(recompiled, cleaningRegex("ew_cache_lru_1"))
    }

    @Test fun cachedRegexMatchesUncachedPatternBehaviorAcrossOptionsAndUnicode() {
        val cases = listOf(
            Triple("\\w+", null, "maría東京_42"),
            Triple("\\s+", null, "\u00A0\u2028 "),
            Triple("café", null, "CAFÉ"),
            Triple("café", RegexOption.IGNORE_CASE, "CAFÉ"),
            Triple("привет", RegexOption.IGNORE_CASE, "ПРИВЕТ"),
            Triple("^second$", RegexOption.MULTILINE, "first\nsecond\nthird"),
            Triple("a.b", RegexOption.DOT_MATCHES_ALL, "a\nb"),
        )
        for ((pattern, option, input) in cases) {
            assertEquals(
                "pattern=$pattern option=$option input=$input",
                uncached(pattern, option).matches(input),
                cleaningRegex(pattern, option).matches(input),
            )
            assertEquals(
                "contains pattern=$pattern option=$option input=$input",
                uncached(pattern, option).containsMatchIn(input),
                cleaningRegex(pattern, option).containsMatchIn(input),
            )
        }
        assertFalse(cleaningRegex("café").matches("CAFÉ"))
        assertTrue(cleaningRegex("café", RegexOption.IGNORE_CASE).matches("CAFÉ"))
    }

    @Test fun concurrentLookupsAndEvictionsReturnMatchingResultsWithoutError() {
        val threads = 8
        val executor = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until threads).map { worker ->
                executor.submit<Boolean> {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS)) { "start latch timed out" }
                    val shared = cleaningRegex("ew_cache_shared_\\p{L}+", RegexOption.IGNORE_CASE)
                    if (!shared.matches("EW_CACHE_SHARED_Café")) return@submit false
                    for (index in 0 until 128) {
                        val token = "ew_cache_t${worker}_$index"
                        val re = cleaningRegex(token, RegexOption.IGNORE_CASE)
                        if (!re.matches(token.uppercase(Locale.ROOT))) return@submit false
                    }
                    true
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            for (future in futures) {
                assertTrue(future.get(10, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun invalidPatternIsNotCachedAndThrowsNormally() {
        val thrown = runCatching { cleaningRegex("[unclosed") }.exceptionOrNull()
        assertTrue(thrown is PatternSyntaxException)
        assertTrue(cleaningRegex("ew_cache_after_invalid").matches("ew_cache_after_invalid"))
    }
}
