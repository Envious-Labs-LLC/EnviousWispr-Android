package com.envi.wispr.ui

import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.cleanup.EnglishSpelling
import com.envi.wispr.cleanup.SpokenPunctuationHelpExample
import com.envi.wispr.cleanup.SpokenPunctuationRules
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.models.ModelDownloadPolicy
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.ui.theme.brandCardBorder

/**
 * The words this sentence NAMES must be words cleanup actually removes. `um` was named here while it was
 * being deleted from German, Portuguese and Croatian, and removing it from the filler set left this line
 * promising something untrue (#36, #107). `FillerCopyTest` binds the two together.
 */
internal const val FILLER_TOGGLE_SUBTITLE = "uh, hmm"

internal const val SPOKEN_PUNCTUATION_ENGLISH_SUBTITLE =
    "“new paragraph” → ¶\n“open paren draft close paren” → (draft)\n“slash remind” → /remind (always on)"

internal const val SPOKEN_PUNCTUATION_EXAMPLES_HINT =
    "Say the start word before a mark so normal words stay text."

internal fun spokenPunctuationSubtitle(): String {
    val lead = SpokenPunctuationRules.helpExamples().joinToString(", ") { it.startWord }
    return "$SPOKEN_PUNCTUATION_ENGLISH_SUBTITLE\nOther languages start words: $lead"
}

internal fun spokenPunctuationExampleLine(example: SpokenPunctuationHelpExample): String =
    "${example.languageName} (${example.startWord}): “${example.examplePhrase}” → ,"

/**
 * The speech engines that turn your voice into text, and the rules that tidy the result (redesigned in #644; the approved
 * prototype is linked from its plan).
 *
 * The cleanup switches sit here rather than on their own page because the macOS reference puts
 * `fillerRemovalEnabled`, `emojiFormatterEnabled` and `spokenPunctuationEnabled` on the same page as
 * the speech engine. They run before AI Polish, so this is where the user reads about them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TranscriptionScreen(
    /** Each engine's card, projected off main by `ModelWorkViewModel` (#255). */
    engineStates: Map<SpeechEngine, ModelUiState>,
    readiness: AppReadiness,
    preferences: AppPreferencesState,
    onSpeechEngineChanged: (SpeechEngine) -> Unit,
    onOpenMemoryAndProcessing: () -> Unit,
    onRefreshReadiness: () -> Unit,
    onFillerRemovalChanged: (Boolean) -> Unit,
    onEmojiFormatterChanged: (Boolean) -> Unit,
    onSpokenPunctuationChanged: (Boolean) -> Unit,
    onEnglishSpellingChanged: (EnglishSpelling) -> Unit,
    onAutoStopOnSilenceChanged: (Boolean) -> Unit,
    onSilencePauseSecondsChanged: (Float) -> Unit,
    onCasualModeChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val view = LocalView.current
    fun tick() { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    fun say(line: String) = Toast.makeText(context, line, Toast.LENGTH_SHORT).show()
    fun updateWithHaptic(value: Boolean, update: (Boolean) -> Unit) { tick(); update(value) }
    var howItWorks by rememberSaveable { mutableStateOf(false) }
    var punctuationHelpExpanded by rememberSaveable { mutableStateOf(false) }
    val punctuationExamples = remember { SpokenPunctuationRules.helpExamples() }
    val usable = readiness.speechEnginesReady
    val chosen = preferences.speechEngine
    val inUse = SpeechEngine.resolve(chosen) { engine -> engine.descriptor.takeIf { engine in usable } }?.engine
    AdaptiveSettings(first = {
        SpeechEngineCard(
            states = engineStates,
            usable = usable,
            chosen = chosen,
            inUse = inUse,
            checked = readiness.modelsChecked,
            onChoose = { tick(); onSpeechEngineChanged(it); say("${it.descriptor.displayName} is now in use") },
            onAction = { engine, action ->
                val model = engine.descriptor
                // "Get & use": the choice is stored now and the other engine keeps dictating until the files are ready.
                if (action == ModelUiAction.DOWNLOAD) onSpeechEngineChanged(engine)
                // Exhaustive with no `else`, so a new ModelUiAction is a compile error here rather than a silent download.
                when (action) {
                    ModelUiAction.DOWNLOAD, ModelUiAction.RETRY -> ModelDeliveryWorker.launch { ModelDeliveryWorker.enqueue(context, model) }
                    ModelUiAction.REPAIR -> ModelDeliveryWorker.launch { ModelDeliveryWorker.enqueueRepair(context, model) }
                    ModelUiAction.UPDATE -> ModelDeliveryWorker.launch { ModelDeliveryWorker.enqueueUpdate(context, model) }
                    ModelUiAction.PAUSE, ModelUiAction.CANCEL -> ModelDeliveryWorker.launch { ModelDeliveryWorker.pause(context, model) }
                    ModelUiAction.RESUME -> ModelDeliveryWorker.launch { ModelDeliveryWorker.resume(context, model) }
                    ModelUiAction.REMOVE, ModelUiAction.NONE -> Unit
                }
                onRefreshReadiness()
            },
            onMobileData = { engine -> ModelDeliveryWorker.launch { ModelDownloadPolicy.allowMobileData(context, engine.descriptor) } },
            onRemove = { engine ->
                ModelDeliveryWorker.launch { ModelDeliveryWorker.enqueueRemove(context, engine.descriptor) }
                onRefreshReadiness()
            },
        )
        SettingsGroup("Recording") {
            SettingsToggleRow(
                title = "Stop on silence",
                checked = preferences.autoStopOnSilenceEnabled,
                onCheckedChange = { updateWithHaptic(it, onAutoStopOnSilenceChanged) },
            )
            if (preferences.autoStopOnSilenceEnabled) {
                HorizontalDivider(Modifier.padding(horizontal = 18.dp))
                SettingsSliderRow(
                    title = "Stop after",
                    value = preferences.silencePauseSeconds,
                    valueRange = 0.5f..3.0f,
                    // Eleven positions: 0.5 to 3.0 in quarter seconds, so nine sit between the ends.
                    steps = 9,
                    valueLabel = "about ${"%.2f".format(preferences.silencePauseSeconds).trimEnd('0').trimEnd('.', ',')}s",
                    onValueChange = { tick(); onSilencePauseSecondsChanged(it) },
                )
            }
        }
    }) {
        SettingsGroup("Text cleanup") {
            SettingsToggleRow(
                title = "Remove filler words",
                subtitle = FILLER_TOGGLE_SUBTITLE,
                checked = preferences.fillerRemovalEnabled,
                onCheckedChange = { updateWithHaptic(it, onFillerRemovalChanged) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsToggleRow(
                title = "Spoken emoji",
                subtitle = "“thumbs up emoji” → 👍",
                checked = preferences.emojiFormatterEnabled,
                onCheckedChange = { updateWithHaptic(it, onEmojiFormatterChanged) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsToggleRow(
                title = "Spoken punctuation",
                subtitle = spokenPunctuationSubtitle(),
                checked = preferences.spokenPunctuationEnabled,
                onCheckedChange = { updateWithHaptic(it, onSpokenPunctuationChanged) },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        onClickLabel = if (punctuationHelpExpanded) {
                            "Hide other language examples"
                        } else {
                            "Show other language examples"
                        },
                    ) {
                        tick()
                        punctuationHelpExpanded = !punctuationHelpExpanded
                    }
                    .semantics(mergeDescendants = true) {
                        stateDescription = if (punctuationHelpExpanded) "Expanded" else "Collapsed"
                    }
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "See other language examples (${punctuationExamples.size})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    if (punctuationHelpExpanded) "Hide" else "Show",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            AnimatedVisibility(visible = punctuationHelpExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 18.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        SPOKEN_PUNCTUATION_EXAMPLES_HINT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    punctuationExamples.forEach { example ->
                        Text(
                            spokenPunctuationExampleLine(example),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsToggleRow(
                title = "Casual mode",
                subtitle = "No final full stop",
                checked = preferences.casualModeEnabled,
                onCheckedChange = { updateWithHaptic(it, onCasualModeChanged) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("English preference", style = MaterialTheme.typography.titleMedium)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().semantics { contentDescription = "English preference" }) {
                    EnglishSpelling.entries.forEachIndexed { index, spelling ->
                        SegmentedButton(
                            selected = preferences.englishSpelling == spelling,
                            onClick = { tick(); onEnglishSpellingChanged(spelling) },
                            shape = SegmentedButtonDefaults.itemShape(index, EnglishSpelling.entries.size),
                            icon = {},
                            colors = SegmentedButtonDefaults.colors(
                                activeContainerColor = MaterialTheme.colorScheme.primary,
                                activeContentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            Text(
                                when (spelling) {
                                    EnglishSpelling.AMERICAN -> "American"
                                    EnglishSpelling.BRITISH -> "British"
                                },
                            )
                        }
                    }
                }
            }
        }
        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            border = brandCardBorder(),
        ) {
            SettingsLinkRow(SettingsPage.MemoryAndProcessing.title, onClick = onOpenMemoryAndProcessing)
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsLinkRow(HOW_IT_WORKS_TITLE) { howItWorks = true }
        }
    }
    if (howItWorks) HowItWorksCards(inUse ?: chosen) { howItWorks = false }
}
