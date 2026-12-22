package com.envi.wispr.casing

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.DeviceNotRun
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.polish.MlKitLanguageDetector
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Harness contract, run by hand: answers the seams `scripts/eval/casing/score.py` cut from public test
 * sentences, with the shipped decision, the mapped assets and the phone's own language detector. The
 * script does the scoring. The sentences are never committed, so without them this row is NOT RUN.
 */
@RunWith(AndroidJUnit4::class)
class ContinuationCasingScoreTest {

    @Test
    fun answersEverySeam() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "casing-seams.tsv")
        DeviceNotRun.skipUnless(file.isFile, "answersEverySeam", "no seams at $file")
        val seams = file.readLines()

        val out = File(context.cacheDir, "casing-answers.tsv")
        val started = SystemClock.elapsedRealtime()
        MlKitLanguageDetector(context).use { detector ->
            out.bufferedWriter().use { sink ->
                for (seam in seams) {
                    val (language, id, _, _, left, dictation) = seam.split('\t')
                    val answer = ContinuationCasing.decide(left, dictation, emptyList(), detector, CasingResources.from(context.assets))
                    sink.write("$language\t$id\t${answer.outcome}\t${answer.language}\n")
                }
            }
        }
        DebugLogger.log("CasingScore", "${seams.size} seams in ${SystemClock.elapsedRealtime() - started} ms")
        assertEquals(seams.size, out.readLines().size)
    }

    private operator fun List<String>.component6() = this[5]
}
