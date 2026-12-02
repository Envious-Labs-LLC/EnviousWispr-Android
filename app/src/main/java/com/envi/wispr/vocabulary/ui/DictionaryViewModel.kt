package com.envi.wispr.vocabulary.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.envi.wispr.vocabulary.ContactNameShaper
import com.envi.wispr.vocabulary.ContactsImportPlan
import com.envi.wispr.vocabulary.ContactsReadResult
import com.envi.wispr.vocabulary.ContactsReader
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.CustomTermRepository
import com.envi.wispr.vocabulary.VocabularyTransfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import com.envi.wispr.BuildConfig
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Dictionary tab's state (#218). */
internal data class DictionaryUiState(
    /** False only in the initial value; every value built from a real emission sets it, an empty list included. */
    val loaded: Boolean = false,
    val allTerms: List<CustomTermRecord> = emptyList(),
    val learned: List<LearnedDictionaryPair> = emptyList(),
    val learningState: DictionaryConsent.State = DictionaryConsent.State.OFF,
    /** Learned words can be applied to new dictation (the take route's checker verified). */
    val learningUseReady: Boolean = false,
    /** The polish model later use needs and the phone lacks (its display name and size), or null. */
    val learningMissingBase: String? = null,
    /** Self-learning files still on this phone (Off keeps them); drives the Remove button. */
    val learningFilesRetained: Boolean = false,
    /** A newly needed checker download waiting for the user's confirmation (name and size), or null. */
    val learningRouteToConfirm: String? = null,
    /** The last Remove's outcome, or null. */
    val learningRemoveResult: String? = null,
    val terms: List<CustomTermRecord> = emptyList(),
    val totalCount: Int = 0,
    val search: String = "",
    val message: String = "",
    val error: String? = null,
)

/** Owns the Dictionary tab (#218): the terms, the search, the six term actions, and the legacy migration. */
private const val REMOVE_WAIT_MS = 90_000L

internal class DictionaryViewModel(
    private val customTermRepository: CustomTermRepository,
    private val appContext: Context,
) : ViewModel() {
    private val customTermSearch = MutableStateFlow("")
    private val customTermMessage = MutableStateFlow("")
    private val customTermError = MutableStateFlow<String?>(null)
    // (files retained, last Remove result), refreshed from disk, never from WorkManager (the model work owner observes that).
    private val learningFiles = MutableStateFlow(false to (null as String?))

    val state: StateFlow<DictionaryUiState> = combine(
        customTermRepository.observe(),
        customTermSearch,
        customTermMessage,
        customTermError,
        if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) customTermRepository.observeLearned() else flowOf(emptyList()),
    ) { terms, termSearch, termMessage, termError, learned ->
        DictionaryUiState(
            loaded = true,
            allTerms = terms,
            learned = learned.filter {
                termSearch.isBlank() || it.replacement?.contains(termSearch, ignoreCase = true) == true ||
                    it.heard?.contains(termSearch, ignoreCase = true) == true
            },
            terms = terms.filter { record ->
                termSearch.isBlank() ||
                    record.term.spelling.contains(termSearch, ignoreCase = true) ||
                    record.term.aliases.any { it.contains(termSearch, ignoreCase = true) } ||
                    record.term.category?.contains(termSearch, ignoreCase = true) == true
            },
            totalCount = terms.size,
            search = termSearch,
            message = termMessage,
            error = termError,
        )
    }.combine(DictionaryConsent.state) { common, learning ->
        common.copy(learningState = learning)
    }.combine(DictionaryConsent.useReady) { common, route ->
        common.copy(learningUseReady = route != null)
    }.combine(learningFiles) { common, files ->
        common.copy(learningFilesRetained = files.first, learningRemoveResult = files.second)
    }.combine(DictionaryConsent.routeToConfirm) { common, model ->
        common.copy(learningRouteToConfirm = model?.let { "${it.displayName} (${com.envi.wispr.ui.formatModelBytes(it.files.sumOf { f -> f.expectedBytes })})" })
    }.combine(DictionaryConsent.missingBase) { common, base ->
        common.copy(learningMissingBase = base?.let { "${it.displayName} (${com.envi.wispr.ui.formatModelBytes(it.files.sumOf { f -> f.expectedBytes })})" })
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DictionaryUiState(),
    )

    init {
        refreshLearningFiles()
        viewModelScope.launch { DictionaryConsent.state.collect { refreshLearningFiles() } }
        viewModelScope.launch {
            runCatching { customTermRepository.migrateLegacySharedPreferences(appContext) }
                .onSuccess { imported ->
                    if (imported > 0) customTermMessage.value = "Imported $imported existing custom terms"
                }
                .onFailure { failure ->
                    customTermError.value = failure.message ?: "Could not migrate existing custom terms"
                }
        }
    }

    fun setLearningEnabled(enabled: Boolean) = DictionaryConsent.setRequested(appContext, enabled)

    /** Downloads the missing polish model for later use without selecting it for polish (Play route D1). */
    fun downloadMissingBase() {
        val base = DictionaryConsent.missingBase.value ?: return
        com.envi.wispr.models.ModelDeliveryWorker.launch { com.envi.wispr.models.ModelDeliveryWorker.enqueueSetup(appContext, base) }
    }

    /** Off keeps the downloaded learning files; this deletes them through the shared installer (Play route D2/G1). */
    fun removeLearningFiles() {
        com.envi.wispr.models.ModelDeliveryWorker.launch {
            com.envi.wispr.models.ModelManifest.DICTIONARY.forEach { model ->
                com.envi.wispr.models.ModelDeliveryWorker.enqueueRemove(appContext, model)
            }
        }
        // Shown complete only once the files are actually gone (Play route F2/G1): the disk is the result.
        viewModelScope.launch {
            learningFiles.value = true to null
            val gone = withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(REMOVE_WAIT_MS) {
                    while (DictionaryConsent.filesRetained(appContext)) kotlinx.coroutines.delay(500)
                    true
                } == true
            }
            // Removal waits for dictation to be idle, so a slow answer is "still removing", not a failure.
            learningFiles.value = !gone to if (gone) "Learning files removed." else "Still removing the learning files; they go once dictation is idle."
        }
    }

    fun confirmLearningRoute() = DictionaryConsent.confirmRouteDownload(appContext)

    private fun refreshLearningFiles() {
        viewModelScope.launch {
            val retained = withContext(Dispatchers.IO) { DictionaryConsent.filesRetained(appContext) }
            learningFiles.value = retained to learningFiles.value.second
        }
    }

    fun removeLearned(revision: String) {
        updateCustomTerms {
            if (customTermRepository.dismissLearned(revision)) "Removed learned word" else "Already removed"
        }
    }

    fun forgetDismissed() {
        updateCustomTerms {
            customTermRepository.forgetLearnedDismissals()
            "Forgot dismissed corrections"
        }
    }

    fun updateCustomTermSearch(value: String) {
        customTermSearch.value = value
    }

    fun addCustomTerm(term: CustomTerm) {
        updateCustomTerms {
            customTermRepository.add(term)
            "Added ${term.spelling.trim()}"
        }
    }

    fun editCustomTerm(record: CustomTermRecord, term: CustomTerm) {
        updateCustomTerms {
            checkNotNull(customTermRepository.edit(record.id, term)) { "Custom term no longer exists" }
            "Updated ${term.spelling.trim()}"
        }
    }

    fun deleteCustomTerm(record: CustomTermRecord) {
        updateCustomTerms {
            check(customTermRepository.delete(record.id)) { "Custom term no longer exists" }
            "Deleted ${record.term.spelling}"
        }
    }

    fun bulkDeleteCustomTerms(ids: Set<Long>) {
        updateCustomTerms {
            val deleted = customTermRepository.bulkDelete(ids)
            "Deleted $deleted custom ${if (deleted == 1) "term" else "terms"}"
        }
    }

    fun importCustomTerms(input: String) {
        updateCustomTerms {
            val existing = customTermRepository.list().map(CustomTermRecord::term)
            val preview = VocabularyTransfer.preview(input, existing)
            val result = customTermRepository.applyImport(preview)
            buildString {
                append("Imported ${result.added}")
                if (result.updated > 0) append("; updated ${result.updated}")
                if (result.skipped > 0) append("; ${result.skipped} duplicates skipped")
                if (result.rejected > 0) append("; ${result.rejected} invalid skipped")
            }
        }
    }

    suspend fun previewContactsImport(): ContactsImportPlan = withContext(Dispatchers.IO) {
        when (val read = ContactsReader.readCandidates(appContext)) {
            ContactsReadResult.PermissionDenied ->
                throw SecurityException("Contacts permission is required to read names.")
            is ContactsReadResult.Candidates -> {
                val existing = customTermRepository.list().map(CustomTermRecord::term)
                ContactNameShaper.planImport(read.names, existing)
            }
        }
    }

    fun applyContactsImport(plan: ContactsImportPlan) {
        updateCustomTerms {
            val result = withContext(Dispatchers.IO) {
                customTermRepository.applyImport(plan.preview)
            }
            if (result.added == 0) {
                "No new words were added from Contacts"
            } else {
                val noun = if (result.added == 1) "word" else "words"
                buildString {
                    append("Added ${result.added} $noun from Contacts")
                    if (result.skipped > 0) append("; ${result.skipped} already in list")
                }
            }
        }
    }

    private fun updateCustomTerms(operation: suspend () -> String) {
        customTermMessage.value = ""
        customTermError.value = null
        viewModelScope.launch {
            runCatching { operation() }.fold(
                onSuccess = { customTermMessage.value = it },
                onFailure = { failure ->
                    if (failure is CancellationException) throw failure
                    customTermError.value = failure.message ?: "Could not update custom terms"
                },
            )
        }
    }

    class Factory(
        private val customTermRepository: CustomTermRepository,
        private val appContext: Context,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DictionaryViewModel::class.java))
            return DictionaryViewModel(customTermRepository, appContext) as T
        }
    }
}
