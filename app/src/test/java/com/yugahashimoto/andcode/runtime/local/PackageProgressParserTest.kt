package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PackageProgressParserTest {
    private val aptHeader =
        listOf(
            "The following NEW packages will be installed:",
            "  git curl libcurl4",
            "0 upgraded, 85 newly installed, 0 to remove and 0 not upgraded.",
            "Need to get 120 MB of archives.",
        ).joinToString("\n")

    @Test
    fun noPackageActivityGivesNull() {
        assertNull(PackageProgressParser.parse(""))
        assertNull(PackageProgressParser.parse(aptHeader))
    }

    @Test
    fun readsTheTotalFromTheNewlyInstalledLine() {
        val progress = requireNotNull(PackageProgressParser.parse(aptHeader + "\nUnpacking libcurl4:arm64 (7.88) ...\n"))
        assertEquals(85, progress.total)
        assertEquals(1, progress.index)
    }

    @Test
    fun countsUnpackingAndSettingUpAndNamesTheLatestPackage() {
        val log =
            aptHeader + "\n" +
                (1..37).joinToString("\n") { "Unpacking pkg$it (1.0) ..." } + "\n" +
                "Setting up pkg1 (1.0) ...\nSetting up libcurl4:arm64 (7.88) ...\n"
        val progress = requireNotNull(PackageProgressParser.parse(log))
        assertEquals(37, progress.index)
        assertEquals(85, progress.total)
        assertEquals("libcurl4:arm64", progress.name)
        // 37 unpacked + 2 configured out of 2 * 85 steps.
        assertEquals(39f / 170f, requireNotNull(progress.fraction), 0.0001f)
    }

    @Test
    fun unknownTotalGivesNoFraction() {
        val progress = requireNotNull(PackageProgressParser.parse("Unpacking git (1:2.39) ...\n"))
        assertNull(progress.total)
        assertNull(progress.fraction)
        assertEquals("git", progress.name)
    }

    @Test
    fun parsesApkCounters() {
        val progress = requireNotNull(PackageProgressParser.parse("fetch ...\n(37/85) Installing libcurl (8.5.0-r0)\n"))
        assertEquals(37, progress.index)
        assertEquals(85, progress.total)
        assertEquals("libcurl", progress.name)
        assertEquals(37f / 85f, requireNotNull(progress.fraction), 0.0001f)
    }
}
