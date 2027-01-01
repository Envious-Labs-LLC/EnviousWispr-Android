package com.envi.wispr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarHost
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.envi.wispr.BuildConfig
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.settings.AppPreferencesState

/**
 * The four tabs in the bottom bar, and nothing else.
 *
 * Names and order follow the macOS reference implementation's `SettingsSection`, where `speechEngine`
 * is labelled "Transcription" and `wordCorrection` is labelled "Dictionary". Anything that is not one
 * of these four is a [SettingsPage] opened from a tab or the drawer.
 */
internal enum class AppDestination(val label: String) {
    History("History"),
    Dictionary("Dictionary"),
    Transcription("Transcription"),
    Polish("AI Polish"),
}

/** Groups appear in this order in the drawer. */
internal enum class SettingsPageGroup(val heading: String) {
    RECORD("Recording"),
    OUTPUT("Text"),
    SYSTEM("Setup and data"),
    APP("App"),
}

/**
 * A full-screen settings page, reachable from the drawer or, when not [inDrawer], from its own tab; always with a back control.
 *
 * This enum is the whole menu: the drawer is rendered from [entries] grouped by [group], so a page
 * added here appears without a second edit, and a page that exists cannot be unreachable.
 */
internal enum class SettingsPage(
    val group: SettingsPageGroup,
    val title: String,
    val subtitle: String,
    /** A page the drawer and a saved route show only once the Developer options are unlocked (#378). */
    val hiddenUntilUnlocked: Boolean = false,
    /** False for a page its own tab opens, so the drawer does not repeat it (#644). */
    val inDrawer: Boolean = true,
    val drawerDetail: String? = null,
) {
    FloatingButton(SettingsPageGroup.RECORD, "Floating button", "Choose where the button appears and how it looks."),
    Microphone(SettingsPageGroup.RECORD, "Microphone", "The microphone EnviousWispr listens with."),
    Sounds(SettingsPageGroup.RECORD, "Sounds", "What you feel and hear when recording starts and stops.", drawerDetail = "and vibration"),
    MemoryAndProcessing(
        SettingsPageGroup.RECORD,
        "Memory and processing",
        "How long the speech model stays loaded, and where it runs.",
        inDrawer = false,
    ),
    Snippets(SettingsPageGroup.OUTPUT, "Snippets", "Insert saved text with a spoken shortcut.", inDrawer = false),
    Clipboard(
        SettingsPageGroup.OUTPUT,
        "Clipboard",
        "How your words reach the clipboard and the app you are typing in.",
        drawerDetail = "and insertion",
    ),
    Permissions(
        SettingsPageGroup.SYSTEM,
        "Permissions",
        "The microphone and accessibility access EnviousWispr needs.",
    ),
    Storage(
        SettingsPageGroup.SYSTEM,
        "Storage",
        "Space used by files in the models folder.",
        drawerDetail = "and downloads",
    ),
    Privacy(
        SettingsPageGroup.SYSTEM,
        "Privacy",
        "What stays on this phone, and the little that leaves it.",
    ),
    Appearance(SettingsPageGroup.APP, "Appearance", "How EnviousWispr looks on this phone."),
    WhatsNew(SettingsPageGroup.APP, "What's New", "The latest improvements and fixes in this release."),
    Licenses(
        SettingsPageGroup.APP,
        "Open Source Licenses",
        "EnviousWispr is built on open source. The third-party notices.",
    ),
    Developer(
        SettingsPageGroup.APP,
        "Developer",
        "Detailed log and saved recordings, for finding problems.",
        hiddenUntilUnlocked = true,
    ),
    ;

    /** Whether this page may show: always, or once the Developer options are unlocked. */
    fun visible(developerUnlocked: Boolean): Boolean = !hiddenUntilUnlocked || developerUnlocked
}


/**
 * What is on screen right now: one of the four tabs, or one settings page on top of them.
 *
 * A sealed type rather than a nullable pair, so the `when` that renders it is exhaustive in the
 * compiler's eyes and a new tab or a new page cannot silently fall into an `else`.
 */
internal sealed interface Screen {
    data class Tab(val destination: AppDestination) : Screen

    data class Page(val page: SettingsPage) : Screen
}

/** What the scaffold needs to know about a page on top of the tabs: its title. Null means a tab is showing. */
internal data class PageChrome(val title: String)

/**
 * The chrome around whatever is on screen: the top bar with its one navigation control, and the
 * bottom bar, which is present only while a tab is showing.
 *
 * [content] receives the modifier carrying the scaffold's insets, so no screen adds its own status-bar
 * padding and no screen can forget it. [topBarBadge], when non-null, renders before the mic button on
 * whichever destination supplies it; every other destination omits it and sees no change.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun AppScaffold(
    destination: AppDestination,
    page: PageChrome?,
    snackbarHostState: SnackbarHostState,
    onOpenDrawer: () -> Unit,
    onBack: () -> Unit,
    onSelectDestination: (AppDestination) -> Unit,
    onStartDictation: () -> Unit,
    onFeedback: () -> Unit,
    topBarBadge: (@Composable () -> Unit)? = null,
    hasUnreadWhatsNew: Boolean = false,
    onOpenSearch: (() -> Unit)? = null,
    inlineIndex: (@Composable () -> Unit)? = null,
    railSelection: AppDestination? = destination,
    content: @Composable (Modifier) -> Unit,
) {
    val layout = currentWindowLayout()
    Row(Modifier.fillMaxSize()) {
        if (layout != WindowLayout.Compact) {
            DestinationRail(layout, railSelection, hasUnreadWhatsNew, onSelectDestination, onOpenDrawer)
        }
        if (inlineIndex != null) {
            Box(
                Modifier.width(if (layout == WindowLayout.Expanded) 388.dp else 332.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .safeDrawingPadding(),
            ) {
                inlineIndex()
            }
        }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val stackBadgeBelowBar = page == null &&
                        topBarBadge != null &&
                        (maxWidth < 380.dp || LocalDensity.current.fontScale >= 1.3f)
                    Column {
                        TopAppBar(
                            title = {
                                Text(
                                    page?.title ?: destination.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            navigationIcon = {
                                if (page == null && layout == WindowLayout.Compact) {
                                    IconButton(
                                        onClick = onOpenDrawer,
                                        modifier = Modifier.semantics {
                                            contentDescription = "Open settings menu"
                                            if (hasUnreadWhatsNew) stateDescription = "New release notes"
                                        },
                                    ) {
                                        BadgedBox(
                                            badge = {
                                                if (hasUnreadWhatsNew) {
                                                    Badge(containerColor = MaterialTheme.colorScheme.primary)
                                                }
                                            },
                                        ) { MenuGlyph() }
                                    }
                                } else if (page != null && inlineIndex == null) {
                                    IconButton(
                                        onClick = onBack,
                                        modifier = Modifier.semantics { contentDescription = "Back" },
                                    ) { BackGlyph() }
                                }
                            },
                            actions = {
                                if (page != null && inlineIndex == null && onOpenSearch != null) {
                                    IconButton(
                                        onClick = onOpenSearch,
                                        modifier = Modifier.semantics { contentDescription = "Search settings"; role = Role.Button },
                                    ) {
                                        SettingsSearchGlyph()
                                    }
                                }
                                IconButton(onClick = onFeedback,
                                    modifier = Modifier.semantics { contentDescription = "Send feedback"; role = Role.Button }) {
                                    FeedbackBugGlyph()
                                }
                                if (page == null) {
                                    if (!stackBadgeBelowBar) {
                                        topBarBadge?.invoke()
                                    }
                                    IconButton(
                                        onClick = onStartDictation,
                                        modifier = Modifier.semantics {
                                            contentDescription = "Start dictation"
                                            role = Role.Button
                                        },
                                    ) {
                                        MicrophoneGlyph(
                                            Modifier.size(24.dp),
                                            color = MaterialTheme.colorScheme.primary,
                                            decorative = true,
                                        )
                                    }
                                }
                            },
                        )
                        if (stackBadgeBelowBar) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(TopAppBarDefaults.topAppBarColors().containerColor)
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                topBarBadge?.invoke()
                            }
                        }
                    }
                }
            },
            bottomBar = {
                if (page == null && layout == WindowLayout.Compact) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val twoByTwoTabs = maxWidth < 360.dp || LocalDensity.current.fontScale >= 1.35f
                        if (twoByTwoTabs) {
                            Surface(
                                color = NavigationBarDefaults.containerColor,
                                contentColor = contentColorFor(NavigationBarDefaults.containerColor),
                                tonalElevation = NavigationBarDefaults.Elevation,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                                        .selectableGroup(),
                                ) {
                                    AppDestination.entries.chunked(2).forEach { rowItems ->
                                        Row(Modifier.fillMaxWidth()) {
                                            rowItems.forEach { item ->
                                                AppNavigationItem(
                                                    item = item,
                                                    selected = item == destination,
                                                    onClick = { onSelectDestination(item) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            NavigationBar {
                                AppDestination.entries.forEach { item ->
                                    AppNavigationItem(
                                        item = item,
                                        selected = item == destination,
                                        onClick = { onSelectDestination(item) },
                                    )
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            content(
                Modifier
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding(),
            )
        }
    }
}

@Composable
private fun RowScope.AppNavigationItem(
    item: AppDestination,
    selected: Boolean,
    onClick: () -> Unit,
) {
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = { DestinationIcon(item, selected) },
        label = {
            Text(
                item.label,
                maxLines = 2,
                softWrap = true,
                textAlign = TextAlign.Center,
                overflow = TextOverflow.Ellipsis,
            )
        },
        // The LABEL only. Material tints it with `secondary`, a DIFFERENT purple
        // from the accent every other tinted thing uses, and on the one bar
        // always on screen two near-identical purples read as a mistake rather
        // than a hierarchy. Measured before this change: #C38BF5 on the label
        // against #A78BFA on the microphone and the drawer headings.
        //
        // `selectedIconColor` is deliberately NOT set here, because it would do
        // nothing: `DestinationIcon` is a `Canvas` that picks its own colour
        // from `onSecondaryContainer`, so the glyph never reads this value.
        // Measured after: the glyph is #E5C4FF on the #612B8F pill.
        colors = NavigationBarItemDefaults.colors(
            selectedTextColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

/**
 * The drawer, rendered from [SettingsPage.entries] grouped by [SettingsPageGroup], so the menu cannot
 * drift from the set of pages that exist.
 */
@Composable
internal fun SettingsDrawerSheet(
    current: SettingsPage?,
    developerUnlocked: Boolean,
    hasUnreadWhatsNew: Boolean = false,
    onVersionTap: () -> Unit,
    onPick: (SettingsPage) -> Unit,
    onOpenSearch: (() -> Unit)? = null,
    preferences: AppPreferencesState = AppPreferencesState(),
    autoPaste: AutoPasteAvailability = AutoPasteAvailability.NOT_PERMITTED,
    onClose: (() -> Unit)? = null,
    inline: Boolean = false,
) {
    val contents: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            SettingsDrawerHeader(onClose)
            if (onOpenSearch != null) {
                Surface(
                    onClick = onOpenSearch,
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = "Search settings"
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SettingsSearchGlyph()
                        Text(
                            "Search settings",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            SettingsPageGroup.entries.forEach { group ->
                val pages = SettingsPage.entries.filter { it.group == group && it.visible(developerUnlocked) && it.inDrawer }
                if (pages.isEmpty()) return@forEach
                Text(
                    group.heading,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(start = 4.dp, top = 12.dp, bottom = 5.dp)
                        .semantics { heading() },
                )
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
                    Column {
                        pages.forEachIndexed { index, page ->
                            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.surfaceContainer)
                            SettingsDrawerRow(
                                page = page,
                                selected = page == current,
                                preferences = preferences,
                                autoPaste = autoPaste,
                                unread = page == SettingsPage.WhatsNew && hasUnreadWhatsNew,
                                onClick = { onPick(page) },
                            )
                        }
                    }
                }
            }
            // Seven taps within three seconds unlock the Developer page (#378 D1); the count lives in the shell.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClick = onVersionTap)
                    .padding(horizontal = 4.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Version ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (inline) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLow) { contents() }
    } else {
        ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow) { contents() }
    }
}

@Composable
private fun DestinationRail(
    layout: WindowLayout,
    destination: AppDestination?,
    unread: Boolean,
    onSelect: (AppDestination) -> Unit,
    onSettings: () -> Unit,
) {
    val expanded = layout == WindowLayout.Expanded
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.width(layout.railWidth.dp).fillMaxHeight(), color = colors.surfaceContainerLow) {
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(10.dp, 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.padding(vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(34.dp)) { drawLips(center.x, center.y, size.width, 0f) }
                if (expanded) Text("EnviousWispr", style = MaterialTheme.typography.titleMedium)
            }
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppDestination.entries.forEach { item ->
                    val active = item == destination
                    Surface(shape = RoundedCornerShape(32.dp),
                        color = if (active) colors.secondaryContainer else colors.surfaceContainerLow) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .selectable(active, role = Role.Tab) { onSelect(item) }
                                .semantics { if (!expanded) contentDescription = item.label }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = if (expanded) Arrangement.spacedBy(10.dp) else Arrangement.Center,
                        ) {
                            DestinationIcon(item, active)
                            if (expanded) Text(item.label, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            Spacer(Modifier.heightIn(min = 16.dp))
            Surface(onClick = onSettings, shape = RoundedCornerShape(32.dp),
                color = if (destination == null) colors.secondaryContainer else colors.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = "Open settings menu"
                    if (unread) stateDescription = "New release notes"
                }) {
                Row(Modifier.heightIn(min = 56.dp).padding(12.dp),
                    horizontalArrangement = if (expanded) Arrangement.spacedBy(10.dp) else Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    BadgedBox(badge = { if (unread) Badge() }) { GearGlyph() }
                    if (expanded) Text("Settings", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun DestinationIcon(destination: AppDestination, selected: Boolean) {
    val color = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Canvas(
        modifier = Modifier.size(24.dp),
    ) {
        val stroke = Stroke(width = 2.1.dp.toPx(), cap = StrokeCap.Round)
        when (destination) {
            AppDestination.History -> {
                drawCircle(color, radius = size.minDimension * 0.34f, style = stroke)
                drawLine(
                    color,
                    Offset(size.width * 0.50f, size.height * 0.50f),
                    Offset(size.width * 0.50f, size.height * 0.29f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color,
                    Offset(size.width * 0.50f, size.height * 0.50f),
                    Offset(size.width * 0.66f, size.height * 0.60f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round,
                )
            }
            AppDestination.Dictionary -> {
                drawLine(color, Offset(size.width * 0.24f, size.height * 0.78f), Offset(size.width * 0.47f, size.height * 0.22f), stroke.width, StrokeCap.Round)
                drawLine(color, Offset(size.width * 0.47f, size.height * 0.22f), Offset(size.width * 0.69f, size.height * 0.78f), stroke.width, StrokeCap.Round)
                drawLine(color, Offset(size.width * 0.31f, size.height * 0.59f), Offset(size.width * 0.62f, size.height * 0.59f), stroke.width, StrokeCap.Round)
                drawCircle(color, size.minDimension * 0.055f, Offset(size.width * 0.78f, size.height * 0.29f))
            }
            AppDestination.Transcription -> {
                // A waveform, matching the macOS Transcription page's `waveform` symbol.
                listOf(0.18f to 0.22f, 0.34f to 0.40f, 0.50f to 0.32f, 0.66f to 0.40f, 0.82f to 0.22f)
                    .forEach { (x, halfHeight) ->
                        drawLine(
                            color,
                            Offset(size.width * x, size.height * (0.5f - halfHeight)),
                            Offset(size.width * x, size.height * (0.5f + halfHeight)),
                            stroke.width,
                            StrokeCap.Round,
                        )
                    }
            }
            AppDestination.Polish -> {
                // Three sparkles, matching the macOS AI Polish page's `sparkles` symbol.
                listOf(
                    Triple(0.38f, 0.38f, 0.26f),
                    Triple(0.72f, 0.24f, 0.14f),
                    Triple(0.70f, 0.72f, 0.16f),
                ).forEach { (cx, cy, radius) ->
                    val path = Path().apply {
                        moveTo(size.width * cx, size.height * (cy - radius))
                        lineTo(size.width * (cx + radius * 0.32f), size.height * (cy - radius * 0.32f))
                        lineTo(size.width * (cx + radius), size.height * cy)
                        lineTo(size.width * (cx + radius * 0.32f), size.height * (cy + radius * 0.32f))
                        lineTo(size.width * cx, size.height * (cy + radius))
                        lineTo(size.width * (cx - radius * 0.32f), size.height * (cy + radius * 0.32f))
                        lineTo(size.width * (cx - radius), size.height * cy)
                        lineTo(size.width * (cx - radius * 0.32f), size.height * (cy - radius * 0.32f))
                        close()
                    }
                    drawPath(path, color, style = stroke)
                }
            }
        }
    }
}

/** The hamburger. Three lines, drawn rather than imported, like every other glyph in the navigation chrome. */
@Composable
private fun MenuGlyph() {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.size(24.dp)) {
        val stroke = 2.1.dp.toPx()
        listOf(0.28f, 0.50f, 0.72f).forEach { y ->
            drawLine(
                color,
                Offset(size.width * 0.17f, size.height * y),
                Offset(size.width * 0.83f, size.height * y),
                stroke,
                StrokeCap.Round,
            )
        }
    }
}

/** The back arrow on every settings page. */
@Composable
private fun BackGlyph() {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.size(24.dp)) {
        val stroke = 2.1.dp.toPx()
        drawLine(
            color,
            Offset(size.width * 0.80f, size.height * 0.50f),
            Offset(size.width * 0.22f, size.height * 0.50f),
            stroke,
            StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(size.width * 0.44f, size.height * 0.28f),
            Offset(size.width * 0.22f, size.height * 0.50f),
            stroke,
            StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(size.width * 0.44f, size.height * 0.72f),
            Offset(size.width * 0.22f, size.height * 0.50f),
            stroke,
            StrokeCap.Round,
        )
    }
}

/** The magnifying glass used in the settings drawer trigger, settings sub-page bar, and search field. */
@Composable
internal fun SettingsSearchGlyph() {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(20.dp)) {
        val stroke = 2.dp.toPx()
        val radius = size.minDimension * 0.30f
        val center = Offset(size.width * 0.42f, size.height * 0.42f)
        drawCircle(color, radius, center, style = Stroke(width = stroke))
        drawLine(
            color,
            Offset(center.x + radius * 0.72f, center.y + radius * 0.72f),
            Offset(size.width * 0.86f, size.height * 0.86f),
            stroke,
            StrokeCap.Round,
        )
    }
}

/**
 * The two saved route strings, resolved (#190). A saved name from a build whose enum had other members resolves
 * to nothing, so the tab falls back to the landing tab rather than crashing and a vanished page shows the tab
 * beneath it. These are the only readers of those saved strings.
 */
internal object AppRoutes {
    fun destination(savedName: String): AppDestination =
        AppDestination.entries.firstOrNull { it.name == savedName } ?: AppDestination.History

    fun settingsPage(savedName: String?, developerUnlocked: Boolean): SettingsPage? =
        savedName?.let { saved -> SettingsPage.entries.firstOrNull { it.name == saved } }
            ?.takeIf { it.visible(developerUnlocked) }
}
