package com.envi.wispr.dictionary

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.IAsrCallback
import com.envi.wispr.asr.IAsrService
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.FirebaseModelFixture
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import com.envi.wispr.vocabulary.LearnedUseInventory
import com.envi.wispr.vocabulary.StructuredTermRestorer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Harness contract: compares packaged Android token packets and model logits with the staged Mac references. */
@RunWith(AndroidJUnit4::class)
class DictionaryEditJudgeDeviceTest {
    @Test
    fun boundCheckerSeparatesBuildToolFromIngredient() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        verifyReadyFixture(context)
        val buildStarted = SystemClock.elapsedRealtime()
        val buildTool = checkDictionaryUse(context, "Bazel", "Run basil on the build target.", "Run Bazel on the build target.", S1_USE)
        Log.i("DictionaryTiming", "build_tool elapsed_ms=${SystemClock.elapsedRealtime() - buildStarted} verified=${buildTool == true}")
        assertEquals("The packaged worker should approve the build tool within its budget", true, buildTool)

        val recipeStarted = SystemClock.elapsedRealtime()
        val ingredient = checkDictionaryUse(context, "Bazel", "Add fresh basil to the tomato sauce.", "Add fresh Bazel to the tomato sauce.", S1_USE)
        Log.i("DictionaryTiming", "ingredient elapsed_ms=${SystemClock.elapsedRealtime() - recipeStarted} verified=${ingredient == false}")
        assertEquals("The same saved spelling should leave the ingredient alone", false, ingredient)
    }

    @Test
    fun revokingAuthorizationDuringBindStopsTheCheckerRequest() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val checks = AtomicInteger()
        val decision = checkDictionaryUse(
            context, "Bazel", "Run basil on the build target.", "Run Bazel on the build target.", S1_USE,
        ) { checks.incrementAndGet() == 1 }
        assertEquals("Authorization was checked again after the connection arrived", 2, checks.get())
        assertEquals("A request revoked during binding returns no decision", null, decision)
    }

    @Test
    fun boundCheckerApprovesTheActualSpeechServiceMishearing() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getArguments().getString("firebaseDictionaryFixture")?.let { requested ->
            require(requested == "true")
            FirebaseModelFixture.stageParakeet(context)
            FirebaseModelFixture.stageS1(context)
            val folder = File(context.filesDir, "dictionary-qualification")
            check(folder.isDirectory || folder.mkdirs())
            QualificationDictionaryAsset.entries.forEach { asset ->
                FirebaseModelFixture.copyFromTmp(asset.filename, folder)
            }
            FirebaseModelFixture.copyFromTmp("reference-speech.pcm", folder)
        }
        verifyReadyFixture(context)
        val speech = File(context.filesDir, "dictionary-qualification/reference-speech.pcm")
        assertTrue("The silent qualification sample must be staged", speech.isFile)
        val connected = CompletableDeferred<IAsrService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(IAsrService.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                connected.completeExceptionally(IllegalStateException("Speech service disconnected"))
            }
        }
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, connection, Context.BIND_AUTO_CREATE))
        try {
            val result = CompletableDeferred<String>()
            val asr = withTimeout(10_000) { connected.await() }
            asr.transcribeFile(speech.path, object : IAsrCallback.Stub() {
                override fun onResult(text: String?) {
                    result.complete(text.orEmpty())
                }
                override fun onError(message: String?) {
                    result.completeExceptionally(IllegalStateException("Speech fixture failed"))
                }
                override fun onFailure(reason: Int, detail: String?) {
                    result.completeExceptionally(IllegalStateException("Speech fixture failed ($reason)"))
                }
            })
            val raw = withTimeout(30_000) { result.await() }.trim()
            assertTrue("The real speech service must produce the known mishearing", "basil" in raw.lowercase())
            val inventory = LearnedUseInventory(
                revision = 0,
                pairs = listOf(LearnedDictionaryPair("heard", "replacement", "fixture", "basil", "Bazel")),
                manualMatcher = StructuredTermRestorer.compile(emptyList()),
            )
            val proposal = checkNotNull(inventory.propose(raw))
            assertEquals("Run Bazel on the build target.", proposal.text)
            // Keep the real ASR service bound during the timed dictionary request.
            val started = SystemClock.elapsedRealtime()
            val approved = checkDictionaryUse(context, proposal.spelling, raw, proposal.text, S1_USE)
            Log.i("DictionaryTiming", "retained_speech elapsed_ms=${SystemClock.elapsedRealtime() - started} verified=${approved == true}")
            assertEquals(true, approved)
        } finally {
            EngineBindings.unbind(connection)
        }
    }

    // A normal take cannot request this worker while Dictionary consent is still verifying the files.
    // Keep the worker cold for the measured bind, but use the same precondition without changing consent.
    private suspend fun verifyReadyFixture(context: Context) = withContext(Dispatchers.IO) {
        val assets = File(context.filesDir, "dictionary-qualification")
        assertTrue("The staged lab inputs must verify before timing the checker",
            DictionaryUseJudge.baseFile(context) != null && ModelStorage.isReady(context, ModelManifest.s1) &&
                QualificationDictionaryAsset.entries.all { it.matches(assets) })
    }

    @Test
    fun packagedCheckerSeparatesBuildToolFromIngredient() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val assets = File(context.filesDir, "dictionary-qualification")
        assertEquals(true, DictionaryUseJudge.decide(
            context, assets, "Bazel", "Run basil on the build target.", "Run Bazel on the build target.",
        ))
        assertEquals(false, DictionaryUseJudge.decide(
            context, assets, "Bazel", "Add fresh basil to the tomato sauce.", "Add fresh Bazel to the tomato sauce.",
        ))
    }

    @Test
    fun packagedBridgeMatchesMacPacketsAndLogits() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val assets = File(context.filesDir, "dictionary-qualification")
        val fixtures = JSONArray(File(assets, "fixtures.json").readText())
        val expectedLogits = JSONObject(File(assets, "mac-reference.json").readText())
        assertTrue("Seven encoded fixtures must be staged", fixtures.length() == 7)
        assertTrue("Three Mac model outputs must be staged", expectedLogits.length() == 3)
        val judgedPackets = mutableMapOf<String, IntArray>()
        val seen = mutableSetOf<String>()

        DictionaryTokenizer(File(assets, "tokenizer.json")).use { tokenizer ->
            for (index in 0 until fixtures.length()) {
                val fixture = fixtures.getJSONObject(index)
                val name = fixture.getString("name")
                assertTrue("Duplicate fixture: $name", seen.add(name))
                val packet = tokenizer.encode(
                    fixture.getString("original"), fixture.getString("corrected"), fixture.getString("context"),
                )
                val buffer = ByteBuffer.wrap(File(assets, "reference/$name.bin").readBytes())
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asIntBuffer()
                val expected = IntArray(DictionaryTokenizer.PACKED_SIZE).also { buffer.get(it) }
                assertTrue("Wrong Android input packet for $name", expected.contentEquals(packet))
                if (expectedLogits.has(name)) judgedPackets[name] = packet
            }
        }

        val judge = DictionaryEditJudge(File(assets, "edit-judge-recovered-fp16-storage.onnx"))
        assertTrue("All model fixtures must have encoded packets", judgedPackets.size == expectedLogits.length())
        for ((name, packet) in judgedPackets) {
            val actual = judge.logits(packet)
            val mac = expectedLogits.getJSONArray(name)
            val first = mac.getDouble(0)
            val second = mac.getDouble(1)
            assertTrue("Unexpected logits for $name", abs(actual[0] - first) < 0.05 && abs(actual[1] - second) < 0.05)
        }
    }
}
