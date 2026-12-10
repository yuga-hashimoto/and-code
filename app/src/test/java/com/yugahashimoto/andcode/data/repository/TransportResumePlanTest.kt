package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransportResumePlanTest {
    private companion object {
        const val PROVIDER_ID = "opencode-go"
        const val MODEL_ID = "deepseek-v4.1-flash"
        const val AGENT = "build"
    }

    @Test
    fun `plans a resume for a turn ended by a dropped provider connection`() {
        val plan = transportResumePlan(listOf(assistant(error = transportError())))

        assertEquals("m1", plan?.errorMessageId)
        assertEquals(PROVIDER_ID, plan?.providerId)
        assertEquals(MODEL_ID, plan?.modelId)
        assertEquals("build", plan?.agent)
    }

    @Test
    fun `reads the model from the top-level fields OpenCode actually sends`() {
        // The shape OpenCode serves for an assistant message: no nested `model` object, the
        // model named in top-level modelID/providerID fields (see UsageReportTest).
        val reply =
            Json { ignoreUnknownKeys = true }.decodeFromString<OpenCodeMessage>(
                """{"info":{"id":"m1","sessionID":"s1","role":"assistant","agent":"build",""" +
                    """"modelID":"deepseek-v4.1-flash","providerID":"opencode-go",""" +
                    """"error":{"name":"provider.transport","data":{"message":""" +
                    """"Connection lost while reading the response: ECONNRESET"}}},"parts":[]}""",
            )

        val plan = transportResumePlan(listOf(reply))

        assertEquals(PROVIDER_ID, plan?.providerId)
        assertEquals(MODEL_ID, plan?.modelId)
    }

    @Test
    fun `a deliberately stopped turn is never resumed`() {
        val stopped =
            assistant(
                error =
                    OpenCodeMessageError(
                        name = "MessageAbortedError",
                        data = mapOf("message" to JsonPrimitive("Aborted")),
                    ),
            )

        assertNull(transportResumePlan(listOf(stopped)))
    }

    @Test
    fun `auth and rate-limit failures keep their existing reporting`() {
        assertNull(transportResumePlan(listOf(assistant(error = transportError(message = "HTTP 429: too many requests")))))
        assertNull(transportResumePlan(listOf(assistant(error = transportError(message = "ProviderAuthError: missing api key")))))
    }

    @Test
    fun `nothing is resumed once the user has already re-prompted`() {
        val user =
            OpenCodeMessage(
                info = OpenCodeMessageInfo(id = "u2", sessionId = "s1", role = "user"),
                parts = emptyList(),
            )

        assertNull(transportResumePlan(listOf(assistant(error = transportError()), user)))
    }

    @Test
    fun `a completed turn and an empty transcript have nothing to resume`() {
        assertNull(transportResumePlan(listOf(assistant())))
        assertNull(transportResumePlan(emptyList()))
    }

    private fun transportError(
        message: String =
            "Connection lost while reading the response: ECONNRESET: The socket connection was " +
                "closed unexpectedly.",
    ): OpenCodeMessageError =
        OpenCodeMessageError(
            name = "provider.transport",
            data = mapOf("message" to JsonPrimitive(message)),
        )

    private fun assistant(
        id: String = "m1",
        error: OpenCodeMessageError? = null,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info =
                OpenCodeMessageInfo(
                    id = id,
                    sessionId = "s1",
                    role = "assistant",
                    model = OpenCodeModelReference(providerId = PROVIDER_ID, modelId = MODEL_ID),
                    agent = AGENT,
                    error = error,
                ),
            parts = emptyList(),
        )
}
