import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

abstract class DictionaryToolchainIdentity : ValueSource<String, DictionaryToolchainIdentity.Params> {
    interface Params : ValueSourceParameters {
        val projectRoot: DirectoryProperty
        val homeEnv: Property<String>
        val cargoHomeEnv: Property<String>
        val rustupHomeEnv: Property<String>
        val pathEnv: Property<String>
    }

    override fun obtain(): String {
        val osName = System.getProperty("os.name").orEmpty()
        val hostLinker = if (osName.startsWith("Mac")) {
            runCommand("xcrun", "--find", "clang")?.let { clangPath ->
                val ver = runCommand(clangPath, "--version")?.lineSequence()?.firstOrNull().orEmpty()
                "$clangPath|$ver"
            } ?: "xcrun-missing"
        } else {
            runCommand("cc", "--version")?.lineSequence()?.firstOrNull().orEmpty()
        }
        val effectiveHome = parameters.homeEnv.orNull?.takeIf { it.isNotBlank() }
            ?: System.getProperty("user.home").orEmpty()
        val effectiveRustupHome = parameters.rustupHomeEnv.orNull?.takeIf { it.isNotBlank() }
            ?: "$effectiveHome/.rustup"
        val projectRootFile = parameters.projectRoot.get().asFile
        val pinnedRustChannel = parsePinnedRustChannel(projectRootFile)
        val rustVersion = resolvePinnedRustVersion(
            effectiveHome = effectiveHome,
            effectiveRustupHome = effectiveRustupHome,
            pathEnv = parameters.pathEnv.orNull.orEmpty(),
            pinnedChannel = pinnedRustChannel,
        )
        val (cargoConfigDigest, hasCargoConfig) = hashCargoConfigs(projectRootFile, effectiveHome, parameters.cargoHomeEnv.orNull)
        return "os=$osName|linker=$hostLinker|pin=$pinnedRustChannel|rust=$rustVersion|cargoConfig=$cargoConfigDigest|localOverrides=$hasCargoConfig"
    }

    private fun parsePinnedRustChannel(projectRoot: File): String {
        val toolchainToml = File(projectRoot, "native/dictionary-tokenizer/rust-toolchain.toml")
        if (!toolchainToml.isFile) return "missing-toolchain-toml"
        val channelRegex = Regex("""^\s*channel\s*=\s*"([^"]+)"""")
        return toolchainToml.readLines()
            .firstNotNullOfOrNull { line -> channelRegex.find(line)?.groupValues?.get(1) }
            ?: "unpinned"
    }

    private fun hashCargoConfigs(projectRoot: File, effectiveHome: String, cargoHomeEnv: String?): Pair<String, Boolean> {
        // Cargo walks parent directories up to `/` for `.cargo/config{.toml}`, so include any ancestor
        // config files alongside the effective Cargo home in the cache key.
        val digest = MessageDigest.getInstance("SHA-256")
        val candidates = linkedSetOf<File>()
        val cargoHome = cargoHomeEnv?.takeIf { it.isNotBlank() }?.let {
            val raw = File(it)
            if (raw.isAbsolute) raw else File(projectRoot, it)
        } ?: File(effectiveHome, ".cargo")
        candidates.add(File(cargoHome, "config.toml"))
        candidates.add(File(cargoHome, "config"))
        var dir: File? = File(projectRoot, "native/dictionary-tokenizer")
        while (dir != null) {
            candidates.add(File(dir, ".cargo/config.toml"))
            candidates.add(File(dir, ".cargo/config"))
            dir = dir.parentFile
        }
        var anyConfig = false
        candidates.forEach { file ->
            if (file.isFile) {
                anyConfig = true
                digest.update(file.canonicalPath.toByteArray())
                digest.update(0)
                digest.update(file.readBytes())
                digest.update(0)
            }
        }
        return (digest.digest().joinToString("") { "%02x".format(it) }) to anyConfig
    }

    private fun resolvePinnedRustVersion(
        effectiveHome: String,
        effectiveRustupHome: String,
        pathEnv: String,
        pinnedChannel: String,
    ): String {
        // The client's PATH, not the daemon's: a bare "rustup" would resolve on whatever PATH started the daemon,
        // while build-dictionary-tokenizer.sh resolves it on the invoking shell's PATH first.
        val fromClientPath = pathEnv.split(File.pathSeparatorChar)
            .filter { it.isNotBlank() }
            .map { File(it, "rustup") }
            .filter { it.isFile && it.canExecute() }
            .map { it.absolutePath }
        val candidates = (fromClientPath + listOf(
            "/opt/homebrew/opt/rustup/bin/rustup",
            "/opt/homebrew/bin/rustup",
            "$effectiveHome/.cargo/bin/rustup",
        )).distinct()
        val rustupEnv = mapOf("HOME" to effectiveHome, "RUSTUP_HOME" to effectiveRustupHome)
        for (rustup in candidates) {
            val toolchains = runCommandWithEnv(rustupEnv, rustup, "toolchain", "list") ?: continue
            val hasPinned = toolchains.lineSequence().any { line ->
                val tc = line.trim().substringBefore(' ')
                tc == pinnedChannel || tc.startsWith("$pinnedChannel-")
            }
            if (hasPinned) {
                val rustcPath = runCommandWithEnv(rustupEnv, rustup, "which", "rustc", "--toolchain", pinnedChannel)
                if (!rustcPath.isNullOrBlank()) {
                    return runCommandWithEnv(rustupEnv, rustcPath, "--version")?.lineSequence()?.firstOrNull() ?: "unknown"
                }
            }
        }
        val toolchainRoot = File(effectiveRustupHome, "toolchains")
        // Same order and test as the script's fallback: the exact channel first, then a host-suffixed one, with both
        // cargo and rustc present.
        val directRustc = (listOf(File(toolchainRoot, pinnedChannel)) +
            (toolchainRoot.listFiles()?.filter { it.name.startsWith("$pinnedChannel-") }?.sortedBy { it.name } ?: emptyList()))
            .firstOrNull { File(it, "bin/cargo").canExecute() && File(it, "bin/rustc").canExecute() }
            ?.let { File(it, "bin/rustc") }
        if (directRustc != null) {
            return runCommandWithEnv(rustupEnv, directRustc.absolutePath, "--version")?.lineSequence()?.firstOrNull() ?: "unknown"
        }
        // Match scripts/build-dictionary-tokenizer.sh fallback: fingerprint standalone cargo/rustc on PATH.
        val pathDirs = pathEnv.split(File.pathSeparatorChar).filter { it.isNotBlank() }
        val standaloneCargo = pathDirs.map { File(it, "cargo") }.firstOrNull { it.isFile && it.canExecute() }
        val standaloneRustc = pathDirs.map { File(it, "rustc") }.firstOrNull { it.isFile && it.canExecute() }
        if (standaloneCargo != null && standaloneRustc != null) {
            val ver = runCommandWithEnv(rustupEnv, standaloneRustc.absolutePath, "--version")?.lineSequence()?.firstOrNull() ?: "unknown"
            return "${standaloneRustc.canonicalPath}|$ver"
        }
        return "missing"
    }

    private fun runCommand(vararg cmd: String): String? = runCommandWithEnv(emptyMap(), *cmd)

    private fun runCommandWithEnv(extraEnv: Map<String, String>, vararg cmd: String): String? = try {
        val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
        if (extraEnv.isNotEmpty()) {
            pb.environment().putAll(extraEnv)
        }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0) out else null
    } catch (_: Exception) {
        null
    }
}

@CacheableTask
abstract class BuildDictionaryTokenizerTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val buildScript: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cargoToml: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cargoLock: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustToolchainFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val ndkSourceProperties: RegularFileProperty

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:Input
    abstract val toolchainIdentity: Property<String>

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:Internal
    abstract val cargoTargetDirectory: DirectoryProperty

    @get:Internal
    abstract val rootProjectDirectory: DirectoryProperty

    @get:Internal
    abstract val homeEnv: Property<String>

    @get:Internal
    abstract val cargoHomeEnv: Property<String>

    @get:Internal
    abstract val rustupHomeEnv: Property<String>

    @get:Internal
    abstract val pathEnv: Property<String>

    @get:OutputDirectory
    abstract val jniOutputDirectory: DirectoryProperty

    init {
        // When ambient Cargo config files exist (e.g., local `paths` or `[patch]` overrides whose crate
        // sources live outside Gradle's inputs), let Cargo evaluate freshness instead of caching stale output.
        val identityProvider = toolchainIdentity
        outputs.upToDateWhen { !identityProvider.get().endsWith("|localOverrides=true") }
        outputs.cacheIf { !identityProvider.get().endsWith("|localOverrides=true") }
    }

    @TaskAction
    fun build() {
        execOperations.exec {
            // Strip ambient Cargo/Rust overrides and wrappers so cached and fresh builds always share identical settings.
            environment.keys.removeAll {
                it == "RUSTFLAGS" ||
                    it == "CARGO_ENCODED_RUSTFLAGS" ||
                    it == "CARGO_BUILD_RUSTFLAGS" ||
                    it == "RUSTC" ||
                    it == "RUSTC_WRAPPER" ||
                    it == "RUSTC_WORKSPACE_WRAPPER" ||
                    it == "CARGO_BUILD_RUSTC" ||
                    it == "CARGO_BUILD_RUSTC_WRAPPER" ||
                    it == "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER" ||
                    it == "CARGO_INCREMENTAL" ||
                    it.startsWith("CARGO_PROFILE_RELEASE_") ||
                    it.endsWith("_RUSTFLAGS")
            }
            // Forward the client's effective HOME/CARGO_HOME/RUSTUP_HOME/PATH so daemon and cache key agree.
            homeEnv.orNull?.takeIf { it.isNotBlank() }?.let { environment("HOME", it) }
            rustupHomeEnv.orNull?.takeIf { it.isNotBlank() }?.let { environment("RUSTUP_HOME", it) }
            pathEnv.orNull?.takeIf { it.isNotBlank() }?.let { environment("PATH", it) }
            cargoHomeEnv.orNull?.takeIf { it.isNotBlank() }?.let { raw ->
                val f = File(raw)
                val resolved = if (f.isAbsolute) f.canonicalPath else File(rootProjectDirectory.get().asFile, raw).canonicalPath
                environment("CARGO_HOME", resolved)
            }
            commandLine(
                "bash",
                buildScript.get().asFile.absolutePath,
                ndkDirectory.get().asFile.absolutePath,
                cargoTargetDirectory.get().asFile.absolutePath,
                jniOutputDirectory.get().asFile.absolutePath,
            )
        }
    }
}

class RoomSchemaArgProvider(
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val sourceSchemaDir: Directory,
    @get:OutputDirectory
    val generatedSchemaDir: Provider<Directory>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf("room.schemaLocation=${generatedSchemaDir.get().asFile.absolutePath}")
}

abstract class RoomSchemaSyncService : BuildService<BuildServiceParameters.None> {
    private val exportedSchemas = mutableMapOf<String, Pair<String, ByteArray>>()

    @Synchronized
    fun recordAndSync(
        producerName: String,
        isAppProducer: Boolean,
        srcRoot: File,
        dstRoot: File,
    ) {
        if (!srcRoot.isDirectory) return
        val seedFile = File(srcRoot, ".room-seed-hashes.txt")
        val seedHashes = if (seedFile.isFile) {
            seedFile.readLines().mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(0, idx) to line.substring(idx + 1) else null
            }.toMap()
        } else {
            emptyMap()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        srcRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }.forEach { src ->
            val rel = src.relativeTo(srcRoot).path.replace(File.separatorChar, '/')
            val srcBytes = src.readBytes()
            val srcHash = digest.also { it.reset() }.digest(srcBytes).joinToString("") { "%02x".format(it) }
            val actualExport = seedHashes[rel] != srcHash
            val dst = File(dstRoot, rel)

            if (actualExport) {
                val prev = exportedSchemas[rel]
                if (prev != null) {
                    if (!prev.second.contentEquals(srcBytes)) {
                        throw GradleException(
                            "Conflicting Room schemas exported in this build for $rel: ${prev.first} vs $producerName"
                        )
                    }
                } else {
                    exportedSchemas[rel] = producerName to srcBytes
                }
            } else if (!isAppProducer || dst.isFile) {
                // Unchanged copied seed inputs are not processor exports; never overwrite newer exports or flag false conflicts.
                return@forEach
            }

            if (!dst.isFile || !dst.readBytes().contentEquals(srcBytes)) {
                dst.parentFile.mkdirs()
                val tmp = File(dst.parentFile, ".${dst.name}.tmp-${ProcessHandle.current().pid()}")
                tmp.writeBytes(srcBytes)
                Files.move(
                    tmp.toPath(),
                    dst.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }
}

abstract class SyncRoomSchemasTask : DefaultTask() {
    @get:Input
    abstract val producerName: Property<String>

    @get:Input
    abstract val appProducer: Property<Boolean>

    @get:Input
    abstract val producerPath: Property<String>

    @get:Input
    abstract val producerScheduled: Property<Boolean>

    @get:Internal
    abstract val generatedSchemaDir: DirectoryProperty

    @get:Internal
    abstract val projectSchemaDir: DirectoryProperty

    @get:Internal
    abstract val syncService: Property<RoomSchemaSyncService>

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun sync() {
        if (!producerScheduled.get()) {
            throw GradleException(
                "$name cannot sync stale Room schemas without ${producerPath.get()} in the same build; run ${producerPath.get()} instead."
            )
        }
        syncService.get().recordAndSync(
            producerName.get(),
            appProducer.get(),
            generatedSchemaDir.get().asFile,
            projectSchemaDir.get().asFile,
        )
    }
}

@CacheableTask
abstract class StageAndroidTestRoomSchemasTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val projectSchemasDirectory: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val generatedSchemasDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val stagedAssetsDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val dstRoot = stagedAssetsDirectory.get().asFile
        dstRoot.deleteRecursively()
        dstRoot.mkdirs()
        listOf(projectSchemasDirectory.get().asFile, generatedSchemasDirectory.get().asFile).forEach { srcRoot ->
            if (!srcRoot.isDirectory) return@forEach
            srcRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }.forEach { src ->
                val rel = src.relativeTo(srcRoot).path
                val dst = File(dstRoot, rel)
                dst.parentFile.mkdirs()
                src.copyTo(dst, overwrite = true)
            }
        }
    }
}

// Opt-in component qualification. Lab helpers are excluded from ordinary debug/release builds.
val recoveryQualification = providers.gradleProperty("recoveryQualification").orNull?.let {
    require(it == "true") { "recoveryQualification accepts only true or an absent property" }
    true
} ?: false

val dictionaryQualification = providers.gradleProperty("dictionaryQualification").orNull?.let {
    require(it == "true") { "dictionaryQualification accepts only true or an absent property" }
    true
} ?: false
require(!(dictionaryQualification && recoveryQualification)) { "Enable only one qualification flag at a time" }
// #574 Play route D7: the one switch for self-learning in a built app (BuildConfig and the :dictionary service together).
// Off unless a build passes -PdictionaryLearning=true; play-internal.yml passes it explicitly and the build receipt records it.
val dictionaryLearning = providers.gradleProperty("dictionaryLearning").orNull?.let {
    require(it == "true" || it == "false") { "dictionaryLearning accepts only true or false" }
    it == "true"
} ?: false
private val SENTRY_PROGUARD_UUID_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
val sentryProguardUuid: String? = providers.gradleProperty("sentryProguardUuid").orNull?.trim()?.takeIf { it.isNotEmpty() }?.also {
    require(SENTRY_PROGUARD_UUID_PATTERN.matches(it)) {
        "sentryProguardUuid must be a lowercase canonical UUID (8-4-4-4-12 hex)"
    }
}

android {
    namespace = "com.envi.wispr"
    compileSdk = 36
    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "com.envi.wispr"
        manifestPlaceholders["applicationLabel"] = "@string/app_name"
        // Android 13: the accessibility input-method route needs API 33, and a phone still on 11 or 12
        // in 2026 cannot run the on-device models comfortably (founder decision 2026-09-13, #141).
        minSdk = 33
        // The same number, for code: telemetry stays off on anything older (Google's review sandbox, #179).
        buildConfigField("int", "MIN_SDK", "$minSdk")
        targetSdk = 36
        versionCode = providers.gradleProperty("playVersionCode").orNull?.toInt() ?: 3
        versionName = "0.4.0"
        // Telemetry keys (issue #176). Both are public client-side identifiers, not secrets: the PostHog
        // project key and the Sentry DSN are embedded in every client that uses them. They come from
        // gradle properties (`-PtelemetryPostHogKey=... -PtelemetrySentryDsn=...`, set by the Play
        // workflow from repository variables) and default to EMPTY, which turns telemetry off: a local
        // build sends nothing. Compiled in, so removing a variable later changes nothing on installed phones.
        buildConfigField("String", "TELEMETRY_POSTHOG_KEY", "\"${providers.gradleProperty("telemetryPostHogKey").orNull.orEmpty()}\"")
        buildConfigField("String", "TELEMETRY_SENTRY_DSN", "\"${providers.gradleProperty("telemetrySentryDsn").orNull.orEmpty()}\"")
        manifestPlaceholders["dictionaryEngineEnabled"] = "$dictionaryLearning"
        buildConfigField("boolean", "DICTIONARY_LEARNING_AVAILABLE", "$dictionaryLearning")
        // The llama.cpp submodule commit this build compiles, for the S1 dictionary prefix contract (#574 Play route D5).
        buildConfigField("String", "LLAMA_CPP_PIN", "\"${providers.exec { commandLine("git", "-C", rootProject.file("third_party/llama.cpp").path, "rev-parse", "HEAD") }.standardOutput.asText.get().trim()}\"")
        // The lab door (benches, stage clock): debug builds with -PdictionaryQualification=true only.
        buildConfigField("boolean", "DICTIONARY_LAB", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    // Opt-in separate app for fresh onboarding UAT without wiping a Play-signed daily installation.
    buildTypes.getByName("debug") {
        if (dictionaryQualification) {
            buildConfigField("boolean", "DICTIONARY_LAB", "true")
        }
        if (providers.gradleProperty("onboardingPreview").orNull == "true") {
            applicationIdSuffix = ".onboardingpreview"
            manifestPlaceholders["applicationLabel"] = "EnviousWispr Preview"
        }
    }

    buildTypes.getByName("release") {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(
            getDefaultProguardFile("proguard-android-optimize.txt"),
            "proguard-rules.pro",
        )
        if (recoveryQualification) {
            proguardFile("recovery-qualification-proguard-rules.pro")
        }
    }

    androidResources {
        // The model must be STORED, not deflated. Measured on this app's own APK: our text asset is
        // Defl:N while ML Kit's model asset is Stored, and the only reason theirs is stored is that they
        // renamed it to .jpg to reach AAPT's built-in never-compress list. .onnx is not on that list.
        noCompress += "onnx"
    }

    buildFeatures {
        compose = true
        aidl = true
        // The drawer footer and the What's New page both name the shipped version, and
        // `ReleaseNotesTest` compares that version against the bundled notes. Generating the constant
        // keeps `versionName` above the one source of that string.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    lint {
        // Android Lint classifies `NewApi` (calls added in API 34+ invoked under minSdk 33) as
        // non-fatal by default, so `lintVitalRelease` exits 0 on calls that crash on Android 13/14.
        fatal += "NewApi"
        if (providers.gradleProperty("lintNewApiOnly").orNull == "true") {
            checkOnly += "NewApi"
        }
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        // The audio owners (#188) subclass `AudioDeviceCallback` and read `AudioDeviceInfo` inside
        // their start paths; `AudioLimbCloseTest` constructs the REAL owners on the JVM and counts what
        // `close` releases, which needs the SDK stubs' constructors to return rather than throw
        // "Stub!". DISCLOSED COST: an unmocked Android call in any JVM test now returns 0/null/false
        // instead of failing, so a JVM test must never assert on a value an Android stub produced.
        unitTests.isReturnDefaultValues = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    sourceSets {
        getByName("test").resources.srcDir("src/main/assets")
        if (dictionaryQualification) {
            getByName("androidTest").java.srcDir("src/dictionaryQualificationTest/java")
        }
        if (recoveryQualification) {
            getByName("release").java.srcDir("src/recoveryQualificationApp/java")
            getByName("release").manifest.srcFile("src/recoveryQualificationApp/AndroidManifest.xml")
            getByName("androidTest").java.setSrcDirs(listOf("src/recoveryQualification/java", "src/androidTest/java/com/envi/wispr/history", "src/androidTest/java/com/envi/wispr/models"))
            getByName("androidTest").assets.srcDir("src/recoveryQualification/assets")
            getByName("androidTest").manifest.srcFile("src/recoveryQualification/AndroidManifest.xml")
        }
    }
    if (recoveryQualification) {
        testBuildType = "release"
        // Both lab APKs use the existing development certificate, never production signing secrets.
        buildTypes.getByName("release").apply {
            signingConfig = signingConfigs.getByName("debug")
            testProguardFiles("test-proguard-rules.pro")
        }
    }
}

run {
    val tokenizerScript = rootProject.layout.projectDirectory.file("scripts/build-dictionary-tokenizer.sh")
    val tokenizerDir = rootProject.layout.projectDirectory.dir("native/dictionary-tokenizer")
    val tokenizerNdk = androidComponents.sdkComponents.ndkDirectory
    val tokenizerCargoTarget = layout.buildDirectory.dir("dictionary-cargo-target")
    val homeProvider = providers.environmentVariable("HOME")
    val cargoHomeProvider = providers.environmentVariable("CARGO_HOME")
    val rustupHomeProvider = providers.environmentVariable("RUSTUP_HOME")
    val pathProvider = providers.environmentVariable("PATH")
    val tokenizerId = providers.of(DictionaryToolchainIdentity::class) {
        parameters.projectRoot.set(rootProject.layout.projectDirectory)
        parameters.homeEnv.set(homeProvider)
        parameters.cargoHomeEnv.set(cargoHomeProvider)
        parameters.rustupHomeEnv.set(rustupHomeProvider)
        parameters.pathEnv.set(pathProvider)
    }
    val pinnedNdkVersion = android.ndkVersion

    androidComponents {
        onVariants { variant ->
            val variantTaskName = "buildDictionaryTokenizer${variant.name.replaceFirstChar { it.uppercase() }}"
            val tokenizerTask = tasks.register<BuildDictionaryTokenizerTask>(variantTaskName) {
                buildScript.set(tokenizerScript)
                rustSources.set(tokenizerDir.dir("src"))
                cargoToml.set(tokenizerDir.file("Cargo.toml"))
                cargoLock.set(tokenizerDir.file("Cargo.lock"))
                rustToolchainFile.set(tokenizerDir.file("rust-toolchain.toml"))
                ndkSourceProperties.set(tokenizerNdk.map { it.file("source.properties") })
                ndkVersion.set(pinnedNdkVersion)
                toolchainIdentity.set(tokenizerId)
                ndkDirectory.set(tokenizerNdk)
                cargoTargetDirectory.set(tokenizerCargoTarget)
                rootProjectDirectory.set(rootProject.layout.projectDirectory)
                homeEnv.set(homeProvider)
                cargoHomeEnv.set(cargoHomeProvider)
                rustupHomeEnv.set(rustupHomeProvider)
                pathEnv.set(pathProvider)
            }
            variant.sources.jniLibs?.addGeneratedSourceDirectory(
                tokenizerTask,
                BuildDictionaryTokenizerTask::jniOutputDirectory,
            )
        }
    }
}

run {
    val projectSchemasDir = layout.projectDirectory.dir("schemas")
    val allRoomSchemasDir = layout.buildDirectory.dir("generated/room-schemas")
    val schemaSyncService = gradle.sharedServices.registerIfAbsent("roomSchemaSync", RoomSchemaSyncService::class.java) {
        maxParallelUsages.set(1)
    }
    val syncTasksByKspName = mutableMapOf<String, TaskProvider<SyncRoomSchemasTask>>()

    androidComponents {
        onVariants { variant ->
            val variantCap = variant.name.replaceFirstChar { it.uppercase() }
            val appKspName = "ksp${variantCap}Kotlin"
            var appSyncTask: TaskProvider<SyncRoomSchemasTask>? = null
            val components = listOfNotNull(variant, variant.unitTest, variant.androidTest)
            components.forEach { component ->
                val cap = component.name.replaceFirstChar { it.uppercase() }
                val kspName = "ksp${cap}Kotlin"
                val taskSchemaDir = allRoomSchemasDir.map { it.dir(kspName) }
                val syncTask = tasks.register<SyncRoomSchemasTask>("syncRoomSchemas$cap") {
                    producerName.set(kspName)
                    appProducer.set(component === variant)
                    producerPath.set(":app:$kspName")
                    producerScheduled.set(false)
                    generatedSchemaDir.set(taskSchemaDir)
                    projectSchemaDir.set(projectSchemasDir)
                    syncService.set(schemaSyncService)
                    usesService(schemaSyncService)
                    mustRunAfter(kspName)
                }
                syncTasksByKspName[kspName] = syncTask
                if (component === variant) {
                    appSyncTask = syncTask
                }
            }
            val androidTestComponent = variant.androidTest
            val syncForApp = appSyncTask
            if (androidTestComponent != null && syncForApp != null) {
                val stageTask = tasks.register<StageAndroidTestRoomSchemasTask>("stageAndroidTestRoomSchemas$variantCap") {
                    projectSchemasDirectory.set(projectSchemasDir)
                    generatedSchemasDirectory.set(allRoomSchemasDir.map { it.dir(appKspName) })
                    dependsOn(appKspName, syncForApp)
                }
                androidTestComponent.sources.assets?.addGeneratedSourceDirectory(
                    stageTask,
                    StageAndroidTestRoomSchemasTask::stagedAssetsDirectory,
                )
            }
        }
    }

    tasks.withType<com.google.devtools.ksp.gradle.KspAATask>().configureEach {
        val taskSchemaDir = allRoomSchemasDir.map { it.dir(name) }
        commandLineArgumentProviders.add(RoomSchemaArgProvider(projectSchemasDir, taskSchemaDir))
        val srcDirFile = projectSchemasDir.asFile
        val dstDirProvider = taskSchemaDir
        doFirst {
            val dst = dstDirProvider.get().asFile
            dst.deleteRecursively()
            dst.mkdirs()
            val seedEntries = mutableListOf<String>()
            if (srcDirFile.isDirectory) {
                srcDirFile.copyRecursively(dst, overwrite = true)
                val digest = MessageDigest.getInstance("SHA-256")
                dst.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }.sortedBy { it.path }.forEach { f ->
                    val rel = f.relativeTo(dst).path.replace(File.separatorChar, '/')
                    val hash = digest.also { it.reset() }.digest(f.readBytes()).joinToString("") { "%02x".format(it) }
                    seedEntries.add("$rel=$hash")
                }
            }
            File(dst, ".room-seed-hashes.txt").writeText(seedEntries.joinToString("\n"))
        }
        val syncTask = syncTasksByKspName[name]
            ?: throw GradleException("No SyncRoomSchemasTask registered for $name")
        finalizedBy(syncTask)
    }

    gradle.taskGraph.whenReady {
        val scheduledPaths = allTasks.associateBy { it.path }
        syncTasksByKspName.forEach { (kspName, _) ->
            val cap = kspName.removePrefix("ksp").removeSuffix("Kotlin")
            val syncTask = scheduledPaths[":app:syncRoomSchemas$cap"] as? SyncRoomSchemasTask
            if (syncTask != null && hasTask(":app:$kspName")) {
                syncTask.producerScheduled.set(true)
            }
        }
    }
}

abstract class UnitTestReleaseNotesLockService : BuildService<BuildServiceParameters.None>

val unitTestReleaseNotesLock = gradle.sharedServices.registerIfAbsent(
    "unitTestReleaseNotesLock",
    UnitTestReleaseNotesLockService::class.java,
) {
    maxParallelUsages.set(1)
}

abstract class GenerateSentryDebugMetaTask : DefaultTask() {
    @get:Input
    @get:Optional
    abstract val proguardUuid: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDir.get().asFile
        val metaFile = dir.resolve("sentry-debug-meta.properties")
        val uuid = proguardUuid.orNull?.trim()?.takeIf { it.isNotEmpty() }
        if (uuid == null) {
            if (metaFile.exists()) {
                metaFile.delete()
            }
            return
        }
        dir.mkdirs()
        metaFile.writeText("io.sentry.ProguardUuids=$uuid\n", Charsets.UTF_8)
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val taskName = "generate${variant.name.replaceFirstChar { it.uppercase() }}SentryDebugMeta"
    val task = tasks.register<GenerateSentryDebugMetaTask>(taskName) {
        proguardUuid.set(sentryProguardUuid)
        outputDir.set(layout.buildDirectory.dir("generated/sentry-debug-meta/${variant.name}"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(task, GenerateSentryDebugMetaTask::outputDir)
}

// `DiagnosticsShapeTest` (#194) reads sources that are not otherwise inputs of every JVM test task: the
// debug sources (not an input of the release unit tests), the instrumentation sources and the llama.cpp
// bridge. Declared here so an edit to any of them ALONE re-runs the unit tests instead of replaying a
// cached green (revert receipt R12 found the cache, 2026-09-22; code review round 1 added the debug set).
tasks.withType<Test>().configureEach {
    // Keep test execution out of the Gradle build cache so non-classpath file checks never replay stale passes.
    outputs.cacheIf { false }
    // `ReleaseNotesTest` writes `app/build/release-notes/release-notes.json`; serialize variant test
    // tasks (and run release last when both are scheduled) so parallel variants never race on it.
    usesService(unitTestReleaseNotesLock)
    if (name == "testReleaseUnitTest") {
        mustRunAfter(tasks.matching { it.name == "testDebugUnitTest" })
    }
    inputs.dir("src/debug/java").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/androidTest/java").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/recoveryQualification").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/recoveryQualificationApp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../llama-android/src/main/cpp/s1_jni.cpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../mnn-android/src/main/cpp/mnn_jni.cpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../native/jni_utf8.hpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        "../THIRD-PARTY-NOTICES.txt",
        "../third_party/llama.cpp/LICENSE",
        "../native/dictionary-tokenizer/Cargo.lock",
        "../scripts/check-visibility.py",
        "../scripts/visibility-allowlist.txt",
        "../scripts/generate-brand-palette.py",
        "../docs/play-listing/store-listing.md",
    ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("../scripts/license-texts").withPathSensitivity(PathSensitivity.RELATIVE)
    // `R8ProguardContractTest` (#9) reads the build script, ProGuard files and Gradle heap properties.
    inputs.file("build.gradle.kts").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("test-proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("recovery-qualification-proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../gradle.properties").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    implementation("com.qualcomm.qti:geniex-android:0.4.0")
    // The portable S1 runtime for phones GenieX cannot run on (#449); its native names never clash with GenieX's.
    implementation(project(":llama-android"))
    // EG-1 Micro's engine (#531): Alibaba MNN from the pinned submodule; S1-mini does not use it.
    implementation(project(":mnn-android"))
    // Speech (Parakeet) and silence detection (Silero) on one ONNX Runtime (#374). Replaced the sherpa-onnx AAR,
    // whose bundled ORT 1.17.1 cannot run the SmoothQuant model (8-bit MatMulNBits).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.30.0")
    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    // 2.10.3+ is required: older releases stop Wi-Fi-only downloads about 1 s in (b/427115602, #501).
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    // Explicitly own feedback call cancellation, whole-call timeout and redirect refusal.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    // On-device language identification, model BUNDLED in the APK. Deliberately not the
    // `play-services-mlkit-language-id` variant, which downloads its model at runtime: stage 1 has no
    // accepted model-acquisition path and dictation must work with no network. Used by
    // `polish/MlKitLanguageDetector.kt` (#107).
    implementation("com.google.mlkit:language-id:17.0.6")
    // Telemetry (issue #176), PINNED: every option the bootstrap sets was read against these exact
    // sources. Sentry runs in all five processes (its own cache dir per process); PostHog in main only.
    // Neither is initialised by a manifest provider: `io.sentry.auto-init` is false and both are started
    // from `ModelBootstrapApplication` through `telemetry/Telemetry.bootstrap`.
    implementation("io.sentry:sentry-android:8.57.0")
    implementation("com.posthog:posthog-android:3.67.0")
    // Google Play campaign attribution, read once per installation (including one-time backfill).
    implementation("com.android.installreferrer:installreferrer:2.2")
    // Google Play's in-app rating card for established users (#611, `about/PlayReviewPrompt`).
    implementation("com.google.android.play:review:2.0.2")
    ksp("androidx.room:room-compiler:2.8.4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    // The view-model rows (#218): `Dispatchers.setMain` on a test dispatcher, at the coroutines version the
    // app already resolves; and a real JVM `org.json`, because the android.jar stub under
    // `isReturnDefaultValues` answers every JSON call with null and `ModelListCache` reads and writes JSON.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
    // #275: a companion `const val` is a public static field whatever its Kotlin visibility; only the class metadata,
    // read through Kotlin reflection at the compiler's version, tells `internal` from public.
    testImplementation("org.jetbrains.kotlin:kotlin-reflect:2.0.21")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.room:room-testing:2.8.4")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.02.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
