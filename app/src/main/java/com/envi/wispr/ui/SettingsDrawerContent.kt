package com.envi.wispr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.envi.wispr.R
import com.envi.wispr.audio.InputDeviceLabels
import com.envi.wispr.audio.InputDevicePick
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.settings.AppPreferencesState

@Composable
internal fun SettingsDrawerHeader(onClose: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Canvas(Modifier.size(26.dp)) { drawLips(center.x, center.y, size.width, 0f) }
                Text("EnviousWispr", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            }
            Text("Settings", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        }
        // Static even when the drawer is open. A decorative waveform must never suggest a live microphone.
        if (LocalDensity.current.fontScale < 1.3f) {
            Canvas(Modifier.size(76.dp, 44.dp)) {
                val bars = listOf(2, 4, 6, 3, 9, 6, 4, 8, 12, 8, 6, 11, 15, 12, 7, 10, 13, 8)
                val gap = size.width / bars.size
                val tint = Brush.horizontalGradient(listOf(colors.primary, colors.tertiary))
                bars.forEachIndexed { index, height ->
                    val x = gap * (index + .5f)
                    val half = size.height * height / 32f
                    drawLine(tint, Offset(x, center.y - half), Offset(x, center.y + half),
                        strokeWidth = gap * .6f, cap = StrokeCap.Round, alpha = .14f + index * .019f)
                }
            }
        }
        if (onClose != null) {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_pill_close), "Close settings menu", tint = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun SettingsDrawerRow(
    page: SettingsPage,
    selected: Boolean,
    preferences: AppPreferencesState,
    autoPaste: AutoPasteAvailability,
    unread: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pasteOff = page == SettingsPage.Permissions && autoPaste == AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY
    val value = when (page) {
        SettingsPage.FloatingButton -> preferences.bubbleLook.title
        SettingsPage.Microphone -> when (val pick = InputDevicePick.parse(preferences.inputDevicePick)) {
            InputDevicePick.Auto -> "Auto"
            is InputDevicePick.Device -> InputDeviceLabels.labelFor(pick.type, pick.name)
        }
        SettingsPage.Sounds -> if (preferences.recordingSoundsEnabled) preferences.recordingSoundPairing.title else "Chimes off"
        SettingsPage.Appearance -> preferences.themeMode.title
        SettingsPage.Permissions -> if (pasteOff) "Auto-paste off" else null
        SettingsPage.Clipboard, SettingsPage.Storage, SettingsPage.Privacy, SettingsPage.WhatsNew,
        SettingsPage.Licenses, SettingsPage.Developer, SettingsPage.Snippets, SettingsPage.MemoryAndProcessing -> null
    }
    Row(
        Modifier.fillMaxWidth()
            .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (unread) stateDescription = "New release notes" }
            .heightIn(min = 48.dp)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DrawerGlyph(page)
        val stack = LocalDensity.current.fontScale >= 1.25f
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            // Keep the destination name independently addressable even when the row names a second control.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                Text(page.title, style = style)
                page.drawerDetail?.let { Text(it, style = style) }
            }
            if (stack && value != null) DrawerValueLabel(value, pasteOff)
        }
        if (!stack && value != null) DrawerValueLabel(value, pasteOff, Modifier.widthIn(max = 102.dp))
        if (unread) Box(Modifier.size(9.dp).background(colors.primary, CircleShape))
    }
}

@Composable
private fun DrawerValueLabel(text: String, warning: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = if (warning) colors.onErrorContainer else colors.onSurfaceVariant,
        modifier = if (warning) modifier.background(colors.errorContainer, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 7.dp, vertical = 4.dp) else modifier,
    )
}

// Original 24-unit outlines shared with the approved phone mockup. The row already supplies the label.
@Composable
private fun DrawerGlyph(page: SettingsPage) {
    val data = when (page) {
        SettingsPage.FloatingButton -> "M14 3H7a4 4 0 0 0-4 4v10a4 4 0 0 0 4 4h10a4 4 0 0 0 4-4v-6M22 5a3.5 3.5 0 1 1-7 0 3.5 3.5 0 1 1 7 0ZM7 12h6m-6 4h9"
        SettingsPage.Microphone -> "M9 5a3 3 0 0 1 6 0v7a3 3 0 0 1-6 0ZM5 10v2a7 7 0 0 0 14 0v-2m-7 9v3"
        SettingsPage.Sounds -> "M3 9h4l5-5v16l-5-5H3Zm13-1q4 4 0 8m3-11q6 7 0 14"
        SettingsPage.Clipboard -> "M8 5H6a2 2 0 0 0-2 2v13q0 2 2 2h12q2 0 2-2V7q0-2-2-2h-2M8 4q0-2 2-2h4q2 0 2 2v2H8Zm0 7h8m-8 5h5"
        SettingsPage.Permissions -> "M12 2l8 3v6q0 7-8 11-8-4-8-11V5ZM8.5 12l2.5 2.5 5-5"
        SettingsPage.Storage -> "M3 14l2-9h14l2 9v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2ZM3 13h18M7 16.5h.3m3 0h.3"
        SettingsPage.Privacy -> "M7 10V7a5 5 0 0 1 10 0v3M6 10h12q2 0 2 2v7q0 2-2 2H6q-2 0-2-2v-7q0-2 2-2Zm6 5v2"
        SettingsPage.Appearance -> "M21 12a9 9 0 1 0-18 0 9 9 0 0 0 9 9q2 0 1-2t2-3h2q4 0 4-4ZM8 9h.3m4-2h.3m4 3h.3M7 14h.3"
        SettingsPage.WhatsNew -> "M3 10l15-6v15L3 14Zm3 6 2 5h3l-2-5M21 9v5"
        SettingsPage.Licenses -> "M6 3h9l5 5v13H4V3Zm8 0v6h6m-12 4h8m-8 4h6"
        SettingsPage.Developer -> "M8 7l-5 5 5 5M16 7l5 5-5 5M14 3l-4 18"
        SettingsPage.Snippets, SettingsPage.MemoryAndProcessing -> return
    }
    val path = remember(data) { PathParser().parsePathString(data).toPath() }
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(21.dp)) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
