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
import com.envi.wispr.vocabulary.DictionaryListEntry
import com.envi.wispr.vocabulary.dictionaryListEntries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import com.envi.wispr.BuildConfig
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.vocabulary.BlockedLearnedFix
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Dictionary tab's state (#218). */
internal data class DictionaryUiState(
    /** False only in the initial value; every value built from a real emission sets it, an empty list included. */
    val loaded: Boolean = false,
    val allTerms: List<CustomTermRecord> = emptyList(),
    /** The one word list, learned words folded in (dictionaryListEntries), filtered by [search]. */
    val entries: List<DictionaryListEntry> = emptyList(),
    /** Learned fixes the user removed, which will not be learned again until forgotten; shown on Dictionary settings. */
    val blocked: List<BlockedLearnedFix> = emptyList(),
    /** Counts finished word-list actions, so a page can show only results that arrived while it was open, even a repeated text. */
    val resultId: Long = 0L,
    val learningState: DictionaryConsent.State = DictionaryConsent.State.OFF,
    /** Learned words can be applied to new dictation (the take route's checker verified). */
    val learningUseReady: Boolean = false,
    /** The polish model later use needs and the phone lacks (its display name and size), or null. */
    val learningMissingBase: String? = null,
    /** Self-learning files still on this phone (Off keeps them); drives the Remove button. */
    val learningFilesRetained: Boolean = false,
    /** A newly needed checker download waiting for the user's confirmation (name and size), or null. */
    val learningRouteToConfirm: String? = null,
    val totalCount: Int = 0,
    val search: String = "",
    val message: String = "",
    val error: String? = null,
)

/** Owns the Dictionary tab (#218): the terms, the search, the six term actions, and the legacy migration. */
internal class DictionaryViewModel(
    private val customTermRepository: CustomTermRepository,
    private val appContext: Context,
) : ViewModel() {
    private val customTermSearch = MutableStateFlow("")
    private val customTermMessage = MutableStateFlow("")
    private val customTermError = MutableStateFlow<String?>(null)
    private val customTermResultId = MutableStateFlow(0L)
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
            entries = dictionaryListEntries(terms, learned, termSearch),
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
        common.copy(learningFilesRetained = files.first)
    }.combine(DictionaryConsent.routeToConfirm) { common, model ->
        common.copy(learningRouteToConfirm = model?.let { "${it.displayName} (${com.envi.wispr.ui.formatModelBytes(it.files.sumOf { f -> f.expectedBytes })})" })
    }.combine(DictionaryConsent.missingBase) { common, base ->
        common.copy(learningMissingBase = base?.let { "${it.displayName} (${com.envi.wispr.ui.formatModelBytes(it.files.sumOf { f -> f.expectedBytes })})" })
    }.combine(
        if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) customTermRepository.observeBlockedLearned() else flowOf(emptyList()),
    ) { common, blocked ->
        common.copy(blocked = blocked)
    }.combine(customTermResultId) { common, id ->
        common.copy(resultId = id)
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
        // The outcome is the Remove work's own terminal state (ModelWorkViewModel.dictionaryRemoval); retained files are
        // re-read from disk when the screen next refreshes.
    }

    fun retryLearning() = DictionaryConsent.retry(appContext)

    /** Re-reads which learning files are still on the phone (after a removal finishes). */
    fun refreshRetainedFiles() = refreshLearningFiles()

    fun confirmLearningRoute() = DictionaryConsent.confirmRouteDownload(appContext)

    private fun refreshLearningFiles() {
        viewModelScope.launch {
            val retained = withContext(Dispatchers.IO) { DictionaryConsent.filesRetained(appContext) }
            learningFiles.value = retained to learningFiles.value.second
        }
    }

    /**
     * Edit on a learned word saves it as the user's own word (CustomTermRepository.promoteLearned). [key] is the row's
     * key and [shownHeard] the learned forms the editor showed, so a form learned while it was open is kept.
     */
    fun editLearned(key: String, shownHeard: List<String>, term: CustomTerm) {
        updateCustomTerms {
            customTermRepository.promoteLearned(key, term, shownHeard)
            "Updated ${term.spelling.trim()}"
        }
    }

    fun forgetDismissed() {
        updateCustomTerms {
            customTermRepository.forgetLearnedDismissals()
            "Blocked words can be learned again"
        }
    }

    /** Unblocks one fix from Dictionary settings, so it may be learned again. */
    fun allowLearnedAgain(fix: BlockedLearnedFix) {
        updateCustomTerms {
            if (customTermRepository.forgetLearnedDismissal(fix.revision)) {
                fix.replacement?.let { "$it can be learned again" } ?: "That fix can be learned again"
            } else {
                "That fix was already allowed"
            }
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

    /** Deletes one row or a selection from the one list by row key (CustomTermRepository.deleteRows). */
    fun deleteEntries(keys: Set<String>) {
        updateCustomTerms {
            val deleted = customTermRepository.deleteRows(keys)
            check(deleted > 0) { if (keys.size == 1) "That word was already removed" else "Those words were already removed" }
            if (deleted == 1) "Deleted 1 word" else "Deleted $deleted words"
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
            customTermResultId.value += 1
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
