package com.yugahashimoto.andcode.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudTTSRequestFactoryTest {
    @Test
    fun `OpenAITTSRequestFactory trims valid api keys and rejects malformed keys without leaking them`() {
        val valid = OpenAITTSRequestFactory(TTSProviderConfig.OpenAI(apiKey = "  sk-tts-valid123\n")).create("hello")
        assertEquals("Bearer sk-tts-valid123", valid.header("Authorization"))

        for (badKey in listOf("sk-secret\nline2", "Bearer sk-secret", "sk-secret\u200B", "sk-secret\u0000", "sk-秘密")) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    OpenAITTSRequestFactory(TTSProviderConfig.OpenAI(apiKey = badKey)).create("hello")
                }
            assertFalse(error.message.orEmpty().contains("sk-secret"))
            assertFalse(error.message.orEmpty().contains("秘密"))
        }
    }

    @Test
    fun `ElevenLabsTTSRequestFactory trims valid api keys and rejects malformed keys without leaking them`() {
        val valid =
            ElevenLabsTTSRequestFactory(
                TTSProviderConfig.ElevenLabs(apiKey = "  xi-valid-key-123\r\n", voiceId = "voice-1"),
            ).create("hello")
        assertEquals("xi-valid-key-123", valid.header("xi-api-key"))

        for (badKey in listOf("xi-secret\nline2", "xi secret", "xi-secret\u200B", "xi-secret\u0000", "xi-秘密")) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    ElevenLabsTTSRequestFactory(
                        TTSProviderConfig.ElevenLabs(apiKey = badKey, voiceId = "voice-1"),
                    ).create("hello")
                }
            assertFalse(error.message.orEmpty().contains("xi-secret"))
            assertFalse(error.message.orEmpty().contains("秘密"))
        }
    }
}
