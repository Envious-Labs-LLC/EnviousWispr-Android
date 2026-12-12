import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

private object MnnStager {
    val requiredPatches = listOf("0001-close-prefix-cache-file-handles.patch")

    fun resolvePinnedCommit(rootDir: File): String {
        // Read the stage-0 index entry (`:0:third_party/MNN`), matching `scripts/generate-notices.py`.
        val proc = ProcessBuilder("git", "-C", rootDir.absolutePath, "rev-parse", ":0:third_party/MNN")
            .redirectErrorStream(true)
            .start()
        val commit = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() != 0 || commit.isEmpty()) {
            throw GradleException("Failed to resolve staged submodule commit (:0:third_party/MNN)")
        }
        return commit
    }

    fun computeStageStamp(commit: String, patchesDir: File, expectedPatches: List<String>): String {
        val present = patchesDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".patch") }
            .map { it.relativeTo(patchesDir).path.replace(File.separatorChar, '/') }
            .sorted()
            .toList()
        val orderedPatches = expectedPatches.map { File(patchesDir, it) }
        if (present != expectedPatches.sorted() || orderedPatches.any { !it.isFile }) {
            throw GradleException("mnn-android/patches must hold exactly $expectedPatches, found $present")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(commit.toByteArray())
        orderedPatches.forEach { patchFile ->
            digest.update(0)
            digest.update(patchFile.name.toByteArray())
            digest.update(0)
            digest.update(patchFile.readBytes())
        }
        return "$commit:" + digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun runCmd(
        args: List<String>,
        workingDir: File? = null,
        env: Map<String, String> = emptyMap(),
        outputFile: File? = null,
    ): Int {
        val pb = ProcessBuilder(args)
        if (workingDir != null) pb.directory(workingDir)
        if (env.isNotEmpty()) pb.environment().putAll(env)
        if (outputFile != null) {
            pb.redirectOutput(outputFile)
            pb.redirectError(ProcessBuilder.Redirect.INHERIT)
        } else {
            pb.redirectErrorStream(true)
        }
        val proc = pb.start()
        if (outputFile == null) {
            proc.inputStream.bufferedReader().readText()
        }
        return proc.waitFor()
    }

    fun stageCleanTree(
        mnnRepo: File,
        stagedDir: File,
        commit: String,
        patchesDir: File,
        expectedPatches: List<String>,
        tempDir: File,
    ): String {
        val stamp = computeStageStamp(commit, patchesDir, expectedPatches)
        if (stagedDir.exists()) {
            stagedDir.deleteRecursively()
        }
        stagedDir.mkdirs()
        tempDir.mkdirs()

        val archiveTar = File(tempDir, "mnn-$commit.tar")
        if (runCmd(listOf("git", "-C", mnnRepo.absolutePath, "archive", "--format=tar", commit), outputFile = archiveTar) != 0) {
            archiveTar.delete()
            throw GradleException("git archive failed for MNN commit $commit in ${mnnRepo.absolutePath}")
        }
        // Extract without archive timestamps (-m) so switching to an older MNN revision invalidates Ninja objects.
        val tarRc = runCmd(listOf("tar", "-xmf", archiveTar.absolutePath, "-C", stagedDir.absolutePath))
        archiveTar.delete()
        if (tarRc != 0) {
            throw GradleException("tar extraction failed into ${stagedDir.absolutePath}")
        }

        val ceilingEnv = mapOf("GIT_CEILING_DIRECTORIES" to stagedDir.parentFile.absolutePath)
        expectedPatches.map { File(patchesDir, it) }.forEach { patchFile ->
            val alreadyApplied = runCmd(
                listOf("git", "apply", "--reverse", "--check", patchFile.absolutePath),
                workingDir = stagedDir,
                env = ceilingEnv,
            ) == 0
            if (alreadyApplied) {
                return@forEach
            }
            val canApplyForward = runCmd(
                listOf("git", "apply", "--check", patchFile.absolutePath),
                workingDir = stagedDir,
                env = ceilingEnv,
            ) == 0
            if (!canApplyForward) {
                throw GradleException("MNN patch ${patchFile.name} neither applies nor is already applied in ${stagedDir.absolutePath}")
            }
            if (runCmd(listOf("git", "apply", patchFile.absolutePath), workingDir = stagedDir, env = ceilingEnv) != 0) {
                throw GradleException("MNN patch ${patchFile.name} failed during git apply in ${stagedDir.absolutePath}")
            }
            if (runCmd(listOf("git", "apply", "--reverse", "--check", patchFile.absolutePath), workingDir = stagedDir, env = ceilingEnv) != 0) {
                throw GradleException("MNN patch ${patchFile.name} failed reverse verification in ${stagedDir.absolutePath}")
            }
        }

        File(stagedDir, ".mnn-stage-stamp").writeText(stamp)
        return stamp
    }
}

abstract class EnsureMnnSourceStagedValueSource : ValueSource<String, EnsureMnnSourceStagedValueSource.Params> {
    interface Params : ValueSourceParameters {
        val rootDir: DirectoryProperty
        val patchesDir: DirectoryProperty
        val mnnRepoDir: DirectoryProperty
        val stagedDir: DirectoryProperty
        val expectedPatches: ListProperty<String>
    }

    override fun obtain(): String {
        val root = parameters.rootDir.get().asFile
        val commit = MnnStager.resolvePinnedCommit(root)
        val patchesDir = parameters.patchesDir.get().asFile
        val expected = parameters.expectedPatches.get()
        val stagedDir = parameters.stagedDir.get().asFile
        val stamp = MnnStager.computeStageStamp(commit, patchesDir, expected)
        val stampFile = File(stagedDir, ".mnn-stage-stamp")
        val defineFile = File(stagedDir, "include/MNN/MNNDefine.h")

        // Populate staged MNN during configuration/IDE sync when absent or stale so Android Studio native sync works on fresh checkouts.
        if (!defineFile.isFile || !stampFile.isFile || stampFile.readText().trim() != stamp) {
            MnnStager.stageCleanTree(
                mnnRepo = parameters.mnnRepoDir.get().asFile,
                stagedDir = stagedDir,
                commit = commit,
                patchesDir = patchesDir,
                expectedPatches = expected,
                tempDir = File(stagedDir.parentFile, "mnn-src-tmp"),
            )
        }
        return stamp
    }
}

abstract class PrepareMnnSourceTask : DefaultTask() {
    @get:Input
    abstract val pinnedCommit: Property<String>

    @get:Input
    abstract val requiredPatches: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val patchFiles: ConfigurableFileCollection

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val patchesDirectory: DirectoryProperty

    @get:Internal
    abstract val mnnRepoDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        val commit = pinnedCommit.get().trim()
        if (commit.isEmpty()) {
            throw GradleException("Pinned commit for third_party/MNN is empty")
        }
        val expected = requiredPatches.get()
        val patchesDirFile = patchesDirectory.get().asFile
        val stagedDir = outputDirectory.get().asFile
        // Ensure declared patchFiles match the validated directory contents.
        val resolvedPatches = patchFiles.files.toList()
        if (resolvedPatches.size != expected.size || resolvedPatches.any { !it.isFile }) {
            throw GradleException("mnn-android/patches must hold exactly $expected")
        }
        // Always rebuild the clean staged tree when Gradle executes this task; Gradle's @OutputDirectory tracking skips intact trees.
        MnnStager.stageCleanTree(
            mnnRepo = mnnRepoDirectory.get().asFile,
            stagedDir = stagedDir,
            commit = commit,
            patchesDir = patchesDirFile,
            expectedPatches = expected,
            tempDir = temporaryDir,
        )
        logger.lifecycle("Staged and patched MNN ($commit) into ${stagedDir.absolutePath}")
    }
}

val requiredMnnPatches = MnnStager.requiredPatches
val stagedMnnDir = layout.buildDirectory.dir("mnn-src")

// EG-1 Micro's engine (#531): Alibaba MNN built from the pinned `third_party/MNN` submodule. S1-mini stays on
// GenieX and `:llama-android`; nothing here is shared with either.
android {
    namespace = "com.envi.wispr.mnn"
    compileSdk = 36
    ndkVersion = "29.0.13113456"

    defaultConfig {
        minSdk = 33
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DMNN_SRC=${stagedMnnDir.get().asFile.absolutePath}",
                )
            }
        }
    }

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    // Reference generation for the step-loop equivalence test (#531 chunk 1): debug libraries only.
                    cppFlags += "-DEW_MNN_TEST_SWITCHES"
                    // #574 Phase A lab bench: checker child entry points, debug libraries with the qualification flag only.
                    if (providers.gradleProperty("dictionaryQualification").orNull == "true") cppFlags += "-DEW_DICTIONARY_BENCH"
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }
}

dependencies {
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}

// MNN fixes this app carries on top of the pinned submodule (#531): stage `<pinnedCommit>` cleanly into
// `build/mnn-src` via `git archive` and apply every required patch there so `third_party/MNN` stays clean.
val pinnedMnnCommit = providers.exec {
    commandLine("git", "-C", rootProject.projectDir.absolutePath, "rev-parse", ":0:third_party/MNN")
}.standardOutput.asText.map { it.trim() }

// Trigger configuration-time staging ONLY for IDE/model sync requests that invoke CMake without running tasks,
// so cold CLI builds stage the 265 MiB MNN tree only once via `prepareMnnSource`.
val isModelSyncOnly = gradle.startParameter.taskNames.isEmpty() ||
    System.getProperty("idea.sync.active") == "true" ||
    gradle.startParameter.taskNames.any { it.contains("BuildScriptModel") }
if (isModelSyncOnly) {
    providers.of(EnsureMnnSourceStagedValueSource::class) {
        parameters.rootDir.set(rootProject.layout.projectDirectory)
        parameters.patchesDir.set(layout.projectDirectory.dir("patches"))
        parameters.mnnRepoDir.set(rootProject.layout.projectDirectory.dir("third_party/MNN"))
        parameters.stagedDir.set(stagedMnnDir)
        parameters.expectedPatches.set(requiredMnnPatches)
    }.get()
}

val prepareMnnSource by tasks.registering(PrepareMnnSourceTask::class) {
    mustRunAfter("clean")
    pinnedCommit.set(pinnedMnnCommit)
    requiredPatches.set(requiredMnnPatches)
    patchFiles.from(requiredMnnPatches.map { layout.projectDirectory.file("patches/$it") })
    patchesDirectory.set(layout.projectDirectory.dir("patches"))
    mnnRepoDirectory.set(rootProject.layout.projectDirectory.dir("third_party/MNN"))
    outputDirectory.set(stagedMnnDir)
}

val cleanMnnNativeMetadata by tasks.registering(Delete::class) {
    delete(layout.projectDirectory.dir(".cxx"))
}

// Keep native metadata in sync with `build/mnn-src` so `:mnn-android:clean` followed by clean or configure
// in the same or next build never runs Ninja against a deleted or partially missing `MNN_SRC` tree.
tasks.named<Delete>("clean").configure {
    dependsOn(cleanMnnNativeMetadata)
    delete(layout.projectDirectory.dir(".cxx"))
}

tasks.configureEach {
    if (name.startsWith("externalNativeBuildClean")) {
        mustRunAfter(cleanMnnNativeMetadata)
        val cxxDir = layout.projectDirectory.dir(".cxx").asFile
        val mnnSrcDir = stagedMnnDir.get().asFile
        doFirst {
            val complete = File(mnnSrcDir, "CMakeLists.txt").isFile &&
                File(mnnSrcDir, "transformers/llm/engine/CMakeLists.txt").isFile &&
                File(mnnSrcDir, ".mnn-stage-stamp").isFile
            if (!complete) {
                cxxDir.deleteRecursively()
            }
        }
    }
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(prepareMnnSource)
    }
}
