package com.yugahashimoto.andcode.compliance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads `res/xml/data_extraction_rules.xml` straight off disk and checks what Android may copy off the device.
 *
 * `android:allowBackup="false"` is not enough on its own. For apps that target Android 12 or higher the
 * Android documentation says that, on devices from some manufacturers, it turns off cloud backup but not
 * device-to-device transfer, and the `<device-transfer>` rules decide what is copied then. The on-device
 * Linux runtime under `filesDir/runtime` keeps agent credentials and `.git-credentials` in plain files, so
 * none of the app's data may be copied by either route, whatever the manifest flag does on a given device.
 */
class DataExtractionRulesTest {
    private val repoRoot: File by lazy { findRepoRoot() }

    private val rules: Element by lazy {
        val file = File(repoRoot, RULES_PATH)
        assertTrue("Expected $RULES_PATH to exist at ${file.absolutePath}", file.exists())
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(file)
            .documentElement
    }

    @Test
    fun `every app data domain is excluded from cloud backup and device transfer`() {
        SECTIONS.forEach { section ->
            DOMAINS.forEach { domain ->
                assertTrue(
                    "<$section> must exclude the whole '$domain' domain (<exclude domain=\"$domain\" path=\".\" />)",
                    isExcluded(section, domain, path = ""),
                )
            }
        }
    }

    @Test
    fun `runtime directory and the credential files inside it are excluded from both`() {
        SECTIONS.forEach { section ->
            RUNTIME_PATHS.forEach { path ->
                assertTrue(
                    "<$section> must exclude files/$path",
                    isExcluded(section, "file", path),
                )
            }
        }
    }

    @Test
    fun `other files kept directly under filesDir are excluded from both`() {
        SECTIONS.forEach { section ->
            OTHER_FILES_PATHS.forEach { path ->
                assertTrue(
                    "<$section> must exclude files/$path",
                    isExcluded(section, "file", path),
                )
            }
        }
    }

    @Test
    fun `manifest keeps backup off and points at these rules`() {
        val manifestFile = File(repoRoot, MANIFEST_PATH)
        assertTrue("Expected $MANIFEST_PATH to exist at ${manifestFile.absolutePath}", manifestFile.exists())
        val manifest = manifestFile.readText()
        listOf(
            """android:allowBackup="false"""",
            """android:fullBackupContent="false"""",
            """android:dataExtractionRules="@xml/data_extraction_rules"""",
        ).forEach { attribute ->
            assertTrue("$MANIFEST_PATH should contain $attribute", manifest.contains(attribute))
        }
    }

    @Test
    fun `rules file has exactly one section per transfer type`() {
        SECTIONS.forEach { section ->
            assertEquals("Expected exactly one <$section> section", 1, rules.getElementsByTagName(section).length)
        }
    }

    private fun isExcluded(
        section: String,
        domain: String,
        path: String,
    ): Boolean {
        val sectionElement = rules.getElementsByTagName(section).item(0) as? Element ?: return false
        val excludes = sectionElement.getElementsByTagName("exclude")
        return (0 until excludes.length).any { index ->
            val exclude = excludes.item(index) as Element
            exclude.getAttribute("domain") == domain &&
                covers(normalise(exclude.getAttribute("path")), path)
        }
    }

    /** An exclude of a directory applies to everything below it; an empty path is the domain's root. */
    private fun covers(
        excludedPath: String,
        path: String,
    ): Boolean = excludedPath.isEmpty() || path == excludedPath || path.startsWith("$excludedPath/")

    /** Android reads `.` and `./` as the root of the domain. */
    private fun normalise(path: String): String {
        val trimmed = path.trim().removePrefix("./").trimEnd('/')
        return if (trimmed == ".") "" else trimmed
    }

    private fun findRepoRoot(): File {
        var dir = File(".").canonicalFile
        repeat(8) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate repository root (looked for settings.gradle.kts) from ${File(".").canonicalPath}")
    }

    private companion object {
        const val RULES_PATH = "app/src/main/res/xml/data_extraction_rules.xml"
        const val MANIFEST_PATH = "app/src/main/AndroidManifest.xml"

        val SECTIONS = listOf("cloud-backup", "device-transfer")

        // Every domain the Android documentation lists for <include>/<exclude> on Android 12 or higher.
        val DOMAINS =
            listOf(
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

        // Paths under filesDir (the `file` domain) that hold agent and Git credentials.
        val RUNTIME_PATHS =
            listOf(
                "runtime",
                "runtime/environment/rootfs/root",
                "runtime/environment/rootfs/root/.git-credentials",
                "runtime/environment/antigravity-rootfs/root",
            )

        // Other things the app keeps directly under filesDir: crash log, catalog cache, speech model.
        val OTHER_FILES_PATHS =
            listOf(
                "diagnostics/last-crash.txt",
                "catalog-cache",
                "vosk",
            )
    }
}
