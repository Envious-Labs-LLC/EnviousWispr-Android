package com.envi.wispr.ui

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Product Outcome (audit P1-3). When this fails, opening settings stalls on about 1 MB of license text read on the
 * main thread, or the Licenses page shows missing, reordered or blank notices. `loadLicenseNotices` is the only
 * reader of the two notices assets; expected values are literals.
 */
class LicenseNoticesTest {
    private val main = "Main notices header\n\n\"S1-mini\" by \"Superwhisper\"\n"
    private val rust = "Rust crates header\nGENERATED line\n\n\nserde 1.0\n"

    private fun assets(vararg present: Pair<String, String>): (String) -> InputStream {
        val files = present.toMap()
        return { name -> ByteArrayInputStream((files[name] ?: throw FileNotFoundException(name)).toByteArray()) }
    }

    @Test fun noticesAreReadOnTheGivenDispatcherNotTheCaller() {
        var ioThread: Thread? = null
        val executor = Executors.newSingleThreadExecutor { Thread(it, "notices-io-test").also { thread -> ioThread = thread } }
        try {
            val readers = mutableListOf<Thread>()
            val open = assets("THIRD_PARTY_NOTICES.txt" to main, "THIRD_PARTY_NOTICES_RUST.txt" to rust)
            runBlocking {
                loadLicenseNotices({ name -> readers += Thread.currentThread(); open(name) }, executor.asCoroutineDispatcher())
            }
            assertNotSame("the test must not run on the reader's thread", ioThread, Thread.currentThread())
            assertEquals(2, readers.size)
            readers.forEach { assertSame("a notices asset was opened off the given dispatcher", ioThread, it) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun bothNoticesAppearInOrderAsParagraphs() {
        val paragraphs = runBlocking {
            loadLicenseNotices(assets("THIRD_PARTY_NOTICES.txt" to main, "THIRD_PARTY_NOTICES_RUST.txt" to rust))
        }
        assertEquals(
            listOf("Main notices header", "\"S1-mini\" by \"Superwhisper\"", "Rust crates header\nGENERATED line", "serde 1.0"),
            paragraphs,
        )
    }

    @Test fun aMissingMainNoticeShowsItsSentenceAndKeepsTheRustNotices() {
        val paragraphs = runBlocking { loadLicenseNotices(assets("THIRD_PARTY_NOTICES_RUST.txt" to rust)) }
        assertEquals(
            listOf("Third-party notices are unavailable in this build.", "Rust crates header\nGENERATED line", "serde 1.0"),
            paragraphs,
        )
    }

    @Test fun aMissingRustNoticeShowsItsSentenceAndKeepsTheMainNotices() {
        val paragraphs = runBlocking { loadLicenseNotices(assets("THIRD_PARTY_NOTICES.txt" to main)) }
        assertEquals(
            listOf("Main notices header", "\"S1-mini\" by \"Superwhisper\"", "Notices for the dictionary word reader are unavailable in this build."),
            paragraphs,
        )
    }
}
