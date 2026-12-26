package com.envi.wispr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.envi.wispr.privacy.PrivacyDisclosures

/**
 * The privacy boundary in the app's own words (issue #176): what stays, what leaves for telemetry, and
 * the policy. The sentences are `PrivacyDisclosures`'s, the enforcer file, so this page cannot drift
 * from what the sanitizer and the identity file actually guarantee. [showDetailedLog] is
 * [detailedLogSentenceShown]'s answer (#378).
 */
/** #378 D5: the detailed-log sentence shows while the switch is on OR while a log file or shared export remains. */
internal fun detailedLogSentenceShown(detailedLogOn: Boolean, retainedFilesExist: Boolean): Boolean =
    detailedLogOn || retainedFilesExist

@Composable
internal fun PrivacyPage(showDetailedLog: Boolean) {
    val uriHandler = LocalUriHandler.current
    var policyUnavailableCount by rememberSaveable { mutableIntStateOf(0) }
    ScreenContainer(subtitle = SettingsPage.Privacy.subtitle) {
        if (showDetailedLog) {
            Card {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Detailed log", style = MaterialTheme.typography.titleMedium)
                    Text(
                        PrivacyDisclosures.DETAILED_LOG,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Card {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Your voice stays with you", style = MaterialTheme.typography.titleMedium)
                Text(
                    PrivacyDisclosures.ON_DEVICE_SUMMARY,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Card {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Usage and crash reports", style = MaterialTheme.typography.titleMedium)
                Text(
                    PrivacyDisclosures.TELEMETRY_SUMMARY,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    PrivacyDisclosures.TELEMETRY_VENDORS,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Card {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Feedback you choose to send", style = MaterialTheme.typography.titleMedium)
                Text(PrivacyDisclosures.FEEDBACK, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        FilledTonalButton(
            onClick = {
                val opened = runCatching { uriHandler.openUri(PrivacyDisclosures.POLICY_URL) }.isSuccess
                policyUnavailableCount = if (opened) 0 else policyUnavailableCount + 1
            },
        ) {
            Text("Read the privacy policy")
        }
        if (policyUnavailableCount > 0) {
            val bringIntoView = remember { BringIntoViewRequester() }
            LaunchedEffect(policyUnavailableCount) {
                withFrameNanos { }
                bringIntoView.bringIntoView()
            }
            Text(
                PrivacyDisclosures.POLICY_UNAVAILABLE_HINT,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.bringIntoViewRequester(bringIntoView),
            )
        }
    }
}
