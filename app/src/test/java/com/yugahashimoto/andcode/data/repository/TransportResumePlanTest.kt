package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransportResumePlanTest {
    @Test
    fun `plans a resume for a turn ended by a dropped provider connection`() {
        val plan = transportResumePlan(listOf(assistant(error = transportError())))

        assertEquals("m1", plan?.errorMessageId)
        assertEquals("opencode-go", plan?.providerId)
        assertEquals("deepseek-v4.1-flash", plan?.modelId)
        assertEquals("build", plan?.agent)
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
        val user = assistant(id = "u2").copy(info = assistant().info.copy(id = "u2", role = "user"))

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
                    model = OpenCodeModelReference(providerId = "opencode-go", modelId = "deepseek-v4.1-flash"),
                    agent = "build",
                    error = error,
                ),
            parts = emptyList(),
        )
}
