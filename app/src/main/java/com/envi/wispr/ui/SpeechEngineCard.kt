package com.envi.wispr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.ui.theme.brandButtonColors

/** What the Transcription page says about each engine (#644). Pure, so every state is testable without a screen. */
internal object SpeechEngineCopy {
    const val SAFE = "Offline. Your voice stays on this phone."
    const val NONE = "No engine ready. Dictation is off."

    private val PARAKEET = ("Bulgarian,Croatian,Czech,Danish,Dutch,English,Estonian,Finnish,French,German,Greek,Hungarian,Italian," +
        "Latvian,Lithuanian,Maltese,Polish,Portuguese,Romanian,Russian,Slovak,Slovenian,Spanish,Swedish,Ukrainian").split(',')
    private val COHERE = "Arabic,Chinese,Dutch,English,French,German,Greek,Italian,Japanese,Korean,Polish,Portuguese,Spanish,Vietnamese".split(',')

    fun languages(engine: SpeechEngine): List<String> = when (engine) {
        SpeechEngine.PARAKEET -> PARAKEET
        SpeechEngine.COHERE_SMALL -> COHERE
    }

    fun claim(engine: SpeechEngine): String = when (engine) {
        SpeechEngine.PARAKEET -> "${PARAKEET.size} European languages"
        SpeechEngine.COHERE_SMALL -> "${COHERE.size} languages"
    }

    fun onlyIn(engine: SpeechEngine): List<String> =
        languages(engine).filter { language -> SpeechEngine.entries.none { it != engine && language in languages(it) } }

    val shared: List<String> = PARAKEET.filter { it in COHERE }

    fun button(action: ModelUiAction): String? = when (action) {
        ModelUiAction.DOWNLOAD -> "Get & use"
        ModelUiAction.PAUSE, ModelUiAction.CANCEL -> "Pause"
        ModelUiAction.RESUME -> "Resume"
        ModelUiAction.RETRY -> "Retry"
        ModelUiAction.REPAIR -> "Repair"
        ModelUiAction.UPDATE -> "Update"
        ModelUiAction.REMOVE, ModelUiAction.NONE -> null
    }

    /** The line under a row whose model is on its way. Null while there is nothing to say. */
    fun status(state: ModelUiState, chosen: Boolean, anotherInUse: Boolean): String? {
        val moving = state.action == ModelUiAction.PAUSE || state.action == ModelUiAction.RESUME || state.action == ModelUiAction.CANCEL
        if (!moving) return if (state.action == ModelUiAction.DOWNLOAD || state.action == ModelUiAction.REMOVE) null else "${state.label}."
        val head = if (state.action != ModelUiAction.RESUME && state.label == "Downloading" && state.total > 0L) {
            "${(state.bytes * 100 / state.total).coerceIn(0, 100)}% of ${formatModelBytes(state.total)}."
        } else {
            "${state.label}."
        }
        return when {
            state.action == ModelUiAction.RESUME || !chosen -> head
            anotherInUse -> "$head Switches when ready."
            else -> "$head You can dictate when it’s ready."
        }
    }

    fun removal(engine: SpeechEngine, next: SpeechEngine): String {
        val lost = languages(engine).count { it !in languages(next) }
        return "Remove it and you switch to ${next.descriptor.displayName}, losing $lost languages."
    }
}

private enum class EngineSheet { OPTIONS, CONFIRM_LAST, LANGUAGES }

/**
 * The speech engines (#644): one list, one tap target to use an engine and one action per row. [inUse] is the engine that
 * runs now, which is not [chosen] while the chosen one downloads.
 */
@Composable
internal fun SpeechEngineCard(
    states: Map<SpeechEngine, ModelUiState>,
    usable: Set<SpeechEngine>,
    chosen: SpeechEngine,
    inUse: SpeechEngine?,
    checked: Boolean,
    onChoose: (SpeechEngine) -> Unit,
    /** The row's button. DOWNLOAD also chooses the engine. */
    onAction: (SpeechEngine, ModelUiAction) -> Unit,
    onMobileData: (SpeechEngine) -> Unit,
    onRemove: (SpeechEngine) -> Unit,
) {
    var sheetName by rememberSaveable { mutableStateOf<String?>(null) }
    var sheetEngineId by rememberSaveable { mutableStateOf(SpeechEngine.DEFAULT.id) }
    val sheetEngine = SpeechEngine.of(sheetEngineId)
    fun open(sheet: EngineSheet, engine: SpeechEngine = sheetEngine) { sheetEngineId = engine.id; sheetName = sheet.name }

    SettingsGroup("Speech engine") {
        Text(
            if (checked && inUse == null) SpeechEngineCopy.NONE else SpeechEngineCopy.SAFE,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        Column(Modifier.selectableGroup()) {
            SpeechEngine.entries.forEachIndexed { index, engine ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 18.dp))
                EngineRow(
                    engine = engine,
                    state = states.getValue(engine),
                    usable = engine in usable,
                    selected = engine == inUse,
                    chosen = engine == chosen,
                    anotherInUse = inUse != null && inUse != engine,
                    onChoose = { onChoose(engine) },
                    onAction = { onAction(engine, it) },
                    onMobileData = { onMobileData(engine) },
                    onOptions = { open(EngineSheet.OPTIONS, engine) },
                )
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 18.dp))
        SettingsLinkRow("Compare languages") { open(EngineSheet.LANGUAGES) }
    }

    val sheet = sheetName?.let { name -> EngineSheet.entries.firstOrNull { it.name == name } } ?: return
    val close = { sheetName = null }
    PageSheet(onDismiss = close) {
        when (sheet) {
            EngineSheet.OPTIONS -> {
                val next = SpeechEngine.entries.firstOrNull { it != sheetEngine && it in usable }
                SheetTitle(sheetEngine.descriptor.displayName)
                Text("${formatModelBytes(sheetEngine.descriptor.files.sumOf { it.expectedBytes })} on this phone", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (sheetEngine == inUse && next != null) {
                    Text(SpeechEngineCopy.removal(sheetEngine, next), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { open(EngineSheet.LANGUAGES) }) { Text("Compare languages") }
                }
                OutlinedButton(
                    onClick = { if (next == null) open(EngineSheet.CONFIRM_LAST) else { close(); onRemove(sheetEngine) } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Remove") }
            }
            EngineSheet.CONFIRM_LAST -> {
                SheetTitle("Remove ${sheetEngine.descriptor.displayName}?")
                Text("It’s your only engine. You can’t dictate until you get one again.", style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { close(); onRemove(sheetEngine) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Remove") }
                    Button(onClick = close, modifier = Modifier.weight(1f).heightIn(min = 48.dp), colors = brandButtonColors()) { Text("Keep it") }
                }
            }
            EngineSheet.LANGUAGES -> {
                SheetTitle("Languages")
                Text("Just speak. Both engines detect the language.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LanguageList("Only Cohere Small", SpeechEngineCopy.onlyIn(SpeechEngine.COHERE_SMALL))
                LanguageList("Both", SpeechEngineCopy.shared)
                LanguageList("Only Parakeet Ultra", SpeechEngineCopy.onlyIn(SpeechEngine.PARAKEET))
                Button(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), colors = brandButtonColors()) { Text("Done") }
            }
        }
    }
}

@Composable
private fun EngineRow(
    engine: SpeechEngine,
    state: ModelUiState,
    usable: Boolean,
    selected: Boolean,
    chosen: Boolean,
    anotherInUse: Boolean,
    onChoose: () -> Unit,
    onAction: (ModelUiAction) -> Unit,
    onMobileData: () -> Unit,
    onOptions: () -> Unit,
) {
    val name = engine.descriptor.displayName
    Column(Modifier.padding(bottom = 4.dp)) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .selectable(selected = selected, enabled = usable, role = Role.RadioButton) { if (!selected || !chosen) onChoose() }
                    .padding(start = 18.dp, top = 14.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null, enabled = usable)
                Column {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    val size = if (state.action == ModelUiAction.DOWNLOAD) " · ${formatModelBytes(engine.descriptor.files.sumOf { it.expectedBytes })}" else ""
                    Text(SpeechEngineCopy.claim(engine) + size, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val button = SpeechEngineCopy.button(state.action)
            when {
                state.action == ModelUiAction.REMOVE ->
                    IconButton(onClick = onOptions, modifier = Modifier.semantics { contentDescription = "$name options" }) { KebabGlyph() }
                button != null ->
                    TextButton(onClick = { onAction(state.action) }, modifier = Modifier.semantics { contentDescription = "$button $name" }) { Text(button) }
            }
        }
        SpeechEngineCopy.status(state, chosen, anotherInUse)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 56.dp, end = 18.dp, bottom = 8.dp))
        }
        if (state.total > 0L && (state.action == ModelUiAction.PAUSE || state.action == ModelUiAction.RESUME)) {
            LinearProgressIndicator(
                progress = { (state.bytes.toFloat() / state.total.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
            )
        }
        if (state.offersMobileData) TextButton(onClick = onMobileData, modifier = Modifier.padding(start = 44.dp)) { Text("Download now on mobile data") }
        state.reason?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 56.dp, end = 18.dp, bottom = 10.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguageList(title: String, languages: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            languages.forEach {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(50)) {
                    Text(it, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
        }
    }
}

@Composable
internal fun SheetTitle(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })

/** The one bottom sheet shape the Transcription page uses. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PageSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}

/** A row that opens a page or a sheet, with its current [value] when it has one. */
@Composable
internal fun SettingsLinkRow(title: String, value: String? = null, onClick: () -> Unit) {
    Surface(onClick = onClick, color = androidx.compose.ui.graphics.Color.Transparent, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (value != null) Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
