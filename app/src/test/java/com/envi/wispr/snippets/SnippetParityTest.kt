package com.envi.wispr.snippets

import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** Product outcomes, checked against the running Mac matcher and transfer document. */
class SnippetParityTest {
    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/snippets/$name")).bufferedReader().use { it.readText() }

    @Test fun macExportPreservesLiteralTextAndMatchesTheSameCommands() {
        val library = SnippetSerializer.decode(fixture("mac-v1.json"))
        assertEquals(library, SnippetSerializer.decode(SnippetSerializer.encode(library)))
        val cases = JSONArray(fixture("mac-delivery.json"))
        val values = SnippetFillIns(Date(0), Locale.US, TimeZone.getTimeZone("UTC"))
        for (index in 0 until cases.length()) {
            val row = cases.getJSONObject(index)
            val input = row.getString("input")
            val expansion = library.expand(input, values)
            val usesClipboard = row.getJSONArray("usedFillIns").toString().contains("clipboard")
            val expected = if (usesClipboard) input else row.getString("finalText")
            assertEquals(input, expected, expansion.restore(expansion.masked))
        }
    }

    @Test fun unavailableLongerTriggerDoesNotFireItsShorterPrefix() {
        val items = listOf(newSnippet("my email", "short"), newSnippet("my email address", "{{clipboard}}"))
        val result = SnippetLibrary(snippets = items).expand("backslash my email address and backslash my email")
        assertEquals("backslash my email address and short", result.restore(result.masked))
    }

    @Test fun dateAndTimeResolveWithoutReadingTheClipboard() {
        val fillIns = SnippetFillIns(Date(0), Locale.US, TimeZone.getTimeZone("UTC"))
        val actual = requireNotNull(fillIns.resolve("{{DATE}} at {{time}}"))
        assertEquals("Jan 1, 1970 at 12:00 AM", actual.replace('\u202F', ' ').replace('\u00A0', ' '))
    }

    @Test fun ambiguousPastedTextNeedsAChoiceAndUnquotedCsvKeepsItsQuote() {
        val empty = SnippetLibrary()
        val ambiguous = """sig = Hello,"Sam"""".trimIndent()
        val preview = SnippetTransfer.preview(ambiguous, SnippetFormat.AUTO, empty)
        assertEquals(ambiguous, preview.ambiguousInput)
        assertEquals("sig", preview.candidates.single().trigger)
        assertEquals("Hello,\"Sam\"", preview.candidates.single().expansion)
        val withHeader = "trigger,text,notes\nsig,Hello,work"
        assertEquals("Hello", SnippetTransfer.preview(withHeader, SnippetFormat.AUTO, empty).candidates.single().expansion)
        assertEquals("""Hello,"Sam"""", SnippetTransfer.preview(ambiguous, SnippetFormat.LIST, empty).candidates.single().expansion)
        val quotedList = "\"sig\": Hello,\"Sam\""
        assertEquals("Hello,\"Sam\"", SnippetTransfer.preview(quotedList, SnippetFormat.AUTO, empty).candidates.single().expansion)
        val mixed = ambiguous + "\n\"bye\",\"Goodbye\""
        val matched = SnippetTransfer.preview(mixed, SnippetFormat.AUTO, empty).candidates
        assertEquals(listOf("sig = Hello" to "Sam", "bye" to "Goodbye"), matched.map { it.trigger to it.expansion })
        assertEquals("5\" screen", SnippetTransfer.preview("screen,5\" screen", SnippetFormat.CSV, empty).candidates.single().expansion)
    }

    @Test fun importKeepsTheWholeTextAndReadsColumnsByTheirNames() {
        val empty = SnippetLibrary()
        fun pairs(text: String, format: SnippetFormat = SnippetFormat.AUTO) =
            SnippetTransfer.preview(text, format, empty).candidates.map { it.trigger to it.expansion }
        assertEquals(listOf("sig" to "Thanks, Sam"), pairs("trigger,text\nsig,Thanks, Sam", SnippetFormat.CSV))
        assertEquals(listOf("sig" to "Thanks"), pairs("text,trigger\nThanks,sig"))
        assertEquals(listOf("sig" to "Thanks, Sam"), pairs("sig,Thanks, Sam", SnippetFormat.CSV))
        val skipped = SnippetTransfer.preview("text,trigger\nThanks,sig\nHi, there,hello", SnippetFormat.CSV, empty)
        assertEquals(listOf("sig" to "Thanks"), skipped.candidates.map { it.trigger to it.expansion })
        assertEquals(1, skipped.skippedLines)
        assertEquals(listOf("booking link" to "https://example.com/book?ref=mobile"), pairs("booking link: https://example.com/book?ref=mobile"))
        assertEquals(listOf("site" to "https://a.b/c?x=1,2"), pairs("site = https://a.b/c?x=1,2", SnippetFormat.LIST))
        val torn = """{"version":1,"keyword":"snippet","snippets":[{"trigger":"sig","expansion":"Hi"}]"""
        val error = assertThrows(IllegalArgumentException::class.java) { SnippetTransfer.preview(torn, SnippetFormat.AUTO, empty) }
        assertTrue(error.message!!.contains("damaged or incomplete"))
        val fileError = assertThrows(IllegalArgumentException::class.java) { SnippetTransfer.preview(torn, SnippetFormat.JSON, empty) }
        assertTrue(fileError.message!!.contains("damaged or incomplete"))
        assertEquals(listOf("form fields" to "Name,Text", "sig" to "Best,Sam"), pairs("form fields,Name,Text\nsig,Best,Sam", SnippetFormat.CSV))
        assertEquals(listOf("https://example.com" to "homepage"), pairs("https://example.com: homepage", SnippetFormat.LIST))
        assertEquals(listOf("{date}" to "September 16"), pairs("{date} = September 16"))
        assertEquals(listOf("sig" to "Thanks"), pairs("text,name\nThanks,sig"))
        assertEquals(listOf("search link" to "https://example.com/search?q="), pairs("search link: https://example.com/search?q="))
        assertEquals(listOf("https://example.com" to "homepage"), pairs("https://example.com, homepage", SnippetFormat.LIST))
        assertEquals(listOf("https://example.com" to "homepage"), pairs("https://example.com= homepage", SnippetFormat.LIST))
        assertEquals(listOf("search" to "https://a.b/?q= more"), pairs("search: https://a.b/?q= more", SnippetFormat.LIST))
        assertEquals(listOf("https://example.com" to "Set MODE=demo"), pairs("https://example.com: Set MODE=demo", SnippetFormat.LIST))
        assertEquals(listOf("signature" to "Best, Sam"), pairs("signature: Best, Sam"))
        assertEquals(listOf("hi" to "there: friend"), pairs("hi, there: friend", SnippetFormat.LIST))
        val fresh = SnippetLibrary(snippets = starterSnippets())
        val own = SnippetTransfer.preview("my signature = Best, Sam", SnippetFormat.LIST, fresh)
        assertTrue(own.alreadySaved.isEmpty())
        assertEquals(setOf(own.candidates.single().id), own.replacesExample)
        val saved = own.commit(fresh, own.replacesExample).snippets.filter { it.trigger == "my signature" }
        assertEquals(listOf("Best, Sam"), saved.map { it.expansion })
        val same = SnippetTransfer.preview(SnippetSerializer.encode(fresh), SnippetFormat.JSON, fresh)
        assertTrue(same.candidates.isEmpty())
        assertEquals(fresh.snippets.size, same.alreadySaved.size)
        val edited = SnippetLibrary(snippets = starterSnippets().map { if (it.trigger == "my signature") it.copy(expansion = "Mine") else it })
        assertEquals(1, SnippetTransfer.preview("my signature = Best, Sam", SnippetFormat.LIST, edited).alreadySaved.size)
        val long = "a".repeat(19_000)
        assertEquals(listOf("long" to long), pairs("long = $long", SnippetFormat.LIST))
        val library = SnippetLibrary(snippets = listOf(newSnippet("sig", "Hi")))
        val marked = "﻿" + SnippetSerializer.encode(library)
        assertEquals(listOf("sig" to "Hi"), pairs(marked))
        assertEquals(SnippetFormat.JSON, SnippetTransfer.preview(marked, SnippetFormat.AUTO, empty).readAs)
    }

    @Test fun oversizedManualSnippetIsRefusedBeforeItCanMakeAnUnrestorableBackup() {
        assertThrows(IllegalArgumentException::class.java) {
            SnippetLibrary().save(null, newSnippet("reply", "a".repeat(20_001)))
        }
    }

    @Test fun aDamagedOrDuplicatedMarkerCannotPublishChangedSavedText() {
        val result = SnippetLibrary(snippets = listOf(newSnippet("signature", "Best,\nSam\n"))).expand("backslash signature.")
        assertNotEquals("Best,\nSam\n", result.masked)
        assertEquals("Best,\nSam\n", result.restore(result.masked + "."))
        assertNull(result.restore("lost the marker"))
        assertNull(result.restore(result.masked + result.masked))
    }
}
