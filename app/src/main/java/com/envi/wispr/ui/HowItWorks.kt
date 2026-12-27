package com.envi.wispr.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.PowerManager
import android.view.Surface
import android.view.TextureView
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.envi.wispr.R
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.shortcuts.RecordingOverlayState
import com.envi.wispr.ui.theme.brandButtonColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val HOW_IT_WORKS_TITLE = "How it works"

/** Words the app draws over a film from [atMs] on. They are never in the film, so they stay sharp, translatable and readable aloud. */
internal data class FilmCaption(val atMs: Int, val text: String)

internal data class FilmCard(
    val title: String,
    val line: String,
    @param:RawRes val film: Int,
    @param:DrawableRes val still: Int,
    /** What the film shows, for a screen reader. */
    val description: String,
    val captions: List<FilmCaption>,
) {
    fun captionAt(positionMs: Int): String = (captions.lastOrNull { positionMs >= it.atMs } ?: captions.first()).text

    /** What a screen reader says for the film. With [captionsShown] as text below it, they are not said twice. */
    fun spoken(captionsShown: Boolean): String = (listOf(description) + if (captionsShown) emptyList() else captions.map { it.text }).joinToString(" ")
}

/** The six "How it works" cards (#644 plan §3.7). [engine] is the one in use, so the language count is true for this phone. */
internal fun howItWorksCards(engine: SpeechEngine): List<FilmCard> = listOf(
    FilmCard(
        "Works offline", "No signal? Keep talking.", R.raw.how_offline, R.drawable.how_offline,
        "A woman on a subway train talks to her phone. With no internet, her words appear in the message box.",
        listOf(FilmCaption(0, "On the train. No internet."), FilmCaption(3_400, "Just talk. It still hears you."), FilmCaption(6_100, "Your phone tidies it up."), FilmCaption(7_300, "Your message is ready.")),
    ),
    FilmCard(
        "Automatic languages", "Switch languages. It keeps up.", R.raw.how_languages, R.drawable.how_languages,
        "A man at a night market replies to his mum in Spanish, then to his work team in English, without changing any setting.",
        listOf(
            FilmCaption(0, "Speak more than one language? No problem."),
            FilmCaption(3_000, "Supports ${SpeechEngineCopy.languages(engine).size} languages, including Spanish."),
            FilmCaption(5_400, "Automatically detects and chooses the right language."),
            FilmCaption(7_600, "Even if you do back-to-back dictations."),
        ),
    ),
    FilmCard(
        "Text cleanup", "Say it messy. Cleanup and AI Polish tidy it.", R.raw.how_cleanup, R.drawable.how_cleanup,
        "A dad holding a toddler dictates a grocery list. She spills the milk, he changes his mind, and a clean list appears in the message box.",
        listOf(
            FilmCaption(0, "“…a bundle of bananas and a jug of milk…”"), FilmCaption(2_700, "“Ugh, never mind… make that two jugs of milk.”"),
            FilmCaption(5_800, "Even if you mess up while you’re speaking…"), FilmCaption(8_800, "EnviousWispr will capture it perfectly."),
            FilmCaption(10_800, "Lists, self-corrections, no problem!"),
        ),
    ),
    FilmCard(
        "Casual mode", "Off the clock? Drop the final full stop.", R.raw.how_casual, R.drawable.how_casual,
        "A woman dictates a work message ending in a full stop. Her friend thinks the same full stop looks angry, so she turns on Casual mode and the next message has none.",
        listOf(
            FilmCaption(0, "“I’ll send the report tomorrow.”"), FilmCaption(2_580, "At work, a full stop looks professional."),
            FilmCaption(5_580, "To your best friend? It looks angry."), FilmCaption(8_830, "Oops."),
            FilmCaption(10_620, "Turn on Casual mode."), FilmCaption(12_830, "No full stop. No drama."),
        ),
    ),
    FilmCard(
        "English preference", "American or British. You choose.", R.raw.how_english, R.drawable.how_english,
        "A view over rainy London flies down to an older man dictating a reply. American spelling appears, he switches English preference to British, the spelling is corrected and he gives a thumbs up.",
        listOf(
            FilmCaption(0, "Built for our British users."), FilmCaption(3_200, "“Grey skies again, my favourite colour.”"),
            FilmCaption(5_290, "Tired of apps that only do American spelling?"), FilmCaption(8_200, "Worry no longer."),
            FilmCaption(9_870, "Full British support."), FilmCaption(11_790, "The best experience for our British users."), FilmCaption(14_910, "Spot on!"),
        ),
    ),
    FilmCard(
        "Smart formatting", "12+ types of formatting. Just say it.", R.raw.how_formatting, R.drawable.how_formatting,
        "A man with concert tickets dictates a message. First the time, price, email and emoji are spelled out in words, then EnviousWispr writes 7:30 PM, \$45, an email address and a party popper.",
        listOf(
            FilmCaption(0, "“Doors open at seven thirty p.m…”"), FilmCaption(2_500, "Tired of messages like this?"), FilmCaption(5_420, "Yikes."),
            FilmCaption(7_000, "12+ types of formatting supported."), FilmCaption(11_290, "Just say it. We’ll format it."),
        ),
    ),
)

/** Films never compete with a take, and never run when the user asked the phone for less (#644 plan §3.7). */
internal fun filmsMayPlay(foreground: Boolean, takeActive: Boolean, batterySaver: Boolean, reducedMotion: Boolean): Boolean =
    foreground && !takeActive && !batterySaver && !reducedMotion

/** Six cards to flip or swipe through. Only the settled card holds a player. */
@Composable
internal fun HowItWorksCards(engine: SpeechEngine, onDismiss: () -> Unit) {
    val cards = remember(engine) { howItWorksCards(engine) }
    val reduced = onboardingReducedMotion()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val take by RecordingOverlayState.snapshots.collectAsStateWithLifecycle()
    val mayPlay = filmsMayPlay(
        foreground = lifecycle.isAtLeast(Lifecycle.State.STARTED),
        takeActive = take.phase != RecordingOverlayState.Phase.IDLE,
        batterySaver = batterySaverOn(),
        reducedMotion = reduced,
    )
    val pager = rememberPagerState { cards.size }
    val scope = rememberCoroutineScope()
    fun go(page: Int) { scope.launch { if (reduced) pager.scrollToPage(page) else pager.animateScrollToPage(page) } }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(vertical = 12.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f, fill = false).widthIn(max = 480.dp),
                contentPadding = PaddingValues(horizontal = 24.dp),
                pageSpacing = 12.dp,
            ) { page ->
                val current = page == pager.settledPage
                FilmCardView(
                    card = cards[page], page = page, count = cards.size, playing = current && mayPlay, showAllCaptions = !mayPlay,
                    onBack = { go(page - 1) }, onNext = { go(page + 1) }, onDone = onDismiss,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilmCardView(
    card: FilmCard,
    page: Int,
    count: Int,
    playing: Boolean,
    showAllCaptions: Boolean,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onDone: () -> Unit,
) {
    var positionMs by remember(card) { mutableIntStateOf(0) }
    Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.weight(1f, fill = false).aspectRatio(FILM_RATIO).clip(RoundedCornerShape(28.dp))
                    .semantics(mergeDescendants = true) { contentDescription = card.spoken(showAllCaptions) },
                contentAlignment = Alignment.TopCenter,
            ) {
                Film(card, playing) { positionMs = it }
                if (!showAllCaptions) {
                    Text(
                        card.captionAt(positionMs),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(12.dp).background(CAPTION_BACKGROUND, RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 8.dp)
                            // Part of the film's own description; a caption every two seconds would talk over it.
                            .clearAndSetSemantics { },
                    )
                }
            }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(card.title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
                Text(card.line, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                Text("Changes apply from your next dictation.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                if (showAllCaptions) card.captions.forEach {
                    Text(it.text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
            }
            Row(Modifier.padding(vertical = 12.dp).clearAndSetSemantics { contentDescription = "Card ${page + 1} of $count" }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(count) {
                    Box(Modifier.size(7.dp).background(if (it == page) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape))
                }
            }
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (page < count - 1) {
                    OutlinedButton(onClick = onDone, modifier = Modifier.heightIn(min = 48.dp)) { Text("Got it") }
                }
                if (page > 0) TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
                if (page < count - 1) {
                    Button(onClick = onNext, modifier = Modifier.heightIn(min = 48.dp), colors = brandButtonColors()) { Text("Next") }
                } else {
                    Button(onClick = onDone, modifier = Modifier.heightIn(min = 48.dp), colors = brandButtonColors()) { Text("Got it") }
                }
            }
        }
    }
}

/** The still picture, and over it the film once its first frame is on screen. A film that cannot play leaves the picture. */
@Composable
private fun Film(card: FilmCard, playing: Boolean, onPosition: (Int) -> Unit) {
    var rendered by remember(card) { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        if (playing) {
            val context = LocalContext.current
            val player = remember(card) { FilmPlayer(context, card.film) { rendered = true } }
            AndroidView(factory = { player.view }, modifier = Modifier.fillMaxSize())
            DisposableEffect(player) { onDispose { rendered = false; player.release() } }
            LaunchedEffect(player) {
                while (true) {
                    onPosition(player.positionMs())
                    delay(CAPTION_TICK_MS)
                }
            }
        }
        if (!rendered) Image(painterResource(card.still), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** One looping, silent film on the phone's video hardware. Main thread only; [release] is final. */
private class FilmPlayer(context: Context, @RawRes film: Int, onFirstFrame: () -> Unit) {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var started = false

    val view = TextureView(context).apply {
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                val target = Surface(texture).also { surface = it }
                val created = MediaPlayer()
                player = created
                runCatching {
                    context.resources.openRawResourceFd(film).use { created.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                    created.setSurface(target)
                    created.isLooping = true
                    created.setOnInfoListener { _, what, _ ->
                        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && player === created) onFirstFrame()
                        false
                    }
                    // Handled here, so an unplayable film leaves the still picture rather than raising onCompletion.
                    created.setOnErrorListener { _, _, _ -> started = false; true }
                    created.setOnPreparedListener { if (player === created) { it.start(); started = true } }
                    created.prepareAsync()
                }.onFailure { com.envi.wispr.debug.DebugLogger.warn("HowItWorks", "Film could not open: ${it.javaClass.simpleName}") }
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { release(); return true }
        }
    }

    fun positionMs(): Int = if (started) runCatching { player?.currentPosition ?: 0 }.getOrDefault(0) else 0

    fun release() {
        started = false
        val retired = player ?: return
        player = null
        retired.setOnPreparedListener(null)
        retired.setOnInfoListener(null)
        runCatching { retired.setSurface(null) }
        runCatching { retired.release() }
        surface?.release()
        surface = null
    }
}

@Composable
private fun batterySaverOn(): Boolean {
    val context = LocalContext.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    var on by remember { mutableStateOf(power.isPowerSaveMode) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(received: Context, intent: Intent) { on = power.isPowerSaveMode }
        }
        context.registerReceiver(receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        on = power.isPowerSaveMode
        onDispose { context.unregisterReceiver(receiver) }
    }
    return on
}

private const val FILM_RATIO = 720f / 960f
private const val CAPTION_TICK_MS = 100L
private val CAPTION_BACKGROUND = Color(0xD9120B24)
