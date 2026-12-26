package com.envi.wispr.ui

import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import com.envi.wispr.providers.ModelAccess
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.capabilities
import com.envi.wispr.providers.disclosure
import com.envi.wispr.ui.theme.brandCardBorder

/** Rungs 2 to 4. Split out so every piece of rung-3 state is keyed on the displayed tile. */
@Composable
internal fun CloudRungs(
    settings: ProviderSettingsUiState,
    discovery: ProviderDiscoveryUiState,
    displayed: Provider?,
    saving: Boolean,
    savingKind: WriteKind?,
    keyWriteCompleted: Int,
    writeError: String?,
    errorKind: WriteKind?,
    onPickTile: (Provider) -> Unit,
    onClearKeyError: () -> Unit,
    onStart: (WriteKind, () -> Int) -> Unit,
    onSave: (Provider, String, String?, Int?) -> Int,
    onClearProvider: (Provider) -> Int,
    onCheckKey: (Provider, String?) -> Int,
    onKeyDraftChanged: (Provider) -> Unit,
    onLoadCachedModels: (Provider) -> Unit,
) {
    RungHeader("2 · PROVIDER")
    ChoiceTileGroup(labels = CloudProviders.map { it.capabilities().displayName }) {
        CloudProviders.forEach { option ->
            ProviderTileButton(
                option,
                selected = option == displayed,
                // The tile says whether this provider has a key, so all four answers are visible without
                // tapping each one (#103). Before this the only way to find a stored key was to open its
                // tile, and after a remove that made three surviving keys look deleted.
                hasKey = option in settings.storedProviders,
                enabled = !saving,
                onClick = { onPickTile(option) },
                modifier = Modifier.weight(1f),
            )
        }
    }
    if (settings.configured && settings.provider == Provider.SELF_HOSTED_POLISH) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.25f)),
            border = brandCardBorder(selected = true),
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Self-hosted · ${hostOf(settings.endpoint)}", style = MaterialTheme.typography.titleSmall)
                Text(
                    Provider.SELF_HOSTED_POLISH.disclosure().summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    // The self-hosted card is only drawn when self-hosted is the SELECTED provider, so it
                    // names itself rather than reading `settings.provider` a second time.
                    onClick = { onStart(WriteKind.REMOVE) { onClearProvider(Provider.SELF_HOSTED_POLISH) } },
                    enabled = !saving,
                ) { Text("Remove") }
                if (writeError != null && errorKind == WriteKind.REMOVE) ErrorLine(writeError)
            }
        }
    }
    if (displayed == null) return
    val name = displayed.capabilities().displayName

    // Everything below is keyed on the displayed tile, so switching tiles starts a fresh rung 3: the
    // previous tile's draft, a check cannot leak into another provider's field.
    // The draft and everything derived from it (the Check it ran, the save that Check produced) share ONE
    // survival policy: none of it outlives a recreation, so nothing can describe a key that is gone.
    var apiKey by remember(displayed) { mutableStateOf("") }
    var checkSequence by remember(displayed) { mutableStateOf<Int?>(null) }
    var savedForSequence by remember(displayed) { mutableStateOf<Int?>(null) }
    LaunchedEffect(displayed) { onLoadCachedModels(displayed) }

    val forTile = discovery.takeIf { it.provider == displayed }
    val draftListing = forTile?.takeIf { checkSequence != null && it.sequence == checkSequence }
    val checking = draftListing?.phase == ProviderDiscoveryUiState.Phase.CHECKING || (saving && savingKind == WriteKind.KEY)
    val failed = draftListing?.phase == ProviderDiscoveryUiState.Phase.FAILED || (writeError != null && errorKind == WriteKind.KEY)

    // An accepted Check saves at once with the suggested model, so "Key connected" is always a stored fact.
    LaunchedEffect(forTile?.phase, forTile?.sequence, checkSequence, apiKey.isBlank(), savedForSequence, saving) {
        if (forTile != null && PolishLadder.saveAtAccept(forTile, displayed, checkSequence, apiKey.isBlank(), savedForSequence, writePending = saving)) {
            val model = PolishLadder.defaultModel(displayed, forTile.models) ?: return@LaunchedEffect
            val sequence = checkSequence
            savedForSequence = sequence
            onStart(WriteKind.KEY) { onSave(displayed, model, apiKey, sequence) }
        }
    }
    // A completed KEY write means the draft has done its work, so drop it.
    LaunchedEffect(keyWriteCompleted) {
        if (keyWriteCompleted > 0) apiKey = ""
    }

    // Shown once above both FIELD and CONNECTED so the user reads what leaves this phone before
    // tapping Check (which auto-saves on success) or picking a model on another stored-key tile.
    Text(
        displayed.disclosure().summary,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    when (PolishLadder.keyRung(displayed, settings)) {
        KeyRung.FIELD -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RungHeader("3 · YOUR ${name.uppercase()} KEY", error = failed)
                Text(
                    "When an accepted key and a model are saved, cloud polish turns on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val pill = PolishLadder.keyPill(draftBlank = apiKey.isBlank(), checking = checking, failed = failed)
            val emptyListing = draftListing?.phase == ProviderDiscoveryUiState.Phase.LISTED && draftListing.models.isEmpty()
            val hint = when {
                checking -> "Asking $name which models this key can reach."
                failed -> (if (errorKind == WriteKind.KEY) writeError else null) ?: draftListing?.line ?: "$name did not accept this key."
                emptyListing -> draftListing?.line ?: "No models this key can use for polish."
                else -> "Encrypted in the Android Keystore. Never written to logs."
            }
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; checkSequence = null; onClearKeyError(); onKeyDraftChanged(displayed) },
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (failed) it.semantics { error(hint) } else it },
                placeholder = { Text(keyPlaceholder(displayed)) },
                isError = failed,
                supportingText = {
                    Text(
                        hint,
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                },
                trailingIcon = {
                    TextButton(
                        onClick = { checkSequence = onCheckKey(displayed, apiKey) },
                        enabled = pill.enabled && !saving,
                    ) { Text(pill.label) }
                },
                singleLine = true,
                enabled = !saving,
                visualTransformation = PasswordVisualTransformation(),
            )
            GetKeyLink(displayed)
            // The key listed nothing this app can use: nothing is stored until a model id is typed, and the
            // key and the id are then saved together, so a key never exists in storage without a model.
            if (draftListing != null && PolishLadder.needsTypedModel(draftListing, displayed, checkSequence, apiKey.isBlank())) {
                var typedModel by remember(displayed, checkSequence) { mutableStateOf("") }
                OutlinedTextField(
                    value = typedModel,
                    onValueChange = { typedModel = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Model id") },
                    supportingText = { Text("$name listed no chat model for this key. Type the model id you want to use.") },
                    singleLine = true,
                    enabled = !saving,
                    trailingIcon = {
                        TextButton(
                            onClick = {
                                val sequence = checkSequence
                                savedForSequence = sequence
                                onStart(WriteKind.KEY) { onSave(displayed, typedModel.trim(), apiKey, sequence) }
                            },
                            enabled = !saving && PolishLadder.typedModelValid(typedModel),
                        ) { Text("Use this model") }
                    },
                )
            }
        }
        KeyRung.CONNECTED -> {
            // ONE LINE, no card (founder 2026-09-02). The card was 92 dp tall to say one thing: its title
            // wrapped to two lines, a Keystore line sat under it, and card padding wrapped the lot. The
            // model count it carried is repeated verbatim by rung 4's header one line below, and the
            // Keystore sentence still shows under the field while a key is being entered, which is when
            // it answers a question anyone is asking.
            //
            // Remove is the only action. Replace was a safe in-place swap that kept the old key live until
            // a new one was accepted, and the founder chose remove-then-enter over carrying a second
            // control for it; #94 already leaves the tab on Cloud with an empty field, so adding another
            // key is the very next thing on screen.
            //
            // TextButton rather than a clickable Text, so the target is Material's minimum interactive
            // size rather than the height of the word.
            //
            // The 48 dp floor in docs/enviouswispr-android-architecture.md is MET, and no explicit
            // heightIn is needed to meet it. Do not add one on the strength of a view-tree reading: the
            // dump UNDER-REPORTS this node by about 3 dp, proven by asking for 72 dp and reading 67.7 dp,
            // and asking for 48 dp reads 45.0 dp exactly as asking for nothing does. An earlier round of
            // this work took that 45.0 for a shortfall and added a modifier that changed nothing.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CheckGlyph()
                RungHeader("3 · KEY CONNECTED", modifier = Modifier.weight(1f))
                // Removes the key of the tile this row is about, which after #103 need not be the active
                // provider: a connected row is drawn for every stored key.
                TextButton(onClick = { onStart(WriteKind.REMOVE) { onClearProvider(displayed) } }, enabled = !saving) { Text("Remove") }
            }
            if (writeError != null && errorKind == WriteKind.REMOVE) ErrorLine(writeError)

            ModelRung(
                provider = displayed,
                settings = settings,
                discovery = forTile,
                saving = saving,
                writeError = writeError?.takeIf { errorKind == WriteKind.MODEL },
                onPick = { id -> onStart(WriteKind.MODEL) { onSave(displayed, id, null, null) } },
                onRefresh = { onCheckKey(displayed, null) },
            )
        }
    }
}

/** Rung 4: the live list (#84) for the connected provider; a row tap saves that model. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelRung(
    provider: Provider,
    settings: ProviderSettingsUiState,
    discovery: ProviderDiscoveryUiState?,
    saving: Boolean,
    writeError: String?,
    onPick: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    var query by remember(provider) { mutableStateOf("") }
    val savedModel = savedModelFor(provider, settings)
    // Only a listing that describes the STORED key shows under a connected row; a draft's list never does.
    val models = discovery?.takeIf { it.usedStoredKey }?.models ?: emptyList()
    val refreshing = discovery?.phase == ProviderDiscoveryUiState.Phase.CHECKING
    val rows = ModelListPresentation.present(provider, models, query, savedModel)
    val allRows = ModelListPresentation.present(provider, models, "", savedModel)
    val countLine = if (models.isEmpty()) null else ModelListPresentation.countLine(allRows, rows.count { !it.typed }, query) +
        (if (discovery?.fromCache == true && discovery.fetchedAt != null) " · from ${relativeAge(discovery.fetchedAt)}" else "")

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
        RungHeader("4 · MODEL")
        Text(
            countLine ?: if (refreshing) "Loading the models this key can use" else "Tap Refresh to load the models this key can use.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
        )
    }
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("Search models") },
        singleLine = true,
        trailingIcon = if (query.isNotEmpty()) {
            {
                TextButton(
                    onClick = { query = "" },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) { Text("Clear") }
            }
        } else null,
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Newest first", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .padding(end = 4.dp)
                .clearAndSetSemantics { contentDescription = "Cost, speed, accuracy" },
        ) {
            listOf("C", "S", "A").forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    // About four and a half rows at standard scale (taller at large text), then the region scrolls on its
    // own; the bounded height is what makes a vertical scroll legal inside the tab's own list. Small result
    // sets (<= 4 rows, e.g. a single typed long model ID at 200% scale) stay in the outer list so they never
    // trap vertical scrolling inside a shorter nested viewport.
    val listMaxHeight = if (LocalDensity.current.fontScale >= 1.35f) 360.dp else 270.dp
    val listScrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .let { if (rows.size > 4) it.heightIn(max = listMaxHeight).verticalScroll(listScrollState) else it }
            .selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEach { row ->
            val selected = row.id == settings.model && row.id == savedModel
            val locked = row.access == ModelAccess.UNAVAILABLE
            Card(
                onClick = { if (!selected) onPick(row.id) },
                enabled = !saving && row.selectable,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        this.selected = selected
                        role = Role.RadioButton
                    },
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    disabledContainerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    disabledContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                border = brandCardBorder(selected = selected),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val selectedFg = MaterialTheme.colorScheme.onSecondaryContainer
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                row.id,
                                style = MaterialTheme.typography.bodyLarge,
                                color = when {
                                    selected -> selectedFg
                                    locked -> MaterialTheme.colorScheme.onSurfaceVariant
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                            )
                            if (row.tag != null) {
                                Text(
                                    row.tag,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) selectedFg else MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        if (row.note != null) {
                            Text(
                                row.note,
                                style = MaterialTheme.typography.bodySmall,
                                color = when {
                                    selected -> selectedFg
                                    locked -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                    if (row.cost != null && row.speed != null && row.accuracy != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { ScoreDots("Cost", row.cost); ScoreDots("Speed", row.speed); ScoreDots("Accuracy", row.accuracy) }
                    }
                }
            }
        }
    }
    if (writeError != null) ErrorLine(writeError)
    // A stored-key Refresh that failed keeps the previous listing (the view model keeps it) and says why here.
    if (discovery?.usedStoredKey == true && discovery.phase == ProviderDiscoveryUiState.Phase.FAILED && discovery.line != null) ErrorLine(discovery.line)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(
            "C cost · S speed · A accuracy.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRefresh, enabled = !saving && !refreshing) { Text(if (refreshing) "Refreshing" else "Refresh") }
    }
}

/**
 * The way out of a key field for someone who has no key (#97).
 *
 * A real link, not a styled button: `LinkAnnotation.Url` gives it link semantics, so TalkBack announces it
 * as a link rather than as text, and the whole string is one focus target.
 *
 * The intent is fired here rather than left to the default handler, so a device that cannot open a browser
 * declines quietly instead of throwing `ActivityNotFoundException` out of a click. The user is not left
 * with nothing: the domain is IN the visible text, so it can be read and typed. That is the accepted
 * limit rather than a closed window, and it is why the domain is shown at all.
 */
@Composable
private fun GetKeyLink(provider: Provider) {
    val portal = keyPortal(provider) ?: return
    val context = LocalContext.current
    val style = SpanStyle(
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
    )
    val text = buildAnnotatedString {
        val link = LinkAnnotation.Url(
            url = portal.url,
            styles = TextLinkStyles(style = style),
        ) {
            val uri = android.net.Uri.parse((it as LinkAnnotation.Url).url)
            runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        withLink(link) { append("Get your key at ${portal.domain}") }
    }
    // A link's touch target is its LINE BOX, not the composable's bounds, so padding the Text would not
    // have helped: measured 16 dp tall before this, against the 48 dp floor in
    // docs/enviouswispr-android-architecture.md. Growing the line height grows the box the link is hit in.
    // Converted from dp rather than written as sp, so a user on a small font scale still gets 48 dp.
    val minTarget = with(LocalDensity.current) { 48.dp.toSp() }
    val body = MaterialTheme.typography.bodySmall
    // Never SHRINK the line: bodySmall is far below the floor today, but comparing rather than assuming
    // means a later typography change cannot silently make the target smaller through this line.
    val lineHeight = if (body.lineHeight.isSp && body.lineHeight.value > minTarget.value) body.lineHeight else minTarget
    Text(
        text,
        style = body.copy(lineHeight = lineHeight),
        modifier = Modifier.padding(top = 2.dp),
    )
}

private fun keyPlaceholder(provider: Provider): String = when (provider) {
    Provider.OPENAI -> "sk-proj-…"
    Provider.GEMINI -> "AIza…"
    Provider.CLAUDE -> "sk-ant-…"
    Provider.SELF_HOSTED_POLISH -> ""
}

@Composable
private fun ProviderTileButton(
    provider: Provider,
    selected: Boolean,
    hasKey: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stacked = LocalChoiceTilesStacked.current
    val fg = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val name = provider.capabilities().displayName
    Surface(
        modifier = modifier
            .heightIn(min = 76.dp)
            .let { if (stacked) it else it.fillMaxHeight() }
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            // The dot is decoration to a screen reader; the tile says the same thing in words instead, so
            // the state is announced once rather than as an unlabelled mark beside a name.
            .semantics(mergeDescendants = true) { contentDescription = if (hasKey) "$name, key connected" else name },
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
                ProviderTile(provider, tint = fg, size = 26.dp)
                Text(name, style = MaterialTheme.typography.labelLarge, color = fg, modifier = Modifier.weight(1f))
                if (hasKey) {
                    Box(
                        Modifier.size(7.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape),
                    )
                }
            }
        } else {
            Box(Modifier.fillMaxSize()) {
                Column(
                    Modifier.fillMaxSize().padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    ProviderTile(provider, tint = fg, size = 26.dp)
                    Spacer(Modifier.height(6.dp))
                    Text(name, style = MaterialTheme.typography.labelLarge, color = fg)
                }
                if (hasKey) {
                    Box(
                        Modifier.align(Alignment.TopEnd).padding(6.dp).size(7.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckGlyph() {
    val colour = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val w = size.width; val h = size.height
        val path = androidx.compose.ui.graphics.Path().apply { moveTo(w * 0.15f, h * 0.55f); lineTo(w * 0.42f, h * 0.8f); lineTo(w * 0.88f, h * 0.22f) }
        drawPath(path, colour, style = androidx.compose.ui.graphics.drawscope.Stroke(width = w * 0.14f))
    }
}
