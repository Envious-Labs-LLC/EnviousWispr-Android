package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.device.DeviceTier
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.polish.LocalPolishModel
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

/** Product outcomes: a wrong language or an omitted cache sends someone to the wrong download. */
class OnboardingRecommendationTest {
    private val micro = LocalPolishModel.EG1_MICRO
    private val mini = LocalPolishModel.S1_MINI
    private val cohere = SpeechEngine.COHERE_SMALL
    private val parakeet = SpeechEngine.PARAKEET
    private val english = SetupDraft("English")
    private val files = (SpeechEngine.entries.map { it.descriptor } + ModelManifest.LOCAL_POLISH).associate {
        it.id to SetupFile(it.files.sumOf { file -> file.expectedBytes }, it.engineCacheBytes, true)
    }
    private val phone = SetupPhone("English", DeviceTier.STANDARD, "SM8850", false, 8_000_000_000L, files)

    @Test fun useOnlyThePrimaryLanguageAndKeepDetectionAutomatic() {
        val codes = "ar bg zh hr cs da nl en et fi fr de el hu it ja ko lv lt mt pl pt ro ru sk sl es sv uk vi".split(" ")
        assertEquals(SetupLanguages.names, codes.map { SetupLanguages.supported(Locale.forLanguageTag(it)) })
        assertNull(SetupLanguages.supported(Locale.forLanguageTag("hi-US")))
        assertNull(phone.recommend(SetupDraft(null)))
        assertEquals("English", SetupLanguages.supported(Locale.forLanguageTag("en-ES")))
        assertEquals("Spanish", SetupLanguages.supported(Locale.forLanguageTag("es-US")))
        assertEquals("日本語", SetupLanguages.nativeName("Japanese"))
        for (name in SetupLanguages.names) {
            val chosen = phone.recommend(SetupDraft(name))!!
            val expected = if (name in SpeechEngineCopy.languages(cohere)) cohere else parakeet
            assertEquals(name, SetupModels(expected, micro), chosen.models)
            assertEquals(name, name == "English", mini in chosen.polishOptions)
            assertEquals(name, name in SpeechEngineCopy.shared, chosen.speechOptions.size == 2)
        }
    }

    @Test fun measuredProcessorsPreferMiniOnlyForEnglishAndAllowOverrides() {
        for (soc in listOf("S5E8835", "sm6475", "s5e8855", "Tensor G3")) {
            val slower = phone.copy(soc = soc)
            assertEquals(mini, slower.recommend(english)!!.models.polish)
            assertEquals(SetupWarning.SPEED, slower.recommend(english)!!.warning)
            assertEquals(SetupModels(cohere, micro), slower.recommend(SetupDraft("Japanese", parakeet, mini))!!.models)
            assertEquals(SetupModels(parakeet, micro), slower.recommend(SetupDraft("English", parakeet, micro))!!.models)
        }
        assertEquals(mini, phone.copy(tier = DeviceTier.MID).recommend(english)!!.models.polish)
        assertFalse(phone.copy(tier = DeviceTier.BLOCKED).recommend(english)!!.canStart)
        assertEquals(SetupWarning.UNKNOWN, phone.copy(soc = null).recommend(english)!!.warning)
    }

    @Test fun separateTransferBytesFromWorkingSpaceAndHonorTheBoundary() {
        val reserve = ReadinessDiagnostics.LOW_STORAGE_THRESHOLD_BYTES
        val speech = files.getValue(cohere.descriptor.id).transfer
        val eg = files.getValue(micro.descriptorId)
        val required = speech + eg.transfer + eg.cache + reserve
        val tight = phone.copy(freeBytes = required)
        assertEquals(micro, tight.recommend(english)!!.models.polish)
        assertEquals(SetupWarning.STORAGE, tight.recommend(english)!!.warning)
        assertEquals(speech + eg.transfer, tight.recommend(english)!!.transfer)
        assertEquals(mini, tight.copy(limitedMemory = true).recommend(english)!!.models.polish)
        val lowRam = phone.copy(limitedMemory = true, freeBytes = required + reserve)
        assertEquals(micro, lowRam.recommend(english)!!.models.polish)
        assertEquals(SetupWarning.MEMORY, lowRam.recommend(english)!!.warning)
        val short = phone.copy(freeBytes = required - 1)
        assertEquals(mini, short.recommend(english)!!.models.polish)
        assertNull(short.recommend(SetupDraft("Japanese"))!!.models.polish)
        assertFalse(phone.copy(freeBytes = speech + reserve - 1).recommend(english)!!.canStart)
        assertTrue(phone.copy(freeBytes = speech + reserve).recommend(english)!!.canStart)
        assertEquals(mini, phone.copy(files = files + (micro.descriptorId to eg.copy(available = false))).recommend(english)!!.models.polish)
        assertNull(phone.copy(cloud = true).recommend(english)!!.models.polish)
        assertNull(phone.copy(polishOff = true).recommend(english.copy(polish = mini))!!.models.polish)
        val ready = phone.copy(files = files.mapValues { it.value.copy(transfer = 0, cache = 0, installed = true) })
        assertEquals(0L, ready.recommend(english)!!.transfer)
        assertTrue(ready.recommend(english)!!.installed)
        val noSpace = ready.copy(freeBytes = 0).recommend(english)!!
        assertTrue(noSpace.canStart)
        assertEquals(micro, noSpace.models.polish)
    }
}
