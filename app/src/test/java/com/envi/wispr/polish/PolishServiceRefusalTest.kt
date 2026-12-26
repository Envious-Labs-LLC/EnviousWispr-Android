package com.envi.wispr.polish

import android.content.SharedPreferences
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingEvidenceStamp
import com.envi.wispr.processing.ProcessingObservation
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import com.envi.wispr.processing.ProcessingUsage
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.providers.ProviderKeyCheck
import com.envi.wispr.providers.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome (F4) + Drift Guard (F4 & F9 native C++ contract).
 * When the behavioral rows fail, a dense or non-Latin sentence that exceeds context discards earlier polished parts
 * of a multi-part take and disqualifies a working backend (`generationFailed = true`) in `ProcessingQualification`.
 */
class PolishServiceRefusalTest {
    private val contextId = "a".repeat(64)
    private val sha = "b".repeat(64)
    private val cpu = ProcessingBackend.CPU
    private val custom = ProcessingPreference.DEFAULT.custom(listOf(cpu))

    /**
     * Product Outcome (F4): MNN and portable S1 prompt-context refusals map to `Answer.Refused` (never `LOCAL_FAILED`),
     * preserving earlier polished parts in `PolishParts.polish` and keeping a single over-context take at
     * `OUTPUT_REJECTED` (`generationFailed = false`).
     * REVERT: route all `"ERROR:"` outputs to `PolishParts.Answer.Failed(PolishReason.LOCAL_FAILED)`.
     */
    @Test fun promptContextRefusalsPreservePriorPartsAndDoNotStrikeHealthyBackend() {
        val part1 = "Please send the quarterly update to everyone on the team before five."
        val part2 = "Ж".repeat(700)
        val parts = listOf(PolishParts.Part(part1, " "), PolishParts.Part(part2, ""))

        for (refusal in listOf("ERROR: prompt exceeds context", "ERROR: S1 prompt exceeds the mobile context limit")) {
            val classified = classifyLocalGenerationOutput(part2, refusal, end = null)
            assertEquals(PolishParts.Answer.Refused("prompt exceeds context"), classified)

            val multi = PolishParts.polish(parts, 10_000L, { 0L }, { false }, {}) { part, _ ->
                if (part == part1) classifyLocalGenerationOutput(part, "Please send the quarterly update to the team before 5.", GenerationEnd("eos", 12, 300, 128))
                else classifyLocalGenerationOutput(part, refusal, null)
            }
            assertEquals(
                "earlier polished part survives while oversized part keeps cleaned words",
                PolishParts.Result.Text("Please send the quarterly update to the team before 5. $part2", accepted = 1),
                multi,
            )

            // Single-part over-context take resolves to OUTPUT_REJECTED -> generationFailed == false -> backend stays qualified.
            val single = PolishParts.polish(listOf(PolishParts.Part(part2, "")), 10_000L, { 0L }, { false }, {}) { part, _ ->
                classifyLocalGenerationOutput(part, refusal, null)
            }
            assertEquals(PolishParts.Result.Failed(PolishReason.OUTPUT_REJECTED), single)
            val reason = (single as PolishParts.Result.Failed).reason
            val generationFailed = reason == PolishReason.LOCAL_FAILED
            assertFalse("prompt-context refusal must not mark generationFailed", generationFailed)

            val prefs = MemoryPreferences()
            val repo = ProviderConfigurationRepository(prefs, NoSecrets) { _, _ -> ProviderKeyCheck.Accepted }
            repo.setS1Processing(custom)
            repo.setS1Qualification(ProcessingQualification.of(contextId, setOf(cpu)))
            repo.recordProcessing(
                ProcessingObservation(
                    takeId = "take-1", requestId = 1L, completedAtMs = 1L, contextToken = "local", reason = reason,
                    speechPreference = custom,
                    local = ProcessingUsage(
                        backend = cpu, contextId = contextId, preference = custom, acceptedLocalText = false,
                        failedBackendCodes = if (generationFailed) cpu.wire else "", runtimeFailed = false,
                        modelId = LocalPolishModel.EG1_MICRO.wire, artifactStamp = "installed", artifactSha256 = sha,
                        generationStamp = ProcessingEvidenceStamp(1, 200), generationFailed = generationFailed,
                    ),
                    takeAcceptedAtMs = 1L, localPreference = custom,
                ),
            )
            assertEquals("healthy backend remains qualified", setOf(cpu), repo.loadS1Qualification().backends)
        }
    }

    /**
     * Product Outcome (F4 two-way control): real native engine errors still map to `Answer.Failed(LOCAL_FAILED)` so a
     * genuinely broken backend IS reported (`generationFailed = true`).
     */
    @Test fun genuineNativeEngineErrorsStillFailWithLocalFailed() {
        val part = "Please send the report tomorrow morning."
        val realErrors = listOf(
            "ERROR: model not loaded",
            "ERROR: no output budget",
            "ERROR: empty prompt",
            "ERROR: no shared prefix",
            "ERROR: prefix session failed",
            "ERROR: engine error",
            "ERROR: S1-mini is not loaded",
            "ERROR: Chat template failed",
            "ERROR: S1 generation decode failed",
            "ERROR: Out of memory during local polish",
        )
        realErrors.forEach { error ->
            assertEquals(
                "real engine error $error must still map to LOCAL_FAILED",
                PolishParts.Answer.Failed(PolishReason.LOCAL_FAILED),
                classifyLocalGenerationOutput(part, error, null),
            )
        }
    }

    /**
     * Product Outcome (F4): a clamped MNN generation that stops on `END_CAP` (`stopReason == "length"`) below the
     * requested cap is refused per part (`Answer.Refused`) without blaming the backend, while `END_STOP` (`"eos"`)
     * within the clamped room is accepted.
     */
    @Test fun clampedGenerationOutputAcceptedOnEosAndRefusedPerPartOnLengthCap() {
        val part = "Please send the report tomorrow morning."
        val eos = classifyLocalGenerationOutput(part, "Please send the report tomorrow morning.", GenerationEnd("eos", 8, 1_500, cap = 904))
        assertEquals(PolishParts.Answer.Accepted("Please send the report tomorrow morning."), eos)

        val capped = classifyLocalGenerationOutput(part, "Please send the report", GenerationEnd("length", 548, 1_500, cap = 904))
        assertTrue("clamped cap stop refuses per part, not LOCAL_FAILED", capped is PolishParts.Answer.Refused)
    }

    /**
     * Drift Guard (F4 & F9): verifies `mnn_jni.cpp` calls `makeRoomFor(key)` BEFORE `roomForEntry()` inside
     * `prepareEntry()`, verifies `makeRoomFor()` checks `roomForEntry(reclaimable)` before evicting any complete
     * prefix entry, and verifies `MnnNative_generate` clamps `effectiveMaxTokens` to `contextLimit - ids.size()`.
     */
    @Test fun mnnJniEvictsBeforeRoomCheckAndClampsMaxTokensToRemainingContext() {
        val mnnCpp = File("../mnn-android/src/main/cpp/mnn_jni.cpp").readText()
        val prepare = mnnCpp.substringAfter("Entry prepareEntry(const std::string& key)").substringBefore("\n}\n")
        val makeRoom = prepare.indexOf("makeRoomFor(key)")
        val roomFor = prepare.indexOf("roomForEntry()")
        assertTrue("makeRoomFor(key) must precede roomForEntry() in prepareEntry()", makeRoom in 0 until roomFor)

        val makeRoomBody = mnnCpp.substringAfter("bool makeRoomFor(const std::string& key)").substringBefore("\n}\n")
        val reclaimGuard = makeRoomBody.indexOf("roomForEntry(reclaimable)")
        val evictLoop = makeRoomBody.indexOf("while (byAge.size() + 1 > MAX_PREFIX_ENTRIES)")
        assertTrue("reclaimable bytes must be checked before evicting complete entries", reclaimGuard in 0 until evictLoop)
        assertTrue("reclaimableEntryBytes uses lstat regular single-link block accounting", mnnCpp.contains("reclaimableEntryBytes") && mnnCpp.contains("info.st_nlink == 1"))

        val generate = mnnCpp.substringAfter("Java_com_envi_wispr_mnn_MnnNative_generate(").substringBefore("\n}\n")
        assertFalse("must not hard-refuse ids.size() + maxTokens > contextLimit", generate.contains("ids.size()) + maxTokens > contextLimit"))
        assertTrue("refuses only when zero context room remains", generate.contains("contextLimit <= 0 || ids.size() >= static_cast<size_t>(contextLimit)"))
        assertTrue("computes clamped effectiveMaxTokens", generate.contains("effectiveMaxTokens"))
        assertTrue("decode loop bounds by effectiveMaxTokens", generate.contains("context->gen_seq_len >= effectiveMaxTokens"))
    }

    private object NoSecrets : SecretStore {
        override fun put(provider: Provider, secret: String) = error("unused")
        override fun get(provider: Provider): String? = null
        override fun remove(provider: Provider) = Unit
        override fun storedProviders(): Set<Provider> = emptySet()
    }

    private class MemoryPreferences : SharedPreferences {
        val values = HashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any>()
            private val removes = HashSet<String>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { if (value == null) removes.add(key) else puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { if (values == null) removes.add(key) else puts[key] = values }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = apply { removes.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) values.clear()
                removes.forEach { values.remove(it) }
                values.putAll(puts)
                return true
            }
            override fun apply() { commit() }
        }
    }
}
