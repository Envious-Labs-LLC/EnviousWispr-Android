package com.envi.wispr.ui

import com.envi.wispr.polish.S1Context
import com.envi.wispr.polish.S1Structure
import com.envi.wispr.polish.S1Styling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drift Guard (#152): the Writing style card says what the Mac says, every chip has a name, and no
 * sentence carries a dash. When this fails, the two products' copy has drifted or a chip is blank.
 */
class S1ControlCopyTest {

    @Test fun everyChipHasADistinctLabel() {
        assertEquals(S1Styling.entries.size, S1Styling.entries.map(S1ControlCopy::label).toSet().size)
        assertEquals(S1Structure.entries.size, S1Structure.entries.map(S1ControlCopy::label).toSet().size)
        assertEquals(S1Context.entries.size, S1Context.entries.map(S1ControlCopy::label).toSet().size)
        for (line in S1ControlCopy.allStrings()) assertTrue(line, line.isNotBlank())
    }

    @Test fun axisLabelsMatchTheMacsVocabulary() {
        assertEquals("Tone", S1ControlCopy.STYLING_LABEL)
        assertEquals("Structure", S1ControlCopy.STRUCTURE_LABEL)
        assertEquals("Context", S1ControlCopy.CONTEXT_LABEL)
    }

    @Test fun casualTonesExplainLowercaseAndFinalPeriod() {
        assertEquals(
            "Keeps sentences lowercase and drops the final period.",
            S1ControlCopy.stylingNote(S1Styling.CASUAL),
        )
        assertEquals(
            "Keeps sentences lowercase and drops the final period.",
            S1ControlCopy.stylingNote(S1Styling.SEMI_CASUAL),
        )
        assertEquals(null, S1ControlCopy.stylingNote(S1Styling.SEMI_FORMAL))
        assertEquals(null, S1ControlCopy.stylingNote(S1Styling.FORMAL))
    }

    @Test fun onlyAutomaticExplainsItself() {
        assertEquals("Lays out longer messages with a greeting or a sign-off as an email.", S1ControlCopy.contextNote(S1Context.AUTO))
        assertEquals(null, S1ControlCopy.contextNote(S1Context.GENERAL))
        assertEquals(null, S1ControlCopy.contextNote(S1Context.EMAIL))
    }

    @Test fun noUserFacingLineCarriesADash() {
        for (line in S1ControlCopy.allStrings()) assertFalse(line, line.contains('—') || line.contains('–'))
    }
}
