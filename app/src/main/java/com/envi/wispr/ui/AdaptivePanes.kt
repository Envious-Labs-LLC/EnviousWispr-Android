package com.envi.wispr.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

internal val FormContentWidth = 560.dp

/** Decide from space left after the rail and insets. Keep the primary slot at the same composition site. */
@Composable
internal fun AdaptivePanes(
    primary: @Composable (paired: Boolean) -> Unit,
    compactDialog: Boolean = false,
    secondary: @Composable (paired: Boolean) -> Unit,
) {
    val layout = currentWindowLayout()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val paired = layout.paired && maxWidth >= 712.dp
        val listWidth = ((maxWidth - 72.dp) * .43f).coerceIn(320.dp, 412.dp)
        Row(
            Modifier.fillMaxSize().then(if (paired) Modifier.padding(horizontal = 24.dp, vertical = 8.dp) else Modifier),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Box(if (paired) Modifier.width(listWidth).fillMaxHeight() else Modifier.fillMaxSize()) {
                primary(paired)
            }
            if (paired || compactDialog) {
                // The compact dialog has its own window. Its zero-width host keeps the draft's
                // composition slot and saved-state key identical across the pane boundary.
                val host = if (paired) Modifier.weight(1f).fillMaxHeight() else Modifier.size(0.dp)
                Surface(host, shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                    secondary(paired)
                }
            }
        }
    }
}

@Composable
internal fun PanePrompt(title: String, description: String) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(description, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** The same controls, in order on compact windows and independently scrollable in wide windows. */
@Composable
internal fun AdaptiveSettings(
    subtitle: String? = null,
    first: @Composable ColumnScope.() -> Unit,
    second: @Composable ColumnScope.() -> Unit,
) {
    // Keep transient UI (including an in-progress key check) in memory when the divider moves.
    // No secret is written to saved state or retained after the owning screen is destroyed.
    val latest = rememberUpdatedState(second)
    val details = remember { movableContentOf<ColumnScope> { scope -> latest.value.invoke(scope) } }
    AdaptivePanes(primary = { paired ->
        ScreenContainer(subtitle = subtitle) {
            first()
            if (!paired) details(this)
        }
    }) {
        ScreenContainer { details(this) }
    }
}

/** Maintain the list's composition and keep a single editor while the window changes shape. */
@Composable
internal fun LibraryPanes(
    edit: Boolean,
    title: String,
    hint: String,
    list: @Composable (Boolean) -> Unit,
    editor: @Composable (Boolean) -> Unit,
) {
    AdaptivePanes(primary = list, compactDialog = edit) { paired ->
        if (edit) editor(paired) else PanePrompt(title, hint)
    }
}

/** A focusable popup enforces the same modal input boundary as the compact editor dialog.
 * Keep the draft outside this size-dependent surface so toggling layouts does not reset the inputs.
 */
@Composable
internal fun LibraryEditor(
    paired: Boolean,
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
) {
    if (!paired) {
        AlertDialog(
            onDismissRequest = onDismissRequest, title = title, text = text,
            dismissButton = dismissButton, confirmButton = confirmButton,
        )
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val pane = Modifier.size(maxWidth, maxHeight)
        Popup(
            alignment = Alignment.TopStart,
            onDismissRequest = onDismissRequest,
            properties = PopupProperties(focusable = true, dismissOnClickOutside = false),
        ) {
            Surface(pane, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Column(
                    Modifier.wrapContentWidth().padding(20.dp).widthIn(max = FormContentWidth).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.headlineSmall, title)
                    Box(Modifier.weight(1f, fill = false)) { text() }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                        dismissButton()
                        confirmButton()
                    }
                }
            }
        }
    }
}
