package com.envi.wispr.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.envi.wispr.processing.*
import com.envi.wispr.ui.theme.brandCardBorder

/** This surface renders qualified options; it never discovers hardware or runs a model itself. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ProcessingPreferenceCard(
    model: String,
    preference: ProcessingPreference,
    implemented: Set<ProcessingBackend>,
    qualified: Set<ProcessingBackend>,
    checks: Map<ProcessingBackend, ProcessingCheckStatus?>,
    enabled: Boolean,
    error: String?,
    onSave: (ProcessingPreference) -> Unit,
    onCheck: ((ProcessingBackend) -> Unit)?,
    onRetry: ((ProcessingPreference) -> Unit)? = null,
    latestResult: String? = null,
    onCloseChecks: () -> Unit = {},
    modelReady: Boolean = true,
    inline: Boolean = false,
    failedBackends: Set<ProcessingBackend> = emptySet(),
    failedAtRevision: Map<ProcessingBackend, Long> = emptyMap(),
    attemptedFailedBackends: Set<ProcessingBackend> = emptySet(),
    gpuEvidenceStamp: ProcessingEvidenceStamp? = null,
    latestObservation: ProcessingObservation? = null,
    runtimeNote: String? = null,
    modelId: String = "s1-mini",
    contextId: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { onCloseChecks() } }
    val order = (preference.customOrder ?: BackendOrder.DEFAULT).backends
    val available = order.filter { modelReady && it in implemented && it in qualified }
    val effectiveFailedAtRevision = if (failedAtRevision.isNotEmpty()) {
        failedAtRevision
    } else {
        failedBackends.associateWith { preference.retryRevision }
    }
    val diagnostics = processingCardDiagnostics(
        preference = preference,
        implemented = implemented,
        qualified = qualified,
        failedAtRevision = effectiveFailedAtRevision,
        attemptedFailedBackends = attemptedFailedBackends,
        gpuEvidenceStamp = gpuEvidenceStamp,
        latestObservation = latestObservation,
        runtimeNote = runtimeNote,
        modelReady = modelReady,
        modelId = modelId,
        contextId = contextId,
    )
    val options: @Composable () -> Unit = options@{
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = preference.automatic, enabled = enabled,
                onClick = { onSave(preference.copy(automatic = true)) }, label = { Text("Automatic") },
                modifier = Modifier.semantics { contentDescription = "Use Automatic" })
            FilterChip(selected = !preference.automatic, enabled = enabled && (available.isNotEmpty() || preference.customOrder != null),
                onClick = { onSave(preference.custom(available)) }, label = { Text("Custom order") },
                modifier = Modifier.semantics { contentDescription = "Use Custom order" })
        }
        WhyCpuDiagnosticsSection(
            diagnostics = diagnostics,
            checks = checks,
            enabled = enabled,
            modelReady = modelReady,
            onRetry = onRetry?.let { retry -> { retry(preference.retry()) } },
            onCheck = onCheck,
            onSwitchToAutomatic = { onSave(preference.copy(automatic = true)) },
        )
        if (inline && preference.automatic) {
            var showOptions by remember { mutableStateOf(false) }
            TextButton(onClick = { showOptions = !showOptions }) {
                Text(if (showOptions) "Hide processing options" else "Check processing options")
            }
            if (!showOptions) {
                error?.let { ErrorLine(it) }
                return@options
            }
        }
        Text(if (preference.automatic) "Keeps the current defaults. Experimental model paths are not selected automatically." else "Tries checked options in your order. If none is checked on this version of Android, it tries every supported option in that order.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        available.forEachIndexed { index, backend ->
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${index + 1}", Modifier.width(28.dp), color = MaterialTheme.colorScheme.primary)
                Text("${backend.label} (${backend.shortLabel})", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (!preference.automatic && available.size > 1) {
                    TextButton(enabled = enabled && index > 0, onClick = { onSave(preference.move(backend, -1, qualified)) }, modifier = Modifier.semantics { contentDescription = "Move ${backend.label} earlier" }) { Text("↑") }
                    TextButton(enabled = enabled && index < available.lastIndex, onClick = { onSave(preference.move(backend, 1, qualified)) }, modifier = Modifier.semantics { contentDescription = "Move ${backend.label} later" }) { Text("↓") }
                }
            }
        }
        if (available.isEmpty()) Text("No checked option for this model yet.", style = MaterialTheme.typography.bodyMedium)
        if (available.size < ProcessingBackend.entries.size) {
            HorizontalDivider()
            Text("Other choices", style = MaterialTheme.typography.titleSmall)
            order.filter { !modelReady || it !in qualified || it !in implemented }.forEach { backend ->
                val status = checks[backend]
                val failedRevision = effectiveFailedAtRevision[backend]
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${backend.label} (${backend.shortLabel})", style = MaterialTheme.typography.bodyMedium)
                        val message = when {
                            backend !in implemented && backend == ProcessingBackend.GPU && diagnostics.gpuUnavailableReason != null ->
                                diagnostics.gpuUnavailableReason
                            backend !in implemented -> "Not supported for this model in this version."
                            !modelReady -> "Download and verify the model first."
                            checks.containsKey(backend) && status == null -> "Checking on this device"
                            status == ProcessingCheckStatus.RUNTIME_FAILED -> "Local model software could not start."
                            status == ProcessingCheckStatus.MODEL_MISSING -> "Download the model first."
                            status == ProcessingCheckStatus.EXPIRED -> "The check did not finish. Try again."
                            status != null -> "This option did not pass its model check."
                            failedRevision != null && preference.retryRevision > failedRevision ->
                                "Failed earlier. Will be tried again on your next dictation."
                            failedRevision != null ->
                                "Failed on an earlier dictation. Retry or check to try again."
                            backend in attemptedFailedBackends ->
                                "Failed on this version of Android. Tap Check ${backend.shortLabel} to try again."
                            else -> "Not checked on this phone yet."
                        }
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (backend in implemented && onCheck != null) {
                        TextButton(enabled = enabled && !(checks.containsKey(backend) && status == null), onClick = { onCheck(backend) }) { Text("Check ${backend.shortLabel}") }
                    }
                }
            }
        }
        if (onRetry != null) {
            TextButton(enabled = enabled, onClick = { onRetry(preference.retry()) }) { Text("Retry preferred option next time") }
        }
        error?.let { ErrorLine(it) }
    }
    if (inline) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Performance", style = MaterialTheme.typography.titleSmall)
            Text("Processing preference", style = MaterialTheme.typography.labelLarge)
            options()
            Text("Changes apply to your next dictation.", style = MaterialTheme.typography.bodySmall)
            latestResult?.takeIf { it.isNotBlank() }?.let { Text("Last result: $it", style = MaterialTheme.typography.bodySmall) }
        }
        return
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = brandCardBorder(),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Processing preference", style = MaterialTheme.typography.titleSmall)
                    Text(if (preference.automatic) "Automatic" else available.joinToString(" → ") { it.shortLabel }.ifEmpty { "Custom order" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                TextButton(enabled = enabled, onClick = { open = true }) { Text("Change") }
            }
            Text("Changes apply to your next dictation.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            latestResult?.takeIf { it.isNotBlank() }?.let { Text("Last result: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (diagnostics.whyCpuTitle != null && diagnostics.whyCpuDetail != null) {
                Text("${diagnostics.whyCpuTitle}: ${diagnostics.whyCpuDetail}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            error?.let { ErrorLine(it) }
        }
    }
    if (open) ModalBottomSheet(onDismissRequest = { open = false; onCloseChecks() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("$model processing", style = MaterialTheme.typography.titleLarge)
            Text("Choose where this model tries to run first.", style = MaterialTheme.typography.bodyMedium)
            options()
            Button(onClick = { open = false; onCloseChecks() }, modifier = Modifier.fillMaxWidth(), colors = com.envi.wispr.ui.theme.brandButtonColors()) { Text("Done") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhyCpuDiagnosticsSection(
    diagnostics: ProcessingCardDiagnostics,
    checks: Map<ProcessingBackend, ProcessingCheckStatus?>,
    enabled: Boolean,
    modelReady: Boolean,
    onRetry: (() -> Unit)?,
    onCheck: ((ProcessingBackend) -> Unit)?,
    onSwitchToAutomatic: () -> Unit,
) {
    val title = diagnostics.whyCpuTitle ?: return
    val detail = diagnostics.whyCpuDetail ?: return
    val target = diagnostics.sidelinedBackend
    val checkingTarget = target != null && checks.containsKey(target) && checks[target] == null
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = brandCardBorder(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val showPrimary = when (diagnostics.primaryAction) {
                ProcessingRecoveryAction.RETRY_PREFERRED -> target != null && onRetry != null
                ProcessingRecoveryAction.CHECK_PREFERRED -> target != null && onCheck != null
                null -> false
            }
            if (showPrimary || diagnostics.offerSwitchToAutomatic) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (diagnostics.primaryAction) {
                        ProcessingRecoveryAction.RETRY_PREFERRED -> if (target != null && onRetry != null) {
                            OutlinedButton(enabled = enabled, onClick = onRetry) {
                                Text("Retry ${target.shortLabel}")
                            }
                        }
                        ProcessingRecoveryAction.CHECK_PREFERRED -> if (target != null && onCheck != null) {
                            OutlinedButton(
                                enabled = enabled && modelReady && !checkingTarget,
                                onClick = { onCheck(target) },
                            ) {
                                Text(if (checkingTarget) "Checking ${target.shortLabel}..." else "Check ${target.shortLabel}")
                            }
                        }
                        null -> Unit
                    }
                    if (diagnostics.offerSwitchToAutomatic) {
                        TextButton(enabled = enabled, onClick = onSwitchToAutomatic) {
                            Text("Switch to Automatic")
                        }
                    }
                }
            }
        }
    }
}
