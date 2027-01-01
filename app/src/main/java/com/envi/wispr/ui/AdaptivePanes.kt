package com.envi.wispr.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Decide from space left after the rail and insets. Keep the primary slot at the same composition site. */
@Composable
internal fun AdaptivePanes(
    primary: @Composable (paired: Boolean) -> Unit,
    secondary: @Composable () -> Unit,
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
            if (paired) {
                Surface(Modifier.weight(1f).fillMaxHeight(), shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                    secondary()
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
