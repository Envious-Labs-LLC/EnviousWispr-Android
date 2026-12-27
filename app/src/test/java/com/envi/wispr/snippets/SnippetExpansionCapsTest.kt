package com.envi.wispr.snippets

import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product outcome (vocab audit P0-1): one take's snippets can add at most [MAX_SNIPPET_FIRINGS_PER_TAKE]
 * expansions and [MAX_SNIPPET_EXPANDED_CHARS] characters, so a repeated trigger can never build a History row
 * too large to read back. A trigger past either cap keeps the spoken words; none are dropped.
 */
class SnippetExpansionCapsTest {
    private fun restored(library: SnippetLibrary, text: String): String {
        val expansion = library.expand(text, SnippetFillIns(Date(0), Locale.US, TimeZone.getTimeZone("UTC")))
        return checkNotNull(expansion.restore(expansion.masked))
    }

    @Test
    fun aRepeatedLargestSnippetStopsAtTheCharacterBudgetAndKeepsTheRestSpoken() {
        val body = "a".repeat(20_000)
        val library = SnippetLibrary(snippets = listOf(newSnippet("sig", body)))
        val fits = MAX_SNIPPET_EXPANDED_CHARS / body.length
        assertEquals(3, fits)

        val actual = restored(library, "backslash sig ".repeat(110))

        assertEquals("$body ".repeat(fits) + "backslash sig ".repeat(110 - fits), actual)
    }

    @Test
    fun aRepeatedShortSnippetStopsAtTheFiringCap() {
        val library = SnippetLibrary(snippets = listOf(newSnippet("hi", "hello")))

        val actual = restored(library, "backslash hi ".repeat(40))

        assertEquals("hello ".repeat(MAX_SNIPPET_FIRINGS_PER_TAKE) + "backslash hi ".repeat(40 - MAX_SNIPPET_FIRINGS_PER_TAKE), actual)
    }

    @Test
    fun takesUnderBothCapsExpandEveryTrigger() {
        val library = SnippetLibrary(snippets = listOf(newSnippet("hi", "hello"), newSnippet("sig", "a".repeat(20_000))))

        val actual = restored(library, "backslash sig and backslash hi.")

        assertEquals("a".repeat(20_000) + " and hello.", actual)
    }

    @Test
    fun repeatedFillInsAllResolveToTheSameDateAndTime() {
        val fillIns = SnippetFillIns(Date(0), Locale.US, TimeZone.getTimeZone("UTC"))
        val one = checkNotNull(fillIns.resolve("{{date}} {{time}}|"))

        assertEquals(one.repeat(500), fillIns.resolve("{{date}} {{time}}|".repeat(500)))
    }
}
