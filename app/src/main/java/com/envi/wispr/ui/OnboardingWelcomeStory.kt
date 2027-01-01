package com.envi.wispr.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.envi.wispr.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.atomic.*
import kotlin.math.roundToInt

private data class WelcomeScene(val video: Int, val poster: String, val title: String, val copy: String)
private val welcomeScenes = listOf(
    WelcomeScene(R.raw.onboarding_on_device, "on_device.png", "On your device. On your terms.", "Your voice stays with you."),
    WelcomeScene(R.raw.onboarding_offline, "offline.png", "Offline. Still ready.", "No Wi-Fi? Your words still flow."),
    WelcomeScene(R.raw.onboarding_polished, "polished.png", "Say it. Send it.", "Keep moving. We’ll tidy your words."),
    WelcomeScene(R.raw.onboarding_free, "free.png", "Free. Private. Yours.", "No account. No subscription."),
)

/** Computes the largest power-of-two [BitmapFactory.Options.inSampleSize] that covers [reqWidth] × [reqHeight]. */
internal fun calculatePosterInSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    reqWidth: Int,
    reqHeight: Int,
): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
    var inSampleSize = 1
    if (srcHeight > reqHeight || srcWidth > reqWidth) {
        val halfHeight = srcHeight / 2
        val halfWidth = srcWidth / 2
        while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
            inSampleSize *= 2
        }
    }
    return inSampleSize
}

/**
 * Decodes an opaque welcome poster in [Bitmap.Config.RGB_565] downsampled to [reqWidth] × [reqHeight]
 * using two passes so oversized PNGs never allocate full ARGB_8888 buffers.
 */
internal fun decodeWelcomePoster(
    openStream: () -> InputStream,
    reqWidth: Int,
    reqHeight: Int,
    isDecodeActive: () -> Boolean = { true },
    decodeStream: (InputStream, BitmapFactory.Options) -> Bitmap? = { s, o -> BitmapFactory.decodeStream(s, null, o) },
): Bitmap? {
    if (reqWidth <= 0 || reqHeight <= 0 || !isDecodeActive()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openStream().use { if (!isDecodeActive()) return null; decodeStream(it, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || !isDecodeActive()) return null
    val sampleSize = calculatePosterInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
    val options = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    return openStream().use { if (!isDecodeActive()) null else decodeStream(it, options) }
}

/**
 * Holds the active welcome poster [Bitmap] outside Compose snapshot state and [androidx.compose.ui.graphics.painter.BitmapPainter]
 * slots so [clear] drops the sole Java reference synchronously on `ON_STOP`.
 */
internal class ClearablePosterHolder {
    private val bitmapRef = AtomicReference<Bitmap?>(null)
    var posterVersion by mutableIntStateOf(0)
        private set

    fun snapshot(): Bitmap? = bitmapRef.get()

    fun set(bitmap: Bitmap?) {
        bitmapRef.set(bitmap)
        posterVersion++
    }

    fun clear() {
        val prev = bitmapRef.getAndSet(null)
        if (prev != null) {
            posterVersion++
        }
    }
}

internal class WelcomeStoryState(val slide: MutableIntState, val pause: MutableState<Boolean?>)

@Composable
internal fun rememberWelcomeStoryState(): WelcomeStoryState {
    val slide = rememberSaveable { mutableIntStateOf(0) }
    val pause = rememberSaveable { mutableStateOf<Boolean?>(null) }
    return remember(slide, pause) { WelcomeStoryState(slide, pause) }
}

@Composable
internal fun OnboardingWelcomeStory(
    surface: Color, foreground: Color, muted: Color, accent: Color,
    state: WelcomeStoryState = rememberWelcomeStoryState(),
) {
    val posterHolder = remember { ClearablePosterHolder() }
    OnboardingWelcomeStoryContent(surface, foreground, muted, accent, posterHolder, state = state, onHost = {})
}

@Composable
internal fun OnboardingWelcomeStoryContent(
    surface: Color,
    foreground: Color,
    muted: Color,
    accent: Color,
    posterHolder: ClearablePosterHolder,
    openPosterAsset: (Context, String) -> InputStream = { ctx, path -> ctx.assets.open(path) },
    decodePosterStream: (InputStream, BitmapFactory.Options) -> Bitmap? = { s, o -> BitmapFactory.decodeStream(s, null, o) },
    onPosterDecodeSettled: () -> Unit = {},
    prepareMedia: (MediaPlayer, Context, Int, () -> Unit) -> Unit = { player, appContext, videoRes, onPrepared ->
        player.setOnPreparedListener { onPrepared() }
        player.setDataSource(appContext, Uri.parse("android.resource://${appContext.packageName}/$videoRes"))
        player.prepareAsync()
    },
    state: WelcomeStoryState = rememberWelcomeStoryState(),
    onHost: (WelcomeVideoHost) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val overrideReduced = LocalReducedMotionOverride.current
    val overrideReducedRef = remember { AtomicReference(overrideReduced) }
    overrideReducedRef.set(overrideReduced)
    val reduced = onboardingReducedMotion()
    val overrideTouchExploration = LocalTouchExplorationOverride.current
    val overrideTouchExplorationRef = remember { AtomicReference(overrideTouchExploration) }
    overrideTouchExplorationRef.set(overrideTouchExploration)
    val touchExploration = onboardingTouchExplorationEnabled()
    var index by state.slide
    // A pause survives rotation. Re-evaluate an explicit Play if accessibility changed meanwhile.
    var manualPause by state.pause
    val manualPauseRef = remember { AtomicReference(manualPause?.takeIf { it || !(reduced || touchExploration) }) }
    val lastReducedRef = remember { AtomicBoolean(reduced) }
    val lastTouchExplorationRef = remember { AtomicBoolean(touchExploration) }
    val pendingManualClearRef = remember { AtomicBoolean(false) }
    var host by remember { mutableStateOf<WelcomeVideoHost?>(null) }
    fun syncLiveReducedState(updateComposeState: Boolean): Pair<Boolean, Boolean> {
        val liveReduced = overrideReducedRef.get() ?: isReducedMotionEnabled(context)
        val liveTouchExploration = overrideTouchExplorationRef.get() ?: isTouchExplorationEnabled(context)
        val prevReduced = lastReducedRef.getAndSet(liveReduced)
        val prevTouchExploration = lastTouchExplorationRef.getAndSet(liveTouchExploration)
        if (newlyEnabledAccessibilityPause(
                wasReduced = prevReduced,
                nowReduced = liveReduced,
                wasTouchExploration = prevTouchExploration,
                nowTouchExploration = liveTouchExploration,
            ) && manualPauseRef.get() != true
        ) {
            manualPauseRef.set(null)
            pendingManualClearRef.set(true)
        }
        if (updateComposeState && pendingManualClearRef.getAndSet(false)) {
            manualPause = null
        }
        host?.let {
            it.animate = !liveReduced
            it.explicitPause = manualPauseRef.get() == true
        }
        return liveReduced to (manualPauseRef.get() ?: (liveReduced || liveTouchExploration))
    }
    val paused = manualPause?.let { manualPauseRef.get() } ?: (reduced || touchExploration)
    var foregrounded by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    val foregroundedRef = remember { AtomicBoolean(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var foregroundGeneration by remember { mutableIntStateOf(0) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val posterJobRef = remember { AtomicReference<Job?>(null) }
    LaunchedEffect(reduced, touchExploration) {
        val (_, effectivePaused) = syncLiveReducedState(updateComposeState = true)
        host?.updatePlayback(foregrounded = foregrounded, paused = effectivePaused)
    }
    LaunchedEffect(index, foregrounded, foregroundGeneration, containerSize) {
        posterJobRef.getAndSet(null)?.cancel()
        if (!foregrounded || containerSize.width <= 0 || containerSize.height <= 0) {
            posterHolder.clear()
            return@LaunchedEffect
        }
        val currentJob = coroutineContext[Job]
        posterJobRef.set(currentJob)
        val posterPath = "onboarding/${welcomeScenes[index].poster}"
        val decoded = withContext(Dispatchers.IO) {
            try {
                runCatching {
                    decodeWelcomePoster(
                        openStream = { openPosterAsset(context, posterPath) },
                        reqWidth = containerSize.width,
                        reqHeight = containerSize.height,
                        isDecodeActive = { foregroundedRef.get() && isActive && posterJobRef.get() === currentJob },
                        decodeStream = decodePosterStream,
                    )
                }.getOrNull()
            } finally {
                onPosterDecodeSettled()
            }
        }
        withContext(Dispatchers.Main.immediate) {
            if (foregrounded && isActive && posterJobRef.get() === currentJob) {
                posterHolder.set(decoded)
            }
        }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    foregroundedRef.set(true)
                    foregrounded = true
                    foregroundGeneration++
                    val (_, currentPaused) = syncLiveReducedState(updateComposeState = true)
                    host?.updatePlayback(foregrounded = true, paused = currentPaused)
                }
                Lifecycle.Event.ON_STOP -> {
                    foregroundedRef.set(false)
                    foregrounded = false
                    posterJobRef.getAndSet(null)?.cancel()
                    posterHolder.clear()
                    val (_, currentPaused) = syncLiveReducedState(updateComposeState = true)
                    host?.updatePlayback(foregrounded = false, paused = currentPaused)
                }
                Lifecycle.Event.ON_CREATE,
                Lifecycle.Event.ON_RESUME,
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_DESTROY,
                Lifecycle.Event.ON_ANY -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            foregroundedRef.set(false)
            posterJobRef.getAndSet(null)?.cancel()
            posterHolder.clear()
            host?.release()
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .onSizeChanged { containerSize = it },
        ) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .testTag("onboarding_welcome_poster_canvas")
                    .semantics { contentDescription = welcomeScenes[index].title },
            ) {
                if (posterHolder.posterVersion < 0) return@Canvas
                val cw = size.width
                val ch = size.height
                if (cw <= 0f || ch <= 0f) return@Canvas
                val poster = posterHolder.snapshot()
                if (poster == null) {
                    // Draw a zero-bitmap brand card while the poster decodes asynchronously after ON_START.
                    val corner = 12.dp.toPx()
                    drawRoundRect(
                        color = muted.copy(alpha = 0.08f),
                        cornerRadius = CornerRadius(corner, corner),
                    )
                    drawRoundRect(
                        color = muted.copy(alpha = 0.25f),
                        cornerRadius = CornerRadius(corner, corner),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                    val barW = 6.dp.toPx()
                    val gapW = 5.dp.toPx()
                    val heights = floatArrayOf(0.20f, 0.34f, 0.48f, 0.34f, 0.20f)
                    val totalW = heights.size * barW + (heights.size - 1) * gapW
                    val startX = (cw - totalW) / 2f
                    heights.forEachIndexed { idx, frac ->
                        val barH = ch * frac
                        val bx = startX + idx * (barW + gapW)
                        drawRoundRect(
                            color = if (idx == 2) accent else accent.copy(alpha = 0.55f),
                            topLeft = Offset(bx, (ch - barH) / 2f),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                        )
                    }
                    return@Canvas
                }
                if (poster.width <= 0 || poster.height <= 0) return@Canvas
                val scale = maxOf(cw / poster.width, ch / poster.height)
                val dstW = (poster.width * scale).roundToInt().coerceAtLeast(1)
                val dstH = (poster.height * scale).roundToInt().coerceAtLeast(1)
                val dx = ((cw - dstW) / 2f).roundToInt()
                val dy = ((ch - dstH) / 2f).roundToInt()
                drawImage(
                    image = poster.asImageBitmap(),
                    dstOffset = IntOffset(dx, dy),
                    dstSize = IntSize(dstW, dstH),
                )
            }
            AndroidView(
                factory = {
                    val (liveReduced, initialPaused) = syncLiveReducedState(updateComposeState = false)
                    WelcomeVideoHost(
                        it,
                        !liveReduced,
                        initialIndex = index,
                        prepareMedia = prepareMedia,
                    ) { scene -> index = scene }.also { created ->
                        created.explicitPause = manualPauseRef.get() == true
                        host = created
                        onHost(created)
                        created.updatePlayback(foregrounded = foregrounded, paused = initialPaused)
                    }
                },
                update = {
                    // Read Compose `paused`, `reduced`, and `touchExploration` so AndroidView.update re-runs
                    // on snapshot changes, while querying live state so stale snapshot refs cannot overwrite ON_START or Pause.
                    @Suppress("UNUSED_VARIABLE")
                    val snapshotPaused = paused
                    @Suppress("UNUSED_VARIABLE")
                    val snapshotReduced = reduced
                    @Suppress("UNUSED_VARIABLE")
                    val snapshotTouchExploration = touchExploration
                    val (_, effectivePaused) = syncLiveReducedState(updateComposeState = false)
                    it.updatePlayback(foregrounded = foregrounded, paused = effectivePaused)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(welcomeScenes[index].title, color = foreground, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 18.dp), fontSize = 16.sp)
        Text(welcomeScenes[index].copy, color = muted, textAlign = TextAlign.Center, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.Center,
            verticalArrangement = Arrangement.Center,
        ) {
            welcomeScenes.indices.forEach { scene ->
                val isSelected = index == scene
                val slideDescription = "Slide ${scene + 1} of ${welcomeScenes.size}: ${welcomeScenes[scene].title}"
                TextButton(
                    onClick = { index = scene; host?.select(scene) },
                    contentPadding = PaddingValues(4.dp),
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics {
                            contentDescription = slideDescription
                            selected = isSelected
                        },
                ) {
                    Text(
                        if (isSelected) "●" else "○",
                        color = accent,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
            TextButton(
                onClick = {
                    syncLiveReducedState(updateComposeState = false)
                    val nextManual = !paused
                    pendingManualClearRef.set(false)
                    manualPauseRef.set(nextManual)
                    manualPause = nextManual
                    host?.explicitPause = nextManual
                    host?.updatePlayback(foregrounded = foregrounded, paused = nextManual)
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(if (paused) "Play" else "Pause", color = accent, fontSize = 12.sp) }
        }
    }
}

/** Two textures retain the outgoing frame until the next clip has actually rendered. */
internal class WelcomeVideoHost(
    private val hostContext: Context,
    var animate: Boolean,
    var explicitPause: Boolean = false,
    initialIndex: Int = 0,
    private val prepareMedia: (MediaPlayer, Context, Int, () -> Unit) -> Unit = { player, appContext, videoRes, onPrepared ->
        player.setOnPreparedListener { onPrepared() }
        player.setDataSource(appContext, Uri.parse("android.resource://${appContext.packageName}/$videoRes"))
        player.prepareAsync()
    },
    private val onScene: (Int) -> Unit,
) : FrameLayout(hostContext) {
    internal data class Clip(
        val view: TextureView,
        var player: MediaPlayer? = null,
        var surface: Surface? = null,
        var prepared: Boolean = false,
        var started: Boolean = false,
        var seekCompleted: Boolean = false,
        var seekCompletedPositionMs: Int = -1,
        var pauseOnFirstFrame: Boolean = false,
        var preSeekTimestampNs: Long = 0L,
        var seekTargetMs: Int = 0,
        var fallbackSeekRetried: Boolean = false,
        var decodedFrameReady: Boolean = false,
        var postFrameCheckScheduled: Boolean = false,
        var firstFrameRendered: Boolean = false,
        @Volatile var retired: Boolean = false,
        val retiredLatch: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(1),
        var surfaceListener: TextureView.SurfaceTextureListener? = null,
    )

    internal var current: Clip? = null
        private set
    internal var outgoing: Clip? = null
        private set
    internal var index = initialIndex.coerceIn(0, welcomeScenes.lastIndex)
        private set
    internal var activeForeground = false
        private set
    internal var playing = false
        private set
    internal var ended = false
        private set
    internal var released = false
        private set
    internal var failed = false
        private set
    internal var savedPositionMs = 0
        private set
    private var restorePausedClipOnForeground = false
    private var requestedPaused = !animate

    fun updatePlayback(foregrounded: Boolean, paused: Boolean) {
        if (released) return
        activeForeground = foregrounded
        requestedPaused = paused
        if (!foregrounded) {
            val active = current
            if (active != null) {
                restorePausedClipOnForeground = animate || explicitPause
                if (active.prepared) {
                    savedPositionMs = runCatching { active.player?.currentPosition ?: 0 }
                        .getOrDefault(0)
                        .coerceAtLeast(0)
                }
            }
            playing = false
            releaseClips()
            return
        }
        playing = !paused
        if (failed) return
        val active = current
        if (!playing) {
            if (active == null) {
                if (restorePausedClipOnForeground && (animate || explicitPause)) {
                    selectInternal(index, resetPosition = false)
                }
            } else if (!ended) {
                if (!active.decodedFrameReady && !active.firstFrameRendered) {
                    // Preserve the one-frame reveal pipeline if Pause arrives mid-restore before the first frame arrives.
                    active.pauseOnFirstFrame = true
                    if (active.prepared && !active.seekCompleted && active.started) {
                        runCatching { active.player?.pause() }
                        active.started = false
                    } else if (active.prepared && active.seekCompleted && !active.started) {
                        runCatching {
                            active.player?.start()
                            active.started = true
                        }
                    }
                } else if (active.started && !active.pauseOnFirstFrame) {
                    runCatching { active.player?.pause() }
                }
            }
            return
        }
        restorePausedClipOnForeground = false
        if (active == null || ended) {
            selectInternal(if (ended) (index + 1) % welcomeScenes.size else index, resetPosition = ended)
        } else if (active.prepared) {
            active.pauseOnFirstFrame = false
            runCatching {
                active.player?.start()
                active.started = true
            }
        }
    }

    fun select(scene: Int) {
        if (released || !activeForeground) return
        if (!animate && requestedPaused) {
            restorePausedClipOnForeground = false
            savedPositionMs = 0
            failed = false
            ended = false
            index = scene
            onScene(scene)
            releaseClips()
            return
        }
        playing = !requestedPaused
        selectInternal(scene, resetPosition = true)
    }

    private fun selectInternal(scene: Int, resetPosition: Boolean) {
        if (released || !activeForeground) return
        restorePausedClipOnForeground = false
        if (resetPosition) {
            savedPositionMs = 0
        }
        failed = false
        index = scene
        onScene(scene)
        ended = false
        val previousOutgoing = outgoing
        outgoing = current
        current = null
        releaseClip(previousOutgoing)
        outgoing?.player?.let { runCatching { it.pause() } }
        val clip = Clip(TextureView(hostContext).apply { alpha = HIDDEN_TEXTURE_ALPHA })
        current = clip
        val listener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                onClipSurfaceAvailable(clip, scene, texture)
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                onClipSurfaceUpdated(clip, texture.timestamp)
            }
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean = onClipSurfaceDestroyed(clip)
        }
        clip.surfaceListener = listener
        clip.view.surfaceTextureListener = listener
        addView(clip.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    internal fun onClipSurfaceAvailable(clip: Clip, scene: Int, texture: SurfaceTexture) {
        if (released || clip.retired || !activeForeground || (current !== clip && outgoing !== clip)) return
        if (current !== clip) return
        clip.prepared = false
        val surface = Surface(texture)
        clip.surface = surface
        val player = MediaPlayer()
        clip.player = player
        player.setSurface(surface)
        player.setVolume(0f, 0f)
        player.setOnInfoListener { _, what, _ ->
            onClipInfo(clip, player, what)
            false
        }
        player.setOnCompletionListener { onClipCompletion(clip, player) }
        player.setOnErrorListener { _, _, _ -> onClipError(clip, player) }
        runCatching {
            prepareMedia(player, hostContext, welcomeScenes[scene].video) {
                onClipPrepared(clip, player)
            }
        }.onFailure {
            failCurrentClip(clip)
        }
    }

    internal fun onClipPrepared(clip: Clip, expectedPlayer: MediaPlayer) {
        if (released || clip.retired || !activeForeground || current !== clip || clip.player !== expectedPlayer) return
        clip.prepared = true
        val resumeAtMs = savedPositionMs
        savedPositionMs = 0
        val seekTargetMs = if (resumeAtMs > 0) resumeAtMs else if (!playing) 1 else 0
        clip.preSeekTimestampNs = clip.view.surfaceTexture?.timestamp ?: 0L
        clip.seekTargetMs = seekTargetMs
        clip.fallbackSeekRetried = false
        clip.decodedFrameReady = false
        clip.postFrameCheckScheduled = false
        clip.pauseOnFirstFrame = !playing
        clip.seekCompleted = seekTargetMs <= 0
        if (seekTargetMs > 0) {
            if (!playing) {
                // Keep alpha strictly > 0f (< 0.5/255) so HWUI runs TextureView.draw()/updateTexImage() while remaining invisible over the poster.
                clip.view.alpha = HIDDEN_TEXTURE_ALPHA
            }
            expectedPlayer.setOnSeekCompleteListener {
                onClipSeekComplete(clip, expectedPlayer)
            }
            val mode = if (resumeAtMs > 0) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_PREVIOUS_SYNC
            runCatching { expectedPlayer.seekTo(seekTargetMs.toLong(), mode) }
        }
        if (playing) {
            runCatching {
                expectedPlayer.start()
                clip.started = true
            }
        }
    }

    internal fun onClipSeekComplete(clip: Clip, expectedPlayer: MediaPlayer) {
        if (released || clip.retired || !activeForeground || current !== clip || clip.player !== expectedPlayer) return
        clip.seekCompleted = true
        clip.seekCompletedPositionMs = runCatching { expectedPlayer.currentPosition }.getOrDefault(-1)
        if (!playing && !clip.decodedFrameReady && clip.pauseOnFirstFrame && !clip.started) {
            // NuPlayer does not decode a frame on seekTo() before start() for video-only clips; prime until the first frame renders.
            runCatching {
                expectedPlayer.start()
                clip.started = true
            }
        } else {
            tryRevealClip(clip, expectedPlayer)
        }
    }

    internal fun onClipSurfaceUpdated(clip: Clip, frameTimestampNs: Long) {
        if (released || clip.retired || !activeForeground || current !== clip || !clip.prepared) return
        val player = clip.player ?: return
        if (isChangedVideoTimestamp(clip, frameTimestampNs)) {
            clip.decodedFrameReady = true
            pausePrimedClipIfNeeded(clip, player)
            tryRevealClip(clip, player)
        } else if (!clip.postFrameCheckScheduled) {
            schedulePostFrameCheck(clip, player)
        }
    }

    internal fun onClipInfo(clip: Clip, expectedPlayer: MediaPlayer, what: Int) {
        if (released || clip.retired || !activeForeground || current !== clip || clip.player !== expectedPlayer) return
        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            val ts = clip.view.surfaceTexture?.timestamp ?: 0L
            if (isChangedVideoTimestamp(clip, ts)) {
                clip.decodedFrameReady = true
                pausePrimedClipIfNeeded(clip, expectedPlayer)
                tryRevealClip(clip, expectedPlayer)
            } else if (!clip.postFrameCheckScheduled) {
                schedulePostFrameCheck(clip, expectedPlayer)
            }
        }
    }

    private fun isChangedVideoTimestamp(clip: Clip, timestampNs: Long): Boolean =
        timestampNs > 0L && timestampNs != clip.preSeekTimestampNs

    private fun pausePrimedClipIfNeeded(clip: Clip, expectedPlayer: MediaPlayer) {
        if (clip.pauseOnFirstFrame && !playing) {
            clip.pauseOnFirstFrame = false
            if (clip.started) {
                runCatching { expectedPlayer.pause() }
            }
        }
    }

    private fun schedulePostFrameCheck(clip: Clip, expectedPlayer: MediaPlayer) {
        clip.postFrameCheckScheduled = true
        clip.view.postOnAnimation {
            clip.postFrameCheckScheduled = false
            if (released || clip.retired || !activeForeground || current !== clip || !clip.prepared || clip.player !== expectedPlayer) {
                return@postOnAnimation
            }
            val postTs = clip.view.surfaceTexture?.timestamp ?: 0L
            if (isChangedVideoTimestamp(clip, postTs)) {
                clip.decodedFrameReady = true
                pausePrimedClipIfNeeded(clip, expectedPlayer)
                tryRevealClip(clip, expectedPlayer)
            }
        }
    }

    private fun tryRevealClip(clip: Clip, expectedPlayer: MediaPlayer) {
        if (released || clip.retired || !activeForeground || current !== clip || clip.player !== expectedPlayer || clip.firstFrameRendered) {
            return
        }
        if (!clip.seekCompleted || !clip.decodedFrameReady) return
        clip.firstFrameRendered = true
        val animator = clip.view.animate()
        if (animator != null) {
            animator.alpha(1f).setDuration(if (animate) 650 else 0).withEndAction {
                if (!released && !clip.retired && current === clip && clip.player === expectedPlayer) {
                    val oldOutgoing = outgoing
                    outgoing = null
                    releaseClip(oldOutgoing)
                }
            }.start()
        } else {
            clip.view.alpha = 1f
            val oldOutgoing = outgoing
            outgoing = null
            releaseClip(oldOutgoing)
        }
    }

    internal fun onClipCompletion(clip: Clip, expectedPlayer: MediaPlayer) {
        if (released || clip.retired || !activeForeground || current !== clip || clip.player !== expectedPlayer) return
        clip.started = false
        if (!playing && !clip.firstFrameRendered && !clip.fallbackSeekRetried) {
            // A pause saved near the clip's end can seek past the last video frame; step back to the previous sync frame.
            clip.fallbackSeekRetried = true
            val durationMs = runCatching { expectedPlayer.duration }.getOrDefault(0).coerceAtLeast(0)
            val baseMs = if (clip.seekTargetMs > 0) clip.seekTargetMs else durationMs
            val fallbackTargetMs = (baseMs - END_FRAME_RETRY_OFFSET_MS).coerceAtLeast(0)
            clip.seekTargetMs = fallbackTargetMs
            clip.seekCompleted = false
            clip.decodedFrameReady = false
            clip.pauseOnFirstFrame = true
            clip.preSeekTimestampNs = clip.view.surfaceTexture?.timestamp ?: 0L
            expectedPlayer.setOnSeekCompleteListener {
                onClipSeekComplete(clip, expectedPlayer)
            }
            // Use SEEK_CLOSEST just ahead of EOF instead of SEEK_PREVIOUS_SYNC so single-keyframe clips do not rewind to 0 ms.
            runCatching { expectedPlayer.seekTo(fallbackTargetMs.toLong(), MediaPlayer.SEEK_CLOSEST) }
                .onFailure { ended = true }
            return
        }
        ended = true
        if (playing) {
            select((index + 1) % welcomeScenes.size)
        }
    }

    internal fun onClipError(clip: Clip, expectedPlayer: MediaPlayer): Boolean {
        if (released || clip.retired || current !== clip || clip.player !== expectedPlayer) return true
        failCurrentClip(clip)
        return true
    }

    internal fun onClipSurfaceDestroyed(clip: Clip): Boolean {
        if (current === clip) current = null
        if (outgoing === clip) outgoing = null
        // Android calls onSurfaceTextureDestroyed while detaching the TextureView; defer removeView until detach returns.
        releaseClip(clip, detachView = false)
        post {
            if (clip.retired && clip.view.parent === this) {
                removeView(clip.view)
            }
        }
        return true
    }

    private fun failCurrentClip(clip: Clip) {
        val out = outgoing
        if (current === clip) current = null
        outgoing = null
        playing = false
        failed = true
        releaseClip(clip)
        releaseClip(out)
    }

    private fun releaseClips() {
        val cur = current
        val out = outgoing
        current = null
        outgoing = null
        releaseClip(cur)
        releaseClip(out)
        removeAllViews()
    }

    private fun releaseClip(clip: Clip?, detachView: Boolean = true) {
        if (clip == null || clip.retired) return
        clip.retired = true
        clip.retiredLatch.countDown()
        val wasStarted = clip.started
        clip.prepared = false
        clip.started = false
        clip.view.animate()?.cancel()
        clip.view.surfaceTextureListener = null
        clip.surfaceListener = null
        clip.player?.let { player ->
            if (wasStarted) runCatching { player.stop() }
            runCatching { player.release() }
        }
        clip.player = null
        clip.surface?.let { runCatching { it.release() } }
        clip.surface = null
        if (detachView) {
            removeView(clip.view)
        }
    }

    fun release() {
        if (released) return
        released = true
        restorePausedClipOnForeground = false
        savedPositionMs = 0
        activeForeground = false
        playing = false
        releaseClips()
    }

    private companion object {
        const val HIDDEN_TEXTURE_ALPHA = 0.002f
        const val END_FRAME_RETRY_OFFSET_MS = 150
    }
}
