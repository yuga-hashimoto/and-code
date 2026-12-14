package com.yugahashimoto.andcode

import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingGateTest {
    @Test
    fun missingRuntimeAndRemoteRequiresOnboarding() {
        assertFalse(
            hasUsableRuntimeSetup(
                localRuntimeStatus = LocalRuntimeStatus.NotInstalled,
                hasRemoteConnection = false,
            ),
        )
    }

    @Test
    fun configuredRemoteIsUsableWithoutLocalRuntime() {
        assertTrue(
            hasUsableRuntimeSetup(
                localRuntimeStatus = LocalRuntimeStatus.NotInstalled,
                hasRemoteConnection = true,
            ),
        )
    }

    @Test
    fun installedLocalRuntimeIsUsableWithoutProviderCredential() {
        assertTrue(
            hasUsableRuntimeSetup(
                localRuntimeStatus = LocalRuntimeStatus.Ready("1.0.0"),
                hasRemoteConnection = false,
            ),
        )
    }

    @Test
    fun readyLocalRuntimeIsUsable() {
        assertTrue(
            hasUsableRuntimeSetup(
                localRuntimeStatus = LocalRuntimeStatus.Ready("1.0.0"),
                hasRemoteConnection = false,
            ),
        )
    }

    @Test
    fun brokenLocalRuntimeCannotBypassOnboarding() {
        assertFalse(
            hasUsableRuntimeSetup(
                localRuntimeStatus = LocalRuntimeStatus.Broken("metadata missing"),
                hasRemoteConnection = false,
            ),
        )
    }

    // A setup guide run that picked only Codex (or only Claude Code / Antigravity) leaves OpenCode
    // NotInstalled; that used to send every restart back to the welcome screen.
    @Test
    fun installedAgentOtherThanOpenCodeIsUsable() {
        assertTrue(
            hasUsableRuntimeSetup(
                localRuntimeStatus = LocalRuntimeStatus.NotInstalled,
                hasRemoteConnection = false,
                hasOtherLocalAgent = true,
            ),
        )
    }
}
