package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product Outcome (#771): when a row here fails, a dictated email opens "Hi Priya." or closes "Maya.", or an ordinary
 * message loses a full stop its writer wanted.
 */
class EmailMarksTest {
    private fun tidy(text: String, language: CleanupLanguage = CleanupLanguage.Unknown, spoken: Boolean = false) =
        EmailMarks.tidy(text, language, spoken)

    private fun assertUnchanged(text: String) = assertEquals(text, tidy(text))

    /** EG-1 Micro's own answer to a take whose speaker paused after the name, 2026-12-29. */
    @Test fun anEmailWithAPauseAfterTheNameReadsLikeAnEmail() {
        assertEquals(
            "Hi Priya,\n\nYes, we're right on track.\n- The slides are done.\n- I'll send the contract on Friday.\n" +
                "- The team can start on Monday.\n\nTalk soon,\nMaya",
            tidy(
                "Hi Priya.\n\nYes, we're right on track.\n- The slides are done.\n- I'll send the contract on Friday.\n" +
                    "- The team can start on Monday.\n\nTalk soon,\nMaya.",
            ),
        )
    }

    @Test fun aGreetingWithoutAPauseKeepsItsComma() {
        assertEquals("Hi Priya,\n\nThe report is ready.\n\nThanks,\nMaya", tidy("Hi Priya,\n\nThe report is ready.\n\nThanks,\nMaya."))
    }

    @Test fun everyoneWhoIsGreetedGetsAComma() {
        for ((written, expected) in listOf(
            "Hi, Priya." to "Hi, Priya,",
            "Good morning Marcus." to "Good morning Marcus,",
            "Hey Jean-Luc O\u2019Neil." to "Hey Jean-Luc O\u2019Neil,",
            "Hi Priya and Tom." to "Hi Priya and Tom,",
            "Hello everyone." to "Hello everyone,",
            "Hi team." to "Hi team,",
            "Dear Dr. Smith." to "Dear Dr. Smith,",
            "Dear Dr. Mary Jane Smith." to "Dear Dr. Mary Jane Smith,",
            "Hi Priya Shah and Tom Lee." to "Hi Priya Shah and Tom Lee,",
            "Dear \u00C9lodie." to "Dear \u00C9lodie,",
            // The full stop belongs to the name, so the comma follows it.
            "Dear John Smith Jr." to "Dear John Smith Jr.,",
            "Hi Priya S." to "Hi Priya S.,",
        )) assertEquals("$expected\n\nThe office is closed.", tidy("$written\n\nThe office is closed."))
    }

    @Test fun aFirstLineThatIsNotOnlyAGreetingIsLeftAlone() {
        for (line in listOf(
            "Hi.", "Good morning.", "Hi Priya!", "Hi Priya?", "Hi Priya...", "Hi Priya. Thanks.", "Hi Priya, thanks for the file.",
            "Hi, I'm Sam.", "Hi, It\u2019s Maya.", "Hello from Paris.", "Hey stop.", "Priya.", "History Club.",
        )) assertUnchanged("$line\n\nThe office is closed.")
    }

    @Test fun theNameUnderASignOffHasNoFullStop() {
        for ((written, expected) in listOf(
            "Thanks,\nAlex." to "Thanks,\nAlex",
            "Best regards,\nElena Lopez." to "Best regards,\nElena Lopez",
            "Yours sincerely,\nDr. Peter O'Neil." to "Yours sincerely,\nDr. Peter O'Neil",
            "Thanks and best regards,\nMaya and Tom." to "Thanks and best regards,\nMaya and Tom",
            "Talk soon.\nDr. Anna Marie Jones." to "Talk soon,\nDr. Anna Marie Jones",
            "See you soon,\nMaya." to "See you soon,\nMaya",
            "Thanks!\nMaya." to "Thanks!\nMaya",
            "Talk soon\nMaya." to "Talk soon\nMaya",
            // The speaker paused after the sign-off too.
            "Talk soon.\nMaya." to "Talk soon,\nMaya",
            "Talk soon.\nMaya" to "Talk soon,\nMaya",
        )) assertEquals("The office is closed.\n\n$expected", tidy("The office is closed.\n\n$written"))
    }

    @Test fun aNameThatEndsInItsOwnFullStopKeepsIt() {
        for (name in listOf("John Smith Jr.", "Maya S.", "J.R.")) assertUnchanged("The office is closed.\n\nThanks,\n$name")
    }

    @Test fun aLastLineThatIsNotOnlyASignedNameIsLeftAlone() {
        for (end in listOf(
            "Thanks,\nI will call Maya.", "Thanks,\nmaya will call.", "Thanks.", "Thanks,\nMaya?", "Thanks,\nMaya...",
            "Please ask Priya.\nMaya.", "Thanks to the team.\nMaya.", "- Bread\n- Milk.", "The best\nof Maya.",
        )) assertUnchanged("The office is closed.\n\n$end")
    }

    @Test fun aMessageOnOneLineIsLeftAlone() {
        for (text in listOf("Hi Priya.", "Hey, what's up?", "Hi Priya. Running late. Thanks, Maya.", "Thanks, Maya.", "", "\n", "Hi Priya.\n")) {
            assertUnchanged(text)
        }
    }

    @Test fun aFullStopTheUserSpokeStays() {
        assertEquals("Hi Priya,\n\nIt is ready.\n\nThanks,\nMaya.", tidy("Hi Priya.\n\nIt is ready.\n\nThanks,\nMaya.", spoken = true))
    }

    @Test fun anotherLanguageIsLeftAlone() {
        val german = "Hi Anna.\n\nWir sehen uns morgen.\n\nBest,\nMaya."
        assertEquals(german, tidy(german, CleanupLanguage.Known("de")))
        assertEquals("Hi Anna,\n\nSee you.\n\nBest,\nMaya", tidy("Hi Anna.\n\nSee you.\n\nBest,\nMaya.", CleanupLanguage.Known("en")))
    }

    @Test fun lineEndingsAndSpacesStayAsTheyWere() {
        assertEquals("Hi Priya, \r\n\r\nIt is ready.\r\n\r\nThanks,  \r\nMaya\r\n", tidy("Hi Priya. \r\n\r\nIt is ready.\r\n\r\nThanks,  \r\nMaya.\r\n"))
    }
}
