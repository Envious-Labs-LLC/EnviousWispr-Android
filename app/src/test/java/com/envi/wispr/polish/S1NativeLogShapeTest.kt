package com.envi.wispr.polish

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Drift Guard: verifies the GenieX native log silencer (`geniex_log_silencer.cpp`), its CMake 16 KB
 * page-size linker option, and `S1GenieXRuntime.initializeSdk` ordering stay intact so neither
 * `libgeniex.so` diagnostics nor `libnpu_jni.so` `JNI_OnLoad` `stdout`/`stderr` redirection can
 * funnel native output (including MNN `printf` after a runtime switch) to Android logcat.
 */
class S1NativeLogShapeTest {
    private fun resolveRepoFile(repoRelativePath: String): File {
        val fromApp = File(repoRelativePath.removePrefix("app/"))
        val fromRoot = File(repoRelativePath)
        val fromParent = File("..", repoRelativePath)
        return listOf(fromRoot, fromApp, fromParent).firstOrNull { it.isFile }
            ?: error("Unable to locate $repoRelativePath from ${File(".").absolutePath}")
    }

    /** REVERT: remove `dup2` on `STDOUT_FILENO`/`STDERR_FILENO`, move `fflush` before `dup2`, or log inside `content_free_log`. */
    @Test
    fun silencerRestoresBothStdioDescriptorsAndKeepsCallbackEmpty() {
        val cpp = resolveRepoFile("app/src/main/cpp/geniex_log_silencer.cpp").readText()
        assertEquals(emptyList<String>(), silencerViolations(cpp))
    }

    /** REVERT: drop `-Wl,-z,max-page-size=16384` or skip `S1NativeLog.installContentFreeLogger() == 0` between `getInstance()` and `sdk.init(`. */
    @Test
    fun cmakeKeeps16KbAlignmentAndRuntimeCallsSilencerBeforeInit() {
        val cmake = resolveRepoFile("app/src/main/cpp/CMakeLists.txt").readText()
        val runtime = resolveRepoFile("app/src/main/java/com/envi/wispr/polish/S1GenieXRuntime.kt").readText()
        assertEquals(emptyList<String>(), cmakeViolations(cmake))
        assertEquals(emptyList<String>(), runtimeViolations(runtime))
    }

    @Test
    fun twoWayControlCatchesEveryViolationAndAllowsValidShapes() {
        assertEquals(emptyList<String>(), silencerViolations(ALLOWED_CPP))
        assertEquals(emptyList<String>(), cmakeViolations(ALLOWED_CMAKE))
        assertEquals(emptyList<String>(), runtimeViolations(ALLOWED_RUNTIME))

        val cppProblems = silencerViolations(BROKEN_CPP_EMPTY_AND_ORDER) +
            silencerViolations(BROKEN_CPP_FLUSH_BEFORE_DUP2) +
            silencerViolations(BROKEN_CPP_MISSING_STDIO)
        for (expected in listOf(
            "callback-body-not-empty",
            "stdio-not-before-dlopen",
            "fflush-before-dup2",
            "missing-devnull",
            "missing-dup2-stdout",
            "missing-dup2-stderr",
            "missing-fflush-stdout",
            "missing-fflush-stderr",
            "missing-geniex-set-log",
            "stdio-rc-not-returned",
        )) {
            assertEquals("Expected control to flag $expected; got $cppProblems", true, expected in cppProblems)
        }

        assertEquals(listOf("missing-16kb-alignment"), cmakeViolations("add_library(enviouswispr-geniex-log SHARED geniex_log_silencer.cpp)"))
        assertEquals(listOf("silencer-order-invalid"), runtimeViolations(BROKEN_RUNTIME_ORDER))
    }

    private fun stripComments(source: String): String = source
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""//[^\n]*"""), "")

    private fun silencerViolations(rawCpp: String): List<String> = buildList {
        val cpp = stripComments(rawCpp)
        val callback = Regex("""void\s+content_free_log\([^)]*\)\s*\{([^}]*)\}""").find(cpp)
        if (callback == null || callback.groupValues[1].isNotBlank()) add("callback-body-not-empty")

        if (!cpp.contains("\"/dev/null\"")) add("missing-devnull")
        val dupOut = Regex("""dup2(?:_retry)?\([^,]+,\s*STDOUT_FILENO\s*\)""").find(cpp)
        val dupErr = Regex("""dup2(?:_retry)?\([^,]+,\s*STDERR_FILENO\s*\)""").find(cpp)
        if (dupOut == null) add("missing-dup2-stdout")
        if (dupErr == null) add("missing-dup2-stderr")

        val flushOut = Regex("""fflush\(\s*stdout\s*\)""").find(cpp)
        val flushErr = Regex("""fflush\(\s*stderr\s*\)""").find(cpp)
        if (flushOut == null) add("missing-fflush-stdout")
        if (flushErr == null) add("missing-fflush-stderr")
        if (dupOut != null && dupErr != null && flushOut != null && flushErr != null) {
            val lastDup = maxOf(dupOut.range.last, dupErr.range.last)
            val firstFlush = minOf(flushOut.range.first, flushErr.range.first)
            if (firstFlush < lastDup) add("fflush-before-dup2")
        }

        if (!cpp.contains("\"geniex_set_log\"") || !cpp.contains("set_log(content_free_log)")) {
            add("missing-geniex-set-log")
        }

        val entry = cpp.substringAfter("Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger", "")
        val stdioCall = entry.indexOf("silence_native_stdio()")
        val dlopenCall = entry.indexOf("dlopen(\"libgeniex.so\"")
        if (stdioCall < 0 || dlopenCall < 0 || stdioCall > dlopenCall) add("stdio-not-before-dlopen")
        if (!Regex("""return\s+stdio_rc\s*;""").containsMatchIn(entry)) add("stdio-rc-not-returned")
    }

    private fun cmakeViolations(rawCmake: String): List<String> = buildList {
        val cmake = rawCmake.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        val aligned = Regex("""target_link_options\(\s*enviouswispr-geniex-log\b[^)]*-Wl,-z,max-page-size=16384""").containsMatchIn(cmake)
        if (!aligned) add("missing-16kb-alignment")
    }

    private fun runtimeViolations(rawRuntime: String): List<String> = buildList {
        val runtime = stripComments(rawRuntime)
        val getInstance = runtime.indexOf("GenieXSdk.getInstance()")
        val silencer = runtime.indexOf("check(S1NativeLog.installContentFreeLogger() == 0)")
        val init = runtime.indexOf("sdk.init(")
        if (getInstance < 0 || silencer < 0 || init < 0 || !(getInstance < silencer && silencer < init)) {
            add("silencer-order-invalid")
        }
    }

    private companion object {
        val ALLOWED_CPP = """
            void content_free_log(int32_t, const char*) {
                // discard
            }
            int silence_native_stdio() {
                int fd = open("/dev/null", O_WRONLY | O_CLOEXEC);
                dup2_retry(fd, STDOUT_FILENO);
                dup2_retry(fd, STDERR_FILENO);
                fflush(stdout);
                fflush(stderr);
                return 0;
            }
            jint Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger(JNIEnv*, jobject) {
                const int stdio_rc = silence_native_stdio();
                void* handle = dlopen("libgeniex.so", RTLD_NOW);
                auto set_log = reinterpret_cast<GenieXSetLog>(dlsym(handle, "geniex_set_log"));
                const int32_t log_rc = set_log(content_free_log);
                if (log_rc != 0) return log_rc;
                return stdio_rc;
            }
        """.trimIndent()

        val BROKEN_CPP_EMPTY_AND_ORDER = """
            void content_free_log(int32_t, const char* msg) { printf("%s", msg); }
            int silence_native_stdio() {
                int fd = open("/dev/null", O_WRONLY);
                dup2(fd, STDOUT_FILENO);
                dup2(fd, STDERR_FILENO);
                fflush(stdout);
                fflush(stderr);
                return 0;
            }
            jint Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger(JNIEnv*, jobject) {
                void* handle = dlopen("libgeniex.so", RTLD_NOW);
                auto set_log = reinterpret_cast<GenieXSetLog>(dlsym(handle, "geniex_set_log"));
                set_log(content_free_log);
                const int stdio_rc = silence_native_stdio();
                return stdio_rc;
            }
        """.trimIndent()

        val BROKEN_CPP_FLUSH_BEFORE_DUP2 = """
            void content_free_log(int32_t, const char*) {}
            int silence_native_stdio() {
                int fd = open("/dev/null", O_WRONLY);
                fflush(stdout);
                fflush(stderr);
                dup2(fd, STDOUT_FILENO);
                dup2(fd, STDERR_FILENO);
                return 0;
            }
            jint Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger(JNIEnv*, jobject) {
                const int stdio_rc = silence_native_stdio();
                void* handle = dlopen("libgeniex.so", RTLD_NOW);
                auto set_log = reinterpret_cast<GenieXSetLog>(dlsym(handle, "geniex_set_log"));
                set_log(content_free_log);
                return stdio_rc;
            }
        """.trimIndent()

        val BROKEN_CPP_MISSING_STDIO = """
            void content_free_log(int32_t, const char*) {}
            jint Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger(JNIEnv*, jobject) {
                void* handle = dlopen("libgeniex.so", RTLD_NOW);
                return 0;
            }
        """.trimIndent()

        val ALLOWED_CMAKE = """
            add_library(enviouswispr-geniex-log SHARED geniex_log_silencer.cpp)
            target_link_options(enviouswispr-geniex-log PRIVATE "-Wl,-z,max-page-size=16384")
        """.trimIndent()

        val ALLOWED_RUNTIME = """
            val sdk = GenieXSdk.getInstance()
            check(S1NativeLog.installContentFreeLogger() == 0) { "Unable to silence" }
            sdk.init(context, cb)
        """.trimIndent()

        val BROKEN_RUNTIME_ORDER = """
            val sdk = GenieXSdk.getInstance()
            sdk.init(context, cb)
            check(S1NativeLog.installContentFreeLogger() == 0)
        """.trimIndent()
    }
}
