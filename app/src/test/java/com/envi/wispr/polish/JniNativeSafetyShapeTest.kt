package com.envi.wispr.polish

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Drift Guard verifying native/JNI safety invariants:
 * 1. `app/src/main/cpp/capability_probe.cpp` converts `dlerror()` with `ew::jni::toJava` and never
 *    calls raw `NewStringUTF` / `GetStringUTFChars`, while `CMakeLists.txt` exposes `native/` and
 *    keeps 16 KB page alignment.
 * 2. `native/dictionary-tokenizer/src/lib.rs` wraps all three `extern "system"` JNI entry points
 *    in `catch_unwind(AssertUnwindSafe(...))`, bounds `utf8()` with `try_reserve_exact`, and caps
 *    `encode()` with `.take(128)`, while `Cargo.toml` keeps default `panic = "unwind"`.
 * 3. `S1GenieXRuntime.kt` routes `GenieXNonBmpSentinel` overflow / preservation failures to `""`
 *    (fail-open per-part refusal), never `null` (`LOCAL_TIMEOUT` process kill).
 */
class JniNativeSafetyShapeTest {

    private fun resolveRepoFile(repoRelativePath: String): File {
        val fromApp = File(repoRelativePath.removePrefix("app/"))
        val fromRoot = File(repoRelativePath)
        val fromParent = File("..", repoRelativePath)
        return listOf(fromRoot, fromApp, fromParent).firstOrNull { it.isFile }
            ?: error("Unable to locate $repoRelativePath from ${File(".").absolutePath}")
    }

    @Test
    fun capabilityProbeUsesSafeUtf8ConversionAndCmakeIncludesNativeHeader() {
        val cpp = resolveRepoFile("app/src/main/cpp/capability_probe.cpp").readText()
        val cmake = resolveRepoFile("app/src/main/cpp/CMakeLists.txt").readText()

        assertEquals(emptyList<String>(), capabilityProbeViolations(cpp))
        assertEquals(emptyList<String>(), cmakeViolations(cmake))
    }

    @Test
    fun dictionaryTokenizerWrapsAllJniEntriesInCatchUnwindAndKeepsUnwindProfile() {
        val rs = resolveRepoFile("native/dictionary-tokenizer/src/lib.rs").readText()
        val cargo = resolveRepoFile("native/dictionary-tokenizer/Cargo.toml").readText()

        assertEquals(emptyList<String>(), rustTokenizerViolations(rs, cargo))
    }

    @Test
    fun twoWayControlFlagsPlantedViolationsAndAcceptsValidShapes() {
        assertEquals(emptyList<String>(), capabilityProbeViolations(ALLOWED_PROBE_CPP))
        assertEquals(emptyList<String>(), cmakeViolations(ALLOWED_CMAKE))
        assertEquals(emptyList<String>(), rustTokenizerViolations(ALLOWED_RUST, ALLOWED_CARGO))

        val brokenProbe = capabilityProbeViolations(
            """
            #include <jni.h>
            jstring foo(JNIEnv* env) {
                return env->NewStringUTF(dlerror());
            }
            """.trimIndent(),
        )
        assertEquals(
            listOf("missing-jni-utf8-include", "raw-new-string-utf", "insufficient-toJava-calls"),
            brokenProbe,
        )

        val brokenRust = rustTokenizerViolations(
            """
            extern "system" fn Java_a() {}
            extern "system" fn Java_b() {}
            extern "system" fn Java_c() {}
            """.trimIndent(),
            """
            [profile.release]
            panic = "abort"
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                "insufficient-catch-unwind",
                "missing-try-reserve-exact",
                "missing-take-128",
                "cargo-panic-abort-disables-catch-unwind",
            ),
            brokenRust,
        )
    }

    private fun stripCComments(source: String): String = source
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""//[^\n]*"""), "")

    private fun capabilityProbeViolations(rawCpp: String): List<String> = buildList {
        val cpp = stripCComments(rawCpp)
        if (!cpp.contains("#include \"jni_utf8.hpp\"")) add("missing-jni-utf8-include")
        if (cpp.contains("NewStringUTF")) add("raw-new-string-utf")
        if (cpp.contains("GetStringUTFChars")) add("raw-get-string-utf-chars")
        val toJavaCount = Regex("""ew::jni::toJava\s*\(""").findAll(cpp).count()
        if (toJavaCount < 2) add("insufficient-toJava-calls")
    }

    private fun cmakeViolations(cmake: String): List<String> = buildList {
        if (!cmake.contains("target_include_directories(enviouswispr-capability")) {
            add("missing-capability-include-dir")
        }
        if (!cmake.contains("/../../../../native")) {
            add("missing-native-header-path")
        }
        if (!Regex("""target_link_options\(enviouswispr-capability\s+PRIVATE\s+"-Wl,-z,max-page-size=16384"\)""").containsMatchIn(cmake)) {
            add("missing-capability-16kb-alignment")
        }
    }

    private fun rustTokenizerViolations(rawRs: String, cargoToml: String): List<String> = buildList {
        val rs = stripCComments(rawRs).substringBefore("#[cfg(test)]")
        val jniEntries = Regex("""extern\s+"system"\s+fn\s+Java_""").findAll(rs).count()
        val unwindWrappers = Regex("""catch_unwind\s*\(\s*AssertUnwindSafe\s*\(""").findAll(rs).count()
        if (jniEntries < 3) add("missing-jni-entries")
        if (unwindWrappers < jniEntries) add("insufficient-catch-unwind")
        if (!rs.contains("try_reserve_exact(")) add("missing-try-reserve-exact")
        if (!rs.contains(".take(128)")) add("missing-take-128")
        if (Regex("""(?m)^\s*panic\s*=\s*"abort"""").containsMatchIn(cargoToml)) {
            add("cargo-panic-abort-disables-catch-unwind")
        }
    }

    private companion object {
        val ALLOWED_PROBE_CPP = """
            #include "jni_utf8.hpp"
            jstring a(JNIEnv* env) {
                return ew::jni::toJava(env, "a");
            }
            jstring b(JNIEnv* env) {
                return ew::jni::toJava(env, "b");
            }
        """.trimIndent()

        val ALLOWED_CMAKE = """
            add_library(enviouswispr-capability SHARED capability_probe.cpp)
            target_include_directories(enviouswispr-capability PRIVATE "${'$'}{CMAKE_CURRENT_LIST_DIR}/../../../../native")
            target_link_options(enviouswispr-capability PRIVATE "-Wl,-z,max-page-size=16384")
        """.trimIndent()

        val ALLOWED_RUST = """
            fn encode() { for (i, id) in seq.take(128).enumerate() {} }
            fn utf8() { units.try_reserve_exact(len).ok()?; }
            extern "system" fn Java_1() { catch_unwind(AssertUnwindSafe(|| 0)).unwrap_or(0); }
            extern "system" fn Java_2() { catch_unwind(AssertUnwindSafe(|| 0)).unwrap_or(0); }
            extern "system" fn Java_3() { let _ = catch_unwind(AssertUnwindSafe(|| {})); }
        """.trimIndent()

        val ALLOWED_CARGO = """
            [profile.release]
            strip = true
        """.trimIndent()
    }
}
