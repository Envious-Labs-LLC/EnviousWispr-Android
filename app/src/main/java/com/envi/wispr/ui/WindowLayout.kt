package com.envi.wispr.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo

/** The whole app window before the keyboard or a pane consumes space. */
internal enum class WindowLayout(val railWidth: Int, val paired: Boolean) {
    Compact(0, false),
    Rail(80, false),
    Paired(80, true),
    Expanded(208, true),
}

internal fun windowLayout(width: Int, height: Int, fontScale: Float): WindowLayout = when {
    width < 600 || height < 480 -> WindowLayout.Compact
    width < 840 -> WindowLayout.Rail
    width >= 1200 && fontScale < 1.5f -> WindowLayout.Expanded
    else -> WindowLayout.Paired
}

@Composable
internal fun currentWindowLayout(): WindowLayout {
    val pixels = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) {
        windowLayout(pixels.width.toDp().value.toInt(), pixels.height.toDp().value.toInt(), fontScale)
    }
}
