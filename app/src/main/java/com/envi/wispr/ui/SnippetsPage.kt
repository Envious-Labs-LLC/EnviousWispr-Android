package com.envi.wispr.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.envi.wispr.snippets.*
import com.envi.wispr.ui.theme.brandButtonColors
import com.envi.wispr.ui.theme.brandCardBorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SnippetsPage(onOpenWords: (() -> Unit)? = null) {
    val store = LocalContext.current.applicationContext.snippetStore
    val scope = rememberCoroutineScope()
    var library by remember { mutableStateOf<SnippetLibrary?>(null) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(store, refresh) {
        try {
            store.data.collect { library = it }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Your snippets couldn't be opened."
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
    var keywordOpen by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmBulkDelete by rememberSaveable { mutableStateOf(false) }
    val current = library
    val selecting = selectedIds.isNotEmpty()
    val listState = rememberLazyListState()
    BackHandler(enabled = selecting) { selectedIds = emptySet() }
    fun write(action: (SnippetLibrary) -> SnippetLibrary, complete: () -> Unit) {
        scope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.updateData(action) }
                complete()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error = e.message
            } catch (_: Exception) {
                error = "Couldn't save your changes. Try again."
            }
        }
    }

    val cardShape = MaterialTheme.shapes.medium
    val cardColor = MaterialTheme.colorScheme.surfaceContainerLow
    val border = brandCardBorder()
    val selected = editId
    // Do not turn a removed entry into an "Add" when the library reloads after rotation.
    val missing = selected != null && selected.isNotEmpty() && current != null &&
        current.snippets.none { it.id == selected }
    LaunchedEffect(missing) {
        if (missing) {
            editId = null
            error = "This snippet is no longer available."
        }
    }
    LibraryPanes(
        edit = selected != null && current != null && !missing,
        title = "Choose a snippet",
        hint = "Select a shortcut to change the text it inserts.",
        list = { _ ->
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (selecting) {
                    SnippetSelectionBar(
                        count = selectedIds.size,
                        onCancel = { selectedIds = emptySet() },
                        onDelete = { confirmBulkDelete = true },
                    )
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (!selecting && onOpenWords != null) {
                        item {
                            Box(Modifier.widthIn(max = 900.dp).padding(bottom = 12.dp)) {
                                DictionarySections(snippets = true, onSwitch = onOpenWords)
                            }
                        }
                    }
                    if (current != null) {
                        if (!selecting) item {
                            Column(Modifier.widthIn(max = 900.dp).fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                CommandWordRow(current) { keywordOpen = true }
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val stack = LocalDensity.current.fontScale >= 1.35f || maxWidth < 280.dp
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (stack) DictionarySearch(query, { query = it }, "Search snippets", Modifier.fillMaxWidth())
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                onClick = { editId = "" }, colors = brandButtonColors(),
                                                contentPadding = PaddingValues(horizontal = 12.dp),
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) {
                                                PlusGlyph(LocalContentColor.current)
                                                Spacer(Modifier.width(4.dp))
                                                Text("Add")
                                            }
                                            SnippetTransferActions(current, showError = { error = it })
                                        }
                                        if (!stack) DictionarySearch(query, { query = it }, "Search snippets", Modifier.fillMaxWidth())
                                    }
                                }
                            }
                        }
                        val search = query.trim()
                        val visible = current.snippets.filter {
                            it.trigger.contains(search, ignoreCase = true) || it.expansion.contains(search, ignoreCase = true)
                        }
                        if (visible.isEmpty()) item { Text(if (search.isEmpty()) "No snippets yet." else "No matching snippets.") }
                        itemsIndexed(visible, key = { _, row -> row.id }) { index, row ->
                            Column(
                                Modifier.widthIn(max = 900.dp).fillMaxWidth()
                                    .libraryCardSlice(index == 0, index == visible.lastIndex, cardShape, cardColor, border)
                            ) {
                                SnippetRow(
                                    row = row,
                                    selecting = selecting,
                                    checked = row.id in selectedIds,
                                    onEdit = { editId = row.id },
                                    onSelect = {
                                        // Selection removes the headers. Anchor the tapped snippet in the new list.
                                        if (!selecting) listState.requestScrollToItem(index)
                                        selectedIds = if (row.id in selectedIds) selectedIds - row.id else selectedIds + row.id
                                    },
                                    onDelete = { deleteId = row.id },
                                )
                                if (index < visible.lastIndex) HorizontalDivider()
                            }
                        }
                    }
                }
            }
        },
    ) { paired ->
        if (selected != null && current != null) key(selected) {
            val initial = remember { current.snippets.find { it.id == selected } }
            var trigger by rememberSaveable { mutableStateOf(initial?.trigger.orEmpty()) }
            var expansion by rememberSaveable { mutableStateOf(initial?.expansion.orEmpty()) }
            if (deleteId == null) {
                LibraryEditor(paired = paired, onDismissRequest = { editId = null }, title = { Text(if (initial == null) "Add snippet" else "Edit snippet") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                trigger,
                                { trigger = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Spoken trigger") },
                            )
                            OutlinedTextField(
                                expansion,
                                { expansion = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Text to insert") },
                                minLines = 3,
                                maxLines = 7,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                TextButton(
                                    onClick = { expansion += "{{date}}" },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Today's date") }
                                TextButton(
                                    onClick = { expansion += "{{time}}" },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Time now") }
                            }
                            if (SnippetFillIns.needsClipboard(expansion)) {
                                Text("This snippet needs the previous clipboard. Android can't read it while you're dictating in another app.")
                            }
                            if (initial != null) TextButton(onClick = { deleteId = initial.id }) { Text("Delete snippet") }
                        }
                    },
                    dismissButton = { TextButton(onClick = { editId = null }) { Text("Cancel") } },
                    confirmButton = { TextButton(enabled = trigger.isNotBlank() && expansion.isNotBlank(), onClick = {
                        val next = initial?.copy(trigger = trigger.trim(), expansion = expansion) ?: newSnippet(trigger, expansion)
                        write({ it.save(initial, next) }) { editId = null }
                    }) { Text("Save") } })
            }
        }
    }
    if (keywordOpen && current != null) {
        CommandWordEditor(
            initial = current.keyword,
            onDismiss = { keywordOpen = false },
            onSave = { word -> write({ it.withKeyword(word) }) { keywordOpen = false } },
        )
    }
    if (current != null && (deleteId != null || confirmBulkDelete)) {
        val targets = current.snippets.filter { if (confirmBulkDelete) it.id in selectedIds else it.id == deleteId }
        fun dismissDelete() {
            deleteId = null
            confirmBulkDelete = false
        }
        if (targets.isEmpty()) {
            LaunchedEffect(Unit) { dismissDelete() }
        } else {
            SnippetDeleteDialog(targets, onCancel = ::dismissDelete) {
                write({ latest ->
                    val removing = targets.toSet()
                    val kept = latest.snippets.filterNot { it in removing }
                    require(kept.size + removing.size == latest.snippets.size) { "Your snippets changed. Try again." }
                    latest.copy(snippets = kept)
                }) {
                    dismissDelete()
                    selectedIds = emptySet()
                    editId = null
                }
            }
        }
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { error = null }, text = { Text(message) }, confirmButton = {
            TextButton(onClick = { error = null; refresh++ }) { Text("OK") }
        })
    }
}

@Composable
private fun SnippetRow(
    row: Snippet,
    selecting: Boolean,
    checked: Boolean,
    onEdit: () -> Unit,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    val gestures = if (selecting) {
        Modifier.toggleable(value = checked, role = Role.Checkbox, onValueChange = { onSelect() })
    } else {
        Modifier.combinedClickable(
            onClickLabel = "Edit snippet", onClick = onEdit,
            onLongClickLabel = "Select snippet", onLongClick = onSelect,
        )
    }
    Row(
        Modifier.fillMaxWidth().then(gestures).padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(row.trigger, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
            Text(row.expansion, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (selecting) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Checkbox(checked = checked, onCheckedChange = null)
            }
        } else {
            LibraryRowMenu(row.trigger, onEdit, onSelect, onDelete)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SnippetSelectionBar(count: Int, onCancel: () -> Unit, onDelete: () -> Unit) {
    FlowRow(
        modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 900.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    ) {
        Text("$count selected", style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.align(Alignment.CenterVertically))
        Spacer(Modifier.weight(1f))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            OutlinedButton(onClick = onDelete) { Text("Delete") }
        }
    }
}

@Composable
private fun SnippetDeleteDialog(targets: List<Snippet>, onCancel: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (targets.size == 1) "Delete snippet?" else "Delete ${targets.size} snippets?") },
        text = {
            LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(targets.size) { Text(targets[it].trigger) }
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        },
    )
}

/** One button in the accessibility tree. The example and the visible Edit action share a hit target. */
@Composable
private fun CommandWordRow(library: SnippetLibrary, onEdit: () -> Unit) {
    val example = library.snippets.firstOrNull { it.trigger.isNotBlank() }
    val colors = MaterialTheme.colorScheme
    val phrase = buildAnnotatedString {
        if (example != null) append("Say “")
        withStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.Bold)) {
            append(library.keyword)
        }
        if (example != null) append(" ${example.trigger}”")
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "Edit command word", onClick = onEdit)
            .padding(vertical = 6.dp),
    ) {
        val stack = maxWidth.value < 264 * LocalDensity.current.fontScale
        @Composable
        fun Label(modifier: Modifier) {
            Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Command word", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                Text(phrase, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        if (stack) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Label(Modifier.fillMaxWidth())
                EditCommandLabel()
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Label(Modifier.weight(1f))
                EditCommandLabel()
            }
        }
    }
}

@Composable
private fun EditCommandLabel() {
    val color = MaterialTheme.colorScheme.primary
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = color,
        shape = MaterialTheme.shapes.small,
        border = brandCardBorder(),
    ) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Canvas(Modifier.size(18.dp)) {
                scale(size.width / 24f, pivot = Offset.Zero) {
                    val pencil = Path().apply {
                        moveTo(3f, 21f)
                        lineTo(4f, 16f)
                        lineTo(17f, 3f)
                        lineTo(21f, 7f)
                        lineTo(8f, 20f)
                        close()
                        moveTo(14f, 6f)
                        lineTo(18f, 10f)
                    }
                    drawPath(pencil, color, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
            Text("Edit", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun CommandWordEditor(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var word by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, selection = TextRange(0, initial.length)))
    }
    val normalized = normalize(word.text)
    val invalid = normalized.any { it.isWhitespace() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit command word") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = word,
                    onValueChange = { word = it },
                    label = { Text("One spoken word") },
                    isError = invalid,
                    supportingText = {
                        Text(when {
                            invalid -> "Use one word without spaces."
                            normalized.isEmpty() -> "Save to reset to “backslash”."
                            else -> "Use this word before any snippet name."
                        })
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(enabled = !invalid, onClick = { onSave(word.text) }, colors = brandButtonColors()) {
                Text("Save")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
