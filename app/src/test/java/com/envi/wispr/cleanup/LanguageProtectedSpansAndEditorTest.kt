package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: the shared immutable UTF-16 snapshot, atomic editor, protected-spans detector,
 * and canonical language-alias resolution protect already-written numbers, addresses, money,
 * measurements, NFD combining marks, and emoji from partial or cross-boundary corruption (#1677).
 */
class LanguageProtectedSpansAndEditorTest {

    @Test fun canonicalLanguageAliasesMatchMacLanguageNormalizer() {
        assertEquals("no", CleanupLanguagePolicy.baseCode("nb"))
        assertEquals("no", CleanupLanguagePolicy.baseCode("nb-NO"))
        assertEquals("no", CleanupLanguagePolicy.baseCode("nn_NO"))
        assertEquals("zh", CleanupLanguagePolicy.baseCode("cmn"))
        assertEquals("zh", CleanupLanguagePolicy.baseCode("cmn-Hans"))
        assertEquals("zh", CleanupLanguagePolicy.baseCode("yue-HK"))
        assertEquals(CleanupLanguage.Known("no"), CleanupLanguagePolicy.resolve(DetectedLanguage("nb-NO", 0.95f)))
        assertEquals(CleanupLanguage.Known("zh"), CleanupLanguagePolicy.resolve(DetectedLanguage("yue", 0.95f)))
    }

    @Test fun protectedSpansClassifyAddressesNumbersMoneyAndMeasurements() {
        val text = "Mail test@example.com oder xn--bcher-kva.de/hilfe, 12 Euro, € 25, 48 Prozent, 3,5 kg."
        val snapshot = LanguageTextSnapshot(text)
        val spans = LanguageProtectedSpans.collect(snapshot)
        val byText = spans.associate { snapshot.substring(it.range)!! to it.kind }

        assertEquals(LanguageProtectedSpan.Kind.ADDRESS, byText["test@example.com"])
        assertEquals(LanguageProtectedSpan.Kind.ADDRESS, byText["xn--bcher-kva.de/hilfe,"])
        assertEquals(LanguageProtectedSpan.Kind.NUMBER, byText["12"])
        assertEquals(LanguageProtectedSpan.Kind.MONEY, byText["Euro,"])
        assertEquals(LanguageProtectedSpan.Kind.MONEY, byText["€"])
        assertEquals(LanguageProtectedSpan.Kind.NUMBER, byText["25,"])
        assertEquals(LanguageProtectedSpan.Kind.NUMBER, byText["48"])
        assertEquals(LanguageProtectedSpan.Kind.MEASUREMENT, byText["Prozent,"])
        assertEquals(LanguageProtectedSpan.Kind.NUMBER, byText["3,5"])
        assertEquals(LanguageProtectedSpan.Kind.MEASUREMENT, byText["kg."])

        assertTrue(LanguageProtectedSpans.isMeasurementOrCurrencyUnit("Liter"))
        assertTrue(LanguageProtectedSpans.isMeasurementOrCurrencyUnit("Euro."))
        assertTrue(LanguageProtectedSpans.isTemperatureOrPercentUnit("Prozent"))
        assertTrue(LanguageProtectedSpans.isTemperatureOrPercentUnit("°C"))
        assertFalse(LanguageProtectedSpans.isTemperatureOrPercentUnit("kg"))
    }

    @Test fun lineBreaksPreventUnitOrCurrencyProtectionAcrossLines() {
        val snapshot = LanguageTextSnapshot("48\nProzent und 12\nEuro")
        val spans = LanguageProtectedSpans.collect(snapshot)
        assertEquals(listOf("48", "12"), spans.map { snapshot.substring(it.range) })
        assertTrue(spans.all { it.kind == LanguageProtectedSpan.Kind.NUMBER })
    }

    @Test fun snapshotRefusesGraphemeClusterSplitsAndStaleSnapshots() {
        val text = "Cafe\u0301 \uD83D\uDCDE ok"
        val snapshot = LanguageTextSnapshot(text)
        val other = LanguageTextSnapshot("Different text")
        assertNotEquals(snapshot.identity, other.identity)

        // Splitting 'e' + U+0301 combining acute accent (offset 4 sits between 'e' at 3 and '\u0301' at 4).
        assertFalse(snapshot.isCharacterBoundary(4))
        assertEquals(
            LanguageMintResult.Failure(LanguageEditRefusal.SplitsCharacter),
            snapshot.edit(Utf16Range(0, 4), "Caf"),
        )
        // Splitting surrogate pair for 📞 (indices 6 and 7).
        assertFalse(snapshot.isScalarBoundary(7))
        assertNull(snapshot.substring(Utf16Range(6, 7)))
        assertEquals(
            LanguageMintResult.Failure(LanguageEditRefusal.SplitsCharacter),
            snapshot.edit(Utf16Range(6, 7), "x"),
        )
        // Stale snapshot rejected on apply.
        val validEdit = (snapshot.edit(Utf16Range(9, 11), "OK") as LanguageMintResult.Success).edit
        assertEquals(
            LanguageEditOutcome.Refused(LanguageEditRefusal.StaleSnapshot),
            LanguageTextEditor.apply(listOf(validEdit), other),
        )
        assertEquals(
            LanguageEditOutcome.Applied("Cafe\u0301 \uD83D\uDCDE OK"),
            LanguageTextEditor.apply(listOf(validEdit), snapshot),
        )
    }

    @Test fun editorEnforcesPermissionsAtomicallyIncludingForgedEdits() {
        val snapshot = LanguageTextSnapshot("um halb 8. dann 9 Leute")
        // "halb 8." = [3, 10), chunk "8." = [8, 10), chunk "9" = [16, 17).
        val honest = (snapshot.editReplacingClockChunks(Utf16Range(3, 10), listOf(Utf16Range(8, 10)), "7:30.") as LanguageMintResult.Success).edit
        assertEquals(
            LanguageEditOutcome.Applied("um 7:30. dann 9 Leute"),
            LanguageTextEditor.apply(listOf(honest), snapshot),
        )

        // Dropped closing punctuation, chunk outside range, overlapping/unordered chunks, empty chunk list.
        val badClockProposals = listOf(
            Triple(Utf16Range(3, 10), listOf(Utf16Range(8, 10)), "7:30"),
            Triple(Utf16Range(3, 9), listOf(Utf16Range(8, 10)), "7:30."),
            Triple(Utf16Range(3, 17), listOf(Utf16Range(8, 10), Utf16Range(8, 10)), "x"),
            Triple(Utf16Range(3, 17), listOf(Utf16Range(16, 17), Utf16Range(8, 10)), "x"),
            Triple(Utf16Range(3, 10), emptyList(), "7:30."),
        )
        for ((range, chunks, repl) in badClockProposals) {
            assertEquals(
                LanguageMintResult.Failure(LanguageEditRefusal.NotAClockChunk),
                snapshot.editReplacingClockChunks(range, chunks, repl),
            )
        }

        // Forged edit that drops closing punctuation is still refused by the editor on apply.
        val forgedDropped = LanguageTextEdit(
            range = Utf16Range(3, 10),
            replacement = "7:30",
            snapshotIdentity = snapshot.identity,
            permission = LanguageTextEdit.Permission.ReplacesClockChunks(listOf(Utf16Range(8, 10))),
        )
        assertEquals(
            LanguageEditOutcome.Refused(LanguageEditRefusal.NotAClockChunk),
            LanguageTextEditor.apply(listOf(forgedDropped), snapshot),
        )

        // Plain edit crossing a number span is refused.
        val plain = (snapshot.edit(Utf16Range(3, 10), "7:30.") as LanguageMintResult.Success).edit
        val plainOutcome = LanguageTextEditor.apply(listOf(plain), snapshot)
        assertTrue(plainOutcome is LanguageEditOutcome.Refused && plainOutcome.refusal is LanguageEditRefusal.IntersectsProtectedSpan)

        // Digit-regrouping edit refuses digit changes or non-ASCII digits.
        val postcodeSnap = LanguageTextSnapshot("10.115")
        assertEquals(
            LanguageMintResult.Failure(LanguageEditRefusal.ChangesDigits),
            postcodeSnap.editRegroupingDigits(Utf16Range(0, 6), "10116"),
        )
        val arabicDigitSnap = LanguageTextSnapshot("1\u0660")
        assertEquals(
            LanguageMintResult.Failure(LanguageEditRefusal.ChangesDigits),
            arabicDigitSnap.editRegroupingDigits(Utf16Range(0, 2), "10"),
        )
    }
}
