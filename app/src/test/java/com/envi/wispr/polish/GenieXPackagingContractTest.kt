package com.envi.wispr.polish

import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingEnvironment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Product Outcome & Drift Guard (W2-06 / #431 / #449 / #473):
 *
 * Keeps the 34-file GenieX 0.4.0 native-library exclusions, the `useLegacyPackaging = true`
 * requirement, the `#473` Hexagon-off guard, and `s1_jni.cpp`'s 7-variant bare-soname loader
 * locked together across build, manifest, Kotlin, and C++ sources:
 * - A1–A3: `GENIEX_VERSION`, `useLegacyPackaging = true`, exact 10 exclude globs, zero collision
 *   with the 17 required GenieX libraries or any first-party/ORT/MNN/MLKit library, and full
 *   coverage of all 34 safe-to-exclude GenieX 0.4.0 files.
 * - B1–B5: `#473` `GGML_HEXAGON_ARCH=75` + `GGML_HEXAGON_NDEV=0` stay set before
 *   `GenieXSdk.getInstance()` / `sdk.init(`, only `llama_cpp` (`GPU`/`CPU`) is reachable,
 *   the 4 `libggml-htp-v*` excludes and the Hexagon-off guard move together (`#431` flip point),
 *   `NDEV=0` semantics stay pinned to GenieX 0.4.0 (upstream llama.cpp b10665 clamps `NDEV >= 1`),
 *   and `AndroidManifest.xml` never strips `libcdsprpc.so` / `libadsprpc.so` / `libOpenCL.so`.
 * - C1–C4: `s1_jni.cpp` `CPU_VARIANT_NAMES[]` matches `third_party/llama.cpp/ggml/src/CMakeLists.txt`
 *   (7 Android ARM64 variants), never uses `opendir`/`readdir`/GenieX's `libggml-cpu.so`/
 *   `ggml_backend_load_all`/`RTLD_GLOBAL`, tries bare soname before `directory + "/" + name`,
 *   and GenieX 0.4.0 ships no colliding `libggml-cpu-android_*` names.
 *
 * REVERT checks:
 * - Flipping `useLegacyPackaging = false` or bumping `geniex-android` fails A1/B4.
 * - Adding an extra glob or excluding `libmtmd.so`/`libggml-hexagon.so`/`libgeniex_vlm.so` fails A2/A3.
 * - Removing `libggml-htp-v81.so` without changing Hexagon env (or enabling `"npu"` while keeping
 *   the 4 HTP globs) fails B3.
 * - Reintroducing `opendir`/`ggml_backend_load_all` or dropping a variant in `s1_jni.cpp` fails C1/C2/C3.
 */
class GenieXPackagingContractTest {

    // ---- A. Packaging pins ----------------------------------------------------------------------------

    @Test
    fun geniexVersionAndPackagingArePinnedTogether() {
        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        val versionMatch = Regex("""com\.qualcomm\.qti:geniex-android:([0-9.]+)""").find(gradle)
        assertNotNull("Expected pinned com.qualcomm.qti:geniex-android dependency in app/build.gradle.kts", versionMatch)
        val gradleVersion = versionMatch!!.groupValues[1]
        assertEquals(GENIEX_PACKAGING_PIN_MESSAGE, GENIEX_VERSION, gradleVersion)
        assertEquals(GENIEX_PACKAGING_PIN_MESSAGE, PINNED_GENIEX_VERSION, GENIEX_VERSION)

        val jniLibs = extractJniLibsBlock(gradle)
        assertTrue(
            GENIEX_PACKAGING_PIN_MESSAGE,
            Regex("""\buseLegacyPackaging\s*=\s*true\b""").containsMatchIn(jniLibs),
        )
        assertFalse(
            GENIEX_PACKAGING_PIN_MESSAGE,
            Regex("""\buseLegacyPackaging\s*=\s*false\b""").containsMatchIn(jniLibs),
        )
    }

    @Test
    fun excludesAreExactlyTheVerifiedSet() {
        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        val parsed = parseJniLibsExcludes(extractJniLibsBlock(gradle))
        assertEquals(
            "Duplicate packaging.jniLibs.excludes entries found: $parsed",
            parsed.size,
            parsed.toSet().size,
        )
        assertEquals(
            "packaging.jniLibs.excludes drifted from the verified 10-glob W2-06 set",
            EXPECTED_EXCLUDE_GLOBS,
            parsed.toSet(),
        )
    }

    @Test
    fun excludesNeverMatchARequiredLibrary() {
        // Partition integrity of the measured 51-file GenieX 0.4.0 AAR census.
        assertEquals(17, REQUIRED_GENIEX_040_SO_NAMES.size)
        assertEquals(34, EXCLUDED_GENIEX_040_SO_NAMES.size)
        assertTrue(
            "Required and excluded GenieX 0.4.0 sets must be disjoint",
            (REQUIRED_GENIEX_040_SO_NAMES intersect EXCLUDED_GENIEX_040_SO_NAMES).isEmpty(),
        )
        assertEquals(
            "Required (17) + excluded (34) must equal the full 51-file GenieX 0.4.0 AAR inventory",
            GENIEX_040_SO_NAMES,
            REQUIRED_GENIEX_040_SO_NAMES + EXCLUDED_GENIEX_040_SO_NAMES,
        )

        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        val globs = parseJniLibsExcludes(extractJniLibsBlock(gradle))
        assertTrue("Expected non-empty packaging.jniLibs.excludes", globs.isNotEmpty())
        val compiled = globs.map { it to globToRegex(it) }

        val allRequired = REQUIRED_GENIEX_040_SO_NAMES + EXPECTED_CPU_VARIANT_SO_NAMES + OTHER_REQUIRED_SO_NAMES
        for (name in allRequired) {
            val path = "lib/arm64-v8a/$name"
            val matchedBy = compiled.filter { (_, regex) -> regex.matches(path) }.map { it.first }
            assertTrue(
                "Required native library $path must NOT match any exclude glob, but matched $matchedBy",
                matchedBy.isEmpty(),
            )
        }

        for (name in EXCLUDED_GENIEX_040_SO_NAMES) {
            val path = "lib/arm64-v8a/$name"
            val matchedBy = compiled.filter { (_, regex) -> regex.matches(path) }.map { it.first }
            assertTrue(
                "Excluded GenieX 0.4.0 library $path must match at least one exclude glob",
                matchedBy.isNotEmpty(),
            )
        }

        for ((glob, regex) in compiled) {
            assertTrue(
                "Exclude glob '$glob' matches none of the 34 verified GenieX 0.4.0 libraries",
                EXCLUDED_GENIEX_040_SO_NAMES.any { regex.matches("lib/arm64-v8a/$it") },
            )
        }
    }

    // ---- B. Hexagon-off contract (#473 and the #431 NPU coupling) -------------------------------------

    @Test
    fun hexagonStaysOffBeforeGenieXStarts() {
        val runtimeCode = stripKotlinComments(
            resolveRepoFile("app/src/main/java/com/envi/wispr/polish/S1GenieXRuntime.kt").readText(),
        )
        val archIdx = runtimeCode.indexOf(HEXAGON_ARCH_LINE)
        val ndevIdx = runtimeCode.indexOf(HEXAGON_NDEV_LINE)
        val getInstanceIdx = runtimeCode.indexOf("GenieXSdk.getInstance()")
        val sdkInitIdx = runtimeCode.indexOf("sdk.init(")

        assertTrue("Missing #473 GGML_HEXAGON_ARCH=75 pin in S1GenieXRuntime.kt", archIdx >= 0)
        assertTrue("Missing #473 GGML_HEXAGON_NDEV=0 pin in S1GenieXRuntime.kt", ndevIdx >= 0)
        assertTrue("Missing GenieXSdk.getInstance() in S1GenieXRuntime.kt", getInstanceIdx >= 0)
        assertTrue("Missing sdk.init( in S1GenieXRuntime.kt", sdkInitIdx >= 0)
        assertTrue("GGML_HEXAGON_ARCH=75 must be set before GenieXSdk.getInstance()", archIdx < getInstanceIdx)
        assertTrue("GGML_HEXAGON_NDEV=0 must be set before GenieXSdk.getInstance()", ndevIdx < getInstanceIdx)
        assertTrue("GGML_HEXAGON_ARCH=75 must be set before sdk.init(", archIdx < sdkInitIdx)
        assertTrue("GGML_HEXAGON_NDEV=0 must be set before sdk.init(", ndevIdx < sdkInitIdx)
    }

    @Test
    fun onlyTheLlamaCppRuntimeWithGpuOrCpuIsReachable() {
        val runtimeCode = stripKotlinComments(
            resolveRepoFile("app/src/main/java/com/envi/wispr/polish/S1GenieXRuntime.kt").readText(),
        )
        assertTrue(
            "S1GenieXRuntime.kt must hardcode runtime_id = \"llama_cpp\"",
            runtimeCode.contains("runtime_id = \"llama_cpp\""),
        )
        assertFalse(
            "S1GenieXRuntime.kt must not reference \"qairt\" while QNN libraries are excluded",
            runtimeCode.contains("\"qairt\""),
        )
        assertFalse(
            "S1GenieXRuntime.kt must not reference QAIRT while QNN libraries are excluded",
            runtimeCode.contains("QAIRT"),
        )
        assertFalse(
            "S1GenieXRuntime.kt must not reference \"npu\" while Hexagon HTP kernels are excluded",
            runtimeCode.contains("\"npu\""),
        )

        val processingEnvCode = stripKotlinComments(
            resolveRepoFile("app/src/main/java/com/envi/wispr/processing/ProcessingEnvironment.kt").readText(),
        )
        assertTrue(
            "ProcessingEnvironment.kt must keep standard polish backends limited to GPU and CPU",
            processingEnvCode.contains("allStandardPolishBackends = setOf(ProcessingBackend.GPU, ProcessingBackend.CPU)"),
        )
        assertEquals(
            setOf(ProcessingBackend.GPU, ProcessingBackend.CPU),
            ProcessingEnvironment.allStandardPolishBackends,
        )
        assertEquals(
            setOf(ProcessingBackend.GPU, ProcessingBackend.CPU),
            S1RuntimeKind.GENIEX.backends,
        )
    }

    @Test
    fun npuKernelsAndHexagonEnvMoveTogether() {
        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        val excludes = parseJniLibsExcludes(extractJniLibsBlock(gradle)).toSet()
        val kernelsExcluded = HTP_KERNEL_EXCLUDE_GLOBS.all { it in excludes }

        val runtimeCode = stripKotlinComments(
            resolveRepoFile("app/src/main/java/com/envi/wispr/polish/S1GenieXRuntime.kt").readText(),
        )
        val archIdx = runtimeCode.indexOf(HEXAGON_ARCH_LINE)
        val ndevIdx = runtimeCode.indexOf(HEXAGON_NDEV_LINE)
        val getInstanceIdx = runtimeCode.indexOf("GenieXSdk.getInstance()")
        val sdkInitIdx = runtimeCode.indexOf("sdk.init(")
        val hexagonDisabledBeforeInit =
            archIdx >= 0 &&
                ndevIdx >= 0 &&
                getInstanceIdx >= 0 &&
                sdkInitIdx >= 0 &&
                archIdx < getInstanceIdx &&
                ndevIdx < getInstanceIdx &&
                archIdx < sdkInitIdx &&
                ndevIdx < sdkInitIdx &&
                !runtimeCode.contains("\"GGML_HEXAGON_NDEV\", \"1\"")
        val npuAbsent = !runtimeCode.contains("\"npu\"")

        assertEquals(
            "The 4 libggml-htp-v* excludes and the #473 Hexagon-off / no-NPU runtime state must flip together (#431)",
            kernelsExcluded,
            hexagonDisabledBeforeInit && npuAbsent,
        )
    }

    @Test
    fun ndevZeroSemanticsArePinnedToThisGenieX() {
        val message =
            "Upstream llama.cpp b10665 deprecates GGML_HEXAGON_NDEV and clamps it to >=1 " +
                "(ggml-hexagon.cpp:5901-5914); a GenieX built from it breaks #473 on the S22. " +
                "Re-run Test Lab SC-51C before changing this."
        assertEquals(message, PINNED_GENIEX_VERSION, GENIEX_VERSION)
        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        val gradleVersion = Regex("""com\.qualcomm\.qti:geniex-android:([0-9.]+)""")
            .find(gradle)
            ?.groupValues
            ?.get(1)
        assertEquals(message, PINNED_GENIEX_VERSION, gradleVersion)
    }

    @Test
    fun vendorRpcLibraryIsNotStrippedFromTheManifest() {
        val manifest = stripXmlComments(resolveRepoFile("app/src/main/AndroidManifest.xml").readText())
        val nativeLibTags = Regex("""<uses-native-library\b[^>]*>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifest)
            .map { it.value }
            .toList()
        val removeAttr = Regex("tools:node\\s*=\\s*\"remove(?:All)?\"")
        val removeAllAttr = Regex("tools:node\\s*=\\s*\"removeAll\"")

        assertFalse(
            "AndroidManifest.xml must not strip all AAR uses-native-library entries via tools:node=\"removeAll\"",
            nativeLibTags.any { removeAllAttr.containsMatchIn(it) },
        )
        for (vendorLib in listOf("libcdsprpc.so", "libadsprpc.so", "libOpenCL.so")) {
            val stripped = nativeLibTags.any { tag ->
                tag.contains(vendorLib) && removeAttr.containsMatchIn(tag)
            }
            assertFalse(
                "AndroidManifest.xml must not strip GenieX's uses-native-library entry for $vendorLib",
                stripped,
            )
        }
    }

    // ---- C. s1_jni.cpp bare-soname loader drift guard -------------------------------------------------

    @Test
    fun cpuVariantTableMatchesLlamaCppCmake() {
        val cppCode = stripCComments(resolveRepoFile("llama-android/src/main/cpp/s1_jni.cpp").readText())
        val tableNames = parseCpuVariantNames(cppCode)
        assertEquals("Expected exactly 7 CPU_VARIANT_NAMES entries in s1_jni.cpp", 7, tableNames.size)
        assertEquals("Duplicate entries in CPU_VARIANT_NAMES", tableNames.size, tableNames.toSet().size)
        assertEquals(
            "CPU_VARIANT_NAMES drifted from the pinned 7 Android ARM64 variants",
            EXPECTED_CPU_VARIANT_SO_NAMES,
            tableNames.toSet(),
        )

        val cmake = findOptionalRepoFile("third_party/llama.cpp/ggml/src/CMakeLists.txt")
        assumeTrue("third_party/llama.cpp submodule is not checked out in this clone", cmake != null)
        val activeCmake = cmake!!.readLines().joinToString("\n") { it.substringBefore('#') }
        val cmakeVariants = Regex("""ggml_add_cpu_backend_variant\(\s*(android_[A-Za-z0-9._]+)""")
            .findAll(activeCmake)
            .map { "libggml-cpu-${it.groupValues[1]}.so" }
            .toSet()

        assertEquals(
            "third_party/llama.cpp Android CPU variants changed; update CPU_VARIANT_NAMES in s1_jni.cpp",
            cmakeVariants,
            tableNames.toSet(),
        )
        assertEquals("Expected 7 Android CPU variants in llama.cpp CMakeLists.txt", 7, cmakeVariants.size)
    }

    @Test
    fun loaderNeverScansOrTouchesGenieXCpu() {
        val cppCode = stripCComments(resolveRepoFile("llama-android/src/main/cpp/s1_jni.cpp").readText())
        for (forbidden in listOf(
            "opendir(",
            "readdir(",
            "<dirent.h>",
            "\"libggml-cpu.so\"",
            "ggml_backend_load_all",
            "ggml_backend_load_best",
        )) {
            assertFalse(
                "s1_jni.cpp code must not contain forbidden token `$forbidden`",
                cppCode.contains(forbidden),
            )
        }
        val tableNames = parseCpuVariantNames(cppCode)
        assertTrue("Expected non-empty CPU_VARIANT_NAMES in s1_jni.cpp", tableNames.isNotEmpty())
        for (name in tableNames) {
            assertTrue(
                "Every CPU_VARIANT_NAMES entry must stay in the libggml-cpu-android_*.so namespace: got $name",
                name.startsWith("libggml-cpu-android_") && name.endsWith(".so"),
            )
        }
    }

    @Test
    fun bareNameIsTriedBeforeDirectoryFallback() {
        val cppCode = stripCComments(resolveRepoFile("llama-android/src/main/cpp/s1_jni.cpp").readText())
        assertFalse("s1_jni.cpp must never pass RTLD_GLOBAL to dlopen", cppCode.contains("RTLD_GLOBAL"))

        val loadCpuBody = extractBraceBlock(
            cppCode,
            Regex("""\bbool\s+load_cpu_backend\s*\([^)]*\)\s*\{"""),
        )
        val bareOpenIdx = loadCpuBody.indexOf("dlopen(spec.c_str(), RTLD_NOW | RTLD_LOCAL)")
        val dirFallbackIdx = loadCpuBody.indexOf("directory + \"/\" + name")
        assertTrue("load_cpu_backend must probe bare soname via dlopen(spec.c_str(), RTLD_NOW | RTLD_LOCAL)", bareOpenIdx >= 0)
        assertTrue("load_cpu_backend must retain directory + \"/\" + name fallback", dirFallbackIdx >= 0)
        assertTrue(
            "load_cpu_backend must try bare soname dlopen before the directory + \"/\" + name fallback",
            bareOpenIdx < dirFallbackIdx,
        )
    }

    @Test
    fun geniexShipsNoCpuVariantNames() {
        assertEquals(
            "GENIEX_040_SO_NAMES inventory must stay bound to GENIEX_VERSION == 0.4.0",
            PINNED_GENIEX_VERSION,
            GENIEX_VERSION,
        )
        assertEquals("Expected all 51 measured GenieX 0.4.0 .so names", 51, GENIEX_040_SO_NAMES.size)
        val collisions = GENIEX_040_SO_NAMES.filter { it.startsWith("libggml-cpu-android_") }
        assertEquals(
            "GenieX AAR ships a colliding libggml-cpu-android_* library (#449 risk): $collisions",
            emptyList<String>(),
            collisions,
        )
    }

    // ---- Source readers & parsers ---------------------------------------------------------------------

    private fun resolveRepoFile(repoRelativePath: String): File =
        findOptionalRepoFile(repoRelativePath)
            ?: error("Unable to locate $repoRelativePath from ${File(".").absolutePath}")

    private fun findOptionalRepoFile(repoRelativePath: String): File? {
        val fromApp = File(repoRelativePath.removePrefix("app/"))
        val fromRoot = File(repoRelativePath)
        val fromParent = File("..", repoRelativePath)
        return listOf(fromRoot, fromApp, fromParent).firstOrNull { it.isFile }
    }

    private fun extractJniLibsBlock(gradleCode: String): String {
        val packagingBlock = extractBraceBlock(gradleCode, Regex("""\bpackaging\s*\{"""))
        return extractBraceBlock(packagingBlock, Regex("""\bjniLibs\s*\{"""))
    }

    private fun parseJniLibsExcludes(jniLibsCode: String): List<String> {
        val globs = mutableListOf<String>()
        for (match in COLLECTION_EXCLUDE_REGEX.findAll(jniLibsCode)) {
            val body = match.groupValues[1].ifEmpty { match.groupValues[2] }
            for (lit in STRING_LITERAL_REGEX.findAll(body)) {
                globs += lit.groupValues[1]
            }
        }
        for (match in SINGLE_EXCLUDE_REGEX.findAll(jniLibsCode)) {
            globs += match.groupValues[1]
        }
        return globs
    }

    private fun parseCpuVariantNames(cppCode: String): List<String> {
        val match = Regex("""CPU_VARIANT_NAMES\s*\[\s*\]\s*=\s*\{([^}]*)\}""", RegexOption.DOT_MATCHES_ALL)
            .find(cppCode)
        assertNotNull("Missing CPU_VARIANT_NAMES[] table in s1_jni.cpp", match)
        return STRING_LITERAL_REGEX.findAll(match!!.groupValues[1]).map { it.groupValues[1] }.toList()
    }

    private fun globToRegex(glob: String): Regex {
        val pattern = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when {
                glob.startsWith("**/", i) -> {
                    pattern.append("(?:.*/)?")
                    i += 3
                }
                glob.startsWith("**", i) -> {
                    pattern.append(".*")
                    i += 2
                }
                glob[i] == '*' -> {
                    pattern.append("[^/]*")
                    i++
                }
                glob[i] == '?' -> {
                    pattern.append("[^/]")
                    i++
                }
                else -> {
                    pattern.append(Regex.escape(glob[i].toString()))
                    i++
                }
            }
        }
        pattern.append('$')
        return Regex(pattern.toString())
    }

    private fun extractBraceBlock(source: String, headerRegex: Regex): String {
        val match = headerRegex.find(source)
        requireNotNull(match) { "Missing block matching ${headerRegex.pattern}" }
        val open = source.indexOf('{', match.range.first)
        require(open >= 0) { "Missing opening brace for ${headerRegex.pattern}" }
        var depth = 0
        var i = open
        var inDouble = false
        var inSingle = false
        while (i < source.length) {
            val ch = source[i]
            when {
                inDouble -> {
                    if (ch == '\\' && i + 1 < source.length) {
                        i += 2
                        continue
                    }
                    if (ch == '"') inDouble = false
                }
                inSingle -> {
                    if (ch == '\\' && i + 1 < source.length) {
                        i += 2
                        continue
                    }
                    if (ch == '\'') inSingle = false
                }
                ch == '"' -> inDouble = true
                ch == '\'' -> inSingle = true
                ch == '{' -> depth++
                ch == '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
            i++
        }
        error("Unclosed brace block for ${headerRegex.pattern}")
    }

    private fun stripKotlinComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            when {
                source.startsWith("\"\"\"", i) -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < n && !source.startsWith("\"\"\"", i)) {
                        out.append(source[i++])
                    }
                    while (i < n && source[i] == '"') {
                        out.append(source[i++])
                    }
                }
                source[i] == '"' -> {
                    out.append(source[i++])
                    while (i < n) {
                        val c = source[i++]
                        out.append(c)
                        if (c == '\\' && i < n) {
                            out.append(source[i++])
                        } else if (c == '"') {
                            break
                        }
                    }
                }
                source[i] == '\'' -> {
                    out.append(source[i++])
                    while (i < n) {
                        val c = source[i++]
                        out.append(c)
                        if (c == '\\' && i < n) {
                            out.append(source[i++])
                        } else if (c == '\'') {
                            break
                        }
                    }
                }
                source.startsWith("//", i) -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                source.startsWith("/*", i) -> {
                    out.append(' ')
                    var depth = 1
                    i += 2
                    while (i < n && depth > 0) {
                        when {
                            source.startsWith("/*", i) -> {
                                depth++
                                i += 2
                            }
                            source.startsWith("*/", i) -> {
                                depth--
                                i += 2
                            }
                            else -> {
                                if (source[i] == '\n') out.append('\n')
                                i++
                            }
                        }
                    }
                }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }

    private fun stripCComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            when {
                source[i] == '"' -> {
                    out.append(source[i++])
                    while (i < n) {
                        val c = source[i++]
                        out.append(c)
                        if (c == '\\' && i < n) {
                            out.append(source[i++])
                        } else if (c == '"') {
                            break
                        }
                    }
                }
                source[i] == '\'' -> {
                    out.append(source[i++])
                    while (i < n) {
                        val c = source[i++]
                        out.append(c)
                        if (c == '\\' && i < n) {
                            out.append(source[i++])
                        } else if (c == '\'') {
                            break
                        }
                    }
                }
                source.startsWith("//", i) -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                source.startsWith("/*", i) -> {
                    out.append(' ')
                    i += 2
                    while (i + 1 < n && !(source[i] == '*' && source[i + 1] == '/')) {
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                    i = (i + 2).coerceAtMost(n)
                }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }

    private fun stripXmlComments(source: String): String =
        Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL).replace(source, "")

    private companion object {
        const val PINNED_GENIEX_VERSION = "0.4.0"
        const val GENIEX_PACKAGING_PIN_MESSAGE =
            "GenieXSdk.init() checks File(nativeLibraryDir, libgeniex_plugin_<id>.so) and the llama_cpp " +
                "plugin sets ADSP_LIBRARY_PATH to extracted files; revalidate excludes on any GenieX bump"

        const val HEXAGON_ARCH_LINE = """Os.setenv("GGML_HEXAGON_ARCH", "75", true)"""
        const val HEXAGON_NDEV_LINE = """Os.setenv("GGML_HEXAGON_NDEV", "0", true)"""

        val STRING_LITERAL_REGEX = Regex("\"([^\"]+)\"")
        val COLLECTION_EXCLUDE_REGEX = Regex(
            """\bexcludes\s*(?:\+=\s*(?:listOf|setOf)\s*\(([^)]*)\)|\.addAll\s*\(\s*(?:listOf|setOf)?\s*\(?([^)]*)\))""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val SINGLE_EXCLUDE_REGEX = Regex("\\bexcludes\\s*(?:\\+=\\s*|\\.add\\s*\\(\\s*)\"([^\"]+)\"")

        val HTP_KERNEL_EXCLUDE_GLOBS = setOf(
            "**/libggml-htp-v73.so",
            "**/libggml-htp-v75.so",
            "**/libggml-htp-v79.so",
            "**/libggml-htp-v81.so",
        )

        val EXPECTED_EXCLUDE_GLOBS = setOf(
            "**/libQnn*.so",
            "**/libPlatformValidatorShared.so",
            "**/libhta_hexagon_runtime_qnn.so",
            "**/libhta_hexagon_runtime_snpe.so",
            "**/libcalculator.so",
            "**/libCalculator_skel.so",
        ) + HTP_KERNEL_EXCLUDE_GLOBS

        val EXPECTED_CPU_VARIANT_SO_NAMES = setOf(
            "libggml-cpu-android_armv8.0_1.so",
            "libggml-cpu-android_armv8.2_1.so",
            "libggml-cpu-android_armv8.2_2.so",
            "libggml-cpu-android_armv8.6_1.so",
            "libggml-cpu-android_armv9.0_1.so",
            "libggml-cpu-android_armv9.2_1.so",
            "libggml-cpu-android_armv9.2_2.so",
        )

        /** 12 LLAMA_CPP closure + 5 QAIRT registerPlugin closure = 17 required GenieX 0.4.0 libs. */
        val REQUIRED_GENIEX_040_SO_NAMES = setOf(
            // Group 1: LLAMA_CPP DT_NEEDED closure (12)
            "libgeniex.so",
            "libgeniex_plugin_llama_cpp.so",
            "libggml-base.so",
            "libggml-cpu.so",
            "libggml-hexagon.so",
            "libggml-opencl.so",
            "libggml.so",
            "libllama-common.so",
            "libllama.so",
            "libmtmd.so",
            "libnpu_jni.so",
            "libomp.so",
            // Group 2: QAIRT registerPlugin DT_NEEDED closure (5)
            "libgeniex-proc-vision.so",
            "libgeniex-proc.so",
            "libgeniex_core.so",
            "libgeniex_plugin_qairt.so",
            "libgeniex_vlm.so",
        )

        /** 34 safe-to-exclude GenieX 0.4.0 QNN/HTP/Hexagon/Calculator libs (0 DT_NEEDED edges from Groups 1–2). */
        val EXCLUDED_GENIEX_040_SO_NAMES = setOf(
            "libCalculator_skel.so",
            "libPlatformValidatorShared.so",
            "libQnnChrometraceProfilingReader.so",
            "libQnnHta.so",
            "libQnnHtaNetRunExtensions.so",
            "libQnnHtp.so",
            "libQnnHtpNetRunExtensions.so",
            "libQnnHtpOptraceProfilingReader.so",
            "libQnnHtpPrepare.so",
            "libQnnHtpProfilingReader.so",
            "libQnnHtpV79.so",
            "libQnnHtpV79CalculatorStub.so",
            "libQnnHtpV79Skel.so",
            "libQnnHtpV79Stub.so",
            "libQnnHtpV81.so",
            "libQnnHtpV81CalculatorStub.so",
            "libQnnHtpV81Skel.so",
            "libQnnHtpV81Stub.so",
            "libQnnIr.so",
            "libQnnJsonProfilingReader.so",
            "libQnnModelDlc.so",
            "libQnnNetRunDirectV79Skel.so",
            "libQnnNetRunDirectV79Stub.so",
            "libQnnNetRunDirectV81Skel.so",
            "libQnnNetRunDirectV81Stub.so",
            "libQnnSaver.so",
            "libQnnSystem.so",
            "libcalculator.so",
            "libggml-htp-v73.so",
            "libggml-htp-v75.so",
            "libggml-htp-v79.so",
            "libggml-htp-v81.so",
            "libhta_hexagon_runtime_qnn.so",
            "libhta_hexagon_runtime_snpe.so",
        )

        /** Complete 51-file `jni/arm64-v8a/*.so` inventory measured from `geniex-android-0.4.0.aar`. */
        val GENIEX_040_SO_NAMES = REQUIRED_GENIEX_040_SO_NAMES + EXCLUDED_GENIEX_040_SO_NAMES

        /** Non-GenieX required app/ORT/MNN/llama/MLKit `.so`s that no exclude glob may ever touch. */
        val OTHER_REQUIRED_SO_NAMES = setOf(
            "libew-llama.so",
            "libew-llama-common.so",
            "libew-ggml.so",
            "libew-ggml-base.so",
            "libs1-polish.so",
            "libMNN.so",
            "libenviouswispr-mnn.so",
            "libenviouswispr-capability.so",
            "libonnxruntime.so",
            "libonnxruntime4j_jni.so",
            "libwispr_dictionary_tokenizer.so",
            "liblanguage_id_l2c_jni.so",
        )
    }
}
