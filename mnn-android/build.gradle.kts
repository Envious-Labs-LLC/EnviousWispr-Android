import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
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
import javax.inject.Inject

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

abstract class PrepareMnnSourceTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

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
        val patchesDirFile = patchesDirectory.get().asFile
        val expected = requiredPatches.get()
        val present = patchesDirFile.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".patch") }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
        val resolvedPatches = patchFiles.files.toList()
        if (present != expected.sorted() || resolvedPatches.size != expected.size || resolvedPatches.any { !it.isFile }) {
            throw GradleException("mnn-android/patches must hold exactly $expected, found $present")
        }

        val stagedDir = outputDirectory.get().asFile
        fileSystemOperations.delete {
            delete(stagedDir)
        }
        stagedDir.mkdirs()

        val commit = pinnedCommit.get().trim()
        if (commit.isEmpty()) {
            throw GradleException("Pinned commit for third_party/MNN is empty")
        }

        val mnnRepo = mnnRepoDirectory.get().asFile
        val archiveTar = File(temporaryDir, "mnn-$commit.tar")
        archiveTar.parentFile.mkdirs()
        archiveTar.outputStream().use { out ->
            execOperations.exec {
                commandLine("git", "-C", mnnRepo.absolutePath, "archive", "--format=tar", commit)
                standardOutput = out
            }
        }
        execOperations.exec {
            commandLine("tar", "-xf", archiveTar.absolutePath, "-C", stagedDir.absolutePath)
        }
        archiveTar.delete()

        val orderedPatches = expected.map { File(patchesDirFile, it) }
        orderedPatches.forEach { patchFile ->
            execOperations.exec {
                commandLine("patch", "-p1", "--batch", "-d", stagedDir.absolutePath, "-i", patchFile.absolutePath)
            }
            val rejectFiles = stagedDir.walkTopDown().filter { it.isFile && it.name.endsWith(".rej") }.toList()
            if (rejectFiles.isNotEmpty()) {
                throw GradleException("MNN patch ${patchFile.name} produced reject files: $rejectFiles")
            }
            val reverseCheck = execOperations.exec {
                isIgnoreExitValue = true
                commandLine("patch", "-p1", "--batch", "--dry-run", "--reverse", "-d", stagedDir.absolutePath, "-i", patchFile.absolutePath)
            }
            if (reverseCheck.exitValue != 0) {
                throw GradleException("MNN patch ${patchFile.name} hunks failed reverse verification in ${stagedDir.absolutePath}")
            }
            logger.lifecycle("Staged and patched MNN ($commit) with ${patchFile.name}")
        }
    }
}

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
val requiredMnnPatches = listOf("0001-close-prefix-cache-file-handles.patch")
val pinnedMnnCommit = providers.exec {
    commandLine("git", "-C", rootProject.projectDir.absolutePath, "rev-parse", "HEAD:third_party/MNN")
}.standardOutput.asText.map { it.trim() }

val prepareMnnSource by tasks.registering(PrepareMnnSourceTask::class) {
    pinnedCommit.set(pinnedMnnCommit)
    requiredPatches.set(requiredMnnPatches)
    patchFiles.from(requiredMnnPatches.map { layout.projectDirectory.file("patches/$it") })
    patchesDirectory.set(layout.projectDirectory.dir("patches"))
    mnnRepoDirectory.set(rootProject.layout.projectDirectory.dir("third_party/MNN"))
    outputDirectory.set(stagedMnnDir)
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(prepareMnnSource)
    }
}
