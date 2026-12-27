package com.envi.wispr.ui

import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.envi.wispr.snippets.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/**
 * Retains transient snippet import, review, selection, pending export snapshot, and in-flight
 * transfer work across configuration changes so rotation never drops an in-progress cloud file
 * load, pasted text, review choices, or the validated export snapshot.
 */
internal class SnippetTransferViewModel internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val defaultDispatcher: CoroutineDispatcher,
) : ViewModel() {
    constructor() : this(Dispatchers.IO, Dispatchers.Default)

    var importing by mutableStateOf(false)
        private set
    var pasted by mutableStateOf("")
        private set
    var format by mutableStateOf(SnippetFormat.AUTO)
        private set
    var review by mutableStateOf<SnippetImport?>(null)
        private set
    var selected by mutableStateOf<Set<String>>(emptySet())
        private set
    var exportSnapshot by mutableStateOf<SnippetLibrary?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    var pendingError by mutableStateOf<String?>(null)
        private set
    var pendingExportLaunch by mutableStateOf(false)
        private set

    fun startImport() {
        pasted = ""
        format = SnippetFormat.AUTO
        review = null
        selected = emptySet()
        importing = true
    }

    fun updatePasted(text: String) {
        pasted = text
    }

    fun selectFormat(kind: SnippetFormat) {
        format = kind
    }

    fun dismissImport() {
        importing = false
        pasted = ""
        format = SnippetFormat.AUTO
    }

    fun openReview(batch: SnippetImport) {
        importing = false
        pasted = ""
        format = SnippetFormat.AUTO
        review = batch
        selected = batch.candidates.mapTo(mutableSetOf()) { it.id }
    }

    fun toggleSelection(id: String, checked: Boolean) {
        selected = if (checked) selected + id else selected - id
    }

    fun dismissReview() {
        review = null
        selected = emptySet()
    }

    fun stageExport(snapshot: SnippetLibrary) {
        exportSnapshot = snapshot
    }

    fun takeExportSnapshot(): SnippetLibrary? {
        val staged = exportSnapshot
        exportSnapshot = null
        return staged
    }

    fun consumeError(): String? {
        val message = pendingError
        pendingError = null
        return message
    }

    fun consumeExportLaunch(): Boolean {
        if (!pendingExportLaunch) return false
        pendingExportLaunch = false
        return true
    }

    fun failExportLaunch() {
        takeExportSnapshot()
        pendingError = "Couldn't read or write the snippet file. Check the file and try again."
    }

    private fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IllegalArgumentException) {
                pendingError = error.message ?: "Couldn't read these snippets."
            } catch (_: Exception) {
                pendingError = "Couldn't read or write the snippet file. Check the file and try again."
            } finally {
                busy = false
            }
        }
    }

    fun importFile(
        current: SnippetLibrary,
        readDocument: () -> Pair<SnippetFormat, String>,
    ) {
        perform {
            val batch = withContext(ioDispatcher) {
                val (kind, content) = readDocument()
                SnippetTransfer.preview(content, kind, current)
            }
            openReview(batch)
        }
    }

    fun previewPasted(current: SnippetLibrary) {
        val input = pasted
        val kind = format
        perform {
            val batch = withContext(defaultDispatcher) { SnippetTransfer.preview(input, kind, current) }
            openReview(batch)
        }
    }

    fun switchAmbiguousFormat(input: String, next: SnippetFormat, current: SnippetLibrary) {
        perform {
            val nextBatch = withContext(defaultDispatcher) {
                SnippetTransfer.preview(input, next, current).copy(ambiguousInput = input)
            }
            openReview(nextBatch)
        }
    }

    fun commitSelected(commit: suspend (SnippetImport, Set<String>) -> Unit) {
        val batch = review ?: return
        val chosen = selected
        if (chosen.isEmpty()) return
        perform {
            commit(batch, chosen)
            notice = "Imported " + chosen.size + " snippets."
            dismissReview()
        }
    }

    fun prepareExport(current: SnippetLibrary) {
        perform {
            withContext(defaultDispatcher) { SnippetTransfer.validateLibrary(current) }
            stageExport(current)
            pendingExportLaunch = true
        }
    }

    fun cancelExport() {
        takeExportSnapshot()
    }

    fun finishExport(
        openOutput: () -> OutputStream?,
        deleteIncomplete: () -> Boolean,
    ) {
        val snapshot = takeExportSnapshot()
        // UNDISPATCHED matches DictionaryScreen: enter try/finally synchronously so ViewModel clearance
        // cannot abandon the empty SAF document the system picker just created.
        if (busy) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val outcome = writeSnippetExport(
                    snapshot = null,
                    openOutput = openOutput,
                    deleteIncomplete = deleteIncomplete,
                    ioDispatcher = ioDispatcher,
                    missingSnapshotMessage = "Another snippet transfer is still running. Tap Export again.",
                )
                if (outcome is SnippetExportOutcome.Failed) pendingError = outcome.message
            }
            return
        }
        busy = true
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (
                    val outcome = writeSnippetExport(
                        snapshot = snapshot,
                        openOutput = openOutput,
                        deleteIncomplete = deleteIncomplete,
                        ioDispatcher = ioDispatcher,
                    )
                ) {
                    SnippetExportOutcome.Saved -> notice = "Snippets exported."
                    is SnippetExportOutcome.Failed -> pendingError = outcome.message
                }
            } finally {
                busy = false
            }
        }
    }
}

internal sealed interface SnippetExportOutcome {
    data object Saved : SnippetExportOutcome
    data class Failed(val message: String) : SnippetExportOutcome
}

/**
 * Writes a validated snippet export to an already-created SAF document and removes that document on
 * any incomplete exit (missing launch snapshot, validation error, stream open/write/close error, or
 * coroutine cancellation), matching `DictionaryScreen`'s export cleanup contract.
 */
internal suspend fun writeSnippetExport(
    snapshot: SnippetLibrary?,
    openOutput: () -> OutputStream?,
    deleteIncomplete: () -> Boolean,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    missingSnapshotMessage: String = "Couldn't finish exporting snippets after restart. Tap Export again.",
): SnippetExportOutcome {
    var completed = false
    var failureMessage: String? = null
    try {
        if (snapshot == null) {
            failureMessage = missingSnapshotMessage
        } else {
            withContext(ioDispatcher) {
                SnippetTransfer.validateLibrary(snapshot)
                val stream = openOutput() ?: throw IOException("Couldn't open the snippet file for writing.")
                stream.use { SnippetSerializer.writeTo(snapshot, it) }
                completed = true
            }
            return SnippetExportOutcome.Saved
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: IllegalArgumentException) {
        failureMessage = error.message ?: "Couldn't read these snippets."
    } catch (_: Exception) {
        coroutineContext.ensureActive()
        failureMessage = "Couldn't write the snippet file. Check the file and try again."
    } finally {
        if (!completed) {
            val removed = withContext(NonCancellable + ioDispatcher) {
                runCatching { deleteIncomplete() }.getOrDefault(false)
            }
            failureMessage = failureMessage?.let { reason ->
                if (removed) {
                    "$reason The incomplete file was removed."
                } else {
                    "$reason An incomplete file may remain, so delete it before trusting it."
                }
            }
        }
    }
    return SnippetExportOutcome.Failed(requireNotNull(failureMessage))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SnippetTransferActions(
    current: SnippetLibrary,
    showError: (String) -> Unit,
    transferViewModel: SnippetTransferViewModel = viewModel(),
) {
    val context = LocalContext.current.applicationContext
    val busy = transferViewModel.busy

    LaunchedEffect(transferViewModel.pendingError) {
        transferViewModel.consumeError()?.let(showError)
    }

    val readFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            transferViewModel.importFile(current) {
                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }.orEmpty()
                val kind = when (name.substringAfterLast('.').lowercase()) {
                    "csv" -> SnippetFormat.CSV
                    "json" -> SnippetFormat.JSON
                    "txt" -> SnippetFormat.LIST
                    else -> SnippetFormat.AUTO
                }
                val content = requireNotNull(context.contentResolver.openInputStream(uri)).use { SnippetTransfer.read(it, kind) }
                kind to content
            }
        }
    }
    val writeFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) {
            transferViewModel.cancelExport()
        } else {
            transferViewModel.finishExport(
                openOutput = { context.contentResolver.openOutputStream(uri, "wt") },
                deleteIncomplete = { DocumentsContract.deleteDocument(context.contentResolver, uri) },
            )
        }
    }

    LaunchedEffect(transferViewModel.pendingExportLaunch) {
        if (transferViewModel.consumeExportLaunch()) {
            try {
                writeFile.launch("EnviousWispr Snippets.json")
            } catch (_: Exception) {
                transferViewModel.failExportLaunch()
            }
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(
            enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp),
            onClick = { transferViewModel.startImport() },
        ) { Text("Import") }
        OutlinedButton(
            enabled = !busy && current.snippets.isNotEmpty(),
            modifier = Modifier.heightIn(min = 48.dp),
            onClick = { transferViewModel.prepareExport(current) },
        ) { Text("Export") }
    }
    if (transferViewModel.notice.isNotEmpty()) {
        Text(
            transferViewModel.notice,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (transferViewModel.importing) AlertDialog(
        onDismissRequest = { if (!busy) transferViewModel.dismissImport() },
        title = { Text("Import snippets") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { readFile.launch(arrayOf("*/*")) },
                ) { Text("Open a file") }
                OutlinedTextField(
                    transferViewModel.pasted,
                    { transferViewModel.updatePasted(it) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Paste a list, CSV or exported JSON") },
                    minLines = 2,
                    maxLines = 5,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SnippetFormat.entries.filter { it != SnippetFormat.JSON }.forEach { kind ->
                        val label = when (kind) {
                            SnippetFormat.AUTO -> "Auto"
                            SnippetFormat.LIST -> "List"
                            SnippetFormat.CSV -> "CSV"
                            SnippetFormat.JSON -> "JSON"
                        }
                        FilterChip(
                            selected = transferViewModel.format == kind,
                            enabled = !busy,
                            onClick = { transferViewModel.selectFormat(kind) },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && transferViewModel.pasted.isNotBlank(),
                onClick = { transferViewModel.previewPasted(current) },
            ) { Text("Review") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { transferViewModel.dismissImport() }) { Text("Cancel") } },
    )
    transferViewModel.review?.let { batch ->
        val selected = transferViewModel.selected
        AlertDialog(
            onDismissRequest = { if (!busy) transferViewModel.dismissReview() },
            title = { Text("Review snippets") },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    batch.ambiguousInput?.let { input ->
                        item {
                            val next = if (batch.readAs == SnippetFormat.LIST) SnippetFormat.CSV else SnippetFormat.LIST
                            Text(if (batch.readAs == SnippetFormat.LIST) "Reading as a list." else "Reading as CSV.")
                            TextButton(
                                enabled = !busy,
                                onClick = { transferViewModel.switchAmbiguousFormat(input, next, current) },
                            ) { Text(if (next == SnippetFormat.CSV) "Read as CSV" else "Read as a list") }
                        }
                    }
                    if (batch.skippedLines > 0) item { Text("Skipped rows: " + batch.skippedLines) }
                    items(batch.candidates, key = { it.id }) { row ->
                        val isChecked = row.id in selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = isChecked,
                                    enabled = !busy,
                                    role = Role.Checkbox,
                                    onValueChange = { checked -> transferViewModel.toggleSelection(row.id, checked) },
                                )
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Checkbox(
                                checked = isChecked,
                                onCheckedChange = null,
                                enabled = !busy,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(row.trigger, style = MaterialTheme.typography.titleSmall)
                                Text(row.expansion, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (SnippetFillIns.needsClipboard(row.expansion)) Text("Clipboard fill-in unavailable on Android.")
                                if (row.id in batch.replacesExample) Text("Replaces the example with this trigger.")
                            }
                        }
                    }
                    items(batch.alreadySaved, key = { it.id }) { Text(it.trigger + " · Already included") }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && selected.isNotEmpty(),
                    onClick = {
                        transferViewModel.commitSelected { toCommit, chosen ->
                            context.snippetStore.updateData { toCommit.commit(it, chosen) }
                        }
                    },
                ) { Text("Import " + selected.size) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { transferViewModel.dismissReview() }) { Text("Close") } },
        )
    }
}
