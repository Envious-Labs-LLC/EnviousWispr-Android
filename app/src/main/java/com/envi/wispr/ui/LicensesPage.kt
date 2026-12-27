package com.envi.wispr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * GPLv3 Appropriate Legal Notice displayed prominently at the top of the Open Source Licenses UI (GPLv3 §0, §5(d)).
 */
internal const val ENVIOUS_WISPR_LEGAL_NOTICE =
    "EnviousWispr for Android\n" +
        "Copyright (C) 2026 Envious Labs LLC\n" +
        "Licensed under GNU GPL v3 (NO WARRANTY). Licensees may convey under GPLv3; " +
        "verbatim GPLv3 and dependency notices follow below. " +
        "Source: https://github.com/Envious-Labs-LLC/EnviousWispr-Android"

/**
 * Reads all notices assets on [io] and splits them into paragraphs (audit P1-3, W2-05). About 1.9 MB of text, so it
 * is read only while Licenses is shown and never on the main thread, and each paragraph becomes its own lazy item so
 * the page never lays out the whole text at once. A missing asset shows its own sentence and keeps the remaining parts.
 */
internal suspend fun loadLicenseNotices(
    open: (String) -> InputStream,
    io: CoroutineDispatcher = Dispatchers.IO,
): List<String> = withContext(io) {
    val main = readNotice(open, "THIRD_PARTY_NOTICES.txt", "Third-party notices are unavailable in this build.")
    ensureActive()
    val deps = readNotice(open, "THIRD_PARTY_NOTICES_DEPS.txt", "Dependency and embedded notices are unavailable in this build.")
    ensureActive()
    // The Rust crates in the dictionary word reader, generated with the repository notices (#574).
    val rust = readNotice(open, "THIRD_PARTY_NOTICES_RUST.txt", "Notices for the dictionary word reader are unavailable in this build.")
    "$ENVIOUS_WISPR_LEGAL_NOTICE\n\n$main\n\n$deps\n\n$rust"
        .split("\n\n")
        .map { it.trim('\n') }
        .filter(String::isNotBlank)
}

private fun readNotice(open: (String) -> InputStream, name: String, fallback: String): String =
    runCatching { open(name).bufferedReader().use { it.readText() } }.getOrElse { failure ->
        if (failure is CancellationException) throw failure
        fallback
    }

@Composable
internal fun LicensesPage() {
    val assets = LocalContext.current.assets
    val paragraphs by produceState<List<String>?>(initialValue = null, assets) {
        value = loadLicenseNotices(assets::open)
    }
    val loaded = paragraphs
    val contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp)
    if (loaded == null) {
        // Outside the notices list: that list is first composed with every paragraph, so a scroll position saved across
        // rotation is applied to the full list instead of being clamped to a two-item one.
        Column(
            modifier = Modifier.fillMaxSize().padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                SettingsPage.Licenses.subtitle,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().widthIn(max = 900.dp),
            )
            Notice("Loading notices", Modifier.fillMaxWidth().widthIn(max = 900.dp))
        }
        return
    }
    // Its own list, not ScreenContainer's one item: the same padding, spacing and width, one item per paragraph.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Text(
                SettingsPage.Licenses.subtitle,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().widthIn(max = 900.dp),
            )
        }
        items(loaded) { paragraph -> Notice(paragraph, Modifier.fillMaxWidth().widthIn(max = 900.dp)) }
    }
}

@Composable
private fun Notice(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
