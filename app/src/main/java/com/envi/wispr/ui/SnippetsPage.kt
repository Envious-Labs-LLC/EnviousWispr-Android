package com.envi.wispr.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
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
    val current = library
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
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (onOpenWords != null) {
            item {
                Box(Modifier.widthIn(max = 900.dp).padding(bottom = 12.dp)) {
                    DictionarySections(snippets = true, onSwitch = onOpenWords)
                }
            }
        }
        if (current != null) {
            item {
                Column(Modifier.widthIn(max = 900.dp).fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Card(colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                            current.snippets.firstOrNull { it.trigger.isNotBlank() }?.let { example ->
                                Text(
                                    "Say “${current.keyword} ${example.trigger}”",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                "Say your command word, then a trigger to insert the saved text.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(
                                onClick = { keywordOpen = true },
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
                                // A pill clips the start of each line when large text wraps the command.
                                shape = MaterialTheme.shapes.extraSmall,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Command word: " + current.keyword) }
                        }
                    }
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
                        .clickable(onClickLabel = "Edit snippet") { editId = row.id },
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                row.trigger, color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            if (row.isUneditedExample()) Text("Example", style = MaterialTheme.typography.labelSmall)
                        }
                        Text(row.expansion, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    if (index < visible.lastIndex) HorizontalDivider()
                }
            }
        }
    }
    if (keywordOpen && current != null) {
        var word by rememberSaveable { mutableStateOf(current.keyword) }
        AlertDialog(onDismissRequest = { keywordOpen = false }, title = { Text("Command word") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        word,
                        { word = it },
                        label = { Text("One spoken word") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = { TextButton(onClick = { write({ it.withKeyword(word) }) { keywordOpen = false } }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { keywordOpen = false }) { Text("Cancel") } })
    }
    val selected = editId
    if (selected != null && current != null) key(selected) {
        val initial = remember { current.snippets.find { it.id == selected } }
        var trigger by rememberSaveable { mutableStateOf(initial?.trigger.orEmpty()) }
        var expansion by rememberSaveable { mutableStateOf(initial?.expansion.orEmpty()) }
        var deleting by rememberSaveable { mutableStateOf(false) }
        if (deleting && initial != null) {
            AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Delete snippet?") },
                text = { Text(initial.trigger) },
                dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
                confirmButton = { TextButton(onClick = {
                    write({ latest -> latest.copy(snippets = latest.snippets.filterNot { it == initial }) }) { editId = null }
                }) { Text("Delete") } })
        } else {
            AlertDialog(onDismissRequest = { editId = null }, title = { Text(if (initial == null) "Add snippet" else "Edit snippet") },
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
                        if (initial != null) TextButton(onClick = { deleting = true }) { Text("Delete snippet") }
                    }
                },
                dismissButton = { TextButton(onClick = { editId = null }) { Text("Cancel") } },
                confirmButton = { TextButton(enabled = trigger.isNotBlank() && expansion.isNotBlank(), onClick = {
                    val next = initial?.copy(trigger = trigger.trim(), expansion = expansion) ?: newSnippet(trigger, expansion)
                    write({ it.save(initial, next) }) { editId = null }
                }) { Text("Save") } })
        }
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { error = null }, text = { Text(message) }, confirmButton = {
            TextButton(onClick = { error = null; refresh++ }) { Text("OK") }
        })
    }
}
