package com.envi.wispr.polish

import android.content.SharedPreferences
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingCheckResult
import com.envi.wispr.processing.ProcessingCheckStatus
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
import org.junit.Test

/**
 * Product Outcome (#559): a local polish timeout falls back for that one take and never locks a Custom priority
 * out of local polish. When this fails, the user sees every later dictation come back unpolished
 * (`LOCAL_NOT_READY`), across restarts, after a single slow generation.
 *
 * The rig is the real repository over an in-memory preference file (a new repository instance is a restart), the
 * engine's own timeout producer [localTimeoutUsage], and the real [S1LoadedConfiguration] that decides whether the
 * next take may load the model. Only the `:polish` service around them is absent.
 */
class LocalTimeoutQualificationTest {
    private val context = "a".repeat(64)
    private val sha = "b".repeat(64)
    private val gpu = ProcessingBackend.GPU
    private val cpu = ProcessingBackend.CPU
    private val geniex = S1RuntimeKind.GENIEX.backends
    private val custom = ProcessingPreference.DEFAULT.custom(listOf(gpu, cpu))
    private val prefs = MemoryPreferences()

    private fun repository() = ProviderConfigurationRepository(prefs, NoSecrets) { _, _ -> ProviderKeyCheck.Accepted }
    private fun stamp(n: Long) = ProcessingEvidenceStamp(1, n)
    private fun observation(id: Long, reason: PolishReason, usage: ProcessingUsage) =
        ProcessingObservation("take-$id", id, id, "local", reason, custom, usage, id)

    /** What the next take's warm-up does with the saved evidence: the routes it may load, or the refusal. */
    private fun nextTakeLoads(preference: ProcessingPreference): Result<ProcessingBackend> {
        val saved = repository()
        val next = S1LoadConfiguration(context, geniex, preference, saved.loadS1Qualification(), artifactStamp = "installed")
        return runCatching { S1LoadedConfiguration().ensure(next) { candidates -> candidates.first() }.backend }
    }

    private fun stageQualifiedCustomPriority() {
        repository().setS1Processing(custom)
        repository().setS1Qualification(ProcessingQualification.of(context, setOf(gpu, cpu)))
        // The staged precondition landed: both routes qualified and the next take loads the preferred one.
        assertEquals(Result.success(gpu), nextTakeLoads(custom))
    }

    /** The engine's timeout fact for [requested], from the resident instance `run` would have generated on. */
    private fun timedOut(requested: S1LoadConfiguration, resident: S1LoadedConfiguration, ready: Boolean = true): ProcessingUsage {
        val policy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT, requested.preference, requested.qualification, LocalPolishModel.S1_MINI)
        // `expireLocal` stamps the engine's timeout fact when the deadline wins; the take is recorded after delivery.
        return localTimeoutUsage(resident, ready, requested, policy, sha).copy(generationStamp = stamp(200))
    }

    @Test fun aLocalTimeoutLeavesACustomPriorityAbleToLoadOnTheNextTakeAndAfterARestart() {
        stageQualifiedCustomPriority()
        val requested = S1LoadConfiguration(context, geniex, custom, repository().loadS1Qualification(), artifactStamp = "installed")
        val resident = S1LoadedConfiguration().also { it.ensure(requested, failureStamp = { stamp(100) }) { gpu } }
        repository().recordProcessing(observation(1, PolishReason.LOCAL_TIMEOUT, timedOut(requested, resident)))

        assertEquals("the timeout disqualified a route", setOf(gpu, cpu), repository().loadS1Qualification().backends)
        assertEquals("the next take after a timeout could not load local polish", Result.success(gpu), nextTakeLoads(custom))
    }

    @Test fun aTimeoutOnTheFallbackStillRecordsThePreferredRouteThatFailedToLoad() {
        stageQualifiedCustomPriority()
        val requested = S1LoadConfiguration(context, geniex, custom, repository().loadS1Qualification(), artifactStamp = "installed")
        // The graphics route failed to load at stamp 100, the processor took over, and its generation then timed out.
        val resident = S1LoadedConfiguration().also { it.ensure(requested, failures = { setOf(gpu) }, failureStamp = { stamp(100) }) { cpu } }
        repository().recordProcessing(observation(1, PolishReason.LOCAL_TIMEOUT, timedOut(requested, resident)))

        assertEquals("the load failure was lost or the timeout struck the fallback", setOf(cpu), repository().loadS1Qualification().backends)
        assertEquals("the next take did not go straight to the working fallback", Result.success(cpu), nextTakeLoads(custom))
    }

    @Test fun aLateTimeoutForAnOlderIdentityLeavesTheCurrentSavedEvidenceAlone() {
        val current = "c".repeat(64)
        repository().setS1Processing(custom)
        val saved = ProcessingQualification.of(current, setOf(gpu, cpu)).encode()
        prefs.values["s1_processing_qualification"] = saved
        // A take admitted under the previous model revision answers after the qualification moved to the current one:
        // once with nothing proved, once carrying a stamped graphics load failure from its processor fallback.
        val older = S1LoadConfiguration(context, geniex, custom, ProcessingQualification.of(context, setOf(gpu, cpu)), artifactStamp = "installed")
        repository().recordProcessing(observation(1, PolishReason.LOCAL_TIMEOUT, timedOut(older, S1LoadedConfiguration(), ready = false)))
        assertEquals("a take that proved nothing replaced the current evidence", saved, prefs.values["s1_processing_qualification"])

        val fallback = S1LoadedConfiguration().also { it.ensure(older, failures = { setOf(gpu) }, failureStamp = { stamp(100) }) { cpu } }
        val lateLoadFailure = timedOut(older, fallback)
        assertEquals("the older take's load failure was not staged", setOf(gpu), lateLoadFailure.failedBackends)
        repository().recordProcessing(observation(2, PolishReason.LOCAL_TIMEOUT, lateLoadFailure))
        assertEquals("an older identity's late load failure replaced the current evidence", saved, prefs.values["s1_processing_qualification"])
    }

    @Test fun aRealRuntimeFailureIsRecordedAndTheNextTakeTriesAgain() {
        stageQualifiedCustomPriority()
        // The load observation's own producer: the runtime could not initialise, so no generation ran.
        val failedLoad = ProcessingUsage(null, context, custom, false, "", runtimeFailed = true, modelId = LocalPolishModel.S1_MINI.wire,
            artifactStamp = "installed", artifactSha256 = sha, loadStamp = stamp(200))
        repository().recordProcessing(observation(1, PolishReason.LOCAL_NOT_READY, failedLoad))

        assertEquals(emptySet<ProcessingBackend>(), repository().loadS1Qualification().backends)
        assertEquals("one failed start turned local polish off for good", Result.success(gpu), nextTakeLoads(custom))
    }

    @Test fun aRuntimeFailedSupportCheckIsRecordedAndTheNextTakeTriesAgain() {
        stageQualifiedCustomPriority()
        val accepted = repository().acceptQualification(ProcessingCheckResult(1, gpu, context, ProcessingCheckStatus.RUNTIME_FAILED, stamp(200))) { true }

        assertEquals(emptySet<ProcessingBackend>(), accepted?.backends)
        assertEquals(emptySet<ProcessingBackend>(), repository().loadS1Qualification().backends)
        assertEquals("one failed check turned local polish off for good", Result.success(gpu), nextTakeLoads(custom))
    }

    @Test fun evidenceAnEarlierTimeoutPoisonedRecoversOnTheNextTakeWithoutAnySetting() {
        repository().setS1Processing(custom)
        // Byte-for-byte what a timeout wrote before #559 over a GPU+CPU qualification at retry revision 0.
        prefs.values["s1_processing_qualification"] = "$context;;cpu:0,gpu:0;cpu=1:200,gpu=1:200"
        assertEquals("the poisoned record was not staged", emptySet<ProcessingBackend>(), repository().loadS1Qualification().backends)
        assertEquals("the phone stayed without local polish", Result.success(gpu), nextTakeLoads(custom))

        recordPolished(gpu, stamp(300))
        assertEquals(setOf(gpu), repository().loadS1Qualification().backends)
        assertEquals(custom, repository().loadS1Processing())
        assertEquals("the first polished take did not keep local polish loadable", Result.success(gpu), nextTakeLoads(custom))
    }

    @Test fun anAndroidUpdateLeavesACustomPriorityAbleToPolishAndProvesTheRouteAgain() {
        repository().setS1Processing(custom)
        // The evidence carries the Android build it was gathered on; after an update it names another one.
        repository().setS1Qualification(ProcessingQualification.of("c".repeat(64), setOf(gpu, cpu)))
        assertEquals("an Android update turned local polish off", Result.success(gpu), nextTakeLoads(custom))

        recordPolished(gpu, stamp(300))
        assertEquals(context, repository().loadS1Qualification().contextId)
        assertEquals(setOf(gpu), repository().loadS1Qualification().backends)
    }

    private fun recordPolished(backend: ProcessingBackend, at: ProcessingEvidenceStamp) =
        repository().recordProcessing(observation(2, PolishReason.POLISHED, ProcessingUsage(backend, context, custom, true, "",
            modelId = LocalPolishModel.S1_MINI.wire, artifactStamp = "installed", artifactSha256 = sha, generationStamp = at)))

    private object NoSecrets : SecretStore {
        override fun put(provider: Provider, secret: String) = error("no key is written by these rows")
        override fun get(provider: Provider): String? = null
        override fun remove(provider: Provider) = Unit
        override fun storedProviders(): Set<Provider> = emptySet()
    }

    /** A preference file in memory; a commit applies its whole batch at once, as the real one does. */
    private class MemoryPreferences : SharedPreferences {
        val values = HashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = synchronized(this) { HashMap(values) }
        override fun getString(key: String, defValue: String?): String? = synchronized(this) { values[key] as? String ?: defValue }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(this) { values[key] as? MutableSet<String> ?: defValues }
        override fun getInt(key: String, defValue: Int): Int = synchronized(this) { values[key] as? Int ?: defValue }
        override fun getLong(key: String, defValue: Long): Long = synchronized(this) { values[key] as? Long ?: defValue }
        override fun getFloat(key: String, defValue: Float): Float = synchronized(this) { values[key] as? Float ?: defValue }
        override fun getBoolean(key: String, defValue: Boolean): Boolean = synchronized(this) { values[key] as? Boolean ?: defValue }
        override fun contains(key: String): Boolean = synchronized(this) { values.containsKey(key) }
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
                synchronized(this@MemoryPreferences) {
                    if (clearAll) values.clear()
                    removes.forEach { values.remove(it) }
                    values.putAll(puts)
                }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
