package com.envi.wispr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** The selected section follows the shell's route, including Back, search and restored pages. */
@Composable
internal fun DictionarySections(snippets: Boolean, onSwitch: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shapes = MaterialTheme.shapes
    val group = Modifier.fillMaxWidth().selectableGroup()
        .background(colors.surfaceContainerHigh, shapes.medium).padding(4.dp)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stack = maxWidth.value < 208 * LocalDensity.current.fontScale
        @Composable
        fun section(label: String, selected: Boolean, modifier: Modifier) {
            Surface(
                modifier = modifier.clip(shapes.small).selectable(
                    selected = selected,
                    role = Role.Tab,
                    onClick = { if (!selected) onSwitch() },
                ),
                color = if (selected) colors.surface else Color.Transparent,
                shape = shapes.small,
            ) {
                Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    Text(
                        label, modifier = Modifier.padding(8.dp), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                        color = if (selected) colors.primary else colors.onSurfaceVariant,
                    )
                }
            }
        }
        if (stack) {
            Column(group) {
                section("Words", !snippets, Modifier.fillMaxWidth())
                section("Snippets", snippets, Modifier.fillMaxWidth())
            }
        } else {
            Row(group) {
                section("Words", !snippets, Modifier.weight(1f))
                section("Snippets", snippets, Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun DictionarySearch(query: String, onChange: (String) -> Unit, hint: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    OutlinedTextField(
        value = query, onValueChange = onChange, modifier = modifier, singleLine = true,
        placeholder = { Text(hint) }, leadingIcon = { SettingsSearchGlyph() },
        shape = RoundedCornerShape(50),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor = colors.surfaceContainerHigh,
            focusedContainerColor = colors.surfaceContainerHigh,
            unfocusedBorderColor = Color.Transparent,
        ),
    )
}
