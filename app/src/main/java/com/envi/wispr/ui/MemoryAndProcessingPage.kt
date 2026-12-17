package com.envi.wispr.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.settings.MemorySaver
import com.envi.wispr.settings.SpeechModelUnload
import com.envi.wispr.settings.memorySaverOn

/** The Memory saver switch (#639). It says when polish loads, not that one model is ever loaded: setup's practice holds speech. */
internal const val MEMORY_SAVER_TITLE = "Memory saver"
internal const val MEMORY_SAVER_LINE = "Loads AI Polish after transcription. Can be slower."
internal const val SPEECH_MODEL_UNLOAD_TITLE = "Unload speech model"
internal const val SPEECH_MODEL_UNLOAD_LINE = "Frees memory when you are not dictating."

/** Added to Never while Memory saver is on (#639), which still lets speech go for on-phone polish. */
internal const val SPEECH_MODEL_UNLOAD_NEVER_SAVER_LINE = "On-phone AI Polish still unloads it."

/** The cost of a choice, said beside it (#37, #621). Null for the timed choices. */
internal fun unloadCost(choice: SpeechModelUnload, memorySaver: Boolean): String? = when (choice) {
    SpeechModelUnload.NEVER -> if (memorySaver) "Uses more memory. $SPEECH_MODEL_UNLOAD_NEVER_SAVER_LINE" else "Uses more memory"
    SpeechModelUnload.IMMEDIATELY -> "Each dictation starts slower"
    SpeechModelUnload.TWO_MINUTES, SpeechModelUnload.FIVE_MINUTES, SpeechModelUnload.TEN_MINUTES, SpeechModelUnload.FIFTEEN_MINUTES, SpeechModelUnload.SIXTY_MINUTES -> null
}

/**
 * Memory saver (#639), the idle unload (#37) and where speech runs, one tap from the Transcription page (#644). Speech has one
 * path, the processor, so the last row states it and offers nothing to change.
 */
@Composable
internal fun MemoryAndProcessingPage(
    preferences: AppPreferencesState,
    latestSpeechResult: String?,
    onMemorySaverChanged: (Boolean) -> Unit,
    onSpeechModelUnloadChanged: (SpeechModelUnload) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val totalMemoryBytes = remember(context) { MemorySaver.totalMemoryBytes(context) }
    val saver = preferences.memorySaverOn(totalMemoryBytes)
    var choosing by rememberSaveable { mutableStateOf(false) }
    ScreenContainer {
        SettingsGroup("Memory") {
            SettingsToggleRow(
                title = MEMORY_SAVER_TITLE,
                subtitle = MEMORY_SAVER_LINE,
                checked = saver,
                onCheckedChange = {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onMemorySaverChanged(it)
                },
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsLinkRow(SPEECH_MODEL_UNLOAD_TITLE, preferences.speechModelUnload.title) { choosing = true }
        }
        SettingsGroup("Processing") {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Runs on CPU", style = MaterialTheme.typography.titleMedium)
                latestSpeechResult?.takeIf { it.isNotBlank() }?.let {
                    Text("Last run: $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (choosing) PageSheet(onDismiss = { choosing = false }) {
        SheetTitle(SPEECH_MODEL_UNLOAD_TITLE)
        Text(SPEECH_MODEL_UNLOAD_LINE, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.selectableGroup()) {
            SpeechModelUnload.entries.forEach { choice ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(selected = choice == preferences.speechModelUnload, role = Role.RadioButton) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSpeechModelUnloadChanged(choice)
                        }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    RadioButton(selected = choice == preferences.speechModelUnload, onClick = null)
                    Column {
                        Text(choice.title, style = MaterialTheme.typography.bodyLarge)
                        unloadCost(choice, saver)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}
