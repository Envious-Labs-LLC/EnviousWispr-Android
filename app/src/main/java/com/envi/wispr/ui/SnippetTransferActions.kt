package com.envi.wispr.ui

import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.envi.wispr.snippets.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream

/**
 * Retains transient snippet import, review, selection, and pending export snapshot state across
 * configuration changes in one place so rotation never wipes pasted text, review choices, or the
 * validated export snapshot, and process death clears the entire session cleanly together.
 */
internal class SnippetTransferViewModel : ViewModel() {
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
    var notice by mutableStateOf("")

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
): SnippetExportOutcome {
    var completed = false
    var failureMessage: String? = null
    try {
        if (snapshot == null) {
            failureMessage = "Couldn't finish exporting snippets after restart. Tap Export again."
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

@Composable
internal fun SnippetTransferActions(
    current: SnippetLibrary,
    showError: (String) -> Unit,
    transferViewModel: SnippetTransferViewModel = viewModel(),
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { showError(e.message ?: "Couldn't read these snippets.") }
            catch (_: Exception) { showError("Couldn't read or write the snippet file. Check the file and try again.") }
            finally { busy = false }
        }
    }

    val readFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            val batch = withContext(Dispatchers.IO) {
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
                SnippetTransfer.preview(content, kind, current)
            }
            transferViewModel.openReview(batch)
        }
    }
    val writeFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val snapshot = transferViewModel.takeExportSnapshot()
        if (uri == null) return@rememberLauncherForActivityResult
        // UNDISPATCHED matches DictionaryScreen: enter try/finally synchronously so scope cancellation
        // cannot abandon the empty SAF document the system picker just created.
        if (busy) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
            }
            return@rememberLauncherForActivityResult
        }
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (
                    val outcome = writeSnippetExport(
                        snapshot = snapshot,
                        openOutput = { context.contentResolver.openOutputStream(uri, "wt") },
                        deleteIncomplete = { DocumentsContract.deleteDocument(context.contentResolver, uri) },
                    )
                ) {
                    SnippetExportOutcome.Saved -> transferViewModel.notice = "Snippets exported."
                    is SnippetExportOutcome.Failed -> showError(outcome.message)
                }
            } finally {
                busy = false
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !busy, onClick = { transferViewModel.startImport() }) { Text("Import") }
        OutlinedButton(enabled = !busy && current.snippets.isNotEmpty(), onClick = {
            perform {
                withContext(Dispatchers.Default) { SnippetTransfer.validateLibrary(current) }
                transferViewModel.stageExport(current)
                try {
                    writeFile.launch("EnviousWispr Snippets.json")
                } catch (error: Exception) {
                    transferViewModel.takeExportSnapshot()
                    throw error
                }
            }
        }) { Text("Export") }
    }
    if (transferViewModel.notice.isNotEmpty()) Text(transferViewModel.notice, style = MaterialTheme.typography.bodySmall)
    if (transferViewModel.importing) AlertDialog(
        onDismissRequest = { if (!busy) transferViewModel.dismissImport() },
        title = { Text("Import snippets") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = { readFile.launch(arrayOf("*/*")) }) { Text("Open a file") }
                OutlinedTextField(
                    transferViewModel.pasted,
                    { transferViewModel.updatePasted(it) },
                    label = { Text("Paste a list, CSV or exported JSON") },
                    minLines = 2,
                    maxLines = 5,
                )
                Row {
                    SnippetFormat.entries.filter { it != SnippetFormat.JSON }.forEach { kind ->
                        TextButton(onClick = { transferViewModel.selectFormat(kind) }) {
                            val label = when (kind) {
                                SnippetFormat.AUTO -> "Auto"
                                SnippetFormat.LIST -> "List"
                                SnippetFormat.CSV -> "CSV"
                                SnippetFormat.JSON -> "JSON"
                            }
                            Text(if (transferViewModel.format == kind) "✓ $label" else label)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && transferViewModel.pasted.isNotBlank(), onClick = {
                val input = transferViewModel.pasted
                val kind = transferViewModel.format
                perform {
                    val batch = withContext(Dispatchers.Default) { SnippetTransfer.preview(input, kind, current) }
                    transferViewModel.openReview(batch)
                }
            }) { Text("Review") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { transferViewModel.dismissImport() }) { Text("Cancel") } },
    )
    transferViewModel.review?.let { batch ->
        val selected = transferViewModel.selected
        AlertDialog(
            onDismissRequest = { if (!busy) transferViewModel.dismissReview() },
            title = { Text("Review snippets") },
            text = {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    batch.ambiguousInput?.let { input ->
                        item {
                            val next = if (batch.readAs == SnippetFormat.LIST) SnippetFormat.CSV else SnippetFormat.LIST
                            Text(if (batch.readAs == SnippetFormat.LIST) "Reading as a list." else "Reading as CSV.")
                            TextButton(enabled = !busy, onClick = {
                                perform {
                                    val nextBatch = withContext(Dispatchers.Default) {
                                        SnippetTransfer.preview(input, next, current).copy(ambiguousInput = input)
                                    }
                                    transferViewModel.openReview(nextBatch)
                                }
                            }) { Text(if (next == SnippetFormat.CSV) "Read as CSV" else "Read as a list") }
                        }
                    }
                    if (batch.skippedLines > 0) item { Text("Skipped rows: " + batch.skippedLines) }
                    items(batch.candidates, key = { it.id }) { row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                row.id in selected,
                                { checked -> transferViewModel.toggleSelection(row.id, checked) },
                            )
                            Column {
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
                TextButton(enabled = !busy && selected.isNotEmpty(), onClick = {
                    val chosen = selected
                    perform {
                        context.snippetStore.updateData { batch.commit(it, chosen) }
                        transferViewModel.notice = "Imported " + chosen.size + " snippets."
                        transferViewModel.dismissReview()
                    }
                }) { Text("Import " + selected.size) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { transferViewModel.dismissReview() }) { Text("Close") } },
        )
    }
}
