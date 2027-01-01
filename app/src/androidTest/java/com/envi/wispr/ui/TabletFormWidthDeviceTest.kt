package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Large tablets should not stretch a form field across the whole available pane. */
class TabletFormWidthDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun wideFormsStayReadableAndShortPhoneWindowsKeepTheirWidth() {
        val width = AtomicInteger()
        val expected = AtomicInteger()
        val short = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            val pixels = LocalWindowInfo.current.containerSize
            val density = Density(if (short.value) pixels.height / 390f else minOf(pixels.width / 1600f, pixels.height / 1000f))
            CompositionLocalProvider(LocalDensity provides density) {
                MaterialTheme {
                    val compact = short.value
                    expected.set(with(density) {
                        if (compact) minOf(900.dp.roundToPx(), pixels.width - 2 * 20.dp.roundToPx())
                        else 560.dp.roundToPx()
                    })
                    AdaptiveSettings(first = {}) {
                        Box(Modifier.fillMaxWidth().height(48.dp).onSizeChanged { width.set(it.width) })
                    }
                }
            }
        }
        compose.runOnIdle { assertEquals(expected.get(), width.get()) }
        compose.runOnIdle { short.value = true }
        compose.runOnIdle { assertEquals(expected.get(), width.get()) }
    }
}
