package com.envi.wispr.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome (W2-05, F-01, F-04..F-12, F-14): verifies that the Play APK ships complete,
 * verbatim third-party and GPLv3 legal notices in `app/src/main/assets/THIRD_PARTY_NOTICES_DEPS.txt`
 * and loads them in `LicensesPage.kt` alongside `THIRD_PARTY_NOTICES.txt` and `THIRD_PARTY_NOTICES_RUST.txt`.
 */
class InApkNoticesComplianceTest {
    private val depsAsset = File("src/main/assets/THIRD_PARTY_NOTICES_DEPS.txt")
    private val deps by lazy { depsAsset.readText() }
    private val rootNotices by lazy { File("../THIRD-PARTY-NOTICES.txt").readText() }
    private val rootLicense by lazy { File("../LICENSE").readText().trimEnd() }
    private val eg1License by lazy { File("../EG-1-MODEL-LICENSE.txt").readText().trimEnd() }
    private val gradleFile by lazy { File("build.gradle.kts").readText() }
    private val licensesPage by lazy { File("src/main/java/com/envi/wispr/ui/LicensesPage.kt").readText() }

    @Test
    fun inApkDepsNoticesExistAndAreLoadedByLicensesPage() {
        assertTrue("app/src/main/assets/THIRD_PARTY_NOTICES_DEPS.txt must exist", depsAsset.isFile)
        assertTrue("THIRD_PARTY_NOTICES_DEPS.txt must be non-empty", deps.isNotBlank())
        assertTrue(
            "LicensesPage.kt must load THIRD_PARTY_NOTICES_DEPS.txt",
            licensesPage.contains("\"THIRD_PARTY_NOTICES_DEPS.txt\""),
        )
        assertTrue(
            "LicensesPage.kt must surface EnviousWispr Appropriate Legal Notice",
            licensesPage.contains("Copyright (C) 2026 Envious Labs LLC") &&
                licensesPage.contains("NO WARRANTY"),
        )
    }

    @Test
    fun inApkDepsNoticesContainAllMavenDependenciesAndDeclaredImplementations() {
        val declared = Regex("""(?:^|\n)\s*implementation\((?:platform\()?"([^"]+:[^"]+)"""")
            .findAll(gradleFile)
            .map { it.groupValues[1].split(':').take(2).joinToString(":") }
            .distinct()
            .toList()
        assertTrue("app/build.gradle.kts must declare dependencies", declared.isNotEmpty())

        val rootCoords = mavenRows(rootNotices)
        val apkCoords = mavenRows(deps)
        assertEquals("in-APK PART 2 must match root PART 2 dependencies", rootCoords, apkCoords)
        val missing = declared.filterNot { apkCoords.containsKey(it) }
        assertTrue("in-APK PART 2 is missing direct implementations: $missing", missing.isEmpty())
    }

    @Test
    fun inApkDepsNoticesReproduceAllMitBsdAndNativeLicenseTexts() {
        listOf(
            "BSD-3-Clause-geniex.txt",
            "BSD-3-Clause-protobuf.txt",
            "MIT-epitaph.txt",
            "MIT-onnxruntime.txt",
            "MIT-posthog-android.txt",
            "MIT-sentry-java.txt",
            "MIT-sentry-native.txt",
            "MIT-llama.cpp.txt",
            "MIT-onnx-asr.txt",
            "MIT-silero-vad.txt",
            "MIT-mmbert-small.txt",
            "MIT-nlohmann-json.txt",
            "MIT-cpp-httplib.txt",
            "MIT-rapidjson.txt",
            "MIT-half.txt",
            "Apache-2.0-kleidiai.txt",
            "Apache-2.0-llvm-openmp.txt",
            "MPL-2.0.txt",
        ).forEach { filename ->
            val expected = File("../scripts/license-texts/$filename").readText().trim()
            assertTrue("missing license text file $filename", expected.isNotEmpty())
            assertTrue("in-APK notices omit $filename", deps.contains(expected))
            assertTrue("root notices omit $filename", rootNotices.contains(expected))
        }
        assertTrue("in-APK notices must carry Apache-2.0 text", deps.contains("Apache License\n                           Version 2.0, January 2004"))
    }

    @Test
    fun inApkNoticesCloseComplianceFindingsF04ThroughF12AndF14() {
        // F-04: mmBERT-small MIT notice + upstream commit
        assertTrue(deps.contains("jhu-clsp/mmBERT-small"))
        assertTrue(deps.contains("Johns Hopkins University Center for Language and Speech Processing"))
        // F-05: VarCon notice verbatim + generator provenance
        val varcon = File("src/main/assets/cleanup/varcon-LICENSE.txt").readText().trim()
        assertTrue(deps.contains(varcon))
        assertTrue(rootNotices.contains(varcon))
        assertTrue(deps.contains("saurabhav88/EnviousWispr"))
        // F-06: OkHttp Public Suffix List NOTICE + MPL-2.0
        val okhttpNotice = File("../scripts/license-texts/NOTICE-okhttp-psl.txt").readText().trim()
        assertTrue(deps.contains(okhttpNotice))
        assertTrue(rootNotices.contains(okhttpNotice))
        // F-07: Arm KleidiAI, nlohmann/json, cpp-httplib, RapidJSON, half, LLVM OpenMP
        listOf("Arm KleidiAI", "v1.24.0", "nlohmann/json", "3.12.0", "cpp-httplib", "RapidJSON", "half", "LLVM OpenMP").forEach { token ->
            assertTrue("in-APK notices missing native attribution $token", deps.contains(token))
        }
        // F-08: EG-1-MODEL-LICENSE.txt + Alibaba Cloud Qwen3.5 attribution
        assertTrue("EG-1-MODEL-LICENSE.txt must exist at repo root", File("../EG-1-MODEL-LICENSE.txt").isFile)
        assertTrue(deps.contains(eg1License))
        assertTrue(deps.contains("Copyright 2026 Alibaba Cloud"))
        assertTrue(deps.contains("Qwen/Qwen3.5-0.8B"))
        // F-09: Parakeet CC BY 4.0 legalcode URI, warranty disclaimer, NVIDIA copyright
        assertTrue(deps.contains("https://creativecommons.org/licenses/by/4.0/legalcode"))
        assertTrue(deps.contains("NVIDIA Corporation"))
        assertTrue(deps.contains("Disclaimer of Warranties (CC BY 4.0"))
        // F-10: Sentry vendored MIT copyrights & Google AAR Eigen MPL-2.0 + XNNPACK/cpuinfo/Ooura FFT
        listOf(
            "Breadwallet — Root Detection",
            "KilianB — PCG-Java",
            "Jon Chambers — UUID String Utils",
            "fzyzcjy — Flutter Screen Recorder",
            "https://eigen.googlesource.com/mirror/",
            "XNNPACK",
            "cpuinfo",
            "pthreadpool",
            "Ooura FFT",
            "UTF-8 Library",
        ).forEach { token ->
            assertTrue("in-APK notices missing embedded notice $token", deps.contains(token))
            assertTrue("root notices missing embedded notice $token", rootNotices.contains(token))
        }
        // F-11: Verbatim GPLv3 inside APK (not altered curly-quote Italian copy)
        assertTrue("in-APK notices must carry verbatim LICENSE GPLv3 text", deps.contains(rootLicense))
        assertFalse(
            "GPLv3 Appropriate Legal Notice header must not say proof of concept",
            licensesPage.contains("proof of concept"),
        )
        // F-12 & F-14: MNN patch disclosure + Silero VAD + Plus Jakarta Sans
        assertTrue(deps.contains("0001-close-prefix-cache-file-handles.patch"))
        assertTrue(deps.contains("9e2449e1087496d8"))
        assertTrue(deps.contains("2.071"))
    }

    @Test
    fun referencedAppAssetPathsInNoticesExistOnDisk() {
        val assetRefs = Regex("""app/src/main/assets/[A-Za-z0-9_./*-]+""")
            .findAll(deps)
            .map { it.value.trimEnd('.', ',', ':', ';', ')') }
            .filterNot { it.contains("*") }
            .distinct()
            .toList()
        assertTrue("expected app asset paths in THIRD_PARTY_NOTICES_DEPS.txt", assetRefs.isNotEmpty())
        assetRefs.forEach { repoRelPath ->
            val resolved = File("..", repoRelPath)
            assertTrue("notice references missing asset $repoRelPath", resolved.isFile)
        }
    }

    private fun mavenRows(text: String): Map<String, String> {
        val start = text.indexOf("PART 2 -")
        assertTrue("notices missing PART 2", start >= 0)
        val after = listOf("PART 3 -", "PART 3B", "PART 4 -").mapNotNull { heading ->
            text.indexOf(heading, start).takeIf { it > start }
        }.minOrNull() ?: text.length
        val row = Regex("""^ {2}(\S+:\S+:\S+) {2,}(\S.*)$""")
        val rows = linkedMapOf<String, String>()
        text.substring(start, after).lineSequence()
            .filter { it.startsWith("  ") && it.isNotBlank() }
            .forEach { line ->
                val match = row.matchEntire(line)
                assertTrue("unparseable Maven row: $line", match != null)
                rows[match!!.groupValues[1]] = match.groupValues[2].trim()
            }
        return rows
    }
}
