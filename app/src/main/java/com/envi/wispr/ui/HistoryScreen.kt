package com.envi.wispr.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.Button
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionOutcomeMessages
import com.envi.wispr.paste.InsertionHandoff
import com.envi.wispr.ui.theme.brandCardBorder
import com.envi.wispr.polish.PolishEngineLabels
import java.text.DateFormat
import java.util.Date

/**
 * Past dictations, newest first.
 *
 * A card is a preview until it is asked for. Collapsed it carries two lines of the finished text and
 * one quiet line of when and which speech engine, which is what a list being SCANNED needs. The tap
 * adds the full finished text, the words as spoken, the details, and the actions. Founder direction
 * against `docs/mockups/android-v2/01-history-collapsed.png` and `-expanded.png`.
 *
 * Two things this screen deliberately does NOT do, so a reader does not go looking: it does not
 * translate a failed dictation into plainer language (#18), and it does not hide the blank card a
 * cancelled dictation leaves behind (#19). Both are about what is STORED, not about how a stored row
 * is laid out.
 */
@Composable
internal fun HistoryScreen(
    transcripts: List<TranscriptEntity>,
    totalCount: Int,
    search: String,
    error: String?,
    expandedId: Long?,
    onExpandedChange: (Long?) -> Unit,
    onSearchChange: (String) -> Unit,
    onKeep: (TranscriptEntity) -> Unit,
    onDelete: (TranscriptEntity) -> Unit,
    onDeleteAll: () -> Unit,
    /** Re-attempts insertion into the focused or last remembered editor (#17). `manualSwitch` uses a longer bounded timeout when History stays visible. */
    onRetryInsert: (TranscriptEntity, Boolean, (InsertionHandoff) -> Unit) -> Unit = { _, _, onResult ->
        onResult(InsertionHandoff.SERVICE_NOT_RUNNING)
    },
    /** Extends the recovery deadline to the manual-switch window if `moveTaskToBack` was declined (#17). */
    onFallbackToManualSwitch: (Long) -> Unit = {},
    /** The Developer page is unlocked (#378 D8): the open card also shows the take's timings. */
    showTimings: Boolean = false,
) {
    var confirmDeleteAll by rememberSaveable { mutableStateOf(false) }
    var confirmDeleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    val confirmDelete = confirmDeleteId?.let { id -> transcripts.firstOrNull { it.id == id } }
    LaunchedEffect(confirmDeleteId, confirmDelete, transcripts) {
        if (confirmDeleteId != null && transcripts.isNotEmpty() && confirmDelete == null) {
            confirmDeleteId = null
        }
    }
    val selectedRow = expandedId?.let { id -> transcripts.firstOrNull { it.id == id } }
    val context = LocalContext.current
    var confirmDuplicateInsert by rememberSaveable { mutableStateOf<Long?>(null) }
    fun executeRetryInsert(transcript: TranscriptEntity) {
        if (!HistoryInsertionRecovery.canRetry(transcript)) {
            Toast.makeText(context, "Already inserted", Toast.LENGTH_SHORT).show()
            return
        }
        val activity = context.findActivity()
        val requiresManualSwitch = activity == null || activity.isInMultiWindowMode
        val appContext = context.applicationContext
        onRetryInsert(transcript, requiresManualSwitch) { handoff ->
            val feedback = HistoryInsertionRecovery.feedbackMessage(handoff)
            if (feedback != null) {
                Toast.makeText(appContext, feedback, Toast.LENGTH_LONG).show()
            } else {
                val currentActivity = context.findActivity()
                val moved = currentActivity != null &&
                    !currentActivity.isFinishing &&
                    !currentActivity.isDestroyed &&
                    !currentActivity.isInMultiWindowMode &&
                    currentActivity.moveTaskToBack(true)
                if (!requiresManualSwitch && !moved) {
                    onFallbackToManualSwitch(transcript.id)
                }
                Toast.makeText(
                    appContext,
                    if (moved) {
                        "Returning to your editor to insert"
                    } else {
                        "Switch to your editor to finish inserting"
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    if (selectedRow != null && confirmDuplicateInsert == selectedRow.id) {
        AlertDialog(
            onDismissRequest = { confirmDuplicateInsert = null },
            title = { Text("Insert again?") },
            text = {
                Text("These words may already be in the editor. Check your editor first so you don't paste them twice.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDuplicateInsert = null
                    executeRetryInsert(selectedRow)
                }) { Text("Insert anyway") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDuplicateInsert = null }) { Text("Cancel") }
            },
        )
    }

    val card: @Composable (TranscriptEntity, Boolean, Boolean) -> Unit = { transcript, expanded, paired ->
        HistoryCard(
            transcript = transcript,
            expanded = expanded,
            paired = paired,
            active = transcript.id == expandedId,
            onToggle = {
                onExpandedChange(if (transcript.id == expandedId) null else transcript.id)
            },
            onKeep = { onKeep(transcript) },
            onDelete = { confirmDeleteId = transcript.id },
            onInsert = {
                HistoryInsertionRecovery.hydratePersistedUncertain(context)
                if (HistoryInsertionRecovery.needsDuplicateCheck(transcript)) {
                    confirmDuplicateInsert = transcript.id
                } else {
                    executeRetryInsert(transcript)
                }
            },
            showTimings = showTimings,
        )
    }
    AdaptivePanes(primary = { paired ->
        BackHandler(enabled = paired && selectedRow != null) { onExpandedChange(null) }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = if (paired) 0.dp else 20.dp, end = if (paired) 0.dp else 20.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                Text(
                    "Your past dictations, searchable and ready to reuse.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.widthIn(max = 900.dp).fillMaxWidth(),
                )
            }
            item {
                OutlinedTextField(
                    value = search,
                    onValueChange = onSearchChange,
                    modifier = Modifier.widthIn(max = 900.dp).fillMaxWidth(),
                    label = { Text("Search history") },
                    singleLine = true,
                )
            }
            if (error != null) {
                item {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .widthIn(max = 900.dp)
                            .fillMaxWidth()
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            if (transcripts.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.widthIn(max = 900.dp).fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        border = brandCardBorder(),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                if (search.isBlank()) "No dictations yet" else "No matching dictations",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                "Completed dictations stay on this phone.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                item {
                    Row(
                        Modifier.widthIn(max = 900.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (paired) HistoryMenu("Delete all") { confirmDeleteAll = true }
                        else TextButton(onClick = { confirmDeleteAll = true }) { Text("Delete all") }
                    }
                }
                items(transcripts, key = { it.id }) { transcript ->
                    card(transcript, !paired && transcript.id == expandedId, paired)
                }
            }
        }
    }) {
        if (selectedRow == null) {
            PanePrompt("Select a dictation", "Choose a result to read, copy or keep it.")
        } else key(selectedRow.id) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                card(selectedRow, true, true)
            }
        }
    }
    confirmDelete?.let { transcript ->
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text("Delete this dictation?") },
            text = { Text("This removes it from local history.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteId = null
                    // The card being removed is the one that is open, so the screen must not be left
                    // holding an id nothing can match.
                    if (expandedId == transcript.id) onExpandedChange(null)
                    onDelete(transcript)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteId = null }) { Text("Cancel") } },
        )
    }
    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text("Delete all history?") },
            text = { Text("This permanently removes all $totalCount saved dictations from this phone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAll = false
                    onExpandedChange(null)
                    onDeleteAll()
                }) { Text("Delete all") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteAll = false }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryCard(
    transcript: TranscriptEntity,
    expanded: Boolean,
    paired: Boolean,
    active: Boolean,
    onToggle: () -> Unit,
    onKeep: () -> Unit,
    onDelete: () -> Unit,
    onInsert: () -> Unit,
    showTimings: Boolean,
) {
    val context = LocalContext.current
    // Empty for every delivery outcome, because where one dictation's words went is a fact about one
    // moment while this row is read for weeks. What survives is a genuine transcript failure. Owner:
    // `InsertionOutcomeMessages.historyStatusLine`. It stays on the COLLAPSED card too: a row the
    // list is being scanned for is exactly where a failure must not hide behind a tap.
    val statusLine = InsertionOutcomeMessages.historyStatusLine(transcript.status)
    val recoveryLine = if (transcript.recovered) transcript.recoveryPartial?.let {
        if (it) "Recovered part of your recording" else "Recovered recording"
    } else null
    val polishLine = PolishEngineLabels.historySummary(
        transcript.polishEngine,
        transcript.polishLatencyMs,
        transcript.polishReason,
        transcript.polishStatus,
        transcript.polishContext,
    )
    // The founder's spec asks the open card for full Final AND full Original, so the pair is always
    // present when there is an original to show. A row whose `originalText` is blank has none stored
    // at all — a draft, or a dictation that heard nothing — and a heading over an empty paragraph
    // names a contrast that is not on the card, so neither heading appears there.
    val hasOriginal = transcript.originalText.isNotBlank()
    // The one deviation, and it serves the same reading: when polish left the words alone, the
    // original is stated rather than reprinted. Repeating a long paragraph verbatim under a second
    // heading rebuilds the wall of text this card exists to avoid, and the reader's question — what
    // did polish change — is answered faster by the sentence than by comparing two identical blocks.
    val originalIsUnchanged = transcript.originalText == transcript.finalText
    // Medium date, short time: `Aug 30, 2026 10:23 PM`. The default pairing carries seconds, which
    // is noise on a row read months later. Built per card rather than shared, because `DateFormat`
    // instances are not safe to hold across callers.
    val timestamp = remember(transcript.createdAtMs) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(transcript.createdAtMs))
    }

    Card(
        modifier = Modifier.widthIn(max = 900.dp).fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (expanded) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceVariant,
        ),
        border = brandCardBorder(selected = active && (!paired || !expanded)),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (paired && !expanded) Modifier.semantics { selected = active } else Modifier)
                    .clickable(
                        onClickLabel = if (active) "Collapse this dictation" else "Show the whole dictation",
                        onClick = onToggle,
                    )
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (recoveryLine != null) {
                        Text(recoveryLine, style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (statusLine.isNotEmpty()) {
                        Text(
                            statusLine,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (expanded && hasOriginal) Eyebrow("Final")
                    Text(
                        transcript.finalText.ifBlank { "No finalized text yet" },
                        style = if (paired && expanded) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                        maxLines = if (expanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (expanded && hasOriginal) {
                        Eyebrow("Original")
                        Text(
                            if (originalIsUnchanged) "Same as the finished text." else transcript.originalText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (expanded) Eyebrow("Details")
                    Text(
                        "$timestamp · ${transcript.speechEngine}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (expanded && polishLine.isNotEmpty()) {
                        Text(
                            polishLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // Which microphone actually captured (#26). Empty means unknown, so nothing is
                    // printed: an older row must never read as "Phone".
                    if (expanded && transcript.captureDevice.isNotEmpty()) {
                        Text(
                            "Microphone: ${transcript.captureDevice}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val timings = if (expanded && showTimings) HistoryTimings.line(transcript) else ""
                    if (timings.isNotEmpty()) {
                        Text(
                            timings,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Chevron(expanded)
            }
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val recoveredIds by HistoryInsertionRecovery.sessionRecoveredIds.collectAsStateWithLifecycle()
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = if (paired) Arrangement.spacedBy(8.dp) else Arrangement.SpaceEvenly,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (HistoryInsertionRecovery.canRetry(transcript, recoveredIds)) {
                        CardAction("Insert", onInsert)
                    }
                    val copyText = {
                        val copied = runCatching {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("EnviousWispr", transcript.finalText))
                                ?: error("Clipboard unavailable")
                        }.isSuccess
                        Toast.makeText(
                            context,
                            if (copied) "Copied" else "Unable to copy",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    if (paired) Button(onClick = copyText) { Text("Copy") } else CardAction("Copy", copyText)
                    CardAction(if (transcript.kept) "Unkeep" else "Keep", onKeep)
                    if (paired) HistoryMenu("Delete", onDelete) else CardAction("Delete", onDelete)
                }
            }
        }
    }
}

/**
 * The small purple heading that separates one part of an open card from the next.
 *
 * `Details` is always the last of them on an open card. Without it the when-and-how lines sat in the
 * same quiet grey directly under the original text and read as more of that paragraph (founder,
 * looking at the built card: "the date and polished by parts kind of blend in with the original").
 */
@Composable
private fun Eyebrow(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun CardAction(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text(label) }
}

/**
 * The open-and-close arrow, drawn rather than imported, like every other glyph in this shell.
 *
 * It points down when there is more to see and up when there is not, and it turns between the two so
 * that the card's own growth is not the only thing the eye has to follow.
 */
@Composable
private fun Chevron(expanded: Boolean) {
    val reduced = onboardingReducedMotion()
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = if (reduced) snap() else spring(),
        label = "chevron",
    )
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .rotate(rotation),
    ) {
        val strokeWidth = 2.1.dp.toPx()
        drawLine(
            color,
            Offset(size.width * 0.28f, size.height * 0.40f),
            Offset(size.width * 0.50f, size.height * 0.62f),
            strokeWidth,
            StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(size.width * 0.50f, size.height * 0.62f),
            Offset(size.width * 0.72f, size.height * 0.40f),
            strokeWidth,
            StrokeCap.Round,
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}


@Composable
private fun HistoryMenu(action: String, perform: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.semantics {
            contentDescription = if (action == "Delete all") "History options" else "Dictation options"
        }) { KebabGlyph() }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(action) }, onClick = { open = false; perform() })
        }
    }
}
