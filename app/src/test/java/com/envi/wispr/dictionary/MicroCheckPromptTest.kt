package com.envi.wispr.dictionary

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Product Outcome: verifies MicroCheckPrompt matches the 85 qualification reference prompts, trims words
 * around the edit, and abstains when over budget or token counting fails.
 */
class MicroCheckPromptTest {
    /**
     * 85 rows from the qualification sets (every trim width, plus the rows that fit at no width), with the token counts and
     * the prompt the Python reference (`window/make_window_cap.py`, the form the add-on was trained and qualified on) chose.
     */
    @Test fun buildsTheExactPromptTheReferenceChose() {
        var rows = 0
        checkNotNull(javaClass.getResourceAsStream("/dictionary/micro-check-prompts.jsonl")).bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() }.forEach { line ->
                val row = JSONObject(line)
                val counts = row.getJSONObject("counts")
                val built = MicroCheckPrompt.build(row.getString("word"), row.getString("a"), row.getString("b")) { prompt ->
                    check(counts.has(prompt)) { "${row.getString("id")}: asked to count a prompt the reference never built" }
                    counts.getInt(prompt)
                }
                val expected = if (row.isNull("expected")) null else row.getString("expected")
                assertEquals(row.getString("id"), expected, built)
                rows++
            }
        }
        assertEquals(85, rows)
    }

    @Test fun trimsAroundTheChangedSpotOnly() {
        val a = "one two three four five six seven basil eight nine ten eleven twelve thirteen fourteen"
        val b = "one two three four five six seven Bazel eight nine ten eleven twelve thirteen fourteen"
        assertEquals(
            "two three four five six seven basil eight nine ten eleven twelve thirteen" to
                "two three four five six seven Bazel eight nine ten eleven twelve thirteen",
            MicroCheckPrompt.trimmed(a, b, 6),
        )
        assertEquals("seven basil eight" to "seven Bazel eight", MicroCheckPrompt.trimmed(a, b, 1))
    }

    @Test fun abstainsWhenNothingFitsOrTheCountFails() {
        assertNull(MicroCheckPrompt.build("Bazel", "run basil now", "run Bazel now") { 50 })
        assertNull(MicroCheckPrompt.build("Bazel", "run basil now", "run Bazel now") { -1 })
    }
}
