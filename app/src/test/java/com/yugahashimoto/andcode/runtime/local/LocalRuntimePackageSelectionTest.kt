package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRuntimePackageSelectionTest {
    @Test
    fun `Alpine default excludes heavy development packages`() {
        assertTrue(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.containsAll(listOf("git", "android-tools", "python3")))
        assertFalse(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.any { it in listOf("openjdk17", "gradle", "nodejs", "gcc", "go") })
        // Alpine's gradle package pulls in openjdk21, which cannot start here (#980).
        assertFalse("gradle" in LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES)
        assertTrue(LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.containsAll(listOf("openjdk17", "nodejs", "gcc", "go")))
        // The terminal needs `script` from util-linux, whichever groups are chosen (LocalTerminalLauncher).
        assertEquals(
            setOf("util-linux"),
            LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES
                .intersect(LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.toSet()),
        )
    }

    @Test
    fun `adding any Alpine group also installs the required packages`() {
        val packages = alpinePackagesFor(setOf(DevelopmentToolGroup.PYTHON))

        assertTrue(packages.containsAll(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES))
        assertTrue("py3-pip" in packages)
        assertFalse("go" in packages)
        assertEquals(packages.distinct(), packages)
    }

    @Test
    fun `Debian default excludes heavy development packages`() {
        assertTrue(DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES.containsAll(listOf("git", "adb", "python3")))
        assertFalse(
            DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES.any {
                it in listOf("openjdk-17-jdk-headless", "gradle", "nodejs", "gcc", "golang-go")
            },
        )
        assertTrue(
            DebianRootfsInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.containsAll(
                listOf("openjdk-17-jdk-headless", "gradle", "nodejs", "gcc", "golang-go"),
            ),
        )
        assertTrue(
            DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES
                .intersect(DebianRootfsInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.toSet())
                .isEmpty(),
        )
    }
}
