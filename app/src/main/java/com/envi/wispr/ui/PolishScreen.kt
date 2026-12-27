package com.envi.wispr.ui

import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.disclosure
import com.envi.wispr.ui.theme.brandCardBorder

/** Which write the tab is waiting on, so its failure lands under the rung that started it. */
internal enum class WriteKind { MODE, LOCAL_MODEL, KEY, MODEL, REMOVE, S1_CONTROL, S1_PROCESSING }

/**
 * The AI Polish tab as the founder's Ladder (#81): four numbered rungs on one page, each unlocking the
 * next. The tab renders persisted `settings` and the live `discovery`; its only local state is
 * navigation (an open Cloud setup, the tile being looked at), the key draft (plain
 * `remember`, never saveable, never hoisted, never logged) and the write it is waiting on. Every
 * "connected", "selected" and "running" on screen is read back from storage after the write that made it
 * so; an accepted key is saved at once with the model `PolishLadder.defaultModel` picks, so the connected
 * row never describes a draft. The loading gate from #66 stays: nothing below is built until the saved
 * configuration is real.
 */
@Composable
internal fun PolishScreen(
    settings: ProviderSettingsUiState,
    s1State: ModelUiState,
    eg1State: ModelUiState = ModelWorkViewModel.CHECKING,
    discovery: ProviderDiscoveryUiState,
    onSetMode: (PolishMode) -> Int,
    onSetLocalModel: (LocalPolishModel) -> Int = { 0 },
    onSetS1Control: (S1ControlSettings) -> Int,
    onSetProcessing: (com.envi.wispr.processing.ProcessingPreference) -> Int = { 0 },
    onCheckProcessing: (com.envi.wispr.processing.ProcessingBackend) -> Unit = {},
    latestPolishResult: String? = null,
    onCancelProcessingChecks: () -> Unit = {},
    onSave: (Provider, String, String?, Int?) -> Int,
    onClearProvider: (Provider) -> Int,
    onCheckKey: (Provider, String?) -> Int,
    onKeyDraftChanged: (Provider) -> Unit,
    onLoadCachedModels: (Provider) -> Unit,
    onRefreshReadiness: () -> Unit,
) {
    // The ONE write this tab started and is waiting on, with the rung that started it. Saveable, so a
    // rotation mid-write keeps waiting on the right sequence; declared ABOVE the loading gate so the gate
    // can clear a target restored after process death, which names a write the dead process never
    // finished and a sequence the new view model can never reach (the setup page's rule from #67).
    var target by rememberSaveable { mutableStateOf<Int?>(null) }
    var targetKindName by rememberSaveable { mutableStateOf<String?>(null) }
    // Pending provider reactivation confirmation: saveable so rotation keeps the disclosure dialog open,
    // declared ABOVE the loading gate so process death clears any stale restored prompt.
    var pendingCloudActivationName by rememberSaveable { mutableStateOf<String?>(null) }
    if (settings.loading) {
        LaunchedEffect(target, pendingCloudActivationName) {
            if (target != null) { target = null; targetKindName = null }
            if (pendingCloudActivationName != null) pendingCloudActivationName = null
        }
        ScreenContainer(subtitle = "Clean up and rewrite your dictation with AI.") {
            Text("Checking polish settings", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val targetKind = targetKindName?.let { name -> WriteKind.entries.firstOrNull { it.name == name } }
    val pendingCloudProvider = pendingCloudActivationName
        ?.let { name -> Provider.entries.firstOrNull { it.name == name } }
        ?.takeIf { pending -> PolishLadder.canConfirmCloudReactivation(pending, settings) }
    LaunchedEffect(pendingCloudActivationName, pendingCloudProvider) {
        if (pendingCloudActivationName != null && pendingCloudProvider == null) {
            pendingCloudActivationName = null
        }
    }
    // Navigation state, saveable: none of it can assert a fact the key draft alone supported.
    var cloudSetup by rememberSaveable { mutableStateOf(false) }
    var browsedName by rememberSaveable { mutableStateOf<String?>(null) }
    val browsed = browsedName?.let { name -> CloudProviders.firstOrNull { it.name == name } }
    val displayed = PolishLadder.displayedProvider(browsed, settings)
    // `start` reaches the cloud rungs as `::start`. Two references to one local function compare equal whatever
    // they captured, so a callback built on an earlier one is kept, and it must read the tile shown NOW through
    // state rather than this composition's `displayed` (#95: pick Gemini, then Remove on the self-hosted card,
    // and the stale value dropped the Gemini tile).
    val displayedNow by rememberUpdatedState(displayed)
    var writeError by remember { mutableStateOf<String?>(null) }
    var errorKind by remember { mutableStateOf<WriteKind?>(null) }
    // Counts completed KEY writes, so rung 3 can drop its draft exactly once per save.
    var keyWriteCompleted by remember { mutableStateOf(0) }

    LaunchedEffect(settings.writeSequence, settings.error, target) {
        when (PolishWritePolicy.outcome(target, settings.writeSequence, settings.error)) {
            PolishWritePolicy.Outcome.WAITING -> Unit
            PolishWritePolicy.Outcome.DONE -> {
                if (targetKind == WriteKind.KEY) keyWriteCompleted++
                target = null; targetKindName = null; writeError = null; errorKind = null
            }
            PolishWritePolicy.Outcome.FAILED -> { writeError = settings.error; errorKind = targetKind; target = null; targetKindName = null }
        }
    }
    val saving = target != null
    // One write at a time: every mutating control below is disabled while `saving`, so a later write can
    // never replace the completion an earlier target is waiting on.
    fun start(kind: WriteKind, write: () -> Int) {
        if (target != null) return
        // A remove keeps the user where they were standing; the rule and the reason are on
        // PolishLadder.browsedAfterRemove. Pinned at START rather than on completion, because by the time
        // the write lands the settings no longer name the provider that was removed. Safe on a FAILED
        // write too: nothing was cleared, so the mode is still PROVIDER and both values agree with it.
        if (kind == WriteKind.REMOVE) {
            val nav = PolishLadder.navigationAfterRemove(displayedNow)
            cloudSetup = nav.cloudSetup
            browsedName = nav.browsedName
        }
        writeError = null; errorKind = null
        targetKindName = kind.name
        target = write()
    }

    var viewedLocal by rememberSaveable { mutableStateOf<LocalPolishModel?>(null) }
    fun modelState(model: LocalPolishModel): ModelUiState = when (model) {
        LocalPolishModel.S1_MINI -> s1State
        LocalPolishModel.EG1_MICRO -> eg1State
    }
    val savedLocal = settings.localPolishModel
    val viewed = viewedLocal ?: savedLocal
    val viewedState = modelState(viewed)
    val activeLocal = savedLocal.takeIf { modelState(it).health == ModelHealth.READY }

    val rungOne = PolishLadder.rungOne(settings.mode, cloudSetup)

    ScreenContainer(subtitle = "Clean up and rewrite your dictation with AI.") {
        RungHeader("1 · WHERE POLISH RUNS")
        ChoiceTileGroup(labels = listOf("Off", "This phone", "Cloud")) {
            RungOneButton(
                label = "Off", selected = rungOne == RungOne.OFF, enabled = !saving,
                onClick = { pendingCloudActivationName = null; cloudSetup = false; start(WriteKind.MODE) { onSetMode(PolishMode.OFF) } },
                modifier = Modifier.weight(1f),
            ) { OffGlyph(it) }
            RungOneButton(
                label = "This phone", selected = rungOne == RungOne.THIS_PHONE, enabled = !saving,
                onClick = { pendingCloudActivationName = null; cloudSetup = false; start(WriteKind.MODE) { onSetMode(PolishMode.OFFLINE_S1) } },
                modifier = Modifier.weight(1f),
            ) { PhoneGlyph(it) }
            RungOneButton(
                label = "Cloud", selected = rungOne == RungOne.CLOUD, enabled = !saving,
                onClick = {
                    when (PolishLadder.cloudTap(settings)) {
                        CloudTap.ALREADY_ACTIVE -> Unit
                        CloudTap.CONFIRM_REACTIVATION -> pendingCloudActivationName = settings.provider.name
                        CloudTap.SETUP -> cloudSetup = true
                    }
                },
                modifier = Modifier.weight(1f),
            ) { CloudGlyph(it) }
        }
        if (writeError != null && errorKind == WriteKind.MODE) ErrorLine(writeError!!)

        val reducedMotion = onboardingReducedMotion()
        Column(
            Modifier.fillMaxWidth().let { if (reducedMotion) it else it.animateContentSize() },
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (rungOne) {
                RungOne.OFF -> QuietCard("No language model runs. Deterministic cleanup still removes obvious filler and spacing issues.")
                RungOne.THIS_PHONE -> {
                    LocalPolishModelSelector(
                        viewed = viewed,
                        active = activeLocal,
                        s1State = s1State,
                        eg1State = eg1State,
                        enabled = !saving,
                        onSelect = { picked ->
                            if (modelState(picked).health == ModelHealth.READY) {
                                viewedLocal = null
                                start(WriteKind.LOCAL_MODEL) { onSetLocalModel(picked) }
                            } else {
                                viewedLocal = picked
                            }
                        },
                    )
                    writeError?.takeIf { errorKind == WriteKind.LOCAL_MODEL }?.let { ErrorLine(it) }
                    if (viewedState.health == ModelHealth.READY) when (viewed) {
                        LocalPolishModel.S1_MINI -> {
                            S1ControlCard(
                                control = settings.s1Control,
                                enabled = !saving,
                                error = writeError?.takeIf { errorKind == WriteKind.S1_CONTROL },
                                onPick = { next -> start(WriteKind.S1_CONTROL) { onSetS1Control(next) } },
                            )
                            val selectedLocalModel = LocalPolishModel.S1_MINI
                            val selectedRuntime = com.envi.wispr.polish.S1RuntimeKind.runtimeKindFor(selectedLocalModel)
                            val selectedContextId = com.envi.wispr.processing.ProcessingEnvironment.s1ContextId(selectedLocalModel.descriptor(), selectedRuntime)
                            val selectedImplemented = com.envi.wispr.processing.ProcessingEnvironment.implementedBackends(selectedRuntime, selectedLocalModel)
                            val selectedQualification = settings.s1Qualification.takeIf { it.contextId == selectedContextId }
                            ProcessingPreferenceCard(
                                model = "S1-mini", preference = settings.s1Processing,
                                modelReady = s1State.health == com.envi.wispr.models.ModelHealth.READY,
                                implemented = selectedImplemented,
                                qualified = selectedQualification?.backends ?: emptySet(),
                                checks = settings.processingChecks, enabled = !saving,
                                error = settings.processingReadError ?: writeError?.takeIf { errorKind == WriteKind.S1_PROCESSING },
                                onSave = { next -> start(WriteKind.S1_PROCESSING) { onSetProcessing(next) } },
                                onCheck = onCheckProcessing, latestResult = latestPolishResult,
                                onRetry = if (s1State.health == com.envi.wispr.models.ModelHealth.READY &&
                                    (settings.s1Processing.automatic || selectedQualification != null &&
                                        (selectedQualification.backends + selectedQualification.failedAtRevision.keys).any { it in selectedImplemented })) {
                                    { next -> start(WriteKind.S1_PROCESSING) { onSetProcessing(next) } }
                                } else null,
                                onCloseChecks = onCancelProcessingChecks,
                                inline = true,
                                qualification = settings.s1Qualification,
                                contextId = selectedContextId,
                                latestObservation = settings.latestProcessingResult,
                                runtimeNote = if (selectedRuntime == com.envi.wispr.polish.S1RuntimeKind.PORTABLE_CPU) com.envi.wispr.polish.S1RuntimeKind.reason else null,
                                modelId = selectedLocalModel.wire,
                            )
                        }
                        LocalPolishModel.EG1_MICRO -> Eg1Strengths()
                    }
                    val fallback = LocalPolishModel.entries.firstOrNull { it != viewed && modelState(it).health == ModelHealth.READY }
                    LocalPolishDeliveryActions(viewed, viewedState, !saving, fallback) {
                        if (viewed == savedLocal) viewedLocal = null
                    }
                    DevelopmentModelCard()
                }
                RungOne.CLOUD -> CloudRungs(
                    settings = settings,
                    discovery = discovery,
                    displayed = displayed,
                    saving = saving,
                    savingKind = targetKind,
                    keyWriteCompleted = keyWriteCompleted,
                    writeError = writeError,
                    errorKind = errorKind,
                    onPickTile = { browsedName = it.name },
                    // An edited or abandoned draft takes its failure with it, so a reopened field never
                    // shows the previous key's rejection with a disabled Retry.
                    onClearKeyError = { if (errorKind == WriteKind.KEY) { writeError = null; errorKind = null } },
                    onStart = ::start,
                    onSave = onSave,
                    onClearProvider = onClearProvider,
                    onCheckKey = onCheckKey,
                    onKeyDraftChanged = onKeyDraftChanged,
                    onLoadCachedModels = onLoadCachedModels,
                )
            }
        }
    }

    if (pendingCloudProvider != null) {
        CloudReactivationDialog(
            provider = pendingCloudProvider,
            endpointLine = PolishLadder.cloudReactivationEndpointLine(pendingCloudProvider, settings.endpoint),
            confirmEnabled = !saving,
            onDismiss = { pendingCloudActivationName = null },
            onConfirm = {
                if (!saving && PolishLadder.canConfirmCloudReactivation(pendingCloudProvider, settings)) {
                    pendingCloudActivationName = null
                    cloudSetup = false
                    start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }
                }
            },
        )
    }
}

@Composable
private fun CloudReactivationDialog(
    provider: Provider,
    endpointLine: String?,
    confirmEnabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(PolishLadder.CLOUD_REACTIVATION_TITLE) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(provider.disclosure().summary, style = MaterialTheme.typography.bodyMedium)
                if (endpointLine != null) {
                    Text(
                        endpointLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(PolishLadder.CLOUD_REACTIVATION_DISMISS) }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(PolishLadder.CLOUD_REACTIVATION_CONFIRM) }
        },
    )
}

@Composable
internal fun RungHeader(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
internal fun ErrorLine(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun QuietCard(text: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = brandCardBorder(),
    ) {
        Text(text, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

/** One of the three rung-1 mode buttons, sized with at least 72 dp height so larger text scales cleanly. */
@Composable
private fun RungOneButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: @Composable (Color) -> Unit,
) {
    val stacked = LocalChoiceTilesStacked.current
    val fg = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier
            .heightIn(min = 72.dp)
            .let { if (stacked) it else it.fillMaxHeight() }
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceVariant,
        border = brandCardBorder(selected = selected),
    ) {
        if (stacked) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                glyph(fg)
                Text(label, style = MaterialTheme.typography.labelLarge, color = fg)
            }
        } else {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                glyph(fg)
                Text(label, style = MaterialTheme.typography.labelLarge, color = fg)
            }
        }
    }
}

@Composable
private fun OffGlyph(colour: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        drawCircle(colour, radius = w * 0.38f, center = androidx.compose.ui.geometry.Offset(w / 2, h / 2), style = androidx.compose.ui.graphics.drawscope.Stroke(width = w * 0.1f))
        drawLine(colour, androidx.compose.ui.geometry.Offset(w / 2, h * 0.22f), androidx.compose.ui.geometry.Offset(w / 2, h * 0.5f), strokeWidth = w * 0.1f)
    }
}

@Composable
private fun PhoneGlyph(colour: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        drawRoundRect(colour, topLeft = androidx.compose.ui.geometry.Offset(w * 0.25f, 0f), size = androidx.compose.ui.geometry.Size(w * 0.5f, h), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f), style = androidx.compose.ui.graphics.drawscope.Stroke(width = w * 0.1f))
        drawLine(colour, androidx.compose.ui.geometry.Offset(w * 0.42f, h * 0.82f), androidx.compose.ui.geometry.Offset(w * 0.58f, h * 0.82f), strokeWidth = w * 0.1f)
    }
}

@Composable
private fun CloudGlyph(colour: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        drawCircle(colour, radius = w * 0.22f, center = androidx.compose.ui.geometry.Offset(w * 0.35f, h * 0.58f))
        drawCircle(colour, radius = w * 0.28f, center = androidx.compose.ui.geometry.Offset(w * 0.58f, h * 0.48f))
        drawRoundRect(colour, topLeft = androidx.compose.ui.geometry.Offset(w * 0.15f, h * 0.55f), size = androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.32f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(h * 0.16f))
    }
}
