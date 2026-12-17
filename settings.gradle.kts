pluginManagement {
    repositories {
        google()
        mavenCentral()
        // Google's copy of Maven Central, asked only for what Central did not supply. Central sometimes refuses CI
        // runners, and Gradle's plugin site only redirects KSP back to Central, so the build stopped (#580).
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "CentralMirror" }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "CentralMirror" } // #580, as above
    }
}

rootProject.name = "EnviousWispr"
include(":app")
include(":llama-android")
include(":mnn-android")
include(":accelerator-benchmark")
