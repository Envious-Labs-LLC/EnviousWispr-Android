package com.envi.wispr.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.asr.AsrService
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.polish.IPolishService
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishService
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.settings.MemorySaver
import com.envi.wispr.settings.memorySaverOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the speech and polish engines bound so their models load BEFORE the first practice take.
 *
 * Measured on the founder's S26 (polish-engines.md FACT: residency-measured-2026-09-01): the speech
 * model takes about 3.4 s to initialise cold and the polish model's first-ever GPU load compiles its
 * kernels for about 10.6 s. A new user meets both on the first dictation of setup, reads it as a slow
 * app, and the founder's phone pass of build 121 named that as the thing that makes people uninstall.
 * Binding the two services makes each load in its own process (`AsrService.onCreate` initialises the
 * recogniser; `warmUpWithPolicy` loads the polish model the user's policy needs), the same warm-at-
 * connect the session owner does, only earlier: once required permissions are granted (#631).
 *
 * Held only while setup's ready permissions, demo, and practice screens are on screen, then released; setup is the
 * user acting, not idle (`architecture-rules.md` RULE: no-idle-cost). A take holds both models only while it
 * runs (RULE: isolate-limbs, #72); after it, only the speech model can stay, for the user's "Unload model after"
 * choice (`asr/SpeechModelKeepAlive`, #37).
 */
internal class EngineWarmUp(private val context: Context, private val scope: CoroutineScope) {
    private var speechBound = false
    /** Written on main, read by the warm-up on IO (#236). */
    @Volatile private var polishBound = false
    /** Setup's warm-up job (#236): cancelled on [stop], so a warm-up is never sent for a binding setup released. */
    private var warming: Job? = null

    private val speech = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            DebugLogger.log(TAG, "Speech engine warming for setup")
        }

        override fun onServiceDisconnected(name: ComponentName?) = Unit

        override fun onBindingDied(name: ComponentName?) {
            speechBound = false
        }

        override fun onNullBinding(name: ComponentName?) {
            speechBound = false
        }
    }

    private val polish = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = IPolishService.Stub.asInterface(binder)
            warming?.cancel()
            warming = scope.launch {
                // The call itself on IO, never on the scope's main dispatcher (#236): it is a synchronous
                // transaction into `:polish`, and setup must not freeze on a stalled polish process.
                withContext(Dispatchers.IO) {
                    // A store that cannot be read warms nothing (#278): a warm-up is best effort.
                    val policy = ProviderConfigurationRepository(context).loadPolicy().freshPolicy
                    if (policy == null) {
                        DebugLogger.warn(TAG, "Polish policy unreadable; no warm-up for setup")
                        return@withContext
                    }
                    if (!polishBound) return@withContext
                    // Memory saver (#621, #639): local polish is not loaded beside the speech model. The rule a take uses.
                    if (policy is PolishPolicy.LocalS1 &&
                        AppPreferences(context).state.first().memorySaverOn(MemorySaver.totalMemoryBytes(context))
                    ) {
                        DebugLogger.log(TAG, "Polish warm-up skipped for setup: Memory saver")
                        return@withContext
                    }
                    runCatching { service.warmUpWithPolicy(policy) }
                        .onFailure { error -> DebugLogger.warn(TAG, "Polish warm-up refused: ${error.javaClass.simpleName}") }
                }
                DebugLogger.log(TAG, "Polish engine warming for setup")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            warming?.cancel()
            warming = null
        }

        override fun onBindingDied(name: ComponentName?) {
            polishBound = false
            warming?.cancel()
            warming = null
        }

        override fun onNullBinding(name: ComponentName?) {
            polishBound = false
            warming?.cancel()
            warming = null
        }
    }

    /** Idempotent: binds only the engine(s) not already bound. */
    fun start(engine: com.envi.wispr.asr.SpeechEngine? = null) {
        // Refused while a model swap holds the gate (#108); a swap that starts later revokes both.
        if (!speechBound) {
            speechBound = EngineBindings.bind(context, EngineBindings.Engine.SPEECH, speech, Context.BIND_AUTO_CREATE, speechEngine = engine) { speechBound = false }
        }
        if (!polishBound) {
            polishBound = EngineBindings.bind(context, EngineBindings.Engine.POLISH, polish, Context.BIND_AUTO_CREATE) {
                polishBound = false
                warming?.cancel()
                warming = null
            }
        }
    }

    fun stop() {
        // Never waits for a call already in flight: a binder transaction cannot be interrupted (#236).
        // Clear the flag first, so a warm-up that already left the policy read sees the release.
        val wasPolishBound = polishBound
        polishBound = false
        warming?.cancel()
        warming = null
        if (speechBound) EngineBindings.unbind(speech)
        if (wasPolishBound) EngineBindings.unbind(polish)
        speechBound = false
    }

    /**
     * Memory saver (#621, #639): a take is about to load local polish, so setup lets go of `:asr`
     * (and its idle `:polish` hold) before Local S1 loads. Leaving `:polish` bound would also keep
     * Local S1 resident after the take ends, overlapping with `:asr` on the next practice take.
     */
    fun releaseForLocalPolish() {
        unregisterActive(this)
        if (!speechBound && !polishBound) return
        DebugLogger.log(TAG, "Releasing setup warm-up before local polish: Memory saver")
        stop()
    }

    internal companion object {
        private const val TAG = "EngineWarmUp"
        private val activeLock = Any()
        private val active = LinkedHashSet<EngineWarmUp>()

        fun registerActive(warmUp: EngineWarmUp) {
            synchronized(activeLock) { active.add(warmUp) }
        }

        fun unregisterActive(warmUp: EngineWarmUp) {
            synchronized(activeLock) { active.remove(warmUp) }
        }

        /**
         * Memory saver (#621, #639): called on main right before a take loads local polish so setup's
         * `:asr` (and idle `:polish`) hold unbinds alongside `SpeechModelKeepAlive` and `PipelineBindings`.
         */
        fun releaseActiveForLocalPolish() {
            val current = synchronized(activeLock) {
                if (active.isEmpty()) return
                active.toList().also { active.clear() }
            }
            current.forEach { it.releaseForLocalPolish() }
        }
    }
}
