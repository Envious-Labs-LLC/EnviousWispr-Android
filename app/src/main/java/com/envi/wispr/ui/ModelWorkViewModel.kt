package com.envi.wispr.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.models.ModelStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The settings shell's model cards (#255, #528): each speech engine on Transcription, S1-mini and EG-1 Micro on AI Polish. */
internal data class ModelWorkUiState(
    val speech: ModelUiState = ModelWorkViewModel.CHECKING,
    val cohereSmall: ModelUiState = ModelWorkViewModel.CHECKING,
    val polish: ModelUiState = ModelWorkViewModel.CHECKING,
    val eg1Micro: ModelUiState = ModelWorkViewModel.CHECKING,
    /** #574: percent of the self-learning files downloaded while a transfer runs (Dictionary tab); null when none runs. */
    val dictionaryProgress: Int? = null,
    /** #574: the last self-learning Remove, from its own work's terminal state: "removing", "removed", "failed", or null. */
    val dictionaryRemoval: String? = null,
) {
    fun speechEngine(engine: SpeechEngine): ModelUiState = when (engine) {
        SpeechEngine.PARAKEET -> speech
        SpeechEngine.COHERE_SMALL -> cohereSmall
    }
}

/**
 * The settings shell's one owner of model-delivery observation (#255). A model is observed only while its tab
 * shows and the activity is started ([show]); its WorkManager work and verified readiness are projected on
 * [io], never during composition, and published on main. Each activation starts its own card at [CHECKING], so a
 * card cached from before a hidden download, removal or repair is never shown as current; the card of the tab
 * being left keeps its last value while that tab fades out. [finished] is the
 * always-on signal that some model work finished, which the activity turns into its readiness refresh.
 * Onboarding keeps its own pipeline (`OnboardingViewModel`), which also verifies files and stages bytes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ModelWorkViewModel(
    /** One unique work's infos by name; production `WorkManager.getWorkInfosForUniqueWorkFlow`. */
    private val work: (String) -> Flow<List<WorkInfo>>,
    /** `ReadinessViewModel.state`: the verified-ready facts, read once they are loaded. */
    private val readiness: Flow<ReadinessUiState>,
    /** `workUiState`, which reads model storage; always called on [io]. */
    private val project: (WorkInfo?, Boolean, ModelDescriptor) -> ModelUiState,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    companion object {
        /** The neutral card before a fresh projection lands: no model action. */
        val CHECKING = ModelUiState("Checking", ModelHealth.UNKNOWN)

        /** The works whose finish can change what is installed. */
        private val WATCHED = listOf(
            ModelDeliveryWorker.downloadWorkName(ModelManifest.parakeet),
            ModelDeliveryWorker.downloadWorkName(ModelManifest.cohereSmall),
            ModelDeliveryWorker.downloadWorkName(ModelManifest.s1),
            ModelDeliveryWorker.downloadWorkName(ModelManifest.eg1Micro),
            ModelDeliveryWorker.adoptionWorkName(ModelManifest.parakeet),
            ModelDeliveryWorker.adoptionWorkName(ModelManifest.cohereSmall),
            ModelDeliveryWorker.adoptionWorkName(ModelManifest.s1),
            ModelDeliveryWorker.adoptionWorkName(ModelManifest.eg1Micro),
        )
    }

    private val published = MutableStateFlow(ModelWorkUiState())
    val models: StateFlow<ModelWorkUiState> = published.asStateFlow()
    private var activation: Job? = null

    /**
     * The visible destination, or null for none (a settings page, onboarding, a stopped activity). Main only.
     * Cancels the previous activation before resetting, so a late projection can never land on a newer
     * tab's state; idempotent for null, because the caller's cleanup can run more than once.
     */
    fun show(destination: AppDestination?) {
        activation?.cancel()
        activation = null
        if (destination == AppDestination.Dictionary) {
            activation = viewModelScope.launch {
                combine(ModelManifest.DICTIONARY.map { work(ModelDeliveryWorker.downloadWorkName(it)) }) { lists ->
                    val all = lists.flatMap { it }
                    val running = all.filter { it.state == WorkInfo.State.RUNNING && (ModelDeliveryWorker.KIND_TAG_PREFIX + ModelDeliveryWorker.KIND_REMOVE) !in it.tags }
                    val total = running.sumOf { it.progress.getLong(ModelDeliveryWorker.KEY_TOTAL, 0L) }
                    val bytes = running.sumOf { it.progress.getLong(ModelDeliveryWorker.KEY_BYTES, 0L) }
                    val progress = if (running.isEmpty()) null else if (total > 0L) ((bytes * 100) / total).toInt().coerceIn(0, 100) else 0
                    // Removal is read from each descriptor's own latest work (review r3 #9, r4 #7): "removed" only when every
                    // descriptor's latest work is a Remove that succeeded; a missing or failed one is not success.
                    val removeTag = ModelDeliveryWorker.KIND_TAG_PREFIX + ModelDeliveryWorker.KIND_REMOVE
                    val latest = lists.map { it.lastOrNull() }
                    val removes = latest.filter { it != null && removeTag in it.tags }.filterNotNull()
                    val removal = when {
                        removes.isEmpty() -> null
                        removes.any { !it.state.isFinished } -> "removing"
                        removes.any { it.state != WorkInfo.State.SUCCEEDED } -> "failed"
                        removes.size < latest.size -> "failed"
                        else -> "removed"
                    }
                    progress to removal
                }.catch { error -> if (error is CancellationException) throw error else emit(null to null) }
                    .collect { (progress, removal) -> published.update { it.copy(dictionaryProgress = progress, dictionaryRemoval = removal) } }
            }
            return
        }
        val observedModels = when (destination) {
            AppDestination.Polish -> listOf(ModelManifest.s1, ModelManifest.eg1Micro)
            AppDestination.Transcription -> SpeechEngine.entries.map { it.descriptor }
            AppDestination.History, AppDestination.Dictionary, null -> return
        }
        // Only the ARRIVING cards restart at Checking. The tab being left is still on screen while it fades
        // out, and resetting its card there flashed a red "Checking" on every tab switch (S26, build 245,
        // 2026-10-01). It is never shown again without passing through this reset first.
        observedModels.forEach { publish(it, CHECKING) }
        activation = viewModelScope.launch {
            observedModels.forEach { model ->
                launch {
                    observe(model)
                        // A failed observation shows the neutral card; the next activation retries.
                        .catch { error -> if (error is CancellationException) throw error else emit(CHECKING) }
                        .collect { state -> publish(model, state) }
                }
            }
        }
    }

    private fun observe(model: ModelDescriptor): Flow<ModelUiState> = combine(
        work(ModelDeliveryWorker.downloadWorkName(model)),
        work(ModelDeliveryWorker.adoptionWorkName(model)),
        readiness.filter { it.loaded }.map {
            when (model.id) {
                ModelManifest.parakeet.id -> SpeechEngine.PARAKEET in it.readiness.speechEnginesReady
                ModelManifest.cohereSmall.id -> SpeechEngine.COHERE_SMALL in it.readiness.speechEnginesReady
                ModelManifest.s1.id -> it.readiness.onboardingPolishModelReady
                ModelManifest.eg1Micro.id -> it.readiness.eg1PolishModelReady
                else -> it.readiness.polishModelReady
            }
        }.distinctUntilChanged(),
    ) { download, adoption, ready -> preferredModelWork(download, adoption) to ready }
        .mapLatest { (info, ready) -> withContext(io) { project(info, ready, model) } }

    private fun publish(model: ModelDescriptor, state: ModelUiState) {
        published.update {
            when (model.id) {
                ModelManifest.s1.id -> it.copy(polish = state)
                ModelManifest.eg1Micro.id -> it.copy(eg1Micro = state)
                ModelManifest.cohereSmall.id -> it.copy(cohereSmall = state)
                else -> it.copy(speech = state)
            }
        }
    }

    private val _storageRefreshTick = MutableStateFlow(0)
    val storageRefreshTick: StateFlow<Int> = _storageRefreshTick.asStateFlow()
    private var lastStorageSnapshot: List<Triple<java.util.UUID, WorkInfo.State, androidx.work.Data>>? = null

    /**
     * One signal per new set of finished works, across every item of each watched chain (WorkManager does not
     * promise the newly finished item is first), so a later finish is not lost behind an older finished work
     * and a repeated snapshot signals nothing. Cold: the activity collects it while started ([collectModelRefresh]).
     *
     * Also bumps [storageRefreshTick] whenever any watched work changes state or progress (#35) so
     * Permissions Storage refreshes from this same single WorkManager subscription without double-subscribing.
     */
    val finished: Flow<Unit> = combine(WATCHED.map(work)) { lists -> lists.flatMap { it } }
        .onEach { infos ->
            val snapshotNow = infos.map { Triple(it.id, it.state, it.progress) }
            if (snapshotNow != lastStorageSnapshot) {
                lastStorageSnapshot = snapshotNow
                _storageRefreshTick.update { it + 1 }
            }
        }
        .map { infos ->
            infos.filter { it.state.isFinished }
                .map { it.id to it.state }
                .toSet()
        }
        .distinctUntilChanged()
        .filter { it.isNotEmpty() }
        .map { }

    class Factory(
        private val appContext: Context,
        private val readiness: Flow<ReadinessUiState>,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ModelWorkViewModel::class.java))
            val workManager = WorkManager.getInstance(appContext)
            return ModelWorkViewModel(
                work = { name -> workManager.getWorkInfosForUniqueWorkFlow(name) },
                readiness = readiness,
                project = { info, _, model ->
                    val installed = ModelStorage.installed(appContext, model)
                    val delivery = workUiState(info, installed == model, model, appContext)
                    delivery.withInstalledPolish(model, installed, info)
                },
            ) as T
        }
    }
}

/**
 * Refreshes readiness on every [signal]. If the observation fails, refreshes once and stops; the activity's
 * next start collects again (#255).
 */
internal suspend fun collectModelRefresh(signal: Flow<Unit>, refresh: () -> Unit) {
    signal
        .catch { error -> if (error is CancellationException) throw error else refresh() }
        .collect { refresh() }
}

/** The health badge and model picker describe the usable installation. Actions still describe the update. */
internal fun ModelUiState.withInstalledPolish(model: ModelDescriptor, installed: ModelDescriptor?, info: WorkInfo?): ModelUiState =
    if (model in ModelManifest.LOCAL_POLISH && installed != null && installed in model.previous &&
        (info == null || !ModelDeliveryWorker.isRemoving(info))
    ) copy(health = ModelHealth.READY) else this
