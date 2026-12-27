package com.envi.wispr.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome, and an unusual one: the user this protects is a Play reviewer and anyone auditing
 * what the app ships. When it fails, a licence document states something false about software we
 * redistribute, which is a policy problem rather than a stale comment.
 *
 * **These are the exact defects that were found (#15).** The shipped asset named S1-mini at
 * `ee2c0f56…` while `ModelManifest` pinned `34add00a…`, and it called llama.cpp Apache-2.0 while
 * llama.cpp's own LICENSE says MIT. Nothing linked either claim to the thing it described.
 *
 * **Every assertion here compares a claim to a source this test did not write** — `ModelManifest`,
 * llama.cpp's own licence file, the dependency list a human typed into `build.gradle.kts`. Asserting
 * that a string appears SOMEWHERE in a notices file proves only that the string is present, not that
 * it is attached to the right component, so each check parses the entry it is about.
 *
 * Both notices files are plain text on disk, so a JVM test reads them without a device.
 */
class ThirdPartyNoticesTest {

    private val shipped = File("src/main/assets/THIRD_PARTY_NOTICES.txt").readText()
    private val rootFile = File("../THIRD-PARTY-NOTICES.txt")
    private val gradleFile = File("build.gradle.kts").readText()

    /**
     * One blank-line-separated entry of the shipped asset, as its `Field: value` pairs.
     *
     * A repeated field is REFUSED rather than resolved. Collapsing pairs into a map keeps the last
     * one, so a false `License:` line sitting above the correct one would be discarded by the parser
     * and the entry would still compare equal: the check would hide the very claim it is reading.
     */
    private fun shippedEntries(): List<Map<String, String>> =
        shipped.split("\n\n").map { block ->
            val fields = mutableMapOf<String, String>()
            block.lineSequence().forEach { line ->
                val separator = line.indexOf(": ")
                if (separator <= 0 || line.first().isWhitespace()) return@forEach
                val name = line.substring(0, separator)
                val value = line.substring(separator + 2).trim()
                val previous = fields.put(name, value)
                assertTrue(
                    "the notices declare '$name' twice in one entry, as '$previous' and '$value'",
                    previous == null,
                )
            }
            fields
        }

    // ---- The notices shipped inside the app ----

    @Test
    fun eachModelEntryCarriesTheRevisionAndLicenceThatModelActuallyHas() {
        val entries = shippedEntries().filter { it.containsKey("Model ID") }
        assertEquals(
            "the notices must carry exactly one entry per model the app ships",
            ModelManifest.all.map { it.id }.sorted(),
            entries.mapNotNull { it["Model ID"] }.sorted(),
        )
        ModelManifest.all.forEach { model ->
            val entry = entries.single { it["Model ID"] == model.id }
            assertEquals(
                "the ${model.id} entry must pin the revision the app uses",
                model.pinnedRevision,
                entry["Pinned revision"],
            )
            assertEquals(
                "the ${model.id} entry must name the licence the app records for it",
                model.license,
                entry["License"],
            )
        }
    }

    @Test
    fun theNoticesDoNotStillNameARevisionNothingPins() {
        // The failing shape is not an absent revision, it is a SECOND one left behind beside the right
        // one. Anything shaped like a full commit hash has to be a revision something still pins.
        val known = ModelManifest.all.map { it.pinnedRevision }.toSet() + SUBMODULE_LLAMA_CPP + SUBMODULE_MNN + WORD_LIST_SOURCE
        val root = rootOwnSections()
        listOf("the shipped notices" to shipped, "the root notices" to root)
            .forEach { (label, text) ->
                val named = Regex("[0-9a-f]{40}").findAll(text).map { it.value }.toSet()
                assertTrue("$label must pin something", named.isNotEmpty())
                assertTrue(
                    "$label names revisions nothing in this app pins: ${named - known}",
                    (named - known).isEmpty(),
                )
            }
    }

    @Test
    fun theDictionaryFilesAreLinkedAtTheCommitTheyWereBuiltFrom() {
        assertTrue("the shipped notices must link the exact dictionary files", shipped.contains("/tree/$WORD_LIST_SOURCE/"))
        // The build script arrives with the word lists, one change after their notices.
        val script = File("../scripts/build-casing-assets.py")
        if (script.isFile()) {
            assertTrue(
                "scripts/build-casing-assets.py must name the same commit",
                script.readText().contains("commit ${WORD_LIST_SOURCE.take(7)} of "),
            )
        }
    }

    @Test
    fun theLicenceClaimedForLlamaCppIsTheOneLlamaCppDeclares() {
        // The oracle is llama.cpp's own licence file. The committed copy under scripts/license-texts is
        // read first so this runs in a clone without submodules; the submodule itself is then compared
        // to that copy when it is present, which is what catches the copy going stale.
        val committed = File("../scripts/license-texts/MIT-llama.cpp.txt")
        assertTrue("the committed copy of llama.cpp's licence must exist", committed.isFile())
        val declared = committed.readLines().first { it.isNotBlank() }.trim()

        val root = rootOwnSections()
        listOf("the shipped notices" to shipped, "the root notices" to root)
            .forEach { (label, text) ->
                val entries = text.split("\n\n")
                    .filter { it.lineSequence().any { line -> line.trim().startsWith("llama.cpp") } }
                    .map { block ->
                        block.lineSequence()
                            .mapNotNull { line ->
                                val trimmed = line.trim()
                                if (!trimmed.startsWith("License: ")) null
                                else trimmed.removePrefix("License: ").trim()
                            }
                            .toList()
                    }
                    .filter { it.isNotEmpty() }
                assertEquals("$label must make exactly one licence claim about llama.cpp", 1, entries.size)
                assertEquals(
                    "$label must not make two licence claims about llama.cpp",
                    1,
                    entries.single().size,
                )
                assertEquals(
                    "llama.cpp's own licence file says '$declared', so $label must say the same",
                    declared,
                    entries.single().single(),
                )
            }
    }

    @Test
    fun theCommittedCopyOfLlamaCppsLicenceStillMatchesTheSubmodule() {
        val submodule = File("../third_party/llama.cpp/LICENSE")
        // A clone without submodules initialised has no file to read, and a red row there would accuse
        // correct code (`validation-discipline.md`: a red row for a scenario the harness cannot stage
        // is worse than a skip). The check above still runs against the committed copy.
        assumeTrue("third_party/llama.cpp is not checked out in this clone", submodule.isFile())
        assertEquals(
            "scripts/license-texts/MIT-llama.cpp.txt has drifted from llama.cpp's own LICENSE",
            submodule.readText(),
            File("../scripts/license-texts/MIT-llama.cpp.txt").readText(),
        )
    }

    @Test
    fun theShippedNoticesNameLibphonenumberAndPhoneNumberKitWithTheirLicences() {
        val libphonenumber = shipped.split("\n\n").single { block ->
            block.lineSequence().firstOrNull()?.trim() == "Google libphonenumber"
        }
        assertTrue("in-app notices must pin Google libphonenumber v9.0.40", libphonenumber.contains("Version: v9.0.40"))
        assertTrue("in-app notices must declare Apache License 2.0 for Google libphonenumber", libphonenumber.contains("License: Apache License 2.0"))
        assertTrue("in-app notices must keep The Libphonenumber Authors copyright", libphonenumber.contains("Copyright (C) 2009 The Libphonenumber Authors"))

        val phoneNumberKit = shipped.split("\n\n").single { block ->
            block.lineSequence().firstOrNull()?.trim() == "PhoneNumberKit"
        }
        assertTrue("in-app notices must pin PhoneNumberKit 5.0.11", phoneNumberKit.contains("Version: 5.0.11"))
        assertTrue("in-app notices must declare MIT License for PhoneNumberKit", phoneNumberKit.contains("License: MIT License"))

        val mitSection = shipped.substringAfter("========================================================================\nPhoneNumberKit\n========================================================================")
            .substringBefore("========================================================================\nWord lists for 12 languages")
        assertTrue("in-app notices must reproduce PhoneNumberKit MIT header", mitSection.contains("The MIT License (MIT)"))
        assertTrue("in-app notices must reproduce Roy Marmelstein copyright", mitSection.contains("Copyright (c) 2018 Roy Marmelstein"))
        assertTrue("in-app notices must reproduce Bruno Guidolim copyright", mitSection.contains("Copyright (c) 2026 Bruno Guidolim and contributors"))
        assertTrue("in-app notices must reproduce MIT permission text", mitSection.contains("Permission is hereby granted, free of charge"))
    }

    // ---- The notices at the repository root ----

    /** #574: every crate Cargo.lock links into the word reader is named, with its licence files, in the app's own notices. */
    @Test
    fun theAppShipsTheWordReadersCrateNotices() {
        val rust = File("src/main/assets/THIRD_PARTY_NOTICES_RUST.txt").readText()
        val lock = File("../native/dictionary-tokenizer/Cargo.lock").readText()
        val crates = Regex("""name = "([^"]+)"\nversion = "([^"]+)"""").findAll(lock).map { "${it.groupValues[1]} ${it.groupValues[2]}" }
            .filter { it != "wispr-dictionary-tokenizer ${Regex("version = \"([^\"]+)\"").find(lock)!!.groupValues[1]}" }.toList()
        val named = rust.lines().filter { line -> crates.any { line == it } }.toSet()
        assertTrue("the Rust notices name the tokenizer crate", "tokenizers 0.21.4" in named)
        assertTrue("the Rust notices carry licence texts", rust.contains("--- LICENSE"))
    }

    @Test
    fun theRootNoticesFileExists() {
        assertTrue(
            "THIRD-PARTY-NOTICES.txt must exist at the repository root; regenerate it with " +
                "scripts/generate-notices.py",
            rootFile.isFile(),
        )
    }

    @Test
    fun everyLibraryTheAppDeclaresIsListedWithAVersionAndALicence() {
        // A dependency added without regenerating the file is how this goes stale, and nothing else
        // would show it. Test-only and debug-only dependencies are excluded: they are not in the
        // release APK, so they are not redistributed.
        //
        // The match is EXACT on group and artifact. An earlier version of this accepted an `-android`
        // suffix as covering the plain artifact, which hid two Compose libraries that were genuinely
        // absent from the file, so a widened matcher here is how the guard stops guarding.
        val declared = Regex("""(?:^|\n)\s*implementation\((?:platform\()?"([^"]+:[^"]+)"""")
            .findAll(gradleFile)
            .map { it.groupValues[1].split(':').take(2).joinToString(":") }
            .distinct()
            .toList()
        assertTrue("the build file must declare dependencies", declared.isNotEmpty())

        val listed = mavenRows()
        assertTrue("the root notices must list dependencies", listed.isNotEmpty())
        val apkNotices = File("src/main/assets/THIRD_PARTY_NOTICES_DEPS.txt").readText()
        assertEquals("in-APK PART 2 must match root PART 2 dependencies", listed, mavenRows(apkNotices))
        val missing = declared.filterNot { listed.containsKey(it) }
        assertTrue(
            "these dependencies are not in the root notices; rerun scripts/generate-notices.py: $missing",
            missing.isEmpty(),
        )
    }

    @Test
    fun noListedDependencyIsMissingItsVersionOrItsLicence() {
        // A row with a blank licence column reads like a row that was checked. It is what a partly
        // failed generation would leave behind, so it must not be able to pass silently.
        mavenRows().forEach { (module, row) ->
            val (version, licence) = row
            assertTrue("$module is listed with no version", version.isNotBlank())
            assertTrue("$module is listed with no licence", licence.isNotBlank())
            // A placeholder satisfies "not blank" while saying nothing, which is the shape a partly
            // failed generation leaves behind. An unresolved ${'$'}{...} is a POM property nobody expanded.
            listOf(version, licence).forEach { value ->
                listOf("unknown", "todo", "tbd", "${'$'}{").forEach { placeholder ->
                    assertTrue(
                        "$module is listed with a placeholder value: '$value'",
                        !value.contains(placeholder, ignoreCase = true),
                    )
                }
            }
        }
    }

    @Test
    fun theRootNoticesNameEveryComponentThatHasNoMavenCoordinate() {
        // These ship inside the APK without a Maven coordinate, so nothing in the dependency listing can
        // account for them and only a named entry can. ONNX Runtime has been a Maven dependency since #374.
        val text = rootFile.readText()
        listOf("onnx-asr audio front end", "llama.cpp", "MNN", "Google libphonenumber").forEach { component ->
            assertTrue("the root notices must name $component", text.contains(component))
        }
        val libphonenumberBlock = text.split("\n\n").single { block ->
            block.lineSequence().any { it.trim() == "Google libphonenumber" }
        }
        assertTrue("Google libphonenumber must pin v9.0.40", libphonenumberBlock.contains("Version: v9.0.40"))
        assertTrue("Google libphonenumber must declare Apache License 2.0", libphonenumberBlock.contains("License: Apache License 2.0"))
        assertTrue(
            "the root notices must pin llama.cpp at the commit this checkout builds",
            text.contains(SUBMODULE_LLAMA_CPP),
        )
        assertTrue("the root notices must pin MNN at the commit this checkout builds (#531)", text.contains(SUBMODULE_MNN))
    }

    /**
     * Every `group:artifact:version  Licence` row of the root file's listing, keyed by
     * `group:artifact`.
     *
     * EVERY indented line in that section must parse. Matching the well-formed rows and letting the
     * rest fall out is how a row with a missing licence column escapes every check that follows: the
     * malformed row is exactly the one worth looking at, and a filter makes it invisible.
     */
    private fun mavenRows(text: String = rootFile.readText()): Map<String, Pair<String, String>> {
        val start = text.indexOf("PART 2 -")
        assertTrue("the root notices must have a dependency listing", start >= 0)
        val after = listOf("PART 3 -", "PART 3B", "PART 4 -").mapNotNull { heading ->
            text.indexOf(heading, start).takeIf { it > start }
        }.minOrNull() ?: text.length
        val section = text.substring(start, after)
        val row = Regex("""^ {2}(\S+):(\S+):(\S+) {2,}(\S.*)$""")

        val rows = mutableMapOf<String, Pair<String, String>>()
        section.lineSequence()
            .filter { it.startsWith("  ") && it.isNotBlank() }
            .forEach { line ->
                val match = row.matchEntire(line)
                assertTrue("this listing row does not parse: '$line'", match != null)
                val module = "${match!!.groupValues[1]}:${match.groupValues[2]}"
                val previous = rows.put(module, match.groupValues[3] to match.groupValues[4].trim())
                assertTrue("$module is listed twice, as '$previous' and again", previous == null)
            }
        return rows
    }

    /**
     * Root notices excluding PART 3B (Rust crates) and PART 5 (verbatim embedded JAR/AAR notices and upstream model
     * links), which reproduce external texts verbatim and carry external commit URLs rather than app pins.
     */
    private fun rootOwnSections(): String {
        val text = rootFile.readText()
        val withoutPart3B = text.indexOf("PART 3B").let { crates ->
            if (crates < 0) text else text.substring(0, crates) + text.substring(text.indexOf("PART 4 - FULL LICENCE TEXTS", crates))
        }
        val part5 = withoutPart3B.indexOf("PART 5 - EMBEDDED")
        return if (part5 < 0) withoutPart3B else withoutPart3B.substring(0, part5)
    }

    private companion object {
        /**
         * The llama.cpp commit this checkout pins, read from `git submodule status` on 2026-09-06.
         *
         * Hard-coded rather than shelled out, because a unit test that runs git is testing git. If the
         * submodule moves and the notices are regenerated, this constant is what goes red, which is the
         * reminder to check the rest of the entry too.
         */
        const val SUBMODULE_LLAMA_CPP = "ca3d5a3e10d53f7ea672cb9b6178faca3e2807bc"
        const val SUBMODULE_MNN = "b6a32165e2855106b76852fba80793d58a829663"

        /** The EnviousWispr for Windows commit that holds the dictionary files; scripts/build-casing-assets.py reads them there. */
        const val WORD_LIST_SOURCE = "0b2021d29a6a5545263a36de94dd546f269f19a3"
    }
}
