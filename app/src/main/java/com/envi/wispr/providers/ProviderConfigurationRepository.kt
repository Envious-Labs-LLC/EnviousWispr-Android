package com.envi.wispr.providers

import com.envi.wispr.processing.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification

import android.content.Context
import android.content.SharedPreferences
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.S1Context
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.polish.S1Structure
import com.envi.wispr.polish.S1Styling

/**
 * One read of the stored polish policy (#278). A store that cannot be read is [Failed], never the
 * user's own Off: it carries the last policy this process read successfully, or null when there is none.
 */
internal sealed interface PolicyRead {
    data class Fresh(val policy: PolishPolicy) : PolicyRead
    data class Failed(val lastRead: PolishPolicy?) : PolicyRead

    /** The policy this read produced, or null when the store could not be read. */
    val freshPolicy: PolishPolicy?
        get() = when (this) {
            is Fresh -> policy
            is Failed -> null
        }
}

/**
 * Reads the policy and remembers the last successful read (#278). The process owns one
 * ([ProviderConfigurationRepository.loadPolicyWith]): the session owner and its service end with every
 * take, so the memory cannot live there.
 */
internal class PolicyReader {
    @Volatile var lastRead: PolishPolicy? = null
        private set

    /** One read at a time, so an older snapshot can never overwrite a newer [lastRead] (#278 review). */
    @Synchronized
    fun read(readSnapshot: () -> Map<String, *>): PolicyRead =
        runCatching { ProviderConfigurationRepository.decodePolicy(readSnapshot()) }.fold(
            onSuccess = { policy -> lastRead = policy; PolicyRead.Fresh(policy) },
            onFailure = { PolicyRead.Failed(lastRead) },
        )
}

/** Explicit polish policy persisted independently from the selected provider credentials. */
internal enum class PolishMode {
    OFF,
    OFFLINE_S1,
    PROVIDER,
}

/** Only the fields a setup confirmation can change. Never includes provider configuration. */
internal data class SetupPolish(
    val mode: PolishMode,
    val model: LocalPolishModel,
    val pending: String,
) {
    fun choosing(selected: LocalPolishModel?): SetupPolish = when {
        mode == PolishMode.PROVIDER -> this
        selected == null -> copy(mode = PolishMode.OFF, pending = "")
        else -> SetupPolish(PolishMode.OFFLINE_S1, selected, "")
    }
}

/**
 * Persists provider selection metadata separately from credentials. API keys are always delegated
 * to [SecretStore]; this class never writes a key to SharedPreferences. The endpoint is accepted
 * here only as explicit user configuration and is revalidated every time it is loaded.
 */
internal class ProviderConfigurationRepository internal constructor(
    private val preferences: SharedPreferences,
    private val secrets: SecretStore,
    /** Asked before any cloud key is written (#61); the production checker is the cloud client itself. */
    private val keyCheck: ProviderKeyChecker,
    /**
     * #574 review r2 #4: called BEFORE the saved local model is written, so a later-use approval taken for the previous
     * model fails its publication recheck (the dictionary authorization advances first). Set by the production constructor.
     */
    private var beforeSavedModelChange: () -> Unit,
) {
    /** Keeps the original three-argument entry point so trailing-lambda [keyCheck] callers bind unambiguously. */
    internal constructor(
        preferences: SharedPreferences,
        secrets: SecretStore,
        keyCheck: ProviderKeyChecker,
    ) : this(preferences, secrets, keyCheck, {})

    /** Production: the app's own preference file, the Keystore-backed store and the live key check. */
    constructor(
        context: Context,
        secrets: SecretStore = AndroidKeystoreSecretStore(context.applicationContext),
        keyCheck: ProviderKeyChecker = ProviderModelDiscoveryClient(),
    ) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
        secrets,
        keyCheck,
    ) {
        beforeSavedModelChange = { com.envi.wispr.dictionary.DictionaryConsent.sharedModelChanged(context.applicationContext) }
    }

    /**
     * The engine the user was on before turning polish off (#67). Written in the SAME editor batch as
     * `mode` by every non-Off write, so the two cannot disagree; never `OFF`. Absent or unreadable reads as
     * This phone, which is the safe engine: it never routes text to a provider it cannot prove.
     */
    fun loadMode(): PolishMode = synchronized(PROCESSING_LOCK) { decodeMode(preferences.all) }

    fun load(): SelectedProviderConfiguration? {
        val selection = synchronized(PROCESSING_LOCK) { decodeSelection(preferences.all) } ?: return null
        val apiKey = runCatching { secrets.get(selection.provider) }.getOrNull()
        // The stored key is validated too: a key carrying a control character is not a usable selection,
        // which is the acceptance this method has always had.
        val validation = ProviderConfigurationValidator.validate(
            ProviderConfiguration(selection.provider, selection.endpoint),
            apiKey,
        )
        if (validation is ValidationResult.Invalid && validation.reason != ValidationReason.API_KEY_REQUIRED) {
            return null
        }
        return SelectedProviderConfiguration(
            provider = selection.provider,
            model = selection.model,
            endpoint = selection.endpoint,
            apiKey = apiKey,
            selfHostedProtocol = selection.protocol,
        )
    }

    /**
     * Every provider holding a usable key, whatever is currently selected (#103).
     *
     * The tab asks this per TILE. Before it existed the tab asked one question about the selected provider
     * and reused the answer for all four tiles, so clearing the selection blanked every tile at once and
     * the two keys that were still in the Keystore became invisible, unusable and impossible to delete
     * (founder report 2026-09-02).
     *
     * An unreadable store is reported as no stored keys, matching [load]: a key that cannot be read is a
     * key that cannot polish, and offering a connected row over one hides the failure until dictation.
     */
    fun storedProviders(): Set<Provider> = runCatching { secrets.storedProviders() }.getOrDefault(emptySet())

    /**
     * Lists [provider]'s models using its stored key, or returns null when there is no readable key.
     *
     * Needed because a connected row is now drawn for every stored key (#103), and its Refresh and its
     * model list have to reach THAT provider's credential rather than the selected one's.
     *
     * **The return type is what enforces `keystore-security.md`
     * RULE: plaintext-never-leaves-the-store here.** Two earlier shapes did not. A
     * `storedKey(provider): String?` handed the plaintext up into the view model outright. A generic
     * `withStoredKey(provider) { key -> ... }` looked safe and was not, because `T` lets a caller write
     * `{ it }` and get the key back — its own test did exactly that (review rounds 2 and 3). Naming the
     * operation and fixing the result to [ProviderDiscovery] closes the question at the TYPE, so no caller
     * can reach the credential however it is written.
     *
     * This mirrors [keyCheck], which the repository has always run against the key inside its own call.
     */
    fun discoverModelsWithStoredKey(
        provider: Provider,
        discoverer: ProviderModelDiscoverer,
    ): ProviderDiscovery? = discoverModelsWithStoredKey(provider, discoverer, ProviderCancellation())

    fun discoverModelsWithStoredKey(
        provider: Provider,
        discoverer: ProviderModelDiscoverer,
        cancellation: ProviderCancellation,
    ): ProviderDiscovery? {
        val key = runCatching { secrets.get(provider) }.getOrNull()?.takeIf(String::isNotBlank) ?: return null
        return discoverer.discoverModels(provider, key, cancellation)
    }

    /**
     * The policy snapshot a dictation session carries to the engine (`PolishPolicy`). ONE read of the
     * preference map, so a commit landing between two reads cannot assemble a policy from two states,
     * and the credential is never read here. A store that cannot be read is [PolicyRead.Failed] (#278).
     */
    fun loadPolicy(): PolicyRead = loadPolicyWith { synchronized(PROCESSING_LOCK) { preferences.all } }

    /** The persisted S1-mini picks for the screen (#152). The engine never calls this; it reads [loadPolicy]. */
    fun loadS1Control(): S1ControlSettings = synchronized(PROCESSING_LOCK) { decodeS1Control(preferences.all) }

    fun loadLocalPolishModel(): LocalPolishModel = synchronized(PROCESSING_LOCK) {
        decodeLocalPolishModel(preferences.all)
    }

    fun offFromSetup(): Boolean = synchronized(PROCESSING_LOCK) {
        decodeMode(preferences.all) == PolishMode.OFF && !preferences.getString(KEY_SETUP_OWNER, "").isNullOrEmpty()
    }

    fun setupPolish(): SetupPolish = synchronized(PROCESSING_LOCK) {
        val values = preferences.all
        SetupPolish(decodeMode(values), decodeLocalPolishModel(values), (values[KEY_LOCAL_POLISH_DOWNLOAD] as? String).orEmpty())
    }

    /** Compare and commit under the worker activation lock. A later Settings edit wins over recovery. */
    fun changeSetupPolish(
        expected: SetupPolish,
        next: SetupPolish,
        attemptId: String = "",
        restoreId: String? = null,
    ): Boolean = synchronized(PROCESSING_LOCK) {
        if (restoreId != null && preferences.all[KEY_SETUP_OWNER] != restoreId) return@synchronized false
        if (setupPolish() != expected) return@synchronized false
        if (expected == next) return@synchronized true
        check(expected.mode != PolishMode.PROVIDER && next.mode != PolishMode.PROVIDER)
        writeProcessing(mapOf(KEY_MODE to next.mode.name, KEY_LOCAL_POLISH_MODEL to next.model.wire,
            KEY_LOCAL_POLISH_DOWNLOAD to next.pending, KEY_SETUP_OWNER to attemptId))
    }

    fun setLocalPolishModel(model: LocalPolishModel) = synchronized(PROCESSING_LOCK) {
        writeProcessing(mapOf(KEY_LOCAL_POLISH_MODEL to model.wire, KEY_LOCAL_POLISH_DOWNLOAD to ""))
    }

    /** The download worker owns completion. Persist only the choice it is allowed to apply. */
    fun requestLocalPolishDownload(model: LocalPolishModel) = synchronized(PROCESSING_LOCK) {
        if (decodeMode(preferences.all) == PolishMode.OFFLINE_S1) {
            writeProcessing(mapOf(KEY_LOCAL_POLISH_DOWNLOAD to model.wire))
        }
    }

    fun cancelLocalPolishDownload(model: LocalPolishModel) = synchronized(PROCESSING_LOCK) {
        if (preferences.all[KEY_LOCAL_POLISH_DOWNLOAD] == model.wire) {
            writeProcessing(mapOf(KEY_LOCAL_POLISH_DOWNLOAD to ""))
        }
    }

    fun completeLocalPolishDownload(model: LocalPolishModel): Boolean = synchronized(PROCESSING_LOCK) {
        val values = preferences.all
        if (decodeMode(values) != PolishMode.OFFLINE_S1 || values[KEY_LOCAL_POLISH_DOWNLOAD] != model.wire) {
            return@synchronized false
        }
        writeProcessing(mapOf(KEY_LOCAL_POLISH_MODEL to model.wire, KEY_LOCAL_POLISH_DOWNLOAD to ""))
    }

    fun fallbackAfterLocalPolishRemoval(removed: LocalPolishModel, fallback: LocalPolishModel): Boolean =
        synchronized(PROCESSING_LOCK) {
            val values = preferences.all
            if (decodeLocalPolishModel(values) != removed) return@synchronized false
            writeProcessing(mapOf(KEY_LOCAL_POLISH_MODEL to fallback.wire))
        }

    fun loadS1Processing(): ProcessingPreference = synchronized(PROCESSING_LOCK) { ProcessingPreference.decode(storedProcessingString(preferences.all, KEY_S1_PROCESSING)) }

    fun loadS1Qualification(model: LocalPolishModel? = null): ProcessingQualification = synchronized(PROCESSING_LOCK) {
        val values = preferences.all
        val selected = model ?: decodeLocalPolishModel(values)
        ProcessingQualification.decode(storedProcessingString(values, qualificationKeyFor(selected)))
    }

    fun loadProcessingDetails(model: LocalPolishModel? = null): ProcessingDetails = synchronized(PROCESSING_LOCK) {
        val values = preferences.all
        val resolvedModel = runCatching { model ?: decodeLocalPolishModel(values) }
        ProcessingDetails(
            resolvedModel.mapCatching { decodeProcessingPreference(values, it) },
            resolvedModel.mapCatching { ProcessingQualification.decode(storedProcessingString(values, qualificationKeyFor(it))) },
            runCatching { ProcessingObservation.decode(storedProcessingString(values, KEY_PROCESSING_RESULT)) },
            resolvedModel.getOrDefault(com.envi.wispr.polish.LocalPolishModel.S1_MINI),
            decodeMode(values),
        )
    }

    fun loadProcessingResult(): ProcessingObservation? = synchronized(PROCESSING_LOCK) { ProcessingObservation.decode(storedProcessingString(preferences.all, KEY_PROCESSING_RESULT)) }

    fun processingChanges() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_MODE || key == KEY_S1_QUALIFICATION || key == KEY_EG1_QUALIFICATION || key == KEY_LOCAL_POLISH_MODEL || key == KEY_PROCESSING_RESULT) trySend(Unit)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun setS1Processing(value: ProcessingPreference) = synchronized(PROCESSING_LOCK) {
        writeProcessing(mapOf(KEY_S1_PROCESSING to value.encode()))
    }

    fun setS1Qualification(value: ProcessingQualification, model: LocalPolishModel = LocalPolishModel.S1_MINI) = synchronized(PROCESSING_LOCK) {
        writeProcessing(mapOf(qualificationKeyFor(model) to value.encode()))
    }

    /** Cancellation can win while the store is suspended; readers see either the previous or accepted snapshot. */
    fun acceptQualification(
        result: ProcessingCheckResult,
        stillCurrent: () -> Boolean,
    ): ProcessingQualification? = acceptQualification(result, LocalPolishModel.S1_MINI, stillCurrent)

    fun acceptQualification(
        result: ProcessingCheckResult,
        model: LocalPolishModel,
        stillCurrent: () -> Boolean,
    ): ProcessingQualification? = synchronized(PROCESSING_LOCK) {
        if (!stillCurrent()) return null
        val key = qualificationKeyFor(model)
        val values = preferences.all
        val previous = ProcessingQualification.decode(storedProcessingString(values, key))
            .takeIf { it.contextId == result.contextId }
            ?: ProcessingQualification.of(result.contextId, emptySet())
        val stamp = result.evidenceStamp ?: return previous
        val revision = runCatching { decodeProcessingPreference(values, model).retryRevision }.getOrDefault(0)
        val next = when (result.status) {
            ProcessingCheckStatus.AVAILABLE -> previous.observed(setOf(result.backend), emptySet(), false, revision, stamp)
            ProcessingCheckStatus.RUNTIME_FAILED -> previous.observed(emptySet(), emptySet(), true, revision, stamp)
            ProcessingCheckStatus.MODEL_MISSING, ProcessingCheckStatus.NOT_IMPLEMENTED, ProcessingCheckStatus.LOAD_FAILED,
            ProcessingCheckStatus.CANARY_FAILED, ProcessingCheckStatus.CANCELLED, ProcessingCheckStatus.EXPIRED -> previous.observed(emptySet(), setOf(result.backend), false, revision, stamp)
        }
        if (!writeProcessing(mapOf(key to next.encode()), stillCurrent)) null else next
    }

    /** Called by the existing application write queue, never before a take's publication commit. */
    fun recordProcessing(observation: ProcessingObservation): Unit = synchronized(PROCESSING_LOCK) {
        val values = preferences.all
        val previousResult = runCatching {
            ProcessingObservation.decode(storedProcessingString(values, KEY_PROCESSING_RESULT))
        }.getOrNull()
        val olderUserTake = previousResult != null && previousResult.processEpoch == observation.processEpoch && previousResult.takeAcceptedAtMs > observation.takeAcceptedAtMs
        val writes = mutableMapOf<String, String>()
        if (!olderUserTake) writes[KEY_PROCESSING_RESULT] = observation.encode()
        observation.local?.let { usage ->
            val model = LocalPolishModel.fromWire(usage.modelId)
            val key = qualificationKeyFor(model)
            val saved = runCatching { ProcessingQualification.decode(storedProcessingString(values, key)) }.getOrNull()
            // A timeout proves nothing about a NEW identity, and one arriving late for an older identity (a model or
            // platform change in between) must not replace the current identity's evidence with its own (#559).
            if (observation.reason == PolishReason.LOCAL_TIMEOUT && saved != null && saved.contextId.isNotEmpty() && saved.contextId != usage.contextId) return@let
            var evidence = saved?.takeIf { it.contextId == usage.contextId }
                ?: ProcessingQualification.of(usage.contextId, emptySet())
            // A take that proves nothing (a timeout, a not-ready take, a late answer for an older model or platform) writes
            // nothing: rewriting the unchanged value would replace another identity's saved evidence with an empty one (#559).
            val before = evidence
            val generationFailure = if (usage.generationFailed && usage.backend != null) setOf(usage.backend) else emptySet()
            usage.loadStamp?.let { stamp -> evidence = evidence.observed(emptySet(), usage.failedBackends - generationFailure, usage.runtimeFailed && usage.generationStamp == null, usage.preferenceRevision, stamp) }
            usage.generationStamp?.let { stamp ->
                val success = if (usage.acceptedLocalText && usage.backend != null && observation.reason == PolishReason.POLISHED) setOf(usage.backend) else emptySet()
                evidence = evidence.observed(success, generationFailure, usage.runtimeFailed, usage.preferenceRevision, stamp)
            }
            if (evidence != before) writes[key] = evidence.encode()
        }
        if (writes.isEmpty()) return
        writeProcessing(writes)
        Unit
    }
    /** SharedPreferences changes memory even when commit fails. Roll back before releasing our readers. */
    private fun writeProcessing(values: Map<String, String>, stillCurrent: () -> Boolean = { true }): Boolean {
        if (KEY_LOCAL_POLISH_MODEL in values) beforeSavedModelChange()
        val previous = preferences.all
        val editor = preferences.edit()
        val changes = if (KEY_SETUP_OWNER !in values && KEY_SETUP_OWNER in previous &&
            (KEY_LOCAL_POLISH_MODEL in values || KEY_LOCAL_POLISH_DOWNLOAD in values)
        ) values + (KEY_SETUP_OWNER to "") else values
        changes.forEach { (key, value) -> editor.putString(key, value) }
        val commit = runCatching { editor.commit() }
        val committed = commit.getOrDefault(false)
        val accepted = committed && stillCurrent()
        if (!accepted) {
            val restore = preferences.edit()
            changes.keys.forEach { key ->
                val old = previous[key]
                when (old) {
                    null -> restore.remove(key)
                    is String -> restore.putString(key, old)
                    is Boolean -> restore.putBoolean(key, old)
                    is Int -> restore.putInt(key, old)
                    is Long -> restore.putLong(key, old)
                    is Float -> restore.putFloat(key, old)
                    is Set<*> -> restore.putStringSet(key, old.map { require(it is String); it }.toSet())
                    else -> error("Unknown preference value type")
                }
            }
            val restored = runCatching { restore.commit() }
            if (!restored.getOrDefault(false)) {
                DebugLogger.error("ProviderConfigRepo", "Failed to roll back processing settings")
                throw IllegalStateException("Could not confirm processing settings restoration", restored.exceptionOrNull())
            }
        }
        // Bumped again after the commit, so a re-verification that ran in between and read the old model is superseded.
        if (accepted && KEY_LOCAL_POLISH_MODEL in values) beforeSavedModelChange()
        commit.exceptionOrNull()?.let { throw it }
        check(committed) { "Could not save processing settings" }
        return accepted
    }

    /**
     * All three axes in ONE commit, so a session snapshot can never see two of the new picks with one
     * old one. Stores the trained wire token, which is the closed value set the enum owns.
     */
    fun setS1Control(control: S1ControlSettings) = synchronized(PROCESSING_LOCK) {
        val committed = preferences.edit()
            .putString(KEY_S1_STYLING, control.styling.token)
            .putString(KEY_S1_STRUCTURE, control.structure.token)
            .putString(KEY_S1_CONTEXT_PICK, control.context.token)
            .remove(KEY_S1_CONTEXT_BEFORE_AUTO)
            .commit()
        check(committed) { "could not persist S1 control settings" }
    }

    /** Saves metadata and the optional key without ever putting the key in preferences. */
    fun saveProvider(
        provider: Provider,
        model: String,
        endpoint: String? = null,
        apiKey: String? = null,
        selfHostedProtocol: SelfHostedProtocol = SelfHostedProtocol.OPENAI_COMPATIBLE,
    ) {
        require(model.isNotBlank() && model.length <= MAX_MODEL_CHARS && model.none(Char::isISOControl)) {
            "invalid provider model"
        }
        // A supplied key is judged on its RAW value first (invalid characters are a refusal, never
        // trimmed away), then trimmed ONCE; that trimmed value is what gets checked and stored. A blank
        // key means "keep the existing encrypted key" when editing model/endpoint, and a stored key is
        // never re-normalised. The key is read only for validation, the check and runtime selection; it
        // never enters preferences or UI.
        require(apiKey == null || ProviderConfigurationValidator.hasValidApiKeyChars(apiKey)) { "invalid provider configuration" }
        val suppliedKey = apiKey?.trim()?.takeIf(String::isNotEmpty)
        // The previous credential is read BEFORE anything is written (#81), because the Keystore put below
        // happens before the preferences commit and a failed commit must give the old key back. For a
        // supplied key the snapshot is mandatory: transient/ambiguous store failures abort here, before
        // any write, while a confirmed unreadable blob or lost Keystore alias yields null so the user can
        // recover by saving a replacement key.
        val previousKey: String? = if (suppliedKey != null) readPreviousKeyForRollback(provider) else runCatching { secrets.get(provider) }.getOrNull()
        val effectiveApiKey = suppliedKey ?: previousKey
        require(
            ProviderConfigurationValidator.validate(ProviderConfiguration(provider, endpoint), effectiveApiKey)
                is ValidationResult.Valid,
        ) { "invalid provider configuration" }
        // The live check (#61) runs before the first write (and never holds PROCESSING_LOCK across network
        // I/O), so nothing is stored unless the provider accepted the key. Self-hosted takes no key.
        if (provider.capabilities().requiresApiKey) {
            // Only an explicit Accepted writes; NotApplicable is a self-hosted answer and, for a provider
            // that needs a key, a checker fault, so it refuses like every other non-acceptance.
            when (val verdict = keyCheck.check(provider, effectiveApiKey.orEmpty())) {
                ProviderKeyCheck.Accepted -> Unit
                ProviderKeyCheck.NotApplicable,
                is ProviderKeyCheck.Rejected,
                is ProviderKeyCheck.Denied,
                is ProviderKeyCheck.Unverified,
                -> throw ProviderKeyRefusedException(provider, verdict)
            }
        }
        synchronized(PROCESSING_LOCK) {
            val rollbackKey = if (suppliedKey != null) readPreviousKeyForRollback(provider) else previousKey
            if (suppliedKey != null) secrets.put(provider, suppliedKey)
            val values = preferences.edit()
                .putString(KEY_MODE, PolishMode.PROVIDER.name)
                .putString(KEY_PROVIDER, provider.name)
                .putString(KEY_MODEL, model)
                .putString(KEY_PROTOCOL, selfHostedProtocol.name)
            if (provider.capabilities().requiresEndpoint) values.putString(KEY_ENDPOINT, endpoint)
            else values.remove(KEY_ENDPOINT)
            if (!values.remove(KEY_LOCAL_POLISH_DOWNLOAD).commit()) {
                // Compensation: the metadata did not change, so the key must not have either. A compensation
                // that fails is reported as what it is; "nothing changed" would be a lie the UI repeats.
                if (suppliedKey != null) {
                    val restored = runCatching { if (rollbackKey != null) secrets.put(provider, rollbackKey) else secrets.remove(provider) }
                    if (restored.isFailure) throw InconsistentProviderStorageException(provider, restored.exceptionOrNull())
                }
                error("could not persist provider configuration")
            }
        }
    }

    /** Compatibility alias for callers that already use the shorter provider-save name. */
    fun save(
        provider: Provider,
        model: String,
        endpoint: String? = null,
        apiKey: String? = null,
        selfHostedProtocol: SelfHostedProtocol = SelfHostedProtocol.OPENAI_COMPATIBLE,
    ) = saveProvider(provider, model, endpoint, apiKey, selfHostedProtocol)

    fun setMode(mode: PolishMode) = synchronized(PROCESSING_LOCK) {
        val editor = preferences.edit().remove(KEY_SETUP_OWNER).putString(KEY_MODE, mode.name)
        if (mode != PolishMode.OFFLINE_S1) editor.remove(KEY_LOCAL_POLISH_DOWNLOAD)
        check(editor.commit()) {
            "could not persist polish mode"
        }
    }

    /**
     * Deletes ONE provider's key (#103), which is what a Remove on a tile means now that every tile with a
     * stored key shows its own connected row.
     *
     * Removing the SELECTED provider's key also clears the selection, because a `PROVIDER` mode pointing at
     * a provider with no key is a mode that fails at dictation time; that is [clearSelection] and it is
     * unchanged. Removing any OTHER provider's key touches only that key, so the selection, the mode and
     * the other providers' keys survive.
     *
     * The selected provider is read the way [clearSelection] reads it, from the raw preference rather than
     * from [decodeSelection], so a selection this build considers unusable still counts as selected and
     * cannot be left behind pointing at a key that has just been deleted.
     */
    fun removeKey(provider: Provider) = synchronized(PROCESSING_LOCK) {
        val selected = (preferences.all[KEY_PROVIDER] as? String)?.let { name ->
            runCatching { Provider.valueOf(name) }.getOrNull()
        }
        if (selected == provider) clearSelection() else secrets.remove(provider)
    }

    fun clearSelection() = synchronized(PROCESSING_LOCK) {
        val selectedProvider = preferences.getString(KEY_PROVIDER, null)?.let { name ->
            runCatching { Provider.valueOf(name) }.getOrNull()
        }
        // The key leaves the Keystore before the preferences commit, so a failed commit must put it back
        // (#81, the mirror of saveProvider): transient/ambiguous store failures abort here, while a
        // confirmed unreadable blob or lost Keystore alias yields null so the broken entry can be cleared.
        val previousKey = selectedProvider?.takeIf { it.capabilities().requiresApiKey }?.let(::readPreviousKeyForRollback)
        selectedProvider?.let { secrets.remove(it) }
        val committed = preferences.edit()
            .putString(KEY_MODE, PolishMode.OFFLINE_S1.name)
            .remove(KEY_PROVIDER)
            .remove(KEY_MODEL)
            .remove(KEY_ENDPOINT)
            .remove(KEY_PROTOCOL)
            .commit()
        if (!committed) {
            if (selectedProvider != null && previousKey != null) {
                val restored = runCatching { secrets.put(selectedProvider, previousKey) }
                if (restored.isFailure) throw InconsistentProviderStorageException(selectedProvider, restored.exceptionOrNull())
            }
            error("could not clear provider configuration")
        }
    }

    /**
     * Reads an existing secret for `#81` rollback compensation while allowing recovery when the stored
     * ciphertext or Keystore alias is confirmed permanently unreadable. Transient storage, lock, and
     * ambiguous/wrapped Keystore backend failures propagate unmodified and abort before any mutation.
     */
    private fun readPreviousKeyForRollback(provider: Provider): String? = try {
        secrets.get(provider)
    } catch (_: UnreadableProviderSecretException) {
        null
    }

    companion object {
        /** The process's one reader (#278); reset only by [resetProcessReaderForTest]. */
        @Volatile private var processReader = PolicyReader()

        /** [loadPolicy] through the process's one reader, separated so the JVM can stage a store that cannot be read. */
        internal fun loadPolicyWith(readSnapshot: () -> Map<String, *>): PolicyRead = processReader.read(readSnapshot)

        /** The process's last successful policy read, read without waiting for a read in progress (#290). */
        fun lastProcessRead(): PolishPolicy? = processReader.lastRead

        internal fun resetProcessReaderForTest() {
            processReader = PolicyReader()
        }

        /** What a fresh install reads: the shipped default for every key (#278). */
        val DECLARED_DEFAULT_POLICY: PolishPolicy get() = decodePolicy(emptyMap<String, Any?>())

        /**
         * Pure decoding of one preference snapshot into the policy. Mirrors [decodeMode] and
         * [decodeSelection] exactly, so the screen and the engine can never disagree about what a
         * stored value means. Unit-tested on the JVM; the repository wraps it with the real store.
         */
        fun decodePolicy(values: Map<String, *>): PolishPolicy = when (decodeMode(values)) {
            PolishMode.OFF -> PolishPolicy.Off
            PolishMode.OFFLINE_S1 -> {
                val model = decodeLocalPolishModel(values)
                PolishPolicy.LocalS1(
                    decodeS1Control(values),
                    decodeProcessingPreference(values, model),
                    ProcessingQualification.decode(storedProcessingString(values, qualificationKeyFor(model))),
                    model,
                )
            }
            PolishMode.PROVIDER -> decodeSelection(values)?.let { selection ->
                PolishPolicy.Cloud(selection.provider, selection.model, selection.endpoint, selection.protocol)
            } ?: PolishPolicy.CloudUnconfigured
        }

        /**
         * An absent or unknown pick reads as the shipped default, per axis. Before Automatic existed, a change of Tone or
         * Structure also stored "general" without the user choosing it, so of the old key only "email" is a choice.
         */
        fun decodeS1Control(values: Map<String, *>): S1ControlSettings = S1ControlSettings(
            styling = S1Styling.fromToken(values[KEY_S1_STYLING] as? String),
            structure = S1Structure.fromToken(values[KEY_S1_STRUCTURE] as? String),
            context = (values[KEY_S1_CONTEXT_PICK] as? String)?.let(S1Context::fromToken)
                ?: S1Context.EMAIL.takeIf { values[KEY_S1_CONTEXT_BEFORE_AUTO] == it.token }
                ?: S1ControlSettings.DEFAULT.context,
        )

        /** An absent or unparseable mode reads as the offline default, as it always has. */
        fun decodeMode(values: Map<String, *>): PolishMode = (values[KEY_MODE] as? String)?.let { name ->
            runCatching { PolishMode.valueOf(name) }.getOrDefault(PolishMode.OFFLINE_S1)
        } ?: PolishMode.OFFLINE_S1

        /**
         * The stored selection when it is usable, or null. Validated with no key, tolerating only the
         * key-required refusal, which is the same acceptance [load] applies with the key present.
         */
        fun decodeSelection(values: Map<String, *>): StoredSelection? {
            val provider = (values[KEY_PROVIDER] as? String)?.let { name ->
                runCatching { Provider.valueOf(name) }.getOrNull()
            } ?: return null
            val model = (values[KEY_MODEL] as? String).orEmpty()
            val endpoint = values[KEY_ENDPOINT] as? String
            val protocol = (values[KEY_PROTOCOL] as? String)?.let { name ->
                runCatching { SelfHostedProtocol.valueOf(name) }.getOrDefault(SelfHostedProtocol.OPENAI_COMPATIBLE)
            } ?: SelfHostedProtocol.OPENAI_COMPATIBLE
            val validation = ProviderConfigurationValidator.validate(ProviderConfiguration(provider, endpoint), null)
            if ((validation is ValidationResult.Invalid && validation.reason != ValidationReason.API_KEY_REQUIRED) ||
                model.isBlank() || model.length > MAX_MODEL_CHARS || model.any(Char::isISOControl)) {
                return null
            }
            return StoredSelection(provider, model, endpoint, protocol)
        }

        private fun storedProcessingString(values: Map<String, *>, key: String): String? {
            val value = values[key] ?: return null
            require(value is String) { "Invalid processing preference type" }
            return value
        }

        private const val PREFERENCES = "envious_wispr_provider_configuration"
        private const val KEY_SETUP_OWNER = "setup_polish_owner"
        private const val KEY_MODE = "mode"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_MODEL = "model"
        private const val KEY_ENDPOINT = "endpoint"
        private const val KEY_PROTOCOL = "protocol"
        private val PROCESSING_LOCK = Any()
        private const val KEY_PROCESSING_RESULT = "latest_processing_result"
        private const val KEY_S1_PROCESSING = "s1_processing"
        private const val KEY_S1_QUALIFICATION = "s1_processing_qualification"
        private const val KEY_LOCAL_POLISH_DOWNLOAD = "local_polish_download"
        private const val KEY_LOCAL_POLISH_MODEL = "local_polish_model"
        private const val KEY_EG1_QUALIFICATION = "eg1_processing_qualification"
        private const val KEY_S1_STYLING = "s1_styling"
        private const val KEY_S1_STRUCTURE = "s1_structure"
        private const val KEY_S1_CONTEXT_PICK = "s1_context_pick"
        private const val KEY_S1_CONTEXT_BEFORE_AUTO = "s1_context"
        private const val MAX_MODEL_CHARS = 256

        internal fun decodeLocalPolishModel(values: Map<String, *>): com.envi.wispr.polish.LocalPolishModel =
            com.envi.wispr.polish.LocalPolishModel.fromWire(storedProcessingString(values, KEY_LOCAL_POLISH_MODEL))

        internal fun qualificationKeyFor(model: com.envi.wispr.polish.LocalPolishModel): String = when (model) {
            com.envi.wispr.polish.LocalPolishModel.S1_MINI -> KEY_S1_QUALIFICATION
            com.envi.wispr.polish.LocalPolishModel.EG1_MICRO -> KEY_EG1_QUALIFICATION
        }

        private fun decodeProcessingPreference(
            values: Map<String, *>,
            model: com.envi.wispr.polish.LocalPolishModel,
        ): ProcessingPreference = when (model) {
            com.envi.wispr.polish.LocalPolishModel.S1_MINI -> ProcessingPreference.decode(storedProcessingString(values, KEY_S1_PROCESSING))
            com.envi.wispr.polish.LocalPolishModel.EG1_MICRO -> ProcessingPreference.DEFAULT
        }
    }
}

/** The credential-free part of a stored selection: what [ProviderConfigurationRepository.decodeSelection] can read. */
internal data class StoredSelection(
    val provider: Provider,
    val model: String,
    val endpoint: String?,
    val protocol: SelfHostedProtocol,
)

internal data class SelectedProviderConfiguration(
    val provider: Provider,
    val model: String,
    val endpoint: String?,
    val apiKey: String?,
    val selfHostedProtocol: SelfHostedProtocol = SelfHostedProtocol.OPENAI_COMPATIBLE,
) {
    fun request(prompt: String): ProviderPolishRequest = ProviderPolishRequest(
        provider = provider,
        model = model,
        prompt = prompt,
        apiKey = apiKey,
        endpoint = endpoint,
        selfHostedProtocol = selfHostedProtocol,
    )
}

/**
 * A failed save could not put the previous key back (#81): the preferences commit failed after the new key
 * reached the Keystore, and the compensation failed too. The stored key and the stored metadata may now
 * disagree, and the only honest repair is to remove the provider and set it up again.
 */
internal class InconsistentProviderStorageException(val provider: Provider, cause: Throwable?) :
    IllegalStateException("provider storage is inconsistent for ${provider.name}", cause)

/** Three processing projections decoded from the same repository snapshot, with explicit per-field failures. */
internal data class ProcessingDetails(
    val preference: Result<ProcessingPreference>,
    val qualification: Result<ProcessingQualification>,
    val observation: Result<ProcessingObservation?>,
    val localPolishModel: com.envi.wispr.polish.LocalPolishModel = com.envi.wispr.polish.LocalPolishModel.S1_MINI,
    val mode: PolishMode,
)
