package com.envi.wispr.dictionary

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.llama.S1Native
import com.envi.wispr.models.FirebaseModelFixture
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelDeliveryStore
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.mnn.MnnNative
import java.io.File
import java.security.MessageDigest
import kotlin.math.exp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Harness Contract (#574 Phase A accuracy bench A1): opt-in qualification bench scoring staged rows through the shipped Android scorers and writing one result line
 * per row. Inputs and outputs live in files/dictionary-bench/ (staged and pulled with adb + run-as).
 * Instrumentation args: benchRows=<file>, benchOut=<file>. Runs only when benchRows is given.
 * Test Lab: benchFromTmp=true copies the S1 model, checker assets and benchRows from /data/local/tmp (uploaded with
 * --other-files) into app storage first; benchOutExternal=true writes results to the app's external files folder
 * (/sdcard/Android/data/com.envi.wispr/files/dictionary-bench) so --directories-to-pull can collect them.
 *
 * Judge 2 row: {"id", "word", "a", "b"}; result adds status, top_b (shipped), full_b, masses, tokens, ms.
 * Judge 1 row: {"id", "original", "replacement", "context"}; result adds logits and p_learn (shipped formula).
 * A row that throws is written with status "failed"; the runner never drops a row.
 */
@RunWith(AndroidJUnit4::class)
class DictionaryQualityBench {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val benchDir get() = File(context.filesDir, "dictionary-bench")
    private val outDir get() = if (args.getString("benchOutExternal") == "true") {
        File(checkNotNull(context.getExternalFilesDir(null)), "dictionary-bench")
    } else benchDir
    private val assets get() = File(context.filesDir, "dictionary-qualification")

    @Test
    fun judge2S1() {
        val (rows, out) = io("judge2")
        val base = checkNotNull(DictionaryUseJudge.baseFile(context)) { "S1 base missing or not the trained weights" }
        assertTrue("Checker files must verify", DictionaryFiles.useFilesReady(context, ROUTE_S1))
        val adapter = DictionaryFiles.s1Adapter(context).path
        val prefix = DictionaryFiles.s1Prefix(context).path
        check(!S1Native.initialize(context.applicationInfo.nativeLibraryDir).startsWith("ERROR:"))
        S1Native.resetAbort()
        val load = S1Native.loadDictionaryBase(base.path)
        check(!load.startsWith("ERROR:")) { load }
        try {
            run(rows, out) { row ->
                val prompt = DictionaryUseJudge.usePrompt(row.getString("word"), row.getString("a"), row.getString("b"))
                val v = S1Native.dictionaryBenchScore(adapter, prompt, prefix)
                check(v.size == 8)
                JSONObject()
                    .put("status", when (v[0].toInt()) { 0 -> "scored"; 1 -> "abstained"; else -> "failed" })
                    .put("top_b", v[1]).put("full_b", v[2]).put("full_mass_a", v[3]).put("full_mass_b", v[4])
                    .put("tokens", v[5].toInt()).put("cached", v[6].toInt()).put("ms", v[7])
                    .put("prompt_sha256", sha256(prompt))
            }
        } finally {
            S1Native.unload()
        }
    }

    /** Qualification only. Use the installed revision and the same split, token cap and cutoff as a take. */
    @Test
    fun judge2MicroPrimed() {
        val (rows, out) = io("judge2MicroPrimed")
        require(rows.isNotEmpty() && !out.exists()) { "Use new output for each model and row set" }
        val model = ModelManifest.eg1Micro
        val store = ModelDeliveryStore(ModelStorage.root(context))
        val base = checkNotNull(store.usableDescriptor(model))
        assertEquals("wrong installed Micro", args.getString("benchRevision"), base.pinnedRevision)
        val checker = ModelManifest.dictionaryCheckMicro
        check(store.isVerified(checker))
        val cutoff = checkNotNull(DictionaryFiles.microCutoff(base))
        val lease = checkNotNull(DictionaryModelLock.of(context).shared(2_000L))
        try {
            check(store.cacheIdentity(model)?.model == base && store.cacheIdentity(checker)?.model == checker)
            val config = File(ModelStorage.directory(context, base), "config.json")
            val cache = File(context.cacheDir, "primed-${base.pinnedRevision}-${com.envi.wispr.polish.MNN_VERSION}")
            check(cache.isDirectory || cache.mkdirs())
            val adapter = config.parentFile!!.toPath().relativize(DictionaryFiles.microAdapter(context).toPath())
            check(MnnNative.loadModel(config.path, "cpu", 4, cache.path, "").isEmpty())
            try {
                check(MnnNative.checkerLoad(adapter.toString()).isEmpty())
                val head = MicroCheckPrompt.HEAD.length
                run(rows, out) { row ->
                    check(MnnNative.checkerPrime(MicroCheckPrompt.full("x", "x", "y"), head))
                    val prompt = MicroCheckPrompt.build(row.getString("word"), row.getString("a"), row.getString("b")) {
                        MnnNative.checkerRestTokens(it, head).also { count -> check(count > 0) }
                    }
                    val result = JSONObject().put("revision", base.pinnedRevision).put("cutoff", cutoff)
                    if (prompt == null) result.put("status", "abstained")
                    else {
                        val score = MnnNative.checkerScorePrimed(prompt, MicroCheckPrompt.MAX_REST_TOKENS)
                        check(score.size == 3 && score[0] == 0.0 && score[1] in 0.0..1.0)
                        result.put("status", "scored").put("score", score[1]).put("approved", score[1] >= cutoff)
                    }
                    File("/proc/self/status").forEachLine { line ->
                        val field = line.substringBefore(':')
                        if (field in setOf("VmHWM", "RssAnon", "RssFile")) {
                            result.put(field, line.substringAfter(':').trim().substringBefore(' ').toLong())
                        }
                    }
                    result
                }
            } finally {
                MnnNative.unload()
            }
            val results = out.readLines().map(::JSONObject)
            assertEquals(rows.size, results.size)
            assertTrue(results.all { it.getString("status") in setOf("scored", "abstained") })
            assertTrue(results.any { it.getString("status") == "scored" })
        } finally {
            lease.release()
        }
    }

    /**
     * EG-1 Micro checker (A4): shipped EG-1 Micro base + the exported split-LoRA child (files/dictionary-qualification/
     * eg1-micro-checker-lora.mnn), Mac HelperWordCheck prompt form, full-softmax pB/(pA+pB). benchMicroBase=true scores
     * the base alone (control). The add-on is lab-staged; it is not a shipped asset yet.
     */
    @Test
    fun judge2Micro() {
        val (rows, out) = io("judge2Micro")
        val useBase = args.getString("benchMicroBase") == "true"
        val model = File(ModelStorage.directory(context, ModelManifest.eg1Micro), "config.json")
        check(model.isFile) { "EG-1 Micro base not staged" }
        val lora = DictionaryFiles.microAdapter(context)
        check(useBase || lora.isFile) { "checker add-on not staged" }
        val cache = File(context.cacheDir, "mnn-bench").apply { check(isDirectory || mkdirs()) }
        val load = MnnNative.loadModel(model.path, "cpu", 4, cache.path, "")
        check(load.isEmpty()) { load }
        try {
            // MNN joins llm_model to the base folder (llmconfig.hpp llm_model()), so the child gets a relative path.
            val relative = model.parentFile!!.toPath().relativize(lora.toPath()).toString()
            if (!useBase) MnnNative.checkerLoad(relative).let { check(it.isEmpty()) { "$it ($relative)" } }
            // benchMicroResident=true: instructions read once and kept; each row reads only the rest (#574 B6 timing).
            // Every 10th row is also scored the full way so the two scores can be compared.
            if (args.getString("benchMicroResident") == "true") {
                check(!useBase)
                val prefixChars = "<|im_start|>system\n$MICRO_SYSTEM<|im_end|>\n".length
                var index = 0
                run(rows, out) { row ->
                    val prompt = microPrompt(row.getString("word"), row.getString("a"), row.getString("b"))
                    val v = MnnNative.checkerScoreResident(prompt, prefixChars)
                    check(v.size == 15)
                    val result = JSONObject().put("status", if (v[0].toInt() == 0) "scored" else "failed")
                        .put("score", v[1]).put("p_a", v[2]).put("p_b", v[3]).put("tokens", v[4].toInt())
                        .put("resident_tokens", v[5].toInt()).put("rest_tokens", v[6].toInt()).put("rest_ms", v[7])
                        .put("primed", v[8].toInt()).put("prime_ms", v[9]).put("tokenize_ms", v[10])
                        .put("arm", "checker_resident")
                        .put("diag", "status_before=${v[11].toInt()} history=${v[12].toInt()} status_after=${v[13].toInt()} outputs=${v[14].toInt()}")
                    if (index++ % 10 == 0) {
                        val full = MnnNative.checkerScore(prompt, false)
                        result.put("full_score", full[1]).put("full_ms", full[5])
                    }
                    result
                }
                return
            }
            run(rows, out) { row ->
                val prompt = microPrompt(row.getString("word"), row.getString("a"), row.getString("b"))
                val v = MnnNative.checkerScore(prompt, useBase)
                check(v.size == 6)
                JSONObject().put("status", if (v[0].toInt() == 0) "scored" else "failed")
                    .put("score", v[1]).put("p_a", v[2]).put("p_b", v[3]).put("tokens", v[4].toInt()).put("ms", v[5])
                    .put("arm", if (useBase) "base_only" else "checker")
            }
        } finally {
            MnnNative.unload()
        }
    }

    /**
     * #574 B6 speed sweep: the same rows scored under several MNN runtime settings, one load each. benchSweep is a
     * `,` or `+` list of `threads/power/dynamic_option` (e.g. `4/normal/0,4/high/0`); each variant writes its own out file.
     * benchSweepRows caps the rows per variant (default 60); the first 3 rows of each variant are warm-up, unscored.
     */
    @Test
    fun judge2MicroSweep() {
        val (rows, _) = io("judge2MicroSweep")
        val sweep = checkNotNull(args.getString("benchSweep")) { "benchSweep not given" }
        val limit = args.getString("benchSweepRows")?.toInt() ?: 60
        val model = File(ModelStorage.directory(context, ModelManifest.eg1Micro), "config.json")
        val lora = DictionaryFiles.microAdapter(context)
        check(model.isFile && lora.isFile) { "EG-1 Micro base or checker add-on not staged" }
        val cache = File(context.cacheDir, "mnn-bench").apply { check(isDirectory || mkdirs()) }
        val relative = model.parentFile!!.toPath().relativize(lora.toPath()).toString()
        sweep.split(',', '+').filter { it.isNotBlank() }.forEachIndexed { order, variant ->
            val (threads, power, dynamic) = variant.split('/')
            val out = File(outDir, "judge2MicroSweep-$order-${variant.replace('/', '_')}.out.jsonl")
            MnnNative.benchExtraConfig("\"power\":\"$power\",\"dynamic_option\":$dynamic")
            val load = MnnNative.loadModel(model.path, "cpu", threads.toInt(), cache.path, "")
            check(load.isEmpty()) { "$variant: $load" }
            try {
                MnnNative.checkerLoad(relative).let { check(it.isEmpty()) { "$variant: $it" } }
                rows.take(3).forEach { MnnNative.checkerScore(microPrompt(it.getString("word"), it.getString("a"), it.getString("b")), false) }
                run(rows.drop(3).take(limit), out) { row ->
                    val v = MnnNative.checkerScore(microPrompt(row.getString("word"), row.getString("a"), row.getString("b")), false)
                    check(v.size == 6)
                    JSONObject().put("status", if (v[0].toInt() == 0) "scored" else "failed")
                        .put("score", v[1]).put("tokens", v[4].toInt()).put("ms", v[5])
                        .put("variant", variant).put("order", order)
                }
            } finally {
                MnnNative.unload()
                MnnNative.benchExtraConfig("")
            }
        }
    }

    /** Control: the shipped one-shot entry (fresh base, adapter and unload per call) agrees with the bench entry. */
    @Test
    fun judge2ShippedEntryParity() {
        val (rows, out) = io("judge2Parity")
        run(rows.take(PARITY_ROWS), out) { row ->
            val word = row.getString("word")
            val a = row.getString("a")
            val b = row.getString("b")
            val started = SystemClock.elapsedRealtime()
            val decision = DictionaryUseJudge.decide(context, word, a, b)
            JSONObject().put("status", if (decision == null) "abstained_or_failed" else "scored")
                .put("approved", decision ?: JSONObject.NULL)
                .put("ms", SystemClock.elapsedRealtime() - started)
        }
    }

    @Test
    fun judge1() {
        val (rows, out) = io("judge1")
        DictionaryTokenizer(DictionaryFiles.tokenizer(context)).use { tokenizer ->
            DictionaryEditJudge(DictionaryFiles.editModel(context)).open().use { session ->
                run(rows, out) { row ->
                    val packet = tokenizer.encode(row.getString("original"), row.getString("replacement"), row.getString("context"))
                    val started = SystemClock.elapsedRealtimeNanos()
                    val logits = session.logits(packet)
                    val ms = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
                    JSONObject().put("status", "scored")
                        .put("logit0", logits[0].toDouble()).put("logit1", logits[1].toDouble())
                        .put("p_learn", 1.0 / (1.0 + exp(logits[0].toDouble() - logits[1].toDouble())))
                        .put("packet_sha256", sha256(packet.joinToString(",")))
                        .put("ms", ms)
                }
            }
        }
    }

    private fun io(arm: String): Pair<List<JSONObject>, File> {
        val rowsName = args.getString("benchRows")
        assumeTrue("benchRows not given", rowsName != null)
        assumeTrue("benchArm selects another arm", args.getString("benchArm") in listOf(null, arm))
        if (args.getString("benchFromTmp") == "true") stageFromTmp(rowsName!!, micro = arm.startsWith("judge2Micro"))
        val input = File(benchDir, rowsName!!)
        val lines = input.readLines().filter { it.isNotBlank() }
        val rows = lines.map(::JSONObject)
        val ids = rows.map { it.getString("id") }
        assertEquals("Duplicate row ids in $rowsName", ids.size, ids.toSet().size)
        check(outDir.isDirectory || outDir.mkdirs())
        val out = File(outDir, args.getString("benchOut") ?: "$arm-${input.nameWithoutExtension}.out.jsonl")
        Log.i(TAG, "arm=$arm rows=${rows.size} input_sha256=${sha256(input.readBytes())} out=${out.name}")
        return rows to out
    }

    private fun stageFromTmp(rowsName: String, micro: Boolean) {
        check(benchDir.isDirectory || benchDir.mkdirs())
        check(assets.isDirectory || assets.mkdirs())
        if (micro) {
            // Admits the five pinned EG-1 Micro files through the production adoption checks (firebaseEg1Fixture=true).
            FirebaseModelFixture.stageEg1IfRequested(context)
            FirebaseModelFixture.stageDictionary(context, micro = true)
        } else {
            FirebaseModelFixture.stageS1(context)
            FirebaseModelFixture.stageDictionary(context)
        }
        FirebaseModelFixture.copyFromTmp(rowsName, benchDir)
    }

    /** Resumable: rows already in [out] are skipped, so a killed run continues where it stopped. */
    private fun run(rows: List<JSONObject>, out: File, score: (JSONObject) -> JSONObject) {
        val done = if (out.exists()) out.readLines().filter { it.isNotBlank() }.map { JSONObject(it).getString("id") }.toSet() else emptySet()
        var failed = 0
        rows.filter { it.getString("id") !in done }.forEachIndexed { index, row ->
            val result = try {
                score(row)
            } catch (error: Throwable) {
                failed++
                JSONObject().put("status", "failed").put("error", error.toString().take(300))
            }
            result.put("id", row.getString("id")).put("pss_kb", Debug.getPss())
            out.appendText(result.toString() + "\n")
            if (index % 200 == 0) Log.i(TAG, "${out.name} ${done.size + index + 1}/${rows.size} failed=$failed")
        }
        Log.i(TAG, "${out.name} complete rows=${rows.size} failed_this_pass=$failed")
    }

    private fun microPrompt(word: String, a: String, b: String) =
        "<|im_start|>system\n$MICRO_SYSTEM<|im_end|>\n<|im_start|>user\nDictionary word: $word\nA: $a\nB: $b<|im_end|>\n" +
            "<|im_start|>assistant\n"

    private fun sha256(text: String) = sha256(text.toByteArray())

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val TAG = "DictionaryQualityBench"
        const val PARITY_ROWS = 40
        // Mac HelperWordCheck system text (same task text as the S1 checker; no think block for EG-1).
        const val MICRO_SYSTEM = "[Task: check] A word from the user's dictionary may have been misheard in a dictated sentence. " +
            "A is the sentence as transcribed. B writes the dictionary word at one spot. Answer B only if the speaker meant " +
            "the dictionary word there; otherwise answer A. Answer with one letter."
    }
}
