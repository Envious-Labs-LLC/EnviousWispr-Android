package com.envi.wispr.ui

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.envi.wispr.paste.BrandLips
import com.envi.wispr.paste.BrandPalette
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

internal val LocalReducedMotionOverride = compositionLocalOf<Boolean?> { null }

internal fun isAnimatorScaleZero(scale: Float): Boolean = scale == 0f

internal fun isReducedMotionEnabled(context: Context): Boolean =
    isAnimatorScaleZero(
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
    )

/** Observes the system "Remove animations" setting live so mounted surfaces start or stop in both directions. */
@Composable
internal fun onboardingReducedMotion(): Boolean {
    LocalReducedMotionOverride.current?.let { return it }
    val context = LocalContext.current
    var reduced by remember(context) { mutableStateOf(isReducedMotionEnabled(context)) }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced = isReducedMotionEnabled(context)
            }
        }
        runCatching { resolver.registerContentObserver(uri, false, observer) }
        reduced = isReducedMotionEnabled(context)
        onDispose { runCatching { resolver.unregisterContentObserver(observer) } }
    }
    return reduced
}

/** The approved brand geometry, animated only while this screen is visible. */
@Composable
internal fun OnboardingLips(modifier: Modifier = Modifier, energetic: Boolean = false) {
    val reduced = onboardingReducedMotion()
    val phase = remember { Animatable(0f) }
    val bounce = remember { Animatable(1f) }
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, reduced, energetic) {
        if (reduced) {
            phase.snapTo(0f)
            bounce.snapTo(1f)
        } else {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                phase.snapTo(0f)
                phase.animateTo(6.2832f, infiniteRepeatable(tween(if (energetic) 1800 else 3600, easing = LinearEasing), RepeatMode.Restart))
            }
        }
    }
    val colors = BrandPalette.RAINBOW.map { Color(it) }
    Canvas(modifier.semantics { contentDescription = "EnviousWispr lips" }.clickable {
        if (!reduced) scope.launch { bounce.animateTo(1.15f, tween(140)); bounce.animateTo(1f, tween(240)) }
    }) {
        val unit = minOf(size.width, size.height) / BrandLips.DRAWING_SIZE
        for (row in 0..1) for (i in 0 until BrandLips.BAR_COUNT) {
            val y = if (row == 0) BrandLips.UPPER_TOP[i] else BrandLips.LOWER_TOP[i]
            val height = if (row == 0) BrandLips.UPPER_HEIGHT[i] else BrandLips.LOWER_HEIGHT[i]
            val scale = if (reduced) 1f else (if (energetic) .35f + .8f * abs(sin(phase.value + i * .6f + row)) else 1f - .13f * abs(sin(phase.value + i * .2f))) * bounce.value
            val h = height * scale
            // Upper bars keep their bottom edge, lower bars their top, so no scale closes the gap.
            val top = y + if (row == 0) height - h else 0f
            val left = BrandLips.BAR_LEFT + i * BrandLips.BAR_STEP
            drawRoundRect(colors[if (row == 0) i else BrandLips.LOWER_COLOUR[i]], Offset(left * unit, top * unit), Size(BrandLips.BAR_WIDTH * unit, h * unit), CornerRadius(BrandLips.BAR_RADIUS * unit))
        }
    }
}
