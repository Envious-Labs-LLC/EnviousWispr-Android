plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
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
val dictionaryJniLibs = layout.buildDirectory.dir("generated/dictionary-jni-libs")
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
        versionName = "0.5.5"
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
        // Memory-mapped where they lie in the APK (`casing/CasingResources.kt`), which needs them stored.
        noCompress += listOf("graph", "weights")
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
            // Keep true while GenieX 0.4.0's GenieXSdk.init() checks
            // File(nativeLibraryDir, "libgeniex_plugin_<id>.so").exists() and the llama_cpp
            // plugin points ADSP_LIBRARY_PATH at extracted files.
            useLegacyPackaging = true
            // GenieX 0.4.0 QNN/HTP/Hexagon/Calculator libs (34 files, 186,168,352 B = 177.54 MiB unpacked,
            // 69,882,793 B = 66.65 MiB DEFLATE) with zero DT_NEEDED edges from the 17 required llama_cpp +
            // qairt plugin libs. Unused because S1GenieXRuntime disables Hexagon (GGML_HEXAGON_ARCH=75,
            // GGML_HEXAGON_NDEV=0, #473) and only uses runtime_id = "llama_cpp".
            // Do NOT exclude libmtmd.so, libggml-hexagon.so, libgeniex_vlm.so, or libgeniex-proc-vision.so
            // (all four are hard DT_NEEDED dependencies). Revalidate on any GENIEX_VERSION bump.
            excludes += listOf(
                "**/libQnn*.so",
                "**/libPlatformValidatorShared.so",
                "**/libhta_hexagon_runtime_qnn.so",
                "**/libhta_hexagon_runtime_snpe.so",
                "**/libggml-htp-v73.so",
                "**/libggml-htp-v75.so",
                "**/libggml-htp-v79.so",
                "**/libggml-htp-v81.so",
                "**/libcalculator.so",
                "**/libCalculator_skel.so",
            )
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
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
        // The word reader ships in every variant (#574 Play route chunk 4): a bundle cannot be built without it.
        getByName("main").jniLibs.srcDir(dictionaryJniLibs)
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
    val buildScript = rootProject.file("scripts/build-dictionary-tokenizer.sh")
    val sources = rootProject.file("native/dictionary-tokenizer")
    val ndk = androidComponents.sdkComponents.ndkDirectory
    val buildDictionaryTokenizer = tasks.register<Exec>("buildDictionaryTokenizer") {
        inputs.file(buildScript)
        inputs.dir(sources)
        inputs.file(ndk.map { it.file("source.properties") })
        outputs.file(dictionaryJniLibs.map { it.file("arm64-v8a/libwispr_dictionary_tokenizer.so") })
        outputs.upToDateWhen { false } // Cargo owns reuse across compiler environment changes.
        commandLine(
            "bash", buildScript.absolutePath, ndk.get().asFile.absolutePath,
            layout.buildDirectory.dir("dictionary-cargo-target").get().asFile.absolutePath,
            dictionaryJniLibs.get().asFile.absolutePath,
        )
    }
    tasks.matching { it.name.startsWith("pre") && it.name.endsWith("Build") }.configureEach {
        dependsOn(buildDictionaryTokenizer)
    }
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

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// `DiagnosticsShapeTest` (#194) reads sources that are not otherwise inputs of every JVM test task: the
// debug sources (not an input of the release unit tests), the instrumentation sources and the llama.cpp
// bridge. Declared here so an edit to any of them ALONE re-runs the unit tests instead of replaying a
// cached green (revert receipt R12 found the cache, 2026-09-22; code review round 1 added the debug set).
tasks.withType<Test>().configureEach {
    inputs.dir("src/debug/java").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/androidTest/java").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/recoveryQualification").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/recoveryQualificationApp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../llama-android/src/main/cpp/s1_jni.cpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../mnn-android/src/main/cpp/mnn_jni.cpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../native/jni_utf8.hpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("src/main/cpp/geniex_log_silencer.cpp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("src/main/cpp/CMakeLists.txt").withPathSensitivity(PathSensitivity.RELATIVE)
    // `R8ProguardContractTest` (#9) reads the build script, ProGuard files and Gradle heap properties.
    inputs.file("build.gradle.kts").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("test-proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("recovery-qualification-proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("../gradle.properties").withPathSensitivity(PathSensitivity.RELATIVE)
    // `GenieXPackagingContractTest` reads AndroidManifest.xml and (when checked out) llama.cpp's CMakeLists.txt.
    inputs.file("src/main/AndroidManifest.xml").withPathSensitivity(PathSensitivity.RELATIVE)
    val llamaGgmlCmake = file("../third_party/llama.cpp/ggml/src/CMakeLists.txt")
    if (llamaGgmlCmake.isFile) {
        inputs.file(llamaGgmlCmake).withPathSensitivity(PathSensitivity.RELATIVE)
    }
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
    // Real SQLite on the JVM, so a DAO statement kept in a `const val` runs against the exported Room schema
    // without a device (`TakeJournalPruneSqlTest`). Test-only, so it never reaches the APK.
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")
    // #275: a companion `const val` is a public static field whatever its Kotlin visibility; only the class metadata,
    // read through Kotlin reflection at the compiler's version, tells `internal` from public.
    testImplementation("org.jetbrains.kotlin:kotlin-reflect:2.0.21")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.room:room-testing:2.8.4")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.02.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
