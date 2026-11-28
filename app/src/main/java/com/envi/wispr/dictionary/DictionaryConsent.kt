package com.envi.wispr.dictionary

import android.content.Context
import com.envi.wispr.BuildConfig
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.vocabulary.DictionaryVocabularyRevision
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Default-process authority for the opt-in lab build. Every state except Ready withholds access. */
internal object DictionaryConsent {
    const val NOTICE_VERSION = 1

    enum class State { OFF, PREPARING, READY, MODELS_MISSING, STOPPING, SAVE_ON_FAILED, SAVE_OFF_FAILED }

    private val current = MutableStateFlow(State.OFF)
    val state = current.asStateFlow()
    private val sharedModelRevision = AtomicLong()
    @Volatile private var verifiedRevision = -1L
    val allowed: Boolean get() = current.value == State.READY &&
        verifiedRevision == sharedModelRevision.get() && ModelSwapGate.main.open
    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val preferenceWrites = Mutex()
    private val modelChecks = Mutex()

    // Changes begin on main. Disk work reads this only to drop superseded requests.
    @Volatile private var request = 0L

    fun restore(context: Context) {
        if (!BuildConfig.DICTIONARY_QUALIFICATION) return
        val app = context.applicationContext
        appScope.launch {
            if (request != 0L) return@launch
            val optedIn = AppPreferences(app).dictionaryConsent.first()
            if (request == 0L && optedIn) verify(app, 0L)
        }
    }

    fun setRequested(context: Context, enabled: Boolean) {
        if (!BuildConfig.DICTIONARY_QUALIFICATION) return
        val app = context.applicationContext
        appScope.launch {
            val ownRequest = ++request
            publish(if (enabled) State.PREPARING else State.STOPPING)
            try {
                preferenceWrites.withLock {
                    if (request == ownRequest) AppPreferences(app).setDictionaryConsent(enabled, NOTICE_VERSION)
                }
            } catch (_: IOException) {
                if (request == ownRequest) publish(if (enabled) State.SAVE_ON_FAILED else State.SAVE_OFF_FAILED)
                return@launch
            }
            if (request != ownRequest) return@launch
            if (enabled) verify(app, ownRequest) else publish(State.OFF)
        }
    }

    private suspend fun verify(context: Context, ownRequest: Long) {
        publish(State.PREPARING)
        modelChecks.withLock {
            while (request == ownRequest) {
                val revision = sharedModelRevision.get()
                val ready = withContext(Dispatchers.IO) {
                    val folder = File(context.filesDir, "dictionary-qualification")
                    DictionaryUseJudge.baseFile(context) != null && ModelStorage.isReady(context, ModelManifest.s1) &&
                        QualificationDictionaryAsset.entries.all {
                            ensureActive()
                            request == ownRequest && it.matches(folder)
                        }
                }
                if (request != ownRequest) return
                if (revision == sharedModelRevision.get()) {
                    verifiedRevision = revision
                    publish(if (ready) State.READY else State.MODELS_MISSING)
                    return
                }
            }
        }
    }

    /** The model store holds its file lock until the change finishes. Verify reads through that same lock. */
    fun sharedModelChanged(context: Context) {
        if (!BuildConfig.DICTIONARY_QUALIFICATION) return
        sharedModelRevision.incrementAndGet()
        appScope.launch {
            if (current.value == State.READY || current.value == State.MODELS_MISSING) {
                verify(context.applicationContext, request)
            }
        }
    }

    private fun publish(value: State) {
        if (current.value == value) return
        current.value = value
        DictionaryVocabularyRevision.invalidateAuthorization()
        if (value != State.READY) PasteAccessibilityService.stopDictionaryObservation()
    }
}

/** Exact artifacts used in the lab. Play delivery will use the verified model descriptor. */
internal enum class QualificationDictionaryAsset(val filename: String, private val bytes: Long, sha256: String) {
    EDIT_MODEL("edit-judge-recovered-fp16-storage.onnx", 281_519_483L, "76ffeeed7e1b8fb42d63180b3b6aaed01257b4d56100bbf7cec672d7c86a2f4b"),
    TOKENIZER("tokenizer.json", 34_363_188L, "609d8f4c067cd3950f88594c5a802616cea245823836ef5848ee4fc40aab5b6f"),
    USE_ADAPTER("s1c-d5-f16.gguf", 80_767_264L, "43da0f1ceda643a26a20898e3577476d4eedace5ff8b0f1ab03e9ff84f54f825"),
    USE_PREFIX("dictionary-prefix.bin", 8_144_684L, "c8e8761e90d553282331b3f4c9bb87e34ef76f994196319a51a6d488f19f9efc");

    private val digest = sha256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun matches(folder: File): Boolean = runCatching {
        val file = File(folder, filename)
        if (!file.isFile || file.length() != bytes) return false
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var count = input.read(buffer)
            while (count > 0) {
                hash.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        hash.digest().contentEquals(digest)
    }.getOrDefault(false)
}
