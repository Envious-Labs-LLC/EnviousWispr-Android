package com.envi.wispr.privacy

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.w3c.dom.Element

/**
 * DRIFT GUARD (`testing-philosophy.md` RULE: every-test-declares-which-of-four-things-it-protects):
 * ensures `AndroidManifest.xml` keeps `android:allowBackup="false"` and wires
 * `android:dataExtractionRules="@xml/data_extraction_rules"`, and that `res/xml/data_extraction_rules.xml`
 * explicitly excludes all nine Android storage domains in both `<cloud-backup>` and `<device-transfer>`.
 * Android 12+ (`targetSdk >= 31`) permits Device-to-Device transfer even when `allowBackup="false"`, and
 * `BackupAgent.onFullBackup` traverses each domain separately with exact canonical path matching, so
 * excluding `root` alone would leave `files/`, `databases/`, `shared_prefs/`, `device_*`, and `external`
 * exposed without a compile error.
 */
class DataExtractionRulesManifestTest {

    @Test
    fun applicationDisablesCloudBackupAndWiresDataExtractionRules() {
        val manifest = parseXml(resolveAppFile("src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element
        assertEquals("false", application.getAttribute("android:allowBackup"))
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules"))
    }

    @Test
    fun dataExtractionRulesExcludeAllNineDomainsInCloudBackupAndDeviceTransfer() {
        val rules = parseXml(resolveAppFile("src/main/res/xml/data_extraction_rules.xml")).documentElement
        assertEquals("data-extraction-rules", rules.tagName)

        val expectedDomains = setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref",
        )
        for (sectionName in listOf("cloud-backup", "device-transfer")) {
            val sections = rules.getElementsByTagName(sectionName)
            assertEquals("Expected one <$sectionName> section", 1, sections.length)
            val section = sections.item(0) as Element
            assertEquals(
                "<$sectionName> must not declare <include> rules",
                0,
                section.getElementsByTagName("include").length,
            )
            val excludes = section.getElementsByTagName("exclude")
            val excludedRoots = mutableSetOf<String>()
            for (index in 0 until excludes.length) {
                val item = excludes.item(index) as Element
                val domain = item.getAttribute("domain")
                val path = item.getAttribute("path")
                assertFalse(
                    "Disallowed '..' or '//' in <$sectionName> path for $domain",
                    path.contains("..") || path.contains("//"),
                )
                assertEquals("Domain $domain in <$sectionName> must exclude root path '.'", ".", path)
                excludedRoots += domain
            }
            assertEquals(
                "All nine Android backup domains must be excluded in <$sectionName>",
                expectedDomains,
                excludedRoots,
            )
        }
    }

    private fun parseXml(file: File) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

    private fun resolveAppFile(relativeToApp: String): File {
        val candidates = listOf(File(relativeToApp), File("app", relativeToApp))
        return candidates.firstOrNull { it.isFile && it.length() > 0L }
            ?: throw AssertionError("Unable to locate $relativeToApp from ${File(".").absolutePath}")
    }
}
