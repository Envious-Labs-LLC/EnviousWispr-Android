package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.device.DeviceTier
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.providers.PolishMode
import java.util.Locale

/** Settings own the engines. Language is advice only, never passed to recognition. */
internal data class SetupModels(
    val speech: SpeechEngine = SpeechEngine.DEFAULT,
    val polish: LocalPolishModel? = LocalPolishModel.S1_MINI,
) {
    val files = listOfNotNull(speech.descriptor, polish?.descriptor())

    fun ready(facts: AppReadiness) = speech in facts.speechEnginesReady &&
        (polish == null || ReadinessDiagnostics.localPolishModelReady(facts, polish))

    companion object {
        fun active(speech: SpeechEngine, mode: PolishMode, model: LocalPolishModel) =
            SetupModels(speech, model.takeIf { mode == PolishMode.OFFLINE_S1 })
    }
}

internal object SetupLanguages {
    val engines = listOf(SpeechEngine.COHERE_SMALL, SpeechEngine.PARAKEET)
    val names = engines.flatMap(SpeechEngineCopy::languages).distinct().sorted()
    private val locales = Locale.getISOLanguages().map { Locale.forLanguageTag(it) }
        .associateBy { it.getDisplayLanguage(Locale.ENGLISH) }

    fun supported(locale: Locale): String? = locale.getDisplayLanguage(Locale.ENGLISH).takeIf(names::contains)
    fun nativeName(name: String): String? = locales[name]?.let { it.getDisplayLanguage(it).replaceFirstChar(Char::titlecase) }
        ?.takeUnless { it == name }
}

internal data class SetupFile(
    val transfer: Long,
    val cache: Long,
    val available: Boolean,
    val installed: Boolean = false,
)

internal data class SetupPhone(
    val language: String?,
    val tier: DeviceTier,
    val soc: String?,
    val limitedMemory: Boolean,
    val freeBytes: Long?,
    val files: Map<String, SetupFile>,
    val cloud: Boolean = false,
    val polishOff: Boolean = false,
) {
    // The paired English runs in #418. Similar chips are a speed estimate, not a support gate.
    val slower = tier == DeviceTier.MID || soc?.trim()?.lowercase(Locale.ROOT) in
        setOf("s5e8835", "sm6475", "s5e8855", "tensor g3")
}

internal data class SetupDraft(
    val language: String?,
    val speech: SpeechEngine? = null,
    val polish: LocalPolishModel? = null,
)

internal enum class SetupWarning { STORAGE, SPEED, MEMORY, UNKNOWN }

internal data class SetupOffer(
    val models: SetupModels,
    val speechOptions: List<SpeechEngine>,
    val polishOptions: List<LocalPolishModel>,
    val transfer: Long,
    val warning: SetupWarning?,
    val canStart: Boolean,
    val installed: Boolean,
) {
    val custom get() = models.speech != speechOptions.first() || models.polish != polishOptions.firstOrNull()
}

internal fun SetupPhone.recommend(draft: SetupDraft): SetupOffer? {
    val speechOptions = SetupLanguages.engines.filter {
        draft.language in SpeechEngineCopy.languages(it) && files.getValue(it.descriptor.id).available
    }
    val speech = draft.speech?.takeIf(speechOptions::contains) ?: speechOptions.firstOrNull() ?: return null
    val reserve = ReadinessDiagnostics.LOW_STORAGE_THRESHOLD_BYTES
    fun file(model: ModelDescriptor) = files.getValue(model.id)
    val recognition = file(speech.descriptor)
    fun headroom(polish: LocalPolishModel?): Long {
        val space = freeBytes ?: return Long.MAX_VALUE
        val extra = polish?.let { file(it.descriptor()) }
        val needed = recognition.transfer + recognition.cache + (extra?.transfer ?: 0L) + (extra?.cache ?: 0L)
        if (needed == 0L && recognition.installed && (extra == null || extra.installed)) return Long.MAX_VALUE
        return space - needed - reserve
    }
    val micro = LocalPolishModel.EG1_MICRO
    val mini = LocalPolishModel.S1_MINI
    val preferMini = slower || (limitedMemory && headroom(micro) < reserve)
    val options = (if (preferMini) listOf(mini, micro) else listOf(micro, mini)).filter {
        !cloud && !polishOff && (it != mini || draft.language == "English") && file(it.descriptor()).available && headroom(it) >= 0L
    }
    val polish = draft.polish?.takeIf(options::contains) ?: options.firstOrNull()
    val models = SetupModels(speech, polish)
    val warning = when {
        polish == null -> null
        headroom(polish) < reserve -> SetupWarning.STORAGE
        slower -> SetupWarning.SPEED
        limitedMemory -> SetupWarning.MEMORY
        soc.isNullOrBlank() -> SetupWarning.UNKNOWN
        else -> null
    }
    return SetupOffer(models, speechOptions, options, models.files.sumOf { file(it).transfer }, warning,
        tier != DeviceTier.BLOCKED && headroom(null) >= 0, models.files.all { file(it).installed })
}
