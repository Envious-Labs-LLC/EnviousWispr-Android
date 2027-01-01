package com.envi.wispr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.polish.LocalPolishModel

private enum class ChoiceSheet(val title: String) {
    LANGUAGE("Main language"), SPEECH("Speech recognition"), POLISH("AI polish")
}

internal fun SetupOffer.subtitle(phone: SetupPhone): String = when {
    !canStart -> "Free up space to download ${models.speech.descriptor.displayName}."
    phone.cloud -> "Your AI polish settings will stay the same."
    phone.polishOff -> "AI polish is off in your settings."
    LocalPolishModel.EG1_MICRO !in polishOptions ->
        if (phone.files.getValue(LocalPolishModel.EG1_MICRO.descriptorId).available)
            "There isn’t enough space for EG-1 Micro." else "EG-1 Micro isn’t available on this phone."
    custom -> "Your choices for this phone."
    models.polish == LocalPolishModel.S1_MINI && phone.slower -> "We suggest S1-mini for quicker cleanup on your phone."
    models.polish == LocalPolishModel.S1_MINI -> "We suggest S1-mini to leave more space on your phone."
    else -> "Recommended for your phone."
}

private fun ModelDescriptor.nameAndSize() = "$displayName · ${formatModelBytes(files.sumOf { it.expectedBytes })}"

@Composable
internal fun SetupChoiceButton(model: OnboardingViewModel, offer: SetupOffer?, fill: Color, openLanguage: () -> Unit) {
    val failed = model.phone == null && model.downloadMessage.isNotBlank()
    val text = when {
        failed -> "Try again"
        model.phone == null -> "Checking your phone…"
        offer == null -> "Choose language"
        !offer.canStart -> "Not enough storage"
        offer.installed -> "Continue"
        offer.transfer == 0L -> "Finish download"
        else -> {
            val both = offer.models.files.count { model.phone?.files?.get(it.id)?.installed == false } > 1
            (if (both) "Download both" else "Download") + " · " + formatModelBytes(offer.transfer)
        }
    }
    SetupButton(text, fill, !model.busy && (failed || model.phone != null && offer?.canStart != false)) {
        when {
            failed -> model.inspectChoice()
            offer == null -> openLanguage()
            else -> model.confirmChoice()
        }
    }
}

@Composable
internal fun OnboardingChoice(
    model: OnboardingViewModel,
    offer: SetupOffer?,
    palette: DemoPalette,
    languageOpen: Boolean,
    onClose: () -> Unit,
) {
    val phone = model.phone ?: return
    val draft = model.choice ?: return
    var sheet by remember { mutableStateOf<ChoiceSheet?>(null) }
    val shown = if (languageOpen) ChoiceSheet.LANGUAGE else sheet
    val close = { sheet = null; onClose() }
    val language = draft.language
    val mini = LocalPolishModel.S1_MINI
    if (offer != null && language != null) {
        val models = offer.models
        val speech = models.speech
        val polish = models.polish
        Row(Modifier.fillMaxWidth().border(1.dp, palette.border, RoundedCornerShape(14.dp))
            .clickable(enabled = !model.busy, role = Role.Button) { sheet = ChoiceSheet.LANGUAGE }
            .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Main language", Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("$language ▾", color = palette.accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
        Surface(color = palette.surface, contentColor = palette.foreground, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                val speechLine = when {
                    offer.speechOptions.size == 1 -> "Only ${speech.descriptor.displayName} supports $language."
                    speech == SpeechEngine.PARAKEET -> "Recognizes $language and 24 other European languages."
                    else -> "Recognizes $language with a smaller download."
                }
                ChoiceRow("Speech recognition", speech.descriptor.nameAndSize(), speechLine, palette,
                    offer.speechOptions.size > 1, !model.busy) { sheet = ChoiceSheet.SPEECH }
                if (offer.canStart) {
                    when {
                        phone.cloud -> ChoiceRow("AI polish", "Your current provider", null, palette)
                        polish == null -> ChoiceRow("Basic cleanup", "Dictate without AI polish.", null, palette)
                        else -> ChoiceRow("AI polish", polish.descriptor().nameAndSize(),
                            if (polish == mini) "English cleanup with a smaller download." else "Tidies sentences, punctuation and lists.",
                            palette, offer.polishOptions.size > 1, !model.busy) { sheet = ChoiceSheet.POLISH }
                    }
                }
            }
        }
        val warning = when (offer.warning) {
            SetupWarning.STORAGE -> "This download will leave very little free space on your phone."
            SetupWarning.SPEED -> if (polish == mini) "Even with S1-mini, longer messages may take a while to polish."
                else "Longer messages may take a while to polish on this phone."
            SetupWarning.MEMORY -> "Memory Saver is on, so polishing may take a little longer."
            SetupWarning.UNKNOWN -> "We couldn’t check this phone’s speed, so longer messages may take a while to polish."
            null -> null
        }
        if (warning != null) Text(warning, Modifier.padding(top = 16.dp), fontSize = 12.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text("Speech detection stays automatic.", Modifier.padding(top = 14.dp), color = palette.muted, fontSize = 12.sp)
        if (polish == LocalPolishModel.EG1_MICRO) {
            val size = models.files.sumOf { it.engineCacheBytes + it.files.sumOf { part -> part.expectedBytes } }
            Text("About ${formatModelBytes(size)} on your phone after setup.", Modifier.padding(top = 8.dp),
                color = palette.muted, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
    }
    if (shown != null) PageSheet(close) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SheetTitle(shown.title) }
            TextButton(onClick = close) { Text("Cancel") }
        }
        Text(when (shown) {
            ChoiceSheet.LANGUAGE -> "Pick the language you speak most. Speech detection stays automatic."
            ChoiceSheet.SPEECH -> "Both detect $language offline."
            ChoiceSheet.POLISH -> "Both tidy up your words on this phone."
        }, style = MaterialTheme.typography.bodyMedium)
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            when (shown) {
                ChoiceSheet.LANGUAGE -> {
                    fun select(name: String) {
                        model.choose(draft.copy(language = name))
                        close()
                    }
                    if (language != null) {
                        ChoiceOption(language, true,
                            "Phone language".takeIf { language == phone.language }, SetupLanguages.nativeName(language)) { select(language) }
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        Text("Other languages", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                    SetupLanguages.names.filterNot { it == language }.forEach { name ->
                        ChoiceOption(name, false, native = SetupLanguages.nativeName(name)) { select(name) }
                    }
                }
                ChoiceSheet.SPEECH -> offer?.speechOptions?.forEachIndexed { index, engine ->
                    val reason = if (engine == SpeechEngine.COHERE_SMALL) "Smaller download. Recognizes 14 languages."
                        else "Recognizes 25 European languages."
                    ChoiceOption(engine.descriptor.nameAndSize(), engine == offer.models.speech,
                        (if (index == 0) "Recommended. " else "") + reason) {
                        model.choose(draft.copy(speech = engine))
                        close()
                    }
                }
                ChoiceSheet.POLISH -> offer?.polishOptions?.forEachIndexed { index, polish ->
                    val reason = if (polish == mini) "For English only. Uses less storage and can finish sooner."
                        else "Our model for detailed cleanup. Uses about ${formatModelBytes(polish.descriptor().engineCacheBytes)} of extra storage after download."
                    ChoiceOption(polish.descriptor().nameAndSize(), polish == offer.models.polish,
                        (if (index == 0) "Recommended. " else "") + reason) {
                        model.choose(draft.copy(polish = polish))
                        close()
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceRow(title: String, value: String, reason: String?, palette: DemoPalette, change: Boolean = false,
                      enabled: Boolean = true, action: () -> Unit = {}) {
    val button = if (change) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = action) else Modifier
    Row(Modifier.fillMaxWidth().then(button).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(value, color = palette.muted, fontSize = 12.sp, lineHeight = 18.sp)
            if (reason != null) Text(reason, color = palette.muted, fontSize = 12.sp, lineHeight = 18.sp)
        }
        if (change) Text("Change", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

@Composable
private fun ChoiceOption(name: String, selected: Boolean, detail: String? = null, native: String? = null, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(if (selected) colors.surfaceContainerHigh else Color.Transparent, RoundedCornerShape(12.dp))
        .selectable(selected, role = Role.RadioButton, onClick = action)
        .heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(name, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
            if (detail != null) Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (native != null) Text(native, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}
