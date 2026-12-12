package com.envi.wispr.telemetry

import io.sentry.SentryEvent
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryStackFrame
import io.sentry.protocol.SentryStackTrace
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drift guard for [R8ProguardContractTest] covering R8 DEX optimization, native JNI keep rules,
 * and Sentry stack-frame / exception-name contracts (issue #9). Reads raw build and ProGuard
 * files on disk so accidental removal of a keep rule or Sentry mapping flag fails JVM unit tests.
 */
class R8ProguardContractTest {

    private fun resolveRepoFile(repoRelativePath: String): File {
        val fromApp = File(repoRelativePath.removePrefix("app/"))
        val fromRoot = File(repoRelativePath)
        val fromParent = File("..", repoRelativePath)
        return listOf(fromRoot, fromApp, fromParent).firstOrNull { it.isFile }
            ?: error("Unable to locate $repoRelativePath from ${File(".").absolutePath}")
    }

    private fun activeProguardLines(file: File): List<String> =
        file.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }

    private fun stripKotlinComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var inString = false
        while (i < source.length) {
            val ch = source[i]
            val next = source.getOrNull(i + 1)
            if (inString) {
                out.append(ch)
                if (ch == '\\' && next != null) {
                    out.append(next)
                    i += 2
                    continue
                }
                if (ch == '"') inString = false
                i++
            } else if (ch == '/' && next == '/') {
                i += 2
                while (i < source.length && source[i] != '\n') i++
            } else if (ch == '/' && next == '*') {
                i += 2
                while (i + 1 < source.length && !(source[i] == '*' && source[i + 1] == '/')) i++
                i += 2
            } else {
                if (ch == '"') inString = true
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun extractBraceBlock(source: String, header: String): String {
        val start = source.indexOf(header)
        require(start >= 0) { "Missing block $header" }
        val open = source.indexOf('{', start + header.length)
        require(open >= 0) { "Missing opening brace for $header" }
        var depth = 0
        var i = open
        var inString = false
        while (i < source.length) {
            val ch = source[i]
            if (inString) {
                if (ch == '\\' && i + 1 < source.length) {
                    i += 2
                    continue
                }
                if (ch == '"') inString = false
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return source.substring(open + 1, i)
                    }
                }
            }
            i++
        }
        error("Unclosed brace block for $header")
    }

    @Test
    fun releaseBuildEnablesR8MinificationAndResourceShrinking() {
        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        val releaseBlock = extractBraceBlock(gradle, """buildTypes.getByName("release")""")
        assertTrue(
            "Expected active isMinifyEnabled = true in release block",
            Regex("""\bisMinifyEnabled\s*=\s*true\b""").containsMatchIn(releaseBlock),
        )
        assertFalse(
            "Release block must not disable minification",
            Regex("""\bisMinifyEnabled\s*=\s*false\b""").containsMatchIn(releaseBlock),
        )
        assertTrue(
            "Expected active isShrinkResources = true in release block",
            Regex("""\bisShrinkResources\s*=\s*true\b""").containsMatchIn(releaseBlock),
        )
        assertFalse(
            "Release block must not disable resource shrinking",
            Regex("""\bisShrinkResources\s*=\s*false\b""").containsMatchIn(releaseBlock),
        )
        assertTrue(
            "Expected proguard-android-optimize.txt in release block",
            releaseBlock.contains("""getDefaultProguardFile("proguard-android-optimize.txt")"""),
        )
        assertTrue(
            "Expected proguard-rules.pro in release block",
            releaseBlock.contains(""""proguard-rules.pro""""),
        )
        assertTrue(
            "Expected recoveryQualification testProguardFiles",
            gradle.contains("""testProguardFiles("test-proguard-rules.pro")"""),
        )
        assertTrue(
            "Expected qualification-only ProGuard rules gated on recoveryQualification",
            Regex("""if\s*\(\s*recoveryQualification\s*\)\s*\{\s*proguardFile\("recovery-qualification-proguard-rules\.pro"\)""").containsMatchIn(releaseBlock),
        )
        val recoveryRulesText = activeProguardLines(resolveRepoFile("app/recovery-qualification-proguard-rules.pro")).joinToString("\n")
        assertFalse(
            "Qualification ProGuard rules must not blanket-keep com.envi.wispr.**",
            Regex("""-keep\s+(?:class|interface|enum)\s+com\.envi\.wispr\.\*\*""").containsMatchIn(recoveryRulesText),
        )
        assertFalse("Qualification ProGuard rules must not add -dontwarn", recoveryRulesText.contains("-dontwarn"))
        assertTrue(
            "Qualification ProGuard rules must keep com.envi.wispr.recovery.**",
            recoveryRulesText.contains("-keep class com.envi.wispr.recovery.** { *; }"),
        )
    }

    @Test
    fun releaseBuildWiresStrictSentryProguardUuidAssetGenerator() {
        val gradle = stripKotlinComments(resolveRepoFile("app/build.gradle.kts").readText())
        assertTrue(
            "Expected canonical lowercase UUID validation",
            gradle.contains("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"),
        )
        assertTrue(
            "Expected GenerateSentryDebugMetaTask emitting sentry-debug-meta.properties",
            gradle.contains("GenerateSentryDebugMetaTask") &&
                gradle.contains("sentry-debug-meta.properties") &&
                gradle.contains("io.sentry.ProguardUuids="),
        )
        assertTrue(
            "Expected release-only variant filter and asset directory wiring for Sentry debug meta",
            gradle.contains("""selector().withBuildType("release")""") &&
                gradle.contains("addGeneratedSourceDirectory") &&
                gradle.contains("GenerateSentryDebugMetaTask::outputDir"),
        )
    }

    @Test
    fun proguardRulesRetainAllJniAndThirdPartyNativeBoundariesWithoutOverKeeping() {
        val rulesText = activeProguardLines(resolveRepoFile("app/proguard-rules.pro")).joinToString("\n")
        assertTrue("Missing ONNX Runtime keep rule", rulesText.contains("-keep class ai.onnxruntime.** { *; }"))
        assertTrue("Missing GenieX SDK keep rule", rulesText.contains("-keep class com.geniex.sdk.** { *; }"))

        val requiredFirstPartyJniHolders = listOf(
            "com.envi.wispr.dictionary.DictionaryTokenizer",
            "com.envi.wispr.polish.S1NativeLog",
            "com.envi.wispr.polish.CpuFeatures\$Companion",
            "com.envi.wispr.polish.OpenClProbe",
            "com.envi.wispr.llama.S1Native",
            "com.envi.wispr.mnn.MnnNative",
        )
        for (holder in requiredFirstPartyJniHolders) {
            val pattern = Regex("""-keep\s+class\s+${Regex.escape(holder)}\s*\{\s*native\s+<methods>;\s*\}""")
            assertTrue("Missing native <methods> keep rule for $holder", pattern.containsMatchIn(rulesText))
        }

        assertTrue(
            "Must keep com.envi.wispr.** package prefix for DebugLogger.location()",
            rulesText.contains("-keeppackagenames com.envi.wispr.**"),
        )
        assertTrue(
            "Must keep app AIDL IInterface definitions for installed test APKs",
            rulesText.contains("-keep interface com.envi.wispr.** extends android.os.IInterface { *; }"),
        )
        assertTrue(
            "Must keep app AIDL Binder Stubs and Proxies for installed test APKs",
            rulesText.contains("-keep class com.envi.wispr.** implements android.os.IInterface { *; }"),
        )
        assertTrue(
            "Must keep app Parcelable AIDL types",
            rulesText.contains("-keep class com.envi.wispr.** implements android.os.Parcelable { *; }"),
        )
        for (payloadType in listOf(
            "com.envi.wispr.polish.PolishPolicy\$*",
            "com.envi.wispr.polish.PolishReason",
            "com.envi.wispr.polish.S1ControlSettings",
            "com.envi.wispr.polish.S1ControlSettings\$*",
            "com.envi.wispr.polish.S1RuntimeKind",
            "com.envi.wispr.polish.S1RuntimeKind\$*",
            "com.envi.wispr.models.ModelDescriptor",
            "com.envi.wispr.models.ModelDescriptor\$*",
            "com.envi.wispr.processing.ProcessingPreference",
            "com.envi.wispr.processing.ProcessingPreference\$*",
            "com.envi.wispr.processing.ProcessingUsage",
            "com.envi.wispr.cleanup.CleanupOptions",
            "com.envi.wispr.providers.Provider",
        )) {
            assertTrue(
                "Must keep AIDL payload signature type $payloadType",
                rulesText.contains("-keep class $payloadType { *; }"),
            )
        }
        assertFalse(
            "Must not over-keep entire app package",
            Regex("""-keep\s+class\s+com\.envi\.wispr\.\*\*\s*\{""").containsMatchIn(rulesText),
        )
        assertFalse("Must not add -dontwarn suppressions", rulesText.contains("-dontwarn"))
    }

    @Test
    fun proguardRulesSatisfySentrySchemaFileAndThrowableContracts() {
        val rulesText = activeProguardLines(resolveRepoFile("app/proguard-rules.pro")).joinToString("\n")
        assertTrue(
            "Must keep SourceFile and LineNumberTable attributes",
            rulesText.contains("-keepattributes SourceFile,LineNumberTable"),
        )
        assertFalse(
            "Must NOT use -renamesourcefileattribute (overwrites sourceFile metadata in mapping.txt)",
            rulesText.contains("-renamesourcefileattribute"),
        )
        assertTrue(
            "Must keep Throwable class names for SentrySchema.THROWABLE_NAME",
            rulesText.contains("-keepnames class * extends java.lang.Throwable"),
        )

        val throwableRegex = Regex("\\A${SentrySchema.THROWABLE_NAME}\\z")
        assertTrue(throwableRegex.matches("IllegalStateException"))
        assertTrue(throwableRegex.matches("OutOfMemoryError"))
        assertFalse("Obfuscated single-letter Throwable name fails SentrySchema", throwableRegex.matches("a"))

        // Minified release DEX frames emit literal "SourceFile" and rely on proguard.map retracing.
        // SentryBootstrap.sanitize must keep "SourceFile" instead of overwriting it with [REDACTED].
        val r8Frame = SentryStackFrame().apply {
            module = "com.envi.wispr.paste.PasteAccessibilityService"
            function = "a"
            filename = "SourceFile"
            lineno = 1750
        }
        val event = SentryEvent().apply {
            exceptions = listOf(
                SentryException().apply {
                    type = "IllegalStateException"
                    module = "java.lang"
                    stacktrace = SentryStackTrace(listOf(r8Frame))
                },
            )
        }
        val sanitized = SentryBootstrap.sanitize(event)
        val sanitizedEx = sanitized.exceptions!!.single()
        val sanitizedFrame = sanitizedEx.stacktrace!!.frames!!.single()
        assertEquals("IllegalStateException", sanitizedEx.type)
        assertEquals("SourceFile", sanitizedFrame.filename)
        assertEquals("a", sanitizedFrame.function)
        assertEquals(1750, sanitizedFrame.lineno)
        assertEquals("[REDACTED]", SentrySchema.fileName("SecretNote"))
        assertEquals("[REDACTED]", SentrySchema.fileName("Meet me.kt"))
    }

    @Test
    fun gradleJvmHeapSupportsReleaseR8AndRustToolchain() {
        val props = resolveRepoFile("gradle.properties").readText()
        assertTrue("Expected -Xmx4096m in gradle.properties for R8 release builds", props.contains("-Xmx4096m"))
        assertTrue(
            "Expected app/test-proguard-rules.pro to exist for recoveryQualification",
            resolveRepoFile("app/test-proguard-rules.pro").readText().isNotBlank(),
        )
    }
}
