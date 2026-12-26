package com.envi.wispr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
 * Scope for [ChoiceTileGroup]: in horizontal mode [weight] delegates to [RowScope.weight] for equal
 * slots; in stacked vertical mode each tile spans the full width instead of taking a vertical weight.
 */
internal interface ChoiceTileScope {
    fun Modifier.weight(weight: Float, fill: Boolean = true): Modifier
}

private class RowChoiceTileScope(private val rowScope: RowScope) : ChoiceTileScope {
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier =
        with(rowScope) { this@weight.weight(weight, fill) }
}

private object StackedChoiceTileScope : ChoiceTileScope {
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = fillMaxWidth()
}

/**
 * Shared responsive group for the three-option rung tiles: keeps a three-across [Row] when labels fit at
 * standard scale, and stacks full-width tiles in a [Column] when `fontScale >= 1.35f` or slots are too narrow.
 */
@Composable
internal fun ChoiceTileGroup(
    labels: List<String>,
    modifier: Modifier = Modifier,
    content: @Composable ChoiceTileScope.() -> Unit,
) {
    val density = LocalDensity.current
    val labelStyle = MaterialTheme.typography.labelLarge
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val horizontalGap = 9.dp
        val count = labels.size.coerceAtLeast(1)
        val slotWidthPx = with(density) { ((maxWidth - horizontalGap * (count - 1)) / count).toPx() }
        val horizontalPaddingPx = with(density) { 20.dp.toPx() }
        val widestLabelNeedPx = remember(labels, labelStyle, density, textMeasurer) {
            labels.maxOfOrNull { label ->
                textMeasurer.measure(label, style = labelStyle).size.width + horizontalPaddingPx
            } ?: 0f
        }
        val stacked = density.fontScale >= 1.35f || widestLabelNeedPx > slotWidthPx
        CompositionLocalProvider(LocalChoiceTilesStacked provides stacked) {
            if (stacked) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(horizontalGap),
                ) {
                    StackedChoiceTileScope.content()
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(horizontalGap),
                ) {
                    val scope = remember(this) { RowChoiceTileScope(this) }
                    scope.content()
                }
            }
        }
    }
}
