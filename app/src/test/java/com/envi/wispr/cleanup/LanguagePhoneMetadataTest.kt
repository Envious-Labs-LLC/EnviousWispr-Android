package com.envi.wispr.cleanup

import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: pure-Kotlin phone-number metadata over pinned libphonenumber v9.0.40
 * `phone-number-metadata.json` validates and formats international (including shared calling
 * codes like Canadian `+1`) and domestic regional phone numbers without ever altering a digit
 * and fails closed to `Unavailable` when metadata is missing or corrupt (#1677).
 */
class LanguagePhoneMetadataTest {

    private val metadata = LanguagePhoneMetadata.shared

    private fun formatted(digits: String): String? =
        (metadata.international(digits) as? LanguagePhoneMetadata.Answer.Valid)?.number?.formatted

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun bundledMetadataMatchesPinnedSha256AndReferenceJson() {
        val refText = checkNotNull(
            CleanupResources::class.java.getResourceAsStream("/cleanup/reference.json"),
        ).bufferedReader().use { it.readText() }
        val pins = Json.parseToJsonElement(refText).jsonObject.getValue("sha256").jsonObject
        val metaBytes = checkNotNull(CleanupResources.readPhoneMetadataBytes())
        assertEquals(
            "76d69e03de3b98f8c365c80236e5786726aa48be93551f4ea9bbc8df62be1944",
            sha256(metaBytes),
        )
        assertEquals(pins.getValue("phone-number-metadata.json").jsonPrimitive.content, sha256(metaBytes))
        val licenseBytes = checkNotNull(
            CleanupResources::class.java.getResourceAsStream("/cleanup/libphonenumber-LICENSE.txt"),
        ).use { it.readBytes() }
        assertEquals(pins.getValue("libphonenumber-LICENSE.txt").jsonPrimitive.content, sha256(licenseBytes))
    }

    @Test fun validInternationalNumbersMatchMacPhoneNumberKitGroupingAndKeepEveryDigit() {
        val cases = listOf(
            "491769087654" to "+49 176 9087654",
            "4317894321" to "+43 1 7894321",
            "436649081122" to "+43 664 9081122",
            "390687708990" to "+39 06 8770 8990",
            "46319876543" to "+46 31 987 65 43",
            "16047291846" to "+1 604 729 1846",
            "79161234567" to "+7 916 123 45 67",
            "81345678901" to "+81 3 4567 8901",
            "3226017744" to "+32 2 601 77 44",
            "442070313000" to "+44 20 7031 3000",
            "687751234" to "+687 75 12 34",
        )
        for ((digits, expected) in cases) {
            val answer = metadata.international(digits)
            assertTrue("$digits -> $answer", answer is LanguagePhoneMetadata.Answer.Valid)
            val valid = (answer as LanguagePhoneMetadata.Answer.Valid).number
            assertEquals(digits, expected, valid.formatted)
            assertEquals(digits, valid.countryCode + valid.nationalNumber)
            assertEquals(digits, valid.formatted.filter { it in '0'..'9' })
        }
    }

    @Test fun invalidNonDigitAndTrunkPrefixDroppingInputsAreRefused() {
        for (bad in listOf("49176", "3908770899", "999999999999", "4930", "0049301234567")) {
            assertEquals(
                bad,
                LanguagePhoneMetadata.Answer.Refused(LanguagePhoneMetadata.Invalid.NOT_A_NUMBER),
                metadata.international(bad),
            )
        }
        for (nonDigit in listOf("", "4", "+491769087654", "49 176 9087654", "4917690876541234", "\u0664\u0669\u0661\u0667\u0666\u0669\u0660\u0668\u0667\u0666\u0665\u0664", "49176908765a")) {
            assertEquals(
                nonDigit,
                LanguagePhoneMetadata.Answer.Refused(LanguagePhoneMetadata.Invalid.NOT_DIGITS),
                metadata.international(nonDigit),
            )
        }
        // UK trunk zero must refuse with DIGITS_CHANGED rather than silently dropping the 0.
        assertEquals(
            LanguagePhoneMetadata.Answer.Refused(LanguagePhoneMetadata.Invalid.DIGITS_CHANGED),
            metadata.international("4402070313000"),
        )
        assertEquals("+44 20 7031 3000", formatted("442070313000"))
    }

    @Test fun domesticNationalFormattingAndCallingCodeLookupMatchMacParity() {
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("030 860800"), metadata.national("030860800", "DE"))
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("01512 2916272"), metadata.national("015122916272", "DE"))
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("0781 975998"), metadata.national("0781975998", "DE"))
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("078 197 59 98"), metadata.national("0781975998", "CH"))
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("(02) 9374 4000"), metadata.national("0293744000", "AU"))
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("(212) 555-1234"), metadata.national("2125551234", "US"))
        assertEquals(LanguagePhoneMetadata.NationalAnswer.Valid("75.12.34"), metadata.national("751234", "NC"))
        assertEquals(
            LanguagePhoneMetadata.NationalAnswer.Refused(LanguagePhoneMetadata.Invalid.NOT_A_NUMBER),
            metadata.national("05111234567", "AT"),
        )

        for (code in listOf("1", "7", "41", "44", "49", "420", "886")) {
            assertEquals(code, true, metadata.isAssignedCallingCode(code))
        }
        for (code in listOf("0", "2", "999", "4917", "", "4a", "\u0664\u0669")) {
            assertEquals(code, false, metadata.isAssignedCallingCode(code))
        }
    }

    @Test fun missingCorruptMetadataFailsClosedAndConcurrentCallsStayConsistent() {
        val missing = LanguagePhoneMetadata { null }
        assertTrue(missing.international("491769087654") is LanguagePhoneMetadata.Answer.Unavailable)
        assertTrue(missing.international("491769087654") is LanguagePhoneMetadata.Answer.Unavailable)
        assertNull(missing.isAssignedCallingCode("49"))

        val corrupt = LanguagePhoneMetadata { """{"nope":1}""".toByteArray() }
        assertEquals(
            LanguagePhoneMetadata.Answer.Unavailable("phone metadata did not decode"),
            corrupt.international("491769087654"),
        )

        val inputs = listOf("491769087654", "390687708990", "49176", "16047291846")
        val expected = inputs.map { metadata.international(it) }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (0 until 200).map { round ->
                val idx = round % inputs.size
                pool.submit(Callable { metadata.international(inputs[idx]) == expected[idx] })
            }
            assertTrue(futures.all { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }
}
