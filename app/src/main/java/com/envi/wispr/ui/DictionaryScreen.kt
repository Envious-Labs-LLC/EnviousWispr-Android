package com.envi.wispr.ui

import com.envi.wispr.BuildConfig
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.R
import com.envi.wispr.vocabulary.DictionaryListEntry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.Settings
import kotlin.coroutines.cancellation.CancellationException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import com.envi.wispr.vocabulary.BlockedLearnedFix
import com.envi.wispr.vocabulary.ui.LearningMemoryResult
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Surface
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.platform.LocalDensity
import com.envi.wispr.privacy.PrivacyDisclosures
import com.envi.wispr.ui.theme.brandButtonColors
import com.envi.wispr.ui.theme.brandCardBorder
import com.envi.wispr.vocabulary.ContactNameShaper
import com.envi.wispr.vocabulary.ContactsImportPlan
import com.envi.wispr.vocabulary.ContactsReader
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.CustomTermAuthoring
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.ImportPreview
import com.envi.wispr.vocabulary.VocabularyExport
import com.envi.wispr.vocabulary.MatchStrictness
import com.envi.wispr.vocabulary.VocabularyTransfer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tighter than the default button padding, so Add/Import/Export usually fit without the row's horizontal-scroll fallback. */
private val pillPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)

/** The magnifying glass on the vocabulary search field. */
@Composable
private fun SearchGlyph() {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(20.dp)) {
        val stroke = 2.dp.toPx()
        val radius = size.minDimension * 0.30f
        val center = Offset(size.width * 0.42f, size.height * 0.42f)
        drawCircle(color, radius, center, style = Stroke(width = stroke))
        drawLine(
            color,
            Offset(center.x + radius * 0.72f, center.y + radius * 0.72f),
            Offset(size.width * 0.86f, size.height * 0.86f),
            stroke,
            StrokeCap.Round,
        )
    }
}

/** The plus mark on the "Add" button. */
@Composable
private fun PlusGlyph(color: Color = MaterialTheme.colorScheme.primary) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = 2.2.dp.toPx()
        drawLine(
            color,
            Offset(size.width * 0.5f, size.height * 0.18f),
            Offset(size.width * 0.5f, size.height * 0.82f),
            stroke,
            StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(size.width * 0.18f, size.height * 0.5f),
            Offset(size.width * 0.82f, size.height * 0.5f),
            stroke,
            StrokeCap.Round,
        )
    }
}

/** The vertical three-dot "more options" mark on a term row. */
@Composable
internal fun KebabGlyph() {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(20.dp)) {
        val radius = size.minDimension * 0.07f
        listOf(0.22f, 0.5f, 0.78f).forEach { y ->
            drawCircle(color, radius, Offset(size.width * 0.5f, size.height * y))
        }
    }
}

/** An arrow rising out of a tray, for the "Import" button and the "Open a file" picker card. */
@Composable
private fun UploadGlyph() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.78f), Offset(size.width * 0.5f, size.height * 0.22f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.22f), Offset(size.width * 0.28f, size.height * 0.46f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.22f), Offset(size.width * 0.72f, size.height * 0.46f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.2f, size.height * 0.92f), Offset(size.width * 0.8f, size.height * 0.92f), stroke, StrokeCap.Round)
    }
}

/** An arrow dropping into a tray, for "Export". */
@Composable
private fun DownloadGlyph() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.18f), Offset(size.width * 0.5f, size.height * 0.72f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.72f), Offset(size.width * 0.28f, size.height * 0.48f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.72f), Offset(size.width * 0.72f, size.height * 0.48f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.2f, size.height * 0.92f), Offset(size.width * 0.8f, size.height * 0.92f), stroke, StrokeCap.Round)
    }
}

/** A clipboard outline, for the "Paste Words" picker card. */
@Composable
private fun ClipboardGlyph() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.7.dp.toPx()
        drawRoundRect(
            color,
            topLeft = Offset(size.width * 0.20f, size.height * 0.16f),
            size = Size(size.width * 0.60f, size.height * 0.76f),
            cornerRadius = CornerRadius(size.width * 0.08f),
            style = Stroke(width = stroke),
        )
        drawRoundRect(
            color,
            topLeft = Offset(size.width * 0.38f, size.height * 0.08f),
            size = Size(size.width * 0.24f, size.height * 0.16f),
            cornerRadius = CornerRadius(size.width * 0.04f),
            style = Stroke(width = stroke),
        )
    }
}

/** An address-card silhouette for importing names from Contacts (#32). */
@Composable
private fun ContactsGlyph() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.7.dp.toPx()
        drawCircle(
            color,
            radius = size.minDimension * 0.19f,
            center = Offset(size.width * 0.50f, size.height * 0.34f),
            style = Stroke(width = stroke),
        )
        val shoulders = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.18f, size.height * 0.84f)
            cubicTo(
                size.width * 0.18f,
                size.height * 0.58f,
                size.width * 0.82f,
                size.height * 0.58f,
                size.width * 0.82f,
                size.height * 0.84f,
            )
        }
        drawPath(shoulders, color, style = Stroke(width = stroke, cap = StrokeCap.Round))
    }
}

/** A right-pointing chevron, for a tappable picker card. */
@Composable
private fun ChevronGlyph() {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(16.dp)) {
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(size.width * 0.35f, size.height * 0.2f), Offset(size.width * 0.68f, size.height * 0.5f), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.68f, size.height * 0.5f), Offset(size.width * 0.35f, size.height * 0.8f), stroke, StrokeCap.Round)
    }
}

/** The macOS sparkle that marks a word or form learned from the user's edits; read aloud as [label]. */
@Composable
private fun LearnedSparkle(label: String) {
    Text(
        "✦",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.semantics { contentDescription = label },
    )
}

/**
 * One word in the flat, divided vocabulary list: spelling, alias count, and an overflow menu. A word learned from the
 * user's edits carries a small sparkle after its spelling, as on macOS; its row is otherwise the same.
 *
 * Tap toggles selection while [selectionMode] is active; a long press, or "Select" in the
 * overflow menu, starts selection from any row, matching the platform's own "select several, act
 * once" pattern rather than an always-on checkbox column the founder's mockup does not show.
 */
@Composable
private fun DictionaryTermRow(
    entry: DictionaryListEntry,
    selectionMode: Boolean,
    selected: Boolean,
    onToggleSelected: () -> Unit,
    onLongPress: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    // The gesture block outlives recompositions with the same key, so it reads the newest entry's callback.
    val latestLongPress by rememberUpdatedState(onLongPress)
    // Outside selection mode a tap does nothing, so it must not claim clickable semantics: a
    // no-op click still draws a ripple and makes TalkBack announce "double tap to activate" for
    // an activation that has no result. Long-press alone, via pointerInput, carries neither.
    //
    // In selection mode the toggle semantics live on the ROW via `toggleable`, the same pattern
    // `SettingsToggleRow` uses for its Switch: the Checkbox passes `onCheckedChange = null` so it
    // does not also register as its own focusable node, which would otherwise give TalkBack two
    // adjacent stops — the row and the checkbox — for one action.
    val rowGestures = if (selectionMode) {
        Modifier.toggleable(value = selected, role = Role.Checkbox, onValueChange = { onToggleSelected() })
    } else {
        Modifier.pointerInput(entry.key) {
            detectTapGestures(onLongPress = { latestLongPress() })
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(rowGestures)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selectionMode) {
            Checkbox(checked = selected, onCheckedChange = null)
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // fill = false keeps room for the sparkle when a long spelling or a large font fills the row.
                Text(entry.spelling, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                if (entry.isLearned) LearnedSparkle(stringResource(R.string.dictionary_learned_marker))
            }
            val aliasCount = entry.aliasCount
            if (aliasCount > 0) {
                Text(
                    if (aliasCount == 1) "1 alias" else "$aliasCount aliases",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (!selectionMode) {
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.semantics { contentDescription = "More options for ${entry.spelling}" },
                ) { KebabGlyph() }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(text = { Text("Edit") }, onClick = { menuExpanded = false; onEdit() })
                    DropdownMenuItem(text = { Text("Select") }, onClick = { menuExpanded = false; onLongPress() })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menuExpanded = false; onDelete() })
                }
            }
        }
    }
}

/**
 * One word row's slice of the word-list card (audit P1-3). A lazy list cannot nest its rows in one `Card`, so each
 * row fills its own slice and strokes the card's outline clipped to its bounds: rounded corners only on the first
 * and last rows, straight sides between, one continuous border like the `Card` it replaces.
 */
private fun Modifier.wordCardSlice(
    first: Boolean,
    last: Boolean,
    card: CornerBasedShape,
    color: Color,
    border: BorderStroke,
): Modifier {
    val square = CornerSize(0.dp)
    val slice = card.copy(
        topStart = if (first) card.topStart else square,
        topEnd = if (first) card.topEnd else square,
        bottomEnd = if (last) card.bottomEnd else square,
        bottomStart = if (last) card.bottomStart else square,
    )
    return clip(slice).background(color, slice).drawWithCache {
        val stroke = border.width.toPx()
        // The outline runs past every edge another row continues, so its corners there fall outside this slice.
        val overhang = maxOf(
            card.topStart.toPx(size, this),
            card.topEnd.toPx(size, this),
            card.bottomEnd.toPx(size, this),
            card.bottomStart.toPx(size, this),
        ) + stroke
        val top = if (first) 0f else -overhang
        val bottom = if (last) size.height else size.height + overhang
        val outlineWidth = size.width - stroke
        val outlineHeight = bottom - top - stroke
        if (outlineWidth <= 0f || outlineHeight <= 0f) {
            return@drawWithCache onDrawWithContent { drawContent() }
        }
        val outline = card.createOutline(Size(outlineWidth, outlineHeight), layoutDirection, this)
        onDrawWithContent {
            drawContent()
            translate(left = stroke / 2, top = top + stroke / 2) { drawOutline(outline, border.brush, style = Stroke(stroke)) }
        }
    }
}

@Composable
internal fun DictionaryLearningControls(
    state: DictionaryConsent.State,
    useReady: Boolean,
    autoPasteReady: Boolean,
    setEnabled: (Boolean) -> Unit,
    onRemoveFiles: (() -> Unit)? = null,
    progress: Int? = null,
    missingBase: String? = null,
    onDownloadBase: (() -> Unit)? = null,
    filesRetained: Boolean = false,
    routeToConfirm: String? = null,
    onConfirmRoute: (() -> Unit)? = null,
    removal: String? = null,
    onRetry: (() -> Unit)? = null,
    onRemovalSettled: (() -> Unit)? = null,
) {
    // A finished Remove re-reads what is left on disk, so the button and the result always agree (review r5 #6).
    androidx.compose.runtime.LaunchedEffect(removal) { if (removal == "removed" || removal == "failed") onRemovalSettled?.invoke() }
    var showConsent by rememberSaveable { mutableStateOf(false) }
    val status = when (state) {
        DictionaryConsent.State.OFF -> R.string.dictionary_learning_off
        DictionaryConsent.State.PREPARING -> R.string.dictionary_learning_preparing
        DictionaryConsent.State.READY -> when {
            !autoPasteReady -> R.string.dictionary_learning_needs_paste
            !useReady -> R.string.dictionary_learning_ready_use_pending
            else -> R.string.dictionary_learning_ready
        }
        DictionaryConsent.State.MODELS_MISSING -> R.string.dictionary_learning_missing
        DictionaryConsent.State.STOPPING -> R.string.dictionary_learning_stopping
        DictionaryConsent.State.SAVE_ON_FAILED, DictionaryConsent.State.SAVE_OFF_FAILED -> R.string.dictionary_setting_failed
    }
    AdaptiveLearningControlsLayout(
        showActions = state != DictionaryConsent.State.STOPPING,
        info = {
            Column {
                Text(stringResource(R.string.dictionary_learning_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(status), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (progress != null) {
                    Text(stringResource(R.string.dictionary_learning_progress, progress), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when (removal) {
                    "removing" -> Text(stringResource(R.string.dictionary_learning_removing), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    "removed" -> Text(stringResource(R.string.dictionary_learning_removed), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    "failed" -> Text(stringResource(R.string.dictionary_learning_remove_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (routeToConfirm != null && state == DictionaryConsent.State.READY) {
                    Text(stringResource(R.string.dictionary_learning_route_confirm, routeToConfirm), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (onConfirmRoute != null) TextButton(onClick = onConfirmRoute) { Text(stringResource(R.string.dictionary_learning_download_base)) }
                }
                if (missingBase != null && state != DictionaryConsent.State.OFF && state != DictionaryConsent.State.STOPPING) {
                    Text(stringResource(R.string.dictionary_learning_needs_base, missingBase), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (onDownloadBase != null) TextButton(onClick = onDownloadBase) { Text(stringResource(R.string.dictionary_learning_download_base)) }
                }
            }
        },
        actions = {
        when (state) {
            DictionaryConsent.State.OFF, DictionaryConsent.State.SAVE_ON_FAILED -> {
                // Available whenever files remain on disk, whatever an earlier Remove reported (review r4 #7).
                if (onRemoveFiles != null && filesRetained && removal != "removing") {
                    TextButton(onClick = onRemoveFiles) { Text(stringResource(R.string.dictionary_learning_remove_files)) }
                }
                TextButton(onClick = { showConsent = true }) { Text(stringResource(R.string.dictionary_learning_enable)) }
            }
            DictionaryConsent.State.STOPPING -> Unit
            DictionaryConsent.State.READY -> {
                if (!useReady && onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.dictionary_learning_retry)) }
                TextButton(onClick = { setEnabled(false) }) { Text(stringResource(R.string.dictionary_learning_disable)) }
            }
            DictionaryConsent.State.MODELS_MISSING -> {
                if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.dictionary_learning_retry)) }
                TextButton(onClick = { setEnabled(false) }) { Text(stringResource(R.string.dictionary_learning_disable)) }
            }
            DictionaryConsent.State.PREPARING, DictionaryConsent.State.SAVE_OFF_FAILED -> TextButton(onClick = { setEnabled(false) }) {
                Text(stringResource(R.string.dictionary_learning_disable))
            }
        }
        },
    )
    if (showConsent) {
        AlertDialog(
            onDismissRequest = { showConsent = false },
            title = { Text(stringResource(R.string.dictionary_learning_title)) },
            text = { Text(stringResource(R.string.dictionary_learning_consent)) },
            dismissButton = {
                TextButton(onClick = { showConsent = false }) { Text(stringResource(R.string.dictionary_learning_decline)) }
            },
            confirmButton = {
                Button(onClick = {
                    showConsent = false
                    setEnabled(true)
                }) {
                    Text(stringResource(R.string.dictionary_learning_enable))
                }
            },
        )
    }
}

/**
 * Dictionary settings, opened from the gear beside Add, Import and Export: the self-learning switch and its learning
 * memory, kept off the word list itself. Learning memory names every blocked fix with its own Allow, so the user can
 * see what is blocked; blocks saved before words were kept are counted, and Forget all clears everything.
 */
@Composable
private fun DictionarySettingsDialog(
    blocked: List<BlockedLearnedFix>,
    result: LearningMemoryResult?,
    onAllow: (BlockedLearnedFix) -> Unit,
    onForgetAll: () -> Unit,
    onDismiss: () -> Unit,
    learningControls: @Composable () -> Unit,
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = MaterialTheme.shapes.large,
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(0.94f).heightIn(max = 680.dp),
        ) {
            Column {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.dictionary_settings),
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.dictionary_settings_close)) }
                    }
                    learningControls()
                    HorizontalDivider()
                    Text(
                        stringResource(R.string.dictionary_learning_memory),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(stringResource(R.string.dictionary_learning_memory_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val named = blocked.filter { it.replacement != null }
                    val unnamed = blocked.size - named.size
                    if (blocked.isEmpty()) {
                        Text(stringResource(R.string.dictionary_learning_memory_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    named.forEach { fix ->
                        key(fix.revision) {
                            val word = fix.replacement.orEmpty()
                            val allow = stringResource(R.string.dictionary_learning_allow_description, fix.heard.orEmpty(), word)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(word, style = MaterialTheme.typography.bodyLarge)
                                    fix.heard?.let {
                                        Text(
                                            stringResource(R.string.dictionary_learning_blocked_heard, it),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { onAllow(fix) },
                                    modifier = Modifier.semantics { contentDescription = allow },
                                ) { Text(stringResource(R.string.dictionary_learning_allow)) }
                            }
                        }
                    }
                    if (unnamed > 0) {
                        Text(
                            pluralStringResource(R.plurals.dictionary_learning_blocked_unnamed, unnamed, unnamed),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (blocked.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                pluralStringResource(R.plurals.dictionary_learning_blocked, blocked.size, blocked.size),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.dictionary_learning_forget_all)) }
                        }
                    }
                }
                // Results of Allow and Forget all, in a footer outside the scroll so they are seen wherever the user tapped
                // (review r6 #4, r7 #2).
                if (result != null) {
                    HorizontalDivider()
                    Text(
                        result.message,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (result.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.dictionary_learning_forget_title)) },
            text = { Text(stringResource(R.string.dictionary_learning_forget_body)) },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    onForgetAll()
                }) { Text(stringResource(R.string.dictionary_learning_forget)) }
            },
        )
    }
}

/** A six-toothed gear, for the Dictionary settings button. */
@Composable
private fun GearGlyph() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.8.dp.toPx()
        val center = Offset(size.width / 2f, size.height / 2f)
        val inner = size.minDimension * 0.30f
        val outer = size.minDimension * 0.46f
        drawCircle(color, size.minDimension * 0.12f, center, style = Stroke(width = stroke))
        drawCircle(color, inner, center, style = Stroke(width = stroke))
        repeat(6) { tooth ->
            val angle = Math.toRadians(tooth * 60.0)
            val dx = kotlin.math.cos(angle).toFloat()
            val dy = kotlin.math.sin(angle).toFloat()
            drawLine(
                color,
                Offset(center.x + dx * inner, center.y + dy * inner),
                Offset(center.x + dx * outer, center.y + dy * outer),
                stroke * 1.6f,
                StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun DictionaryScreen(
    entries: List<DictionaryListEntry>,
    allTerms: List<CustomTermRecord>,
    search: String,
    message: String,
    error: String?,
    onSearchChange: (String) -> Unit,
    onAdd: (CustomTerm) -> Unit,
    onEdit: (CustomTermRecord, CustomTerm) -> Unit,
    onDelete: (Set<String>) -> Unit,
    onImport: (String) -> Unit,
    blocked: List<BlockedLearnedFix> = emptyList(),
    learningMemoryResult: LearningMemoryResult? = null,
    onClearLearningMemoryResult: () -> Unit = {},
    learningState: DictionaryConsent.State = DictionaryConsent.State.OFF,
    learningUseReady: Boolean = false,
    learningAutoPasteReady: Boolean = false,
    onRemoveLearningFiles: (() -> Unit)? = null,
    learningProgress: Int? = null,
    learningMissingBase: String? = null,
    onDownloadLearningBase: (() -> Unit)? = null,
    learningFilesRetained: Boolean = false,
    learningRouteToConfirm: String? = null,
    onConfirmLearningRoute: (() -> Unit)? = null,
    learningRemoval: String? = null,
    onRetryLearning: (() -> Unit)? = null,
    onLearningRemovalSettled: (() -> Unit)? = null,
    onSetLearningEnabled: (Boolean) -> Unit = {},
    onEditLearned: (String, List<String>, CustomTerm) -> Unit = { _, _, _ -> },
    onForgetDismissed: () -> Unit = {},
    onAllowLearnedAgain: (BlockedLearnedFix) -> Unit = {},
    onPreviewContacts: suspend () -> ContactsImportPlan = { ContactsImportPlan.EMPTY },
    onApplyContacts: (ContactsImportPlan) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val imported = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val bytes = stream.readNBytes(2_000_001)
                        require(bytes.size <= 2_000_000) { "That vocabulary file is too large." }
                        bytes.toString(Charsets.UTF_8)
                    } ?: error("That vocabulary file could not be opened.")
                }
            }
            imported.onSuccess(onImport).onFailure { failure ->
                Toast.makeText(context, failure.message ?: "Unable to read vocabulary", Toast.LENGTH_LONG).show()
            }
        }
    }
    val exportFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(VocabularyExport.MIME_TYPE),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val terms = allTerms.map(CustomTermRecord::term)
        // UNDISPATCHED so the body is entered SYNCHRONOUSLY, before anything can cancel it. With the
        // default start, a scope cancelled between the picker returning and this coroutine being
        // dispatched would never run at all, and the empty document the picker just created would
        // survive with nothing having taken responsibility for it. Nothing before the first suspension
        // does real work, so this adds nothing to the main thread.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // ONE FLAG AND A `finally`, because the question is not "which failure" but "every way this
            // can end without a complete file". Three review rounds each found a different one: a write
            // that failed part way, a cancellation during the write, and a cancellation before the write
            // even started. A `finally` covers all of them and any fourth, which patching each in turn
            // could not.
            //
            // The picker has already created the document by the time this runs, so every incomplete
            // exit leaves a file behind. A half-written one is the dangerous shape: it imports cleanly
            // as a SMALLER word list, so the user keeps a backup that quietly lost words and finds out
            // on the day they need it.
            var completed = false
            var message: String? = null
            try {
                withContext(Dispatchers.IO) {
                    // Built and CHECKED before the writer opens. A list too large fails here with
                    // nothing written, and `verifiedPayload` also refuses a list that would export but
                    // not import: the two sides of the format do not share limits, so "it saved" was
                    // not the same promise as "you can get it back".
                    val payload = VocabularyExport.verifiedPayload(terms)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                        stream.write(payload.toByteArray(Charsets.UTF_8))
                    } ?: error("That file could not be opened for writing.")
                    // Set only after the write AND the close have both returned. `use` closes here, and
                    // a close that throws is a write that did not finish.
                    completed = true
                }
                message = "Saved ${terms.count { term -> term.spelling.isNotBlank() }} words"
            } catch (failure: Throwable) {
                // A cancellation is not a save error and the user is not told about one: the screen
                // they would be told on is already gone.
                if (failure !is CancellationException) {
                    message = failure.message ?: "Your words could not be saved."
                }
            } finally {
                if (!completed) {
                    // NonCancellable, because the commonest way to arrive here is the screen leaving
                    // composition, which cancels this scope. Ordinary cleanup would be skipped and the
                    // partial file would survive with nothing said about it.
                    val removed = withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            DocumentsContract.deleteDocument(context.contentResolver, uri)
                        }.getOrDefault(false)
                    }
                    message = message?.let { reason ->
                        if (removed) {
                            "$reason The incomplete file was removed."
                        } else {
                            "$reason An incomplete file may remain, so delete it before trusting it."
                        }
                    }
                }
                message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
            }
        }
    }
    // Row keys only (DictionaryListEntry.key): a delete resolves them against the words as they are when it runs.
    var selected by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    var showNewEditor by rememberSaveable { mutableStateOf(false) }
    var editTarget by rememberSaveableEntryTarget(entries, allTerms)
    var deleteTarget by rememberSaveableEntryTarget(entries, allTerms)
    var confirmBulkDelete by rememberSaveable { mutableStateOf(false) }
    var showImport by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showImportPicker by rememberSaveable { mutableStateOf(false) }
    // Save only the dialog's open flag; ContactsImportPlan holds up to 2,000 terms and is safely re-previewed after rotation.
    var showContactsPreview by rememberSaveable { mutableStateOf(false) }
    var pendingContactsPlan by remember { mutableStateOf<ContactsImportPlan?>(null) }
    val latestOnPreviewContacts by rememberUpdatedState(onPreviewContacts)
    LaunchedEffect(showContactsPreview) {
        if (!showContactsPreview || pendingContactsPlan != null) return@LaunchedEffect
        runCatching { latestOnPreviewContacts() }
            .onSuccess { pendingContactsPlan = it }
            .onFailure { failure ->
                if (failure is CancellationException) throw failure
                showContactsPreview = false
                val message = if (failure is SecurityException) {
                    "Contacts permission is needed to preview names."
                } else {
                    failure.message ?: "Could not read Contacts."
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
    }
    fun loadContactsPreview() {
        showContactsPreview = true
    }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            loadContactsPreview()
        } else {
            val activity = context as? Activity
            val canPromptAgain = activity != null &&
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.READ_CONTACTS)
            if (!canPromptAgain && activity != null) {
                Toast.makeText(context, "Allow Contacts in App Settings to import names.", Toast.LENGTH_LONG).show()
                activity.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                )
            } else {
                Toast.makeText(context, "Contacts permission is needed to preview names.", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val selectionMode = selected.isNotEmpty()
    val cardShape = MaterialTheme.shapes.medium
    val cardColor = MaterialTheme.colorScheme.surfaceContainerLow
    val cardBorder = brandCardBorder()
    // Each header item's width and the 16 dp gap ScreenContainer's spacing gave it; the word rows touch, so the list
    // itself carries no spacing.
    val header = Modifier.fillMaxWidth().widthIn(max = 900.dp).padding(bottom = 16.dp)
    // A lazy list, not ScreenContainer's one item (audit P1-3): only the rows on screen are composed, so thousands of
    // words stay responsive to search and selection. Same padding and width as ScreenContainer.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item(key = "controls") {
            if (selectionMode) {
                Row(
                    modifier = header,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "${selected.size} selected",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { selected = emptySet() }) { Text("Cancel") }
                    OutlinedButton(onClick = { confirmBulkDelete = true }) { Text("Delete") }
                }
            } else {
                // The gear sits outside the scrolling row, so large text or a narrow screen cannot push the only way into
                // Dictionary settings off screen (review r6 #3).
                Row(
                    modifier = header,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { showNewEditor = true }, contentPadding = pillPadding) {
                            PlusGlyph()
                            Spacer(Modifier.width(4.dp))
                            Text("Add", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(onClick = { showImportPicker = true }, contentPadding = pillPadding) {
                            UploadGlyph()
                            Spacer(Modifier.width(4.dp))
                            Text("Import", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            contentPadding = pillPadding,
                            enabled = allTerms.isNotEmpty(),
                            // Writes a FILE, and no longer the clipboard. A clipboard CAN be pasted into a
                            // message and carried that way, so it was not useless; it is just not a backup.
                            // It survives nothing, it is gone the next time anything is copied, and an hour of
                            // word-building deserves better than that.
                            //
                            // It also closes a window rather than handling it. Overwriting the clipboard made
                            // the insertion fallback's own instruction, "Copied. Press and hold, then tap
                            // Paste.", false without retracting it. The previous version knew: it carried a
                            // comment saying exactly that, above an empty `if (copied) { }` that did nothing
                            // about it. Not touching the clipboard means there is nothing left to retract.
                            onClick = { exportFile.launch(VocabularyExport.FILENAME) },
                        ) {
                            DownloadGlyph()
                            Spacer(Modifier.width(4.dp))
                            Text("Export", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) {
                        val settingsLabel = stringResource(R.string.dictionary_settings)
                        OutlinedButton(
                            onClick = {
                                onClearLearningMemoryResult()
                                showSettings = true
                            },
                            contentPadding = pillPadding,
                            modifier = Modifier.semantics { contentDescription = settingsLabel },
                        ) { GearGlyph() }
                    }
                }
            }
        }
        item(key = "search") {
            OutlinedTextField(
                value = search,
                onValueChange = onSearchChange,
                modifier = header,
                placeholder = { Text("Search your words") },
                leadingIcon = { SearchGlyph() },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f),
                    unfocusedContainerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.25f),
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                ),
            )
        }
        if (message.isNotBlank()) {
            item(key = "message") { Text(message, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = header) }
        }
        error?.let {
            item(key = "error") { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = header) }
        }
        if (entries.isEmpty()) {
            item(key = "empty") {
                Card(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 900.dp),
                    colors = CardDefaults.cardColors(containerColor = cardColor),
                    border = cardBorder,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            if (search.isBlank()) "No custom terms yet" else "No matching terms",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            "Add a preferred spelling and optional aliases.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            // Keyed, so a word added above an open menu never moves the menu to another word.
            itemsIndexed(entries, key = { _, entry -> entry.key }, contentType = { _, _ -> "word" }) { index, entry ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .widthIn(max = 900.dp)
                        .wordCardSlice(first = index == 0, last = index == entries.lastIndex, cardShape, cardColor, cardBorder),
                ) {
                    DictionaryTermRow(
                        entry = entry,
                        selectionMode = selectionMode,
                        selected = entry.key in selected,
                        onToggleSelected = {
                            selected = if (entry.key in selected) selected - entry.key else selected + entry.key
                        },
                        onLongPress = { selected = selected + entry.key },
                        onEdit = { editTarget = entry },
                        onDelete = { deleteTarget = entry },
                    )
                    if (index < entries.lastIndex) HorizontalDivider()
                }
            }
        }
    }

    if (showNewEditor || editTarget != null) {
        val target = editTarget
        // Snapshot the heard forms shown when the editor opened so a fix learned while away is merged
        // by CustomTermRepository.promoteLearned instead of being treated as user-removed.
        val shownLearnedHeard by rememberSaveable(target?.key, stateSaver = StringListSaver) {
            mutableStateOf(target?.heardForms.orEmpty())
        }
        CustomTermEditorDialog(
            record = target?.record,
            // A learned word opens prefilled with its spelling and heard forms; saving makes it the user's own.
            learned = target?.takeIf { it.record == null }?.let { CustomTerm(it.spelling, shownLearnedHeard) },
            learnedHeard = shownLearnedHeard,
            onDismiss = {
                showNewEditor = false
                editTarget = null
            },
            onSave = { term ->
                when {
                    target == null -> onAdd(term)
                    target.record != null -> onEdit(target.record, term)
                    else -> onEditLearned(target.key, shownLearnedHeard, term)
                }
                showNewEditor = false
                editTarget = null
            },
        )
    }
    deleteTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete ${entry.spelling}?") },
            text = {
                Text(
                    if (entry.record == null) stringResource(R.string.dictionary_delete_learned_body)
                    else "This removes the term and its aliases from this phone.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    selected = selected - entry.key
                    onDelete(setOf(entry.key))
                    deleteTarget = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
        )
    }
    if (confirmBulkDelete && selected.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { confirmBulkDelete = false },
            title = { Text(if (selected.size == 1) "Delete 1 word?" else "Delete ${selected.size} words?") },
            text = { Text("This permanently removes the selected words from this phone.") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(selected)
                    selected = emptySet()
                    confirmBulkDelete = false
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmBulkDelete = false }) { Text("Cancel") } },
        )
    }
    if (showSettings && BuildConfig.DICTIONARY_LEARNING_AVAILABLE) {
        DictionarySettingsDialog(
            blocked = blocked,
            result = learningMemoryResult,
            onAllow = onAllowLearnedAgain,
            onForgetAll = onForgetDismissed,
            onDismiss = { showSettings = false },
        ) {
            DictionaryLearningControls(learningState, learningUseReady, learningAutoPasteReady, onSetLearningEnabled, onRemoveLearningFiles, learningProgress, learningMissingBase, onDownloadLearningBase, learningFilesRetained, learningRouteToConfirm, onConfirmLearningRoute, learningRemoval, onRetryLearning, onLearningRemovalSettled)
        }
    }
    if (showImport) {
        VocabularyImportDialog(
            onDismiss = { showImport = false },
            onImport = {
                onImport(it)
                showImport = false
            },
        )
    }
    if (showImportPicker) {
        ImportPickerDialog(
            onDismiss = { showImportPicker = false },
            onPasteWords = { showImportPicker = false; showImport = true },
            onOpenFile = {
                showImportPicker = false
                importFile.launch(arrayOf("application/json", "text/plain"))
            },
            onImportContacts = {
                showImportPicker = false
                if (ContactsReader.hasPermission(context)) {
                    loadContactsPreview()
                } else {
                    contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                }
            },
        )
    }
    pendingContactsPlan?.let { plan ->
        ContactsImportConfirmDialog(
            plan = plan,
            onDismiss = {
                pendingContactsPlan = null
                showContactsPreview = false
            },
            onConfirm = {
                onApplyContacts(plan)
                pendingContactsPlan = null
                showContactsPreview = false
            },
        )
    }
}

@Composable
private fun CustomTermEditorDialog(
    record: CustomTermRecord?,
    onDismiss: () -> Unit,
    onSave: (CustomTerm) -> Unit,
    learned: CustomTerm? = null,
    learnedHeard: List<String> = emptyList(),
) {
    val existing = record?.term ?: learned
    val stateKey = record?.id ?: learned?.spelling
    var spelling by rememberSaveable(stateKey) { mutableStateOf(existing?.spelling.orEmpty()) }
    var aliases by rememberSaveable(stateKey, stateSaver = StringListSaver) {
        mutableStateOf(existing?.aliases.orEmpty())
    }
    var newAlias by rememberSaveable(stateKey) { mutableStateOf("") }
    var matchStrictness by rememberSaveable(stateKey, stateSaver = MatchStrictnessSaver) {
        mutableStateOf(MatchStrictness.from(existing?.minSimilarityOverride))
    }
    var error by rememberSaveable(stateKey) { mutableStateOf<String?>(null) }
    val learnedLabel = stringResource(R.string.dictionary_learned_marker)
    // Forms learned for one of the user's own words are shown, marked and read-only; only authored aliases are saved.
    val attachedLearned = if (learned == null) learnedHeard.filter { heard -> aliases.none { it.equals(heard, ignoreCase = true) } } else emptyList()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Add custom term" else "Edit custom term") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.72f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = spelling,
                    onValueChange = { spelling = it; error = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Preferred spelling") },
                    singleLine = true,
                )
                Text("What EnviousWispr might hear", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Add each misspelling or alternate phrase that should become the preferred spelling.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (learnedHeard.isNotEmpty()) {
                    Text(
                        stringResource(
                            if (learned != null) R.string.dictionary_learned_edit_note else R.string.dictionary_learned_aliases_note,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                attachedLearned.forEach { heard ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
                        border = brandCardBorder(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            LearnedSparkle(learnedLabel)
                            Text(heard, modifier = Modifier.weight(1f))
                        }
                    }
                }
                aliases.forEachIndexed { index, alias ->
                    val isLearned = learned != null && learnedHeard.any { it.equals(alias, ignoreCase = true) }
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isLearned) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                        border = brandCardBorder(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (isLearned) LearnedSparkle(learnedLabel)
                            Text(alias, modifier = Modifier.weight(1f))
                            TextButton(onClick = { aliases = aliases.toMutableList().also { it.removeAt(index) } }) {
                                Text("Remove")
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = newAlias,
                        onValueChange = { newAlias = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Misspelling or alias") },
                        singleLine = true,
                    )
                    OutlinedButton(
                        onClick = {
                            val updated = CustomTermAuthoring.includePendingAlias(aliases, newAlias)
                            if (updated !== aliases) {
                                aliases = updated
                                newAlias = ""
                            }
                        },
                        enabled = newAlias.isNotBlank(),
                    ) { Text("Add") }
                }
                Text("Match strictness", style = MaterialTheme.typography.titleSmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MatchStrictness.entries.forEach { strictness ->
                        FilterChip(
                            selected = matchStrictness == strictness,
                            onClick = { matchStrictness = strictness },
                            label = { Text(strictness.name.lowercase().replaceFirstChar(Char::uppercase)) },
                        )
                    }
                }
                error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            Button(colors = brandButtonColors(), onClick = {
                val normalizedSpelling = spelling.trim()
                val savedAliases = CustomTermAuthoring.includePendingAlias(aliases, newAlias)
                when {
                    normalizedSpelling.isEmpty() -> error = "Enter a preferred spelling."
                    normalizedSpelling.length > 200 -> error = "Preferred spelling must be 200 characters or fewer."
                    else -> onSave(
                        CustomTerm(
                            spelling = normalizedSpelling,
                            aliases = savedAliases,
                            category = existing?.category,
                            priority = existing?.priority ?: 0,
                            forceReplace = existing?.forceReplace ?: false,
                            caseSensitive = existing?.caseSensitive ?: false,
                            minSimilarityOverride = matchStrictness.thresholdOverride,
                            usageCount = existing?.usageCount ?: 0,
                            imported = existing?.imported ?: false,
                        ),
                    )
                }
            }) { Text("Save") }
        },
    )
}

@Composable
private fun ImportPickerDialog(
    onDismiss: () -> Unit,
    onPasteWords: () -> Unit,
    onOpenFile: () -> Unit,
    onImportContacts: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ImportPickerCard(
                    glyph = { ContactsGlyph() },
                    title = "Import from Contacts",
                    description = "Preview distinctive names from your address book.",
                    onClick = onImportContacts,
                )
                ImportPickerCard(
                    glyph = { ClipboardGlyph() },
                    title = "Paste Words",
                    description = "Paste an EnviousWispr export or one word per line.",
                    onClick = onPasteWords,
                )
                ImportPickerCard(
                    glyph = { UploadGlyph() },
                    title = "Open a file",
                    description = "Choose a .txt list or an EnviousWispr .json export.",
                    onClick = onOpenFile,
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ContactsImportConfirmDialog(
    plan: ContactsImportPlan,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val hasNew = plan.newContactCount > 0 && plan.newTermCount > 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import from Contacts") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    ContactNameShaper.confirmationSummary(plan),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (hasNew) {
                    Text(
                        PrivacyDisclosures.CONTACTS_IMPORT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        dismissButton = {
            if (hasNew) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        confirmButton = {
            if (hasNew) {
                val label = if (plan.newContactCount == 1) "Add 1 name" else "Add ${plan.newContactCount} names"
                Button(onClick = onConfirm, colors = brandButtonColors()) {
                    Text(label)
                }
            } else {
                Button(onClick = onDismiss, colors = brandButtonColors()) {
                    Text("Done")
                }
            }
        },
    )
}

@Composable
private fun ImportPickerCard(
    glyph: @Composable () -> Unit,
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = brandCardBorder(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BrandIconTile { glyph() }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ChevronGlyph()
        }
    }
}

@Composable
private fun VocabularyImportDialog(onDismiss: () -> Unit, onImport: (String) -> Unit) {
    var input by rememberSaveable(stateSaver = BoundedImportDraftSaver) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import vocabulary") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Paste an EnviousWispr vocabulary export or one spelling per line.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp),
                    label = { Text("Vocabulary data") },
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            Button(
                onClick = { if (input.isNotBlank()) onImport(input) },
                enabled = input.isNotBlank(),
                colors = brandButtonColors(),
            ) {
                Text("Import")
            }
        },
    )
}

internal const val DICTIONARY_LEARNING_STACK_FONT_SCALE = 1.35f
internal const val DICTIONARY_LEARNING_STACK_WIDTH_DP = 360f
internal const val MAX_SAVEABLE_IMPORT_DRAFT_CHARS = 64_000

internal fun shouldStackDictionaryLearningControls(
    fontScale: Float,
    availableWidthDp: Float,
): Boolean = fontScale >= DICTIONARY_LEARNING_STACK_FONT_SCALE ||
    availableWidthDp < DICTIONARY_LEARNING_STACK_WIDTH_DP

internal val StringListSaver: Saver<List<String>, ArrayList<String>> = Saver(
    save = { ArrayList(it) },
    restore = { it.toList() },
)

internal val StringSetSaver: Saver<Set<String>, ArrayList<String>> = Saver(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)

internal val MatchStrictnessSaver: Saver<MatchStrictness, String> = Saver(
    save = { it.name },
    restore = { saved -> MatchStrictness.entries.firstOrNull { it.name == saved } ?: MatchStrictness.DEFAULT },
)

internal val BoundedImportDraftSaver: Saver<String, String> = Saver(
    save = { draft -> if (draft.length <= MAX_SAVEABLE_IMPORT_DRAFT_CHARS) draft else "" },
    restore = { it },
)

internal fun resolveDictionaryEntry(
    key: String,
    entries: List<DictionaryListEntry>,
    allTerms: List<CustomTermRecord>,
): DictionaryListEntry? {
    entries.firstOrNull { it.key == key }?.let { return it }
    if (!key.startsWith("term:")) return null
    val id = key.removePrefix("term:").toLongOrNull() ?: return null
    val record = allTerms.firstOrNull { it.id == id } ?: return null
    return DictionaryListEntry(record.term.spelling, record, emptyList())
}

@Composable
private fun rememberSaveableEntryTarget(
    entries: List<DictionaryListEntry>,
    allTerms: List<CustomTermRecord>,
): MutableState<DictionaryListEntry?> {
    var targetKey by rememberSaveable { mutableStateOf<String?>(null) }
    val currentEntries by rememberUpdatedState(entries)
    val currentAllTerms by rememberUpdatedState(allTerms)
    return remember {
        object : MutableState<DictionaryListEntry?> {
            override var value: DictionaryListEntry?
                get() = targetKey?.let { resolveDictionaryEntry(it, currentEntries, currentAllTerms) }
                set(value) { targetKey = value?.key }

            override fun component1(): DictionaryListEntry? = value
            override fun component2(): (DictionaryListEntry?) -> Unit = { value = it }
        }
    }
}

@Composable
private fun AdaptiveLearningControlsLayout(
    showActions: Boolean,
    info: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stack = shouldStackDictionaryLearningControls(
            fontScale = density.fontScale,
            availableWidthDp = maxWidth.value,
        )
        if (stack) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                info()
                if (showActions) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        actions()
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.weight(1f)) { info() }
                if (showActions) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        actions()
                    }
                }
            }
        }
    }
}
