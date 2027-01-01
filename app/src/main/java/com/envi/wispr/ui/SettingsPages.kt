package com.envi.wispr.ui

import android.os.StatFs
import androidx.compose.material3.RadioButton
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.envi.wispr.BuildConfig
import com.envi.wispr.about.PlayStoreLink
import com.envi.wispr.about.ReleaseNotes
import com.envi.wispr.telemetry.InstallSource
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.envi.wispr.models.EngineCache
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.BubbleLook
import com.envi.wispr.polish.EgOneMnnRuntime
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.MNN_VERSION
import com.envi.wispr.settings.ThemeMode
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.settings.AppPreferencesState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WhatsNewPage(onSeen: () -> Unit = {}, onRatedOnPlay: (opened: Boolean) -> Unit = {}) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val installNote = androidx.compose.runtime.remember { PlayStoreLink.installNote(InstallSource.of(context)) }
    var playUnavailable by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) { onSeen() }
    ScreenContainer(subtitle = SettingsPage.WhatsNew.subtitle) {
        Text(
            "You are running version ${BuildConfig.VERSION_NAME}.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // #38: Play's own listing shows Update when a newer version exists; the app reads no update state itself.
        FilledTonalButton(onClick = { playUnavailable = !PlayStoreLink.open(context) }, modifier = Modifier.fillMaxWidth()) {
            Text("Check for updates on Google Play")
        }
        // #611: the listing, never the review API, which Google reserves for app-initiated moments.
        OutlinedButton(
            onClick = {
                val opened = PlayStoreLink.open(context)
                playUnavailable = !opened
                onRatedOnPlay(opened)
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Rate EnviousWispr on Google Play")
        }
        listOfNotNull(installNote, if (playUnavailable) "Google Play could not be opened on this phone." else null).forEach { line ->
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ReleaseNotes.entries.forEach { note ->
            ElevatedCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val stackHeader = LocalDensity.current.fontScale >= 1.35f
                    if (stackHeader) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "Version ${note.version}",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                note.date,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Version ${note.version}",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { heading() },
                            )
                            Text(
                                note.date,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    note.lines.forEach { line ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("•", style = MaterialTheme.typography.bodyMedium)
                            Text(line, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FloatingButtonPage(
    preferences: AppPreferencesState,
    bubbleVisibility: BubbleVisibilityUiState,
    actions: AppearanceActions,
) {
    ScreenContainer {
        BubbleWhereItAppears(
            state = bubbleVisibility,
            onShowOnPasswordsChanged = actions.onBubbleShowOnPasswordsChanged,
            onHideIn = actions.onBubbleHideIn,
            onShowIn = actions.onBubbleShowIn,
            onLoadPickable = actions.onLoadBubblePickableApps,
        )
        SettingsGroup("Button and recorder look") {
            BubbleLookPicker(selected = preferences.bubbleLook, onSelect = actions.onBubbleLookChanged)
        }
        Text(
            "The floating button and recorder share this look.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun AppearancePage(preferences: AppPreferencesState, actions: AppearanceActions) {
    ScreenContainer(subtitle = SettingsPage.Appearance.subtitle) {
        SettingsGroup("Theme") {
            ThemeModePicker(
                selected = preferences.themeMode,
                onSelect = actions.onThemeModeChanged,
            )
        }
        Text(
            "Choose System to follow this phone, or choose Light or Dark.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsGroup("Colours") {
            SettingsToggleRow(
                title = "Use Galaxy colours",
                // Wallpaper colours are Android 12; every supported phone has them at minSdk 33 (#260).
                subtitle = "Take the colours from this phone's wallpaper instead of EnviousWispr's own.",
                checked = preferences.dynamicColorEnabled,
                onCheckedChange = actions.onDynamicColorChanged,
            )
        }
        Text(
            "EnviousWispr uses its own purple. Turn this on and the app takes your wallpaper's colours instead.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ThemeModePicker(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val view = LocalView.current
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        val slotWidth = (maxWidth - 20.dp) / ThemeMode.entries.size
        val estimatedSystemLabelWidth = 56.dp * density.fontScale
        val stack = density.fontScale >= 1.35f || slotWidth < estimatedSystemLabelWidth + 24.dp
        if (stack) {
            Column(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ThemeMode.entries.forEach { mode ->
                    ThemeModeOption(
                        mode = mode,
                        selected = mode == selected,
                        singleLine = false,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(mode)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ThemeMode.entries.forEach { mode ->
                    ThemeModeOption(
                        mode = mode,
                        selected = mode == selected,
                        singleLine = true,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(mode)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeModeOption(
    mode: ThemeMode,
    selected: Boolean,
    singleLine: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = mode.title,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                maxLines = if (singleLine) 1 else 2,
                overflow = if (singleLine) TextOverflow.Ellipsis else TextOverflow.Clip,
            )
        }
    }
}

internal const val BUBBLE_LOOK_STACK_FONT_SCALE = 1.35f
internal const val BUBBLE_LOOK_MIN_SLOT_WIDTH_DP = 110f

internal fun shouldStackBubbleLookPicker(fontScale: Float, slotWidthDp: Float): Boolean =
    fontScale >= BUBBLE_LOOK_STACK_FONT_SCALE || slotWidthDp < BUBBLE_LOOK_MIN_SLOT_WIDTH_DP

/**
 * Three equal tiles, one per [BubbleLook], each carrying a preview: the look's ground with the brand
 * lips on it, drawn over a half-white, half-dark strip so the user sees how it reads on both kinds
 * of page before choosing. Stacks vertically at large font scales or narrow slot widths so titles
 * and descriptions never truncate. A radio group to a screen reader.
 */
@Composable
private fun BubbleLookPicker(selected: BubbleLook, onSelect: (BubbleLook) -> Unit) {
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        val gap = 10.dp
        val slotWidth = (maxWidth - gap * (BubbleLook.entries.size - 1)) / BubbleLook.entries.size
        val stack = shouldStackBubbleLookPicker(
            fontScale = density.fontScale,
            slotWidthDp = slotWidth.value,
        )
        if (stack) {
            Column(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BubbleLook.entries.forEach { look ->
                    BubbleLookTile(
                        look = look,
                        selected = look == selected,
                        stacked = true,
                        onClick = { onSelect(look) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                BubbleLook.entries.forEach { look ->
                    BubbleLookTile(
                        look = look,
                        selected = look == selected,
                        stacked = false,
                        onClick = { onSelect(look) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun BubbleLookTile(
    look: BubbleLook,
    selected: Boolean,
    stacked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    // Full-opacity onPrimary clears WCAG 4.5:1 on both light (#7C3AED -> 5.70:1) and dark (#A78BFA -> 4.97:1) fills.
    val muted = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = "${look.title}. ${look.description}" },
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BubbleLookPreview(look)
            Text(
                look.title,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                maxLines = if (stacked) Int.MAX_VALUE else 1,
                overflow = if (stacked) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
            Text(
                look.description,
                style = MaterialTheme.typography.bodySmall,
                color = muted,
                minLines = if (stacked) 1 else 4,
                maxLines = if (stacked) Int.MAX_VALUE else 4,
                overflow = if (stacked) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
        }
    }
}

/** The look at 44 dp, over a strip that is white on the left and near-black on the right. */
@Composable
private fun BubbleLookPreview(look: BubbleLook) {
    val ground = Color(look.surfaceFill)
    val lipsFraction = look.lipsDp / 56f
    Canvas(Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(8.dp))) {
        drawRect(Color.White, size = Size(size.width / 2f, size.height))
        drawRect(Color(0xFF14121A), topLeft = Offset(size.width / 2f, 0f), size = Size(size.width / 2f, size.height))
        val bubble = 44.dp.toPx()
        val visible = bubble * (48f / 56f)
        val radius = CornerRadius(bubble * (14f / 56f))
        listOf(size.width * 0.25f, size.width * 0.75f).forEach { centreX ->
            val left = centreX - visible / 2f
            val top = (size.height - visible) / 2f
            if (ground.alpha > 0f) drawRoundRect(ground, Offset(left, top), Size(visible, visible), radius)
            drawLips(centreX, size.height / 2f, bubble * lipsFraction, edge = if (look.inkEdgeDp > 0f) look.inkEdgeDp.dp.toPx() else 0f)
        }
    }
}

/** The brand lips on the 256-unit grid, the same drawing as `OnboardingLips`, static, with an optional dark edge behind each bar. */
internal fun DrawScope.drawLips(centreX: Float, centreY: Float, side: Float, edge: Float) {
    val upperY = floatArrayOf(84.2f, 65.75f, 43.36f, 63.04f, 81.43f, 63.04f, 43.36f, 65.75f, 84.2f)
    val upperH = floatArrayOf(20f, 32f, 48f, 36f, 24f, 36f, 48f, 32f, 20f)
    val lowerY = floatArrayOf(125.8f, 119.35f, 112.96f, 120.64f, 127.03f, 120.64f, 112.96f, 119.35f, 125.8f)
    val lowerH = floatArrayOf(20f, 36f, 48f, 60f, 68f, 60f, 48f, 36f, 20f)
    val colors = listOf(0xFFFF2A40, 0xFFFF8C00, 0xFFFFD700, 0xFFADFF2F, 0xFF00FA9A, 0xFF00FFFF, 0xFF1E90FF, 0xFF4169E1, 0xFF8A2BE2).map { Color(it) }
    val lowerColors = listOf(7, 6, 5, 4, 3, 2, 1, 0, 8)
    val unit = side / 256f
    val originX = centreX - side / 2f
    val originY = centreY - side / 2f
    val ink = Color(0xD9131019)
    for (row in 0..1) for (i in 0..8) {
        val y = (if (row == 0) upperY[i] else lowerY[i]) + 13f
        val h = if (row == 0) upperH[i] else lowerH[i]
        val left = originX + (24 + i * 24) * unit
        val top = originY + y * unit
        if (edge > 0f) {
            drawRoundRect(ink, Offset(left - edge, top - edge), Size(14 * unit + 2 * edge, h * unit + 2 * edge), CornerRadius(5 * unit + edge))
        }
        drawRoundRect(colors[if (row == 0) i else lowerColors[i]], Offset(left, top), Size(14 * unit, h * unit), CornerRadius(5 * unit))
    }
}

@Composable
internal fun ClipboardPage(
    preferences: AppPreferencesState,
    onAutoCopyChanged: (Boolean) -> Unit,
    onRestoreClipboardChanged: (Boolean) -> Unit,
    onSmartInsertionChanged: (Boolean) -> Unit,
) {
    val view = LocalView.current
    fun updateWithHaptic(value: Boolean, update: (Boolean) -> Unit) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        update(value)
    }
    ScreenContainer(subtitle = SettingsPage.Clipboard.subtitle) {
        SettingsGroup("Clipboard and insertion") {
            SettingsToggleRow(
                title = "Auto-copy to clipboard",
                subtitle = "Keep completed text ready to paste when direct insertion is unavailable.",
                checked = preferences.autoCopyToClipboard,
                onCheckedChange = { updateWithHaptic(it, onAutoCopyChanged) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsToggleRow(
                title = "Restore clipboard after paste",
                subtitle = "Put back everything that was on your clipboard before automatic paste.",
                checked = preferences.restoreClipboardAfterPaste,
                onCheckedChange = { updateWithHaptic(it, onRestoreClipboardChanged) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            SettingsToggleRow(
                title = "Smart insertion",
                subtitle = "Match spacing and capitalization to the text around your cursor.",
                checked = preferences.smartInsertionEnabled,
                onCheckedChange = { updateWithHaptic(it, onSmartInsertionChanged) },
            )
        }
        Text(
            "These choices are locked when recording starts, so changing one never alters a dictation already in progress.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Everything the app needs from the phone, in one place.
 *
 * This page carries the readiness surfaces that used to sit on the deleted Home screen. They belong
 * beside the permissions they describe, and `AutoPasteWiringTest` pins every one of them.
 */
@Composable
internal fun PermissionsPage(
    readiness: AppReadiness,
    autoPaste: AutoPasteAvailability,
    providerSettings: ProviderSettingsUiState = ProviderSettingsUiState(),
    speechEngine: com.envi.wispr.asr.SpeechEngine = com.envi.wispr.asr.SpeechEngine.DEFAULT,
    modelWorkRefreshTick: Int = 0,
    onboardingComplete: Boolean,
    onContinueSetup: () -> Unit,
    onReplay: (() -> Unit)? = null,
    onOpenTab: (AppDestination) -> Unit,
    onOpenStorage: () -> Unit = {},
    onRequestMicrophone: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
) {
    val context = LocalContext.current
    var storageRefreshTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        storageRefreshTick++
        onPauseOrDispose {}
    }
    val storageRefreshKey = listOf(
        storageRefreshTick,
        modelWorkRefreshTick,
        providerSettings.mode,
        providerSettings.localPolishModel,
        speechEngine,
        readiness.modelsChecked,
        readiness.speechModelReady,
        readiness.speechEnginesReady,
        readiness.onboardingPolishModelReady,
        readiness.eg1PolishModelReady,
    )
    val storageReadiness by produceState<StorageReadiness>(
        initialValue = StorageReadiness.Checking,
        key1 = storageRefreshKey,
    ) {
        // Keep the last measured reading visible during background progress refreshes so the
        // Storage row and chip stay steady instead of flashing back to Checking on every tick.
        value = withContext(Dispatchers.IO) {
            try {
                // Measure only the active setup's remaining engine cache without touching
                // `ModelDeliveryStore`'s download lock, then read free space immediately after.
                val runnableSpeech = ReadinessDiagnostics.runnableSpeechModel(readiness, speechEngine)
                val chosenSpeech = speechEngine.descriptor
                val remainingCache = buildMap {
                    put(chosenSpeech.id, EngineCache.remainingBytes(context, chosenSpeech, MNN_VERSION))
                    if (runnableSpeech.id != chosenSpeech.id) {
                        put(runnableSpeech.id, EngineCache.remainingBytes(context, runnableSpeech, MNN_VERSION))
                    }
                    if (providerSettings.mode == PolishMode.OFFLINE_S1) {
                        val polishModel = providerSettings.localPolishModel.descriptor()
                        val neededCache = if (providerSettings.localPolishModel == LocalPolishModel.EG1_MICRO) {
                            EgOneMnnRuntime.requiredEngineCacheBytes(
                                EgOneMnnRuntime.installedCache(context),
                            )
                        } else {
                            EngineCache.remainingBytes(context, polishModel, MNN_VERSION)
                        }
                        put(polishModel.id, neededCache)
                    }
                }
                val available = StatFs(context.filesDir.path).availableBytes
                if (available < 0L) {
                    StorageReadiness.Unavailable
                } else {
                    StorageReadiness.Measured(available, remainingCache)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                StorageReadiness.Unavailable
            }
        }
    }
    val speechRow = ReadinessDiagnostics.speechModelRow(readiness, speechEngine)
    val polishRow = ReadinessDiagnostics.polishAndProviderRow(readiness, providerSettings)
    val storageRow = ReadinessDiagnostics.storageRow(storageReadiness, readiness, providerSettings, speechEngine)
    val onContinue = {
        when (setupContinue(onboardingComplete, readiness, providerSettings)) {
            SetupContinue.GUIDED_SETUP -> onContinueSetup()
            SetupContinue.SPEECH_MODEL -> onOpenTab(AppDestination.Transcription)
            SetupContinue.POLISH_MODEL -> onOpenTab(AppDestination.Polish)
            SetupContinue.MICROPHONE -> onRequestMicrophone()
            SetupContinue.AUTO_PASTE -> onOpenAccessibility()
        }
    }
    ScreenContainer(subtitle = SettingsPage.Permissions.subtitle) {
        if (setupCardShows(readiness, autoPaste, providerSettings)) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    StatusDot(
                        ready = false,
                        notReadyColor = MaterialTheme.colorScheme.onErrorContainer,
                        decorative = true,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Setup needs attention", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Complete the guided checks so dictation can start and insert text where you type.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        FilledTonalButton(
                            onClick = onContinue,
                            modifier = Modifier.padding(top = 8.dp),
                        ) {
                            Text("Continue")
                        }
                    }
                }
            }
        }

        // A separate, CALMER card, and calmer has to be visible or the split is only in the source.
        // Neither state is the setup a new user still has to do, so routing either back to the guided
        // checks would be a wrong instruction. The service is legitimately unbound for a moment at every
        // cold start, and firing the red alarm through that window would train the user to ignore it.
        // Suppressed entirely while the setup card above is showing, so the screen never carries two
        // alarm cards for one unfinished setup; the row below still names the auto-paste state then.
        calmAutoPasteNotice(readiness, autoPaste, providerSettings)?.let { notice ->
            AutoPasteNoticeCard(autoPaste, notice, onOpenAccessibility, onOpenAppInfo)
        }

        Text(
            "Readiness",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ReadinessChip("Microphone", readiness.microphoneGranted)
            speechRow.ready?.let { ready -> ReadinessChip("Speech", ready) }
            polishRow.ready?.let { ready -> ReadinessChip("Polish", ready) }
            ReadinessChip(
                label = "Insert",
                ready = autoPaste == AutoPasteAvailability.LIVE,
                description = autoPaste.statusDescription(),
            )
            storageRow.ready?.let { ready ->
                ReadinessChip("Storage", ready)
            }
        }

        SettingsGroup("What EnviousWispr needs") {
            SettingsActionRow(
                title = "Microphone",
                subtitle = if (readiness.microphoneGranted) {
                    "Granted"
                } else {
                    "Needed before any dictation can start"
                },
                ready = readiness.microphoneGranted,
                enabled = !readiness.microphoneGranted,
                onClick = onRequestMicrophone,
            )
            HorizontalDivider()
            SettingsActionRow(
                title = "Recording controls",
                subtitle = if (readiness.notificationsGranted) {
                    "Stop and Cancel available in notifications"
                } else {
                    "Allow notifications for Stop and Cancel"
                },
                ready = readiness.notificationsGranted,
                enabled = !readiness.notificationsGranted,
                onClick = onRequestNotifications,
            )
            HorizontalDivider()
            SettingsActionRow(
                title = "Auto-paste access",
                subtitle = autoPasteRowSubtitle(autoPaste, readiness.autoPasteStoppedCleanly),
                ready = autoPaste == AutoPasteAvailability.LIVE,
                statusDescription = autoPaste.statusDescription(),
                onClick = onOpenAccessibility,
            )
            // Completed setup cannot be resumed, so the row would do nothing there (#441).
            if (!onboardingComplete) {
                HorizontalDivider()
                SettingsActionRow(
                    title = "Continue guided setup",
                    subtitle = "Resume from your saved step",
                    ready = null,
                    onClick = onContinueSetup,
                )
            } else if (onReplay != null) {
                HorizontalDivider()
                SettingsActionRow(
                    title = "Replay onboarding",
                    subtitle = "Preview recommendations and practice with your current models.",
                    ready = null,
                    onClick = onReplay,
                )
            }
        }

        SettingsGroup("Models, providers, and storage") {
            SettingsActionRow(
                title = speechRow.title,
                subtitle = speechRow.subtitle,
                ready = speechRow.ready,
                onClick = { onOpenTab(AppDestination.Transcription) },
            )
            HorizontalDivider()
            SettingsActionRow(
                title = polishRow.title,
                subtitle = polishRow.subtitle,
                ready = polishRow.ready,
                onClick = { onOpenTab(AppDestination.Polish) },
            )
            HorizontalDivider()
            SettingsActionRow(
                title = storageRow.title,
                subtitle = storageRow.subtitle,
                ready = storageRow.ready,
                onClick = onOpenStorage,
            )
        }
    }
}

/**
 * Whether auto-paste still needs first-time setup rather than calm recovery (#622 Part 2).
 * Already-connected installs returning after a clean stop ([AppReadiness.autoPasteStoppedCleanly])
 * get the calm recovery card instead of the red first-time setup alarm.
 */
private fun autoPasteNeedsFirstTimeSetup(
    readiness: AppReadiness,
    autoPaste: AutoPasteAvailability,
): Boolean = autoPaste == AutoPasteAvailability.NOT_PERMITTED && !readiness.autoPasteStoppedCleanly

/**
 * The red "Setup needs attention" card: core setup unfinished, or auto-paste never set up. A model the file
 * check has not answered for yet is not a missing model, so it never raises the card (#403).
 */
internal fun setupCardShows(readiness: AppReadiness, autoPaste: AutoPasteAvailability): Boolean =
    !readiness.microphoneGranted ||
        (readiness.modelsChecked && !readiness.requiredModelsReady) ||
        autoPasteNeedsFirstTimeSetup(readiness, autoPaste)

/**
 * Mode-aware setup card check (#35): only flags a missing local polish model when on-device polish
 * is selected, so AI Polish Off or configured cloud polish does not contradict the readiness rows.
 */
internal fun setupCardShows(
    readiness: AppReadiness,
    autoPaste: AutoPasteAvailability,
    providerSettings: ProviderSettingsUiState,
): Boolean {
    val polishNeeded = when (providerSettings.mode) {
        PolishMode.OFF, PolishMode.PROVIDER -> false
        PolishMode.OFFLINE_S1 -> !providerSettings.loading &&
            readiness.modelsChecked &&
            !ReadinessDiagnostics.localPolishModelReady(readiness, providerSettings.localPolishModel)
    }
    return !readiness.microphoneGranted ||
        (readiness.modelsChecked && !readiness.speechModelReady) ||
        polishNeeded ||
        autoPasteNeedsFirstTimeSetup(readiness, autoPaste)
}

/** Where the setup card's Continue takes the user (#406). */
internal enum class SetupContinue { GUIDED_SETUP, SPEECH_MODEL, POLISH_MODEL, MICROPHONE, AUTO_PASTE }

/**
 * Unfinished guided setup resumes it. Once setup was completed, the guided flow cannot reopen, so Continue
 * goes straight to the first unmet need, in the guided flow's own order: downloads, then permissions. Only
 * called while [setupCardShows], so with every model and the microphone in place the unmet need is auto-paste.
 */
internal fun setupContinue(onboardingComplete: Boolean, readiness: AppReadiness): SetupContinue = when {
    !onboardingComplete -> SetupContinue.GUIDED_SETUP
    readiness.modelsChecked && !readiness.speechModelReady -> SetupContinue.SPEECH_MODEL
    readiness.modelsChecked && !readiness.polishModelReady -> SetupContinue.POLISH_MODEL
    !readiness.microphoneGranted -> SetupContinue.MICROPHONE
    else -> SetupContinue.AUTO_PASTE
}

internal fun setupContinue(
    onboardingComplete: Boolean,
    readiness: AppReadiness,
    providerSettings: ProviderSettingsUiState,
): SetupContinue {
    val polishNeedsAttention = when (providerSettings.mode) {
        PolishMode.OFF, PolishMode.PROVIDER -> false
        PolishMode.OFFLINE_S1 -> !providerSettings.loading &&
            readiness.modelsChecked &&
            !ReadinessDiagnostics.localPolishModelReady(readiness, providerSettings.localPolishModel)
    }
    return when {
        !onboardingComplete -> SetupContinue.GUIDED_SETUP
        readiness.modelsChecked && !readiness.speechModelReady -> SetupContinue.SPEECH_MODEL
        polishNeedsAttention -> SetupContinue.POLISH_MODEL
        !readiness.microphoneGranted -> SetupContinue.MICROPHONE
        else -> SetupContinue.AUTO_PASTE
    }
}

/** The calm card, only once core setup is done, so the page never carries two alarm cards. */
internal fun calmAutoPasteNotice(readiness: AppReadiness, autoPaste: AutoPasteAvailability): AutoPasteNotice? =
    if (readiness.coreReady) {
        autoPasteNotice(
            autoPaste = autoPaste,
            shortcutOn = readiness.accessibilityShortcutOn,
            batteryUnrestricted = readiness.batteryUnrestricted,
            stoppedCleanly = readiness.autoPasteStoppedCleanly,
        )
    } else {
        null
    }

/**
 * Mode-aware calm auto-paste card (#35): uses the same mode-aware core readiness as
 * [setupCardShows], so Off / configured cloud polish can still show the auto-paste recovery card
 * and a missing cloud key never shows both cards at once.
 */
internal fun calmAutoPasteNotice(
    readiness: AppReadiness,
    autoPaste: AutoPasteAvailability,
    providerSettings: ProviderSettingsUiState,
): AutoPasteNotice? =
    if (ReadinessDiagnostics.coreReadyForMode(readiness, providerSettings) &&
        !setupCardShows(readiness, autoPaste, providerSettings)
    ) {
        autoPasteNotice(
            autoPaste = autoPaste,
            shortcutOn = readiness.accessibilityShortcutOn,
            batteryUnrestricted = readiness.batteryUnrestricted,
            stoppedCleanly = readiness.autoPasteStoppedCleanly,
        )
    } else {
        null
    }

/**
 * The words of the Permissions page's calm auto-paste card: a title, one line on what happened, then short steps shown
 * as bullets (founder 2026-12-11: the single paragraph was a wall of text nobody would read). [batteryHelp]: the card
 * also offers the App info button, because battery use was read as not Unrestricted (#622).
 */
internal data class AutoPasteNotice(
    val title: String,
    val lead: String,
    val steps: List<String>,
    val batteryHelp: Boolean = false,
)

/** Re-enabling can bring Android's full-access notice back (#622); said so the user is not alarmed by it. */
internal const val AUTO_PASTE_ANDROID_NOTICE =
    "After you turn EnviousWispr back on, Android may show a “full device access” notice. That is normal for accessibility apps."

/** Granola's published advice (#622, founder 2026-12-10); no source says it prevents a Samsung force-stop. */
internal const val AUTO_PASTE_BATTERY_HELP =
    "To help keep auto-paste on, set battery use to Unrestricted in App info."

/**
 * The calm card for a known auto-paste state with one way out, or null where there is none. Neither state
 * is the setup a new user still has to do, so routing either back to the guided checks would be wrong.
 * [shortcutOn] is the measured `AccessibilityShortcut` fact (#475). [batteryUnrestricted] is the read battery fact;
 * only a read `false` adds the battery help, so an unread or failed read never tells the user to do something.
 * [stoppedCleanly] is true only for verified revoked, unbound installs whose stop marker recorded
 * `LastServiceStop.CLEAN` (#622 Part 2), giving returning users calm non-accusatory recovery guidance
 * while leaving first-time setup (`NEVER`) untouched.
 */
internal fun autoPasteNotice(
    autoPaste: AutoPasteAvailability,
    shortcutOn: Boolean,
    batteryUnrestricted: Boolean? = null,
    stoppedCleanly: Boolean = false,
): AutoPasteNotice? = baseAutoPasteNotice(autoPaste, shortcutOn, stoppedCleanly)?.let { notice ->
    if (batteryUnrestricted == false) {
        notice.copy(steps = notice.steps + AUTO_PASTE_BATTERY_HELP, batteryHelp = true)
    } else {
        notice
    }
}

private fun baseAutoPasteNotice(
    autoPaste: AutoPasteAvailability,
    shortcutOn: Boolean,
    stoppedCleanly: Boolean,
): AutoPasteNotice? = when (autoPaste) {
    AutoPasteAvailability.PERMITTED_NOT_RUNNING -> AutoPasteNotice(
        title = "Auto-paste is not connected",
        // No destination named here. `autoCopyToClipboard` decides whether that is the clipboard or
        // History, and this card cannot see it; the line after a dictation names the measured one.
        lead = "Your words will not go into the field until it reconnects.",
        steps = listOf("If it stays disconnected, turn EnviousWispr off and then on in Accessibility settings."),
    )
    // The stop marker proves only that no orderly stop was recorded, not who switched it off, so the
    // body says how it CAN happen and never states a cause (#131). The floating button: a customer S22+ (#475).
    // With a shortcut assigned to us, that much is measured and named; it is still not stated as the cause.
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY -> AutoPasteNotice(
        title = "Auto-paste was switched off",
        lead = if (shortcutOn) {
            "The EnviousWispr accessibility shortcut is on, and using it can switch auto-paste off."
        } else {
            "This can happen when the app is stopped, or when Android’s floating accessibility button is tapped."
        },
        steps = if (shortcutOn) {
            listOf(
                "Turn the EnviousWispr shortcut off.",
                "Turn EnviousWispr back on in Accessibility settings.",
                AUTO_PASTE_ANDROID_NOTICE,
            )
        } else {
            listOf(
                "Turn EnviousWispr back on in Accessibility settings.",
                "Leave the EnviousWispr shortcut off.",
                AUTO_PASTE_ANDROID_NOTICE,
            )
        },
    )
    // #622 Part 2: two-week telemetry recorded 6/9 launch-only (6/10 insertion-assisted) losses as
    // NOT_PERMITTED after an orderly stop (LastServiceStop.CLEAN). Offer calm, non-accusatory recovery
    // guidance without claiming a force-stop or blaming the phone or user; first-time setup stays null.
    AutoPasteAvailability.NOT_PERMITTED -> if (stoppedCleanly) {
        AutoPasteNotice(
            title = "Auto-paste is off",
            // No destination named here, for the same autoCopyToClipboard reason as PERMITTED_NOT_RUNNING.
            lead = if (shortcutOn) {
                "The EnviousWispr accessibility shortcut is on, and using it can turn auto-paste off."
            } else {
                "Your words will not go into the field until auto-paste is back on."
            },
            steps = if (shortcutOn) {
                listOf(
                    "Turn the EnviousWispr shortcut off.",
                    "Turn EnviousWispr back on in Accessibility settings.",
                    AUTO_PASTE_ANDROID_NOTICE,
                )
            } else {
                listOf(
                    "Turn EnviousWispr back on in Accessibility settings.",
                    "Leave the EnviousWispr shortcut off.",
                    AUTO_PASTE_ANDROID_NOTICE,
                )
            },
        )
    } else {
        null
    }
    AutoPasteAvailability.LIVE -> null
}

/** The Permissions page's auto-paste row, per state. */
/** The ready row's explanation of Android's later notice (#622). */
internal const val AUTO_PASTE_READY_NOTICE =
    ". A “full device access” notice from Android is normal for accessibility apps."

/** The Permissions page's auto-paste row when an already-connected install stopped cleanly (#622 Part 2). */
internal const val AUTO_PASTE_CLEAN_STOP_ROW = "Off. Turn it back on in Accessibility settings."

internal fun autoPasteRowSubtitle(
    autoPaste: AutoPasteAvailability,
    stoppedCleanly: Boolean = false,
): String = when (autoPaste) {
    // Android's notice can arrive hours after auto-paste is back on, when no card shows (#622 code review r5).
    AutoPasteAvailability.LIVE -> "Ready for side-button dictation" + AUTO_PASTE_READY_NOTICE
    AutoPasteAvailability.PERMITTED_NOT_RUNNING ->
        "Turned on but not connected. Words will not go into the field until it reconnects."
    AutoPasteAvailability.NOT_PERMITTED ->
        if (stoppedCleanly) AUTO_PASTE_CLEAN_STOP_ROW else "Needs accessibility permission"
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY -> AUTO_PASTE_SWITCHED_OFF_ROW
}

@Composable
private fun AutoPasteNoticeCard(
    autoPaste: AutoPasteAvailability,
    notice: AutoPasteNotice,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            StatusDot(
                ready = false,
                description = autoPaste.statusDescription(),
                notReadyColor = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            // The button sits UNDER the words, not beside them: beside them, its label took most of the
            // row on the S26 and the title wrapped mid-word ("Auto-pas te", build 244, 2026-10-01).
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(notice.title, style = MaterialTheme.typography.titleMedium)
                Text(notice.lead, style = MaterialTheme.typography.bodyMedium)
                notice.steps.forEach { step ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Decoration only: TalkBack reads each step, not a stop on the bullet glyph.
                        Text("•", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.clearAndSetSemantics {})
                        Text(step, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                FilledTonalButton(onClick = onOpenAccessibility, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Accessibility settings")
                }
                // Stacked under the first, never beside it, for the same wrapping reason (#622).
                if (notice.batteryHelp) {
                    // The card's own text color: the default label had poor contrast on the dark card
                    // (S26 phone pass, build 365, 2026-12-11).
                    OutlinedButton(
                        onClick = onOpenAppInfo,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ),
                    ) {
                        Text("App info")
                    }
                }
            }
        }
    }
}
