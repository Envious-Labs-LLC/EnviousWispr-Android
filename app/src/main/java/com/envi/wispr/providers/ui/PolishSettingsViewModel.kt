package com.envi.wispr.providers.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.ProcessingCheckClient
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingCheckStatus
import com.envi.wispr.processing.ProcessingEnvironment
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishFailure
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.providers.DiscoveredModel
import com.envi.wispr.providers.InconsistentProviderStorageException
import com.envi.wispr.providers.ModelListCache
import com.envi.wispr.providers.ModelListRules
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.ProviderCancellation
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.providers.ProviderConfigurationValidator
import com.envi.wispr.providers.ProviderDiscovery
import com.envi.wispr.providers.ProviderKeyCheck
import com.envi.wispr.providers.ProviderKeyRefusedException
import com.envi.wispr.providers.ProviderModelDiscoverer
import com.envi.wispr.providers.ProviderModelDiscoveryClient
import com.envi.wispr.providers.SelfHostedProtocol
import com.envi.wispr.providers.capabilities
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.AppLaunchFacts
import com.envi.wispr.telemetry.Telemetry
import com.envi.wispr.ui.ProviderDiscoveryApplyPolicy
import com.envi.wispr.ui.discoveryLine
import com.envi.wispr.ui.keyCheckLine
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ProviderSettingsUiState(
    val loading: Boolean = true,
    val mode: PolishMode = PolishMode.OFFLINE_S1,
    val provider: Provider = Provider.OPENAI,
    val model: String = "",
    val endpoint: String = "",
    val selfHostedProtocol: SelfHostedProtocol = SelfHostedProtocol.OPENAI_COMPATIBLE,
    val configured: Boolean = false,
    /**
     * Every provider holding a usable key, whatever is selected (#103). The AI Polish tab asks this per
     * TILE, so a key that is stored stays visible, switchable and removable even when another provider is
     * the active one.
     */
    val storedProviders: Set<Provider> = emptySet(),
    /** The PERSISTED S1-mini picks (#152); the chips never show an unsaved draft. */
    val s1Control: S1ControlSettings = S1ControlSettings.DEFAULT,
    val localPolishModel: LocalPolishModel = LocalPolishModel.S1_MINI,
    val s1Processing: ProcessingPreference = ProcessingPreference.DEFAULT,
    val s1Qualification: ProcessingQualification = ProcessingQualification.NONE,
    val processingReadError: String? = null,
    val processingChecks: Map<ProcessingBackend, ProcessingCheckStatus?> = emptyMap(),
    val latestProcessingResult: com.envi.wispr.processing.ProcessingObservation? = null,
    val message: String = "",
    val error: String? = null,
    /** The request sequence of the LAST COMPLETED write, success or failure; 0 before any write (#67). */
    val writeSequence: Int = 0,
) {
    /**
     * The SELECTED provider's key is in the Keystore. DERIVED from [storedProviders] rather than stored
     * beside it, so the tab's per-tile answer and the status chip's one-provider answer cannot disagree.
     * Self-hosted stores no key and so is never credentialed, which is what it has always reported.
     */
    val credentialStored: Boolean get() = configured && provider in storedProviders
}

/** The setup page's live model list (#84): one provider at a time, one sequence, one phase. */
internal data class ProviderDiscoveryUiState(
    val provider: Provider? = null,
    val sequence: Int = 0,
    val phase: Phase = Phase.IDLE,
    val models: List<DiscoveredModel> = emptyList(),
    val fetchedAt: Long? = null,
    val fromCache: Boolean = false,
    /** True when the list describes the STORED credential (a cache read or a stored-key Check). */
    val usedStoredKey: Boolean = false,
    val line: String? = null,
) {
    enum class Phase { IDLE, CHECKING, LISTED, FAILED }
}

/**
 * Owns the AI Polish tab (#218): the persisted provider settings, their serialized writes, and the setup
 * page's live model list. Both states are the existing `MutableStateFlow`s, exposed read-only.
 */
internal class PolishSettingsViewModel(
    private val providerRepository: ProviderConfigurationRepository,
    /** The live model list (#84): the discoverer and the per-provider cache, both replaceable by a test. */
    private val discoverer: ProviderModelDiscoverer = ProviderModelDiscoveryClient(),
    private val modelCache: ModelListCache,
    private val processingClient: ProcessingCheckClient? = null,
) : ViewModel() {
    private val processingCheckGeneration = java.util.concurrent.atomic.AtomicLong()
    fun cancelProcessingChecks() {
        processingCheckGeneration.incrementAndGet()
        processingClient?.cancelAll()
        setChecks(providerSettings.value.processingChecks.mapValues { (_, status) -> status ?: ProcessingCheckStatus.CANCELLED })
    }
    private fun setChecks(value: Map<ProcessingBackend, ProcessingCheckStatus?>) {
        providerSettings.value = providerSettings.value.copy(processingChecks = value)
    }

    fun setS1Processing(value: ProcessingPreference): Int = updateProviderSettings {
        providerRepository.setS1Processing(value)
        "Processing preference saved"
    }
    fun checkProcessing(backend: ProcessingBackend) {
        val model = providerSettings.value.localPolishModel
        val runtime = com.envi.wispr.polish.S1RuntimeKind.runtimeKindFor(model)
        val contextId = ProcessingEnvironment.s1ContextId(model.descriptor(), runtime)
        if (backend !in ProcessingEnvironment.implementedBackends(runtime, model) || providerSettings.value.processingChecks.containsKey(backend) && providerSettings.value.processingChecks[backend] == null) return
        setChecks(providerSettings.value.processingChecks + (backend to null))
        val client = processingClient
        if (client == null) {
            setChecks(providerSettings.value.processingChecks + (backend to ProcessingCheckStatus.RUNTIME_FAILED))
            return
        }
        val generation = processingCheckGeneration.get()
        client.check(backend, model) { result ->
            viewModelScope.launch {
                if (generation != processingCheckGeneration.get() || result.contextId != contextId) return@launch
                providerSettingsMutex.withLock {
                    if (generation != processingCheckGeneration.get()) return@withLock
                    val checked = withContext(Dispatchers.IO) { runCatching {
                        providerRepository.acceptQualification(result, model) { generation == processingCheckGeneration.get() && result.contextId == contextId }
                            ?.let { providerRepository.loadProcessingDetails() }
                    } }
                    if (generation != processingCheckGeneration.get() || result.contextId != contextId) return@withLock
                    checked.onSuccess { next -> if (next != null) providerSettings.value = providerSettings.value.copy(
                        s1Qualification = next.qualification.getOrElse { providerSettings.value.s1Qualification },
                        s1Processing = next.preference.getOrElse { providerSettings.value.s1Processing },
                        latestProcessingResult = next.observation.getOrElse { providerSettings.value.latestProcessingResult },
                        processingChecks = providerSettings.value.processingChecks + (backend to result.status),
                    ) }
                        .onFailure { setChecks(providerSettings.value.processingChecks + (backend to ProcessingCheckStatus.LOAD_FAILED)) }
                }
            }
        }
    }
    override fun onCleared() {
        activeDiscoveryJobs.values.forEach { (job, cancellation) ->
            cancellation.cancel()
            job.cancel()
        }
        activeDiscoveryJobs.clear()
        processingClient?.close()
        super.onCleared()
    }

    private val providerDiscoveryState = MutableStateFlow(ProviderDiscoveryUiState())
    /** The setup page's live model list; separate from [settings] because it is per page, not per app. */
    val providerDiscovery: StateFlow<ProviderDiscoveryUiState> = providerDiscoveryState.asStateFlow()

    // Discovery's own counters, allocated and compared on Main (never the write sequence, never the
    // settings mutex): only the latest discovery per provider may touch the UI or the cache (#84).
    private var nextDiscoverySequence = 0
    private val latestDiscoveryByProvider = HashMap<Provider, Int>()
    private val activeDiscoveryJobs = HashMap<Provider, Pair<Job, ProviderCancellation>>()
    /** A draft-key result waits here per provider, under its sequence, until a Save carrying that sequence succeeds. */
    private val draftResults = HashMap<Provider, Pair<Int, ProviderDiscovery.Listed>>()

    private val providerSettings = MutableStateFlow(ProviderSettingsUiState())
    // AI Polish now commits mode and provider changes immediately on tap rather than behind a single
    // Apply button (`ui/PolishScreen.kt`), so two writes launched in quick succession (Off, then This
    // phone) can otherwise race on `Dispatchers.IO` and persist whichever finishes last rather than
    // whichever was tapped last. This serializes every provider-settings write to launch order.
    private val providerSettingsMutex = Mutex()
    /** The persisted AI Polish settings and the sequence of the last completed write. */
    val settings: StateFlow<ProviderSettingsUiState> = providerSettings.asStateFlow()

    suspend fun observeProcessingUpdates() {
        providerRepository.processingChanges().collect {
                providerSettingsMutex.withLock {
                    val read = withContext(Dispatchers.IO) { runCatching { providerRepository.loadProcessingDetails() } }
                    read.onSuccess { details ->
                        val qualification = details.qualification.getOrElse { providerSettings.value.s1Qualification }
                        val observation = details.observation.getOrElse { providerSettings.value.latestProcessingResult }
                        val activeModel = details.localPolishModel
                        val activeRuntime = com.envi.wispr.polish.S1RuntimeKind.runtimeKindFor(activeModel)
                        val activeContextId = ProcessingEnvironment.s1ContextId(activeModel.descriptor(), activeRuntime)
                        var checks = if (activeModel == providerSettings.value.localPolishModel) providerSettings.value.processingChecks else emptyMap()
                        if (observation != providerSettings.value.latestProcessingResult) observation?.local?.let { usage ->
                            val usageModel = LocalPolishModel.fromWire(usage.modelId)
                            if (usageModel == activeModel && usage.contextId == activeContextId) {
                                // A result saved before #559 marked a local timeout as a runtime failure; a timeout never is one.
                                val runtimeFailed = usage.runtimeFailed && observation.reason != com.envi.wispr.polish.PolishReason.LOCAL_TIMEOUT
                                val failures = if (runtimeFailed) ProcessingEnvironment.implementedBackends(activeRuntime, usageModel) else usage.failedBackends
                                failures.forEach { backend ->
                                    // A timeout's load failure is shown only where the repository kept it: a newer check of that route wins.
                                    if (observation.reason == com.envi.wispr.polish.PolishReason.LOCAL_TIMEOUT &&
                                        (usage.loadStamp == null || qualification.contextId != usage.contextId || qualification.evidenceStamps[backend] != usage.loadStamp)) return@forEach
                                    if (!checks.containsKey(backend) || checks[backend] != null) checks = checks + (backend to if (runtimeFailed) ProcessingCheckStatus.RUNTIME_FAILED else ProcessingCheckStatus.LOAD_FAILED)
                                }
                            }
                        }
                        providerSettings.value = providerSettings.value.copy(mode = details.mode, localPolishModel = activeModel, s1Qualification = qualification, latestProcessingResult = observation, processingChecks = checks,
                            s1Processing = details.preference.getOrElse { providerSettings.value.s1Processing },
                            processingReadError = if (details.preference.isFailure || details.qualification.isFailure || details.observation.isFailure) "Processing details could not be read. Previous details retained." else null)
                    }.onFailure { providerSettings.value = providerSettings.value.copy(processingReadError = "Processing details could not be read. Previous details retained.") }
                }
        }
    }

    init {
        // Routed through the same mutex as every write, not called bare: without this, the initial
        // load and a fast user-triggered write race with no ordering between them at all, and if the
        // initial load's own read happened before the write but its publish lands after, it can
        // revert `providerSettings.value` to the pre-write snapshot — a real bug caught in code
        // review, 2026-09-01, distinct from (and found right after) the ordering fix inside
        // `updateProviderSettings` itself.
        viewModelScope.launch {
            providerSettingsMutex.withLock {
                withContext(Dispatchers.IO) { refreshProviderSettings() }
            }
        }
    }

    /** The polish policy as the `polish_policy` token, read from the repository inside the write lock. */
    private fun polishPolicyToken(): String =
        providerRepository.loadPolicy().freshPolicy?.let { PolishContext.from(it).encode() } ?: AppLaunchFacts.UNKNOWN

    /** A mode tap on the tab. Returns the request sequence of the write it queued. */
    fun setPolishMode(mode: PolishMode): Int {
        var before = AppLaunchFacts.UNKNOWN
        return updateProviderSettings(
            beforeWrite = { before = withContext(Dispatchers.IO) { polishPolicyToken() } },
            afterWrite = { succeeded ->
                if (succeeded) {
                    val after = withContext(Dispatchers.IO) { polishPolicyToken() }
                    if (after != before) Telemetry.capture(AnalyticsEvent.SettingsChanged(AppLaunchFacts.POLISH_POLICY, before, after))
                }
            },
        ) {
            if (mode == PolishMode.PROVIDER && providerRepository.load() == null) {
                error("Save provider settings before selecting provider mode")
            }
            providerRepository.setMode(mode)
            ""
        }
    }

    /** A selection tap between S1-mini and EG-1 Micro (#528). Returns the request sequence of the write it queued. */
    fun setLocalPolishModel(model: LocalPolishModel): Int {
        processingCheckGeneration.incrementAndGet()
        processingClient?.cancelAll()
        var before = AppLaunchFacts.UNKNOWN
        return updateProviderSettings(
            beforeWrite = {
                before = withContext(Dispatchers.IO) {
                    runCatching { providerRepository.loadLocalPolishModel().wire }.getOrDefault(AppLaunchFacts.UNKNOWN)
                }
            },
            afterWrite = { succeeded ->
                if (succeeded) {
                    val after = withContext(Dispatchers.IO) {
                        runCatching { providerRepository.loadLocalPolishModel().wire }.getOrDefault(model.wire)
                    }
                    if (after != before) {
                        setChecks(emptyMap())
                        Telemetry.capture(AnalyticsEvent.SettingsChanged(AppLaunchFacts.LOCAL_POLISH_MODEL, before, after))
                    }
                }
            },
        ) {
            providerRepository.setLocalPolishModel(model)
            ""
        }
    }

    /** A chip tap on the Writing style card (#152). Returns the request sequence of the write it queued. */
    fun setS1Control(control: S1ControlSettings): Int = updateProviderSettings {
        providerRepository.setS1Control(control)
        ""
    }

    /** The Ladder's save (#81): an accepted key with its starting model, or a model change. Returns the request sequence the tab waits for. */
    fun saveProviderSettings(
        provider: Provider,
        model: String,
        endpoint: String?,
        apiKey: String?,
        selfHostedProtocol: SelfHostedProtocol,
        /** The Check the page ran on this same key draft, so its list can become the cache on success (#84). */
        discoverySequence: Int? = null,
    ): Int {
        val suppliedKey = !apiKey.isNullOrBlank()
        return updateProviderSettings(
            // A supplied key clears the provider's persisted cache BEFORE the write (#81): the commit and the
            // promotion below are two steps, and a process death between them would otherwise restart with
            // the old key's cache labelled as the stored key's. Losing a valid old cache on a failed save is
            // safe; showing an old key's models under a newly stored key is not.
            beforeWrite = {
                if (ProviderDiscoveryApplyPolicy.clearsCacheBeforeSave(suppliedKey)) {
                    withContext(Dispatchers.IO) { modelCache.clear(provider) }
                }
            },
            // Awaited BEFORE the completed write is published, so the tab reads the promoted or cleared
            // cache, never the stale one.
            afterWrite = { succeeded ->
                // Never the key: the provider, what was done and whether it landed (macOS #1173).
                Telemetry.capture(AnalyticsEvent.ApiKeyChanged(provider.name.lowercase(Locale.ROOT), if (suppliedKey) ApiKeyTelemetry.ACTION_SAVE else ApiKeyTelemetry.ACTION_MODEL_CHANGE, if (succeeded) ApiKeyTelemetry.RESULT_SUCCESS else ApiKeyTelemetry.RESULT_FAILED))
                when (ProviderDiscoveryApplyPolicy.afterSave(succeeded, suppliedKey, discoverySequence, draftResults[provider]?.first)) {
                    ProviderDiscoveryApplyPolicy.CacheAction.PROMOTE -> {
                        val listed = draftResults.remove(provider)?.second
                        if (listed != null) {
                            withContext(Dispatchers.IO) { modelCache.write(provider, ModelListCache.Entry(listed.fetchedAt, listed.models)) }
                            if (providerDiscoveryState.value.provider == provider) {
                                providerDiscoveryState.value = providerDiscoveryState.value.copy(usedStoredKey = true)
                            }
                        }
                    }
                    ProviderDiscoveryApplyPolicy.CacheAction.CLEAR -> {
                        draftResults.remove(provider)
                        withContext(Dispatchers.IO) { modelCache.clear(provider) }
                        if (providerDiscoveryState.value.provider == provider) providerDiscoveryState.value = ProviderDiscoveryUiState(provider = provider)
                    }
                    ProviderDiscoveryApplyPolicy.CacheAction.NONE -> Unit
                }
            },
        ) {
            providerRepository.saveProvider(
                provider = provider,
                model = model.trim(),
                endpoint = endpoint?.trim()?.takeIf(String::isNotEmpty),
                apiKey = apiKey?.takeIf(String::isNotBlank),
                selfHostedProtocol = selfHostedProtocol,
            )
            "${provider.capabilities().displayName} saved"
        }
    }

    /**
     * Remove, from the Ladder's connected row or the self-hosted card. Takes the provider the ROW is about
     * (#103), not the selected one: with a connected row per stored key, a Remove on an inactive tile must
     * delete that tile's key and leave the active provider running.
     *
     * Returns the request sequence.
     */
    fun removeProviderKey(provider: Provider): Int = updateProviderSettings(
        afterWrite = { succeeded ->
            Telemetry.capture(AnalyticsEvent.ApiKeyChanged(provider.name.lowercase(Locale.ROOT), ApiKeyTelemetry.ACTION_REMOVE, if (succeeded) ApiKeyTelemetry.RESULT_SUCCESS else ApiKeyTelemetry.RESULT_FAILED))
            if (succeeded) {
                draftResults.remove(provider)
                withContext(Dispatchers.IO) { modelCache.clear(provider) }
                if (providerDiscoveryState.value.provider == provider) providerDiscoveryState.value = ProviderDiscoveryUiState(provider = provider)
            }
        },
    ) {
        providerRepository.removeKey(provider)
        "${provider.capabilities().displayName} removed"
    }

    /** The page's cached list on open (#84); never replaces a live result already showing for that provider. */
    fun loadCachedModels(provider: Provider) {
        // The page that opened is the active one from this moment; another provider's late completion
        // can no longer touch the state (ProviderDiscoveryApplyPolicy.appliesToActivePage).
        val current0 = providerDiscoveryState.value
        if (current0.provider != provider) providerDiscoveryState.value = ProviderDiscoveryUiState(provider = provider)
        viewModelScope.launch {
            val entry = withContext(Dispatchers.IO) { modelCache.read(provider) }
            val current = providerDiscoveryState.value
            if (current.provider != provider || current.phase != ProviderDiscoveryUiState.Phase.IDLE) return@launch
            providerDiscoveryState.value = if (entry == null) ProviderDiscoveryUiState(provider = provider) else ProviderDiscoveryUiState(
                provider = provider,
                phase = ProviderDiscoveryUiState.Phase.LISTED,
                models = entry.models,
                fetchedAt = entry.fetchedAt,
                fromCache = true,
                usedStoredKey = true,
            )
        }
    }

    /** The user edited the key: a draft result no longer describes the credential on the page (#84). */
    fun keyDraftChanged(provider: Provider) {
        draftResults.remove(provider)
        val current = providerDiscoveryState.value
        if (current.provider == provider && !current.usedStoredKey) providerDiscoveryState.value = ProviderDiscoveryUiState(provider = provider)
    }

    /**
     * Check on the setup page (#84): the live list for [provider] with the draft key, else the stored one.
     * Runs on IO outside the settings mutex; the completion applies only if this sequence is still the
     * latest for the provider. @return the sequence, which the page hands back to Save.
     */
    fun discoverModels(provider: Provider, apiKeyDraft: String?): Int {
        val sequence = ++nextDiscoverySequence
        latestDiscoveryByProvider[provider] = sequence
        activeDiscoveryJobs.remove(provider)?.let { (previousJob, previousCancellation) ->
            previousCancellation.cancel()
            previousJob.cancel()
        }
        // The draft is judged RAW first (invalid characters refuse, never trim away), then trimmed once,
        // the same rule the repository applies on Save.
        val draftInvalid = apiKeyDraft != null && !ProviderConfigurationValidator.hasValidApiKeyChars(apiKeyDraft)
        val draft = apiKeyDraft?.trim()?.takeIf(String::isNotEmpty)
        val usingDraft = draft != null || draftInvalid
        val previous = providerDiscoveryState.value.takeIf { it.provider == provider && !usingDraft }
        providerDiscoveryState.value = ProviderDiscoveryUiState(
            provider = provider,
            sequence = sequence,
            phase = ProviderDiscoveryUiState.Phase.CHECKING,
            // A draft-key Check shows nothing of the saved credential while it runs.
            models = previous?.models.orEmpty(),
            fetchedAt = previous?.fetchedAt,
            fromCache = previous?.fromCache == true,
            usedStoredKey = previous?.usedStoredKey == true,
        )
        val cancellation = ProviderCancellation()
        val job = viewModelScope.launch {
            try {
                val usedStoredKey = !usingDraft
                val outcome = if (draftInvalid) {
                    ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST))
                } else try {
                    withContext(Dispatchers.IO) {
                        // A stored-key Check reaches THIS provider's credential, not the selected one's (#103).
                        // Reading it through `load()` meant Refresh only ever worked on the active provider, so on
                        // any other connected tile it refused with no key while the key sat in the Keystore.
                        //
                        // The stored key is never named here: the repository runs the discovery with it and hands
                        // back only the listing, so no shape of this call can reach the plaintext
                        // (keystore-security.md RULE: plaintext-never-leaves-the-store).
                        if (draft != null) discoverer.discoverModels(provider, draft, cancellation)
                        else providerRepository.discoverModelsWithStoredKey(provider, discoverer, cancellation)
                            ?: ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED))
                }
                val name = provider.capabilities().displayName
                Telemetry.capture(AnalyticsEvent.ApiKeyValidationCompleted(provider.name.lowercase(Locale.ROOT), ApiKeyTelemetry.keyCheckToken(outcome)))
                // The class of defect this closes: a completion judged on state read BEFORE a suspension. There
                // are three suspensions in this coroutine (the discovery itself, the cache read for the merge,
                // the cache write), and after EACH the completion re-asks both questions on the state as it is
                // now: is this still the latest Check for the provider, and is its page still the active one.
                fun appliesNow() = ProviderDiscoveryApplyPolicy.isLatest(sequence, latestDiscoveryByProvider[provider]) &&
                    ProviderDiscoveryApplyPolicy.appliesToActivePage(provider, providerDiscoveryState.value.provider)
                when (outcome) {
                    is ProviderDiscovery.Listed -> {
                        if (outcome.models.isEmpty()) {
                            // A discovery hiccup, never a reason to drop what the cache holds.
                            if (appliesNow()) providerDiscoveryState.value = providerDiscoveryState.value.copy(phase = ProviderDiscoveryUiState.Phase.LISTED, line = "No models this key can use for polish.")
                            return@launch
                        }
                        // Only a stored-key discovery borrows the saved credential's cached access.
                        val merged = if (ProviderDiscoveryApplyPolicy.mergesWithCache(usedStoredKey)) {
                            val cached = withContext(Dispatchers.IO) { modelCache.read(provider)?.models.orEmpty() }
                            ModelListRules.sort(ModelListRules.mergeAccess(outcome.models, cached))
                        } else {
                            ModelListRules.sort(outcome.models)
                        }
                        val listed = ProviderDiscovery.Listed(merged, outcome.fetchedAt)
                        // A stored-key list is cached even if the user has moved on, but never over a newer
                        // Check's result for the same provider.
                        if (ProviderDiscoveryApplyPolicy.isLatest(sequence, latestDiscoveryByProvider[provider]) &&
                            ProviderDiscoveryApplyPolicy.writesCacheNow(usedStoredKey, true)
                        ) {
                            withContext(Dispatchers.IO) { modelCache.write(provider, ModelListCache.Entry(listed.fetchedAt, listed.models)) }
                        }
                        if (!appliesNow()) return@launch
                        if (!usedStoredKey) draftResults[provider] = sequence to listed
                        providerDiscoveryState.value = ProviderDiscoveryUiState(
                            provider = provider,
                            sequence = sequence,
                            phase = ProviderDiscoveryUiState.Phase.LISTED,
                            models = merged,
                            fetchedAt = listed.fetchedAt,
                            fromCache = false,
                            usedStoredKey = usedStoredKey,
                        )
                    }
                    is ProviderDiscovery.Refused -> if (appliesNow()) {
                        providerDiscoveryState.value = providerDiscoveryState.value.copy(
                            sequence = sequence,
                            phase = ProviderDiscoveryUiState.Phase.FAILED,
                            line = discoveryLine(outcome.verdict, name) ?: "Couldn't check the key with $name.",
                        )
                    }
                }
            } finally {
                if (activeDiscoveryJobs[provider]?.second === cancellation) {
                    activeDiscoveryJobs.remove(provider)
                }
            }
        }
        if (job.isActive) {
            activeDiscoveryJobs[provider] = job to cancellation
        }
        return sequence
    }

    private fun refreshProviderSettings(
        message: String = "",
        error: String? = null,
        sequence: Int = providerSettings.value.writeSequence,
    ) {
        val mode = providerRepository.loadMode()
        val processingDetails = runCatching { providerRepository.loadProcessingDetails() }
        val localPolishModel = processingDetails.mapCatching { it.localPolishModel }.getOrDefault(LocalPolishModel.S1_MINI)
        val processingRead = processingDetails.mapCatching { it.preference.getOrThrow() }
        val qualificationRead = processingDetails.mapCatching { it.qualification.getOrThrow() }
        val observationRead = processingDetails.mapCatching { it.observation.getOrThrow() }
        val selected = providerRepository.load()
        providerSettings.value = ProviderSettingsUiState(
            loading = false,
            mode = mode,
            provider = selected?.provider ?: Provider.OPENAI,
            model = selected?.model.orEmpty(),
            endpoint = selected?.endpoint.orEmpty(),
            selfHostedProtocol = selected?.selfHostedProtocol
                ?: SelfHostedProtocol.OPENAI_COMPATIBLE,
            configured = selected != null,
            storedProviders = providerRepository.storedProviders(),
            s1Control = providerRepository.loadS1Control(),
            localPolishModel = localPolishModel,
            processingChecks = providerSettings.value.processingChecks,
            latestProcessingResult = observationRead.getOrElse { providerSettings.value.latestProcessingResult },
            s1Processing = processingRead.getOrElse { providerSettings.value.s1Processing },
            s1Qualification = qualificationRead.getOrElse { providerSettings.value.s1Qualification },
            processingReadError = if (processingRead.isFailure || qualificationRead.isFailure || observationRead.isFailure) "Processing preference could not be read. Previous selection retained." else null,
            message = message,
            error = error,
            writeSequence = sequence,
        )
    }

    /** Allocated before a write is enqueued, so a caller can wait for ITS write and not an older one (#67). */
    private var nextWriteSequence = 0

    private fun updateProviderSettings(
        /**
         * Run inside the write mutex and inside the captured outcome, before [operation] (#81): a throw here
         * means the repository write does not run and this same sequence publishes a failure.
         */
        beforeWrite: suspend () -> Unit = {},
        /** Awaited BEFORE the completed write is published, with whether it succeeded (#84 cache decisions). */
        afterWrite: suspend (Boolean) -> Unit = {},
        operation: () -> String,
    ): Int {
        val sequence = ++nextWriteSequence
        providerSettings.value = providerSettings.value.copy(message = "", error = null)
        // Launching straight onto `Dispatchers.IO` would let two calls reach `withLock` in whichever
        // order the multithreaded IO pool happens to schedule them, not the order they were tapped —
        // a real bug caught in code review, 2026-09-01. `viewModelScope`'s default dispatcher is
        // `Main.immediate`, and every caller here is itself a Main-thread UI callback, so acquiring
        // the lock on the DEFAULT dispatcher first preserves tap order; only the blocking work inside
        // the lock moves to IO.
        viewModelScope.launch {
            providerSettingsMutex.withLock {
                val outcome = runCatching {
                    beforeWrite()
                    withContext(Dispatchers.IO) { operation() }
                }
                if (outcome.exceptionOrNull() is CancellationException) throw outcome.exceptionOrNull()!!
                // Cache maintenance is a limb: a failure here must never stop the write's completion from
                // publishing, or the tab waits on this sequence for ever (code review, 2026-09-02).
                runCatching { afterWrite(outcome.isSuccess) }.exceptionOrNull()?.let { failure ->
                    if (failure is CancellationException) throw failure
                }
                withContext(Dispatchers.IO) {
                    outcome.fold(
                        onSuccess = { message -> refreshProviderSettings(message = message, sequence = sequence) },
                        // A refused key check (#61) names its verdict from the verdict and the provider,
                        // never from exception text; a failed key restore (#81) names its own sentence;
                        // every other failure gets one calm sentence, because the exception text is
                        // internal wording ("could not persist provider configuration"), never copy.
                        onFailure = { failure ->
                            refreshProviderSettings(
                                error = when (failure) {
                                    is ProviderKeyRefusedException -> keyCheckLine(failure.verdict, failure.provider.capabilities().displayName)
                                    is InconsistentProviderStorageException -> "Could not restore your saved key. Remove the provider and set it up again."
                                    else -> "Could not update AI Polish settings"
                                },
                                sequence = sequence,
                            )
                        },
                    )
                }
            }
        }
        return sequence
    }

    class Factory(
        private val providerRepository: ProviderConfigurationRepository,
        private val modelCache: ModelListCache,
        private val processingClient: ProcessingCheckClient? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(PolishSettingsViewModel::class.java))
            return PolishSettingsViewModel(providerRepository, modelCache = modelCache, processingClient = processingClient) as T
        }
    }
}
