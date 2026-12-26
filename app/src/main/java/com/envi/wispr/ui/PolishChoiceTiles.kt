package com.envi.wispr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp

internal val LocalChoiceTilesStacked = staticCompositionLocalOf { false }

/**
 * Shared responsive group for the three-option rung tiles: keeps a three-across row when labels fit at
 * standard scale, and stacks full-width tiles when `fontScale >= 1.35f` or slots are too narrow.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChoiceTileGroup(
    labels: List<String>,
    modifier: Modifier = Modifier,
    content: @Composable FlowRowScope.() -> Unit,
) {
    val density = LocalDensity.current
    val labelStyle = MaterialTheme.typography.labelLarge
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val horizontalGap = 9.dp
        val count = labels.size.coerceAtLeast(1)
        val slotWidthPx = with(density) { ((maxWidth - horizontalGap * (count - 1)) / count).toPx() }
        val horizontalPaddingPx = with(density) { 20.dp.toPx() }
        val widestLabelNeedPx = remember(labels, labelStyle, density.fontScale, density.density) {
            labels.maxOfOrNull { label ->
                textMeasurer.measure(label, style = labelStyle).size.width + horizontalPaddingPx
            } ?: 0f
        }
        val stacked = density.fontScale >= 1.35f || widestLabelNeedPx > slotWidthPx
        CompositionLocalProvider(LocalChoiceTilesStacked provides stacked) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (stacked) it else it.height(IntrinsicSize.Min) }
                    .selectableGroup(),
                maxItemsInEachRow = if (stacked) 1 else count,
                horizontalArrangement = Arrangement.spacedBy(horizontalGap),
                verticalArrangement = Arrangement.spacedBy(horizontalGap),
                content = content,
            )
        }
    }
}
