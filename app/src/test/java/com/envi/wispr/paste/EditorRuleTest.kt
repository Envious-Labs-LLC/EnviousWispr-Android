package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Product Outcome: verifies EditorRule.rejection permits insertion only when editable, focused,
 * visible, and admitted across all 16 state combinations.
 */
class EditorRuleTest {
    @Test
    fun `only an editable focused visible admitted editor passes`() {
        assertNull(EditorRule.rejection(editable = true, focused = true, visible = true, admitted = true))
    }

    @Test
    fun `every single missing fact rejects, with its own code`() {
        assertEquals("not_editable", EditorRule.rejection(editable = false, focused = true, visible = true, admitted = true))
        assertEquals("not_focused", EditorRule.rejection(editable = true, focused = false, visible = true, admitted = true))
        assertEquals("not_visible", EditorRule.rejection(editable = true, focused = true, visible = false, admitted = true))
        assertEquals("not_admitted", EditorRule.rejection(editable = true, focused = true, visible = true, admitted = false))
    }

    @Test
    fun `all sixteen combinations pass only when all four hold`() {
        for (mask in 0 until 16) {
            val facts = List(4) { mask shr it and 1 == 1 }
            val passes = EditorRule.rejection(facts[0], facts[1], facts[2], facts[3]) == null
            assertEquals(facts.all { it }, passes)
        }
    }
}
