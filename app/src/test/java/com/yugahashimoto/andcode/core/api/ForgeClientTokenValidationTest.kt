package com.yugahashimoto.andcode.core.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ForgeClientTokenValidationTest {
    @Test
    fun `GitHubForgeClient trims valid tokens, omits blank tokens, and rejects malformed tokens without leaking them`() {
        assertNull(GitHubForgeClient("   ").buildRequest("https://api.github.com/repos/o/r").header("Authorization"))
        assertEquals(
            "Bearer ghp_validToken123",
            GitHubForgeClient("  ghp_validToken123\n").buildRequest("https://api.github.com/repos/o/r").header("Authorization"),
        )

        for (bad in listOf("ghp_secret\nline2", "Bearer ghp_secret", "ghp_secret\u200B", "ghp_secret\u0000", "ghp_秘密")) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    GitHubForgeClient(bad).buildRequest("https://api.github.com/repos/o/r")
                }
            assertFalse(error.message.orEmpty().contains("ghp_secret"))
            assertFalse(error.message.orEmpty().contains("秘密"))
        }
    }

    @Test
    fun `GiteaForgeClient trims valid tokens, omits blank tokens, and rejects malformed tokens without leaking them`() {
        assertNull(
            GiteaForgeClient(
                "https://git.example.com",
                null,
            ).buildRequest("https://git.example.com/api/v1/repos/o/r").header("Authorization"),
        )
        assertEquals(
            "token gt_validToken123",
            GiteaForgeClient("https://git.example.com", "\tgt_validToken123\r\n")
                .buildRequest("https://git.example.com/api/v1/repos/o/r")
                .header("Authorization"),
        )

        for (bad in listOf("gt_secret\nline2", "token gt_secret", "gt_secret\u200B", "gt_secret\u0000", "gt_秘密")) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    GiteaForgeClient("https://git.example.com", bad).buildRequest("https://git.example.com/api/v1/repos/o/r")
                }
            assertFalse(error.message.orEmpty().contains("gt_secret"))
            assertFalse(error.message.orEmpty().contains("秘密"))
        }
    }
}
