package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.PromptRequest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The voice assistant and schedules can pair a stored provider/model with a different target than
 * the one it came from. Only the target that owns the provider may receive that model id.
 */
class PromptModelSelectionTest {
    @Test
    fun `a model from another agent is not forwarded`() {
        val request =
            PromptRequest(
                text = "hello",
                providerId = ClaudeModels.PROVIDER_ID,
                modelId = "fable",
                variant = "high",
                serviceTier = "priority",
            )

        assertEquals(
            ForwardedModel(null, null, null),
            request.forwardedModel(CodexModels.PROVIDER_ID),
        )
        assertEquals(
            ForwardedModel(null, null, null),
            request.forwardedModel(AntigravityModels.PROVIDER_ID),
        )
    }

    @Test
    fun `a model from the target's own provider is forwarded`() {
        val request =
            PromptRequest(
                text = "hello",
                providerId = CodexModels.PROVIDER_ID,
                modelId = "gpt-5.2-codex",
                variant = "high",
                serviceTier = "priority",
            )

        assertEquals(
            ForwardedModel("gpt-5.2-codex", "high", "priority"),
            request.forwardedModel(CodexModels.PROVIDER_ID),
        )
    }

    @Test
    fun `a request with no provider may use the target's remembered model`() {
        val request = PromptRequest(text = "hello")

        assertEquals(
            ForwardedModel("remembered", "medium", null),
            request.forwardedModel(AntigravityModels.PROVIDER_ID, rememberedModel = "remembered", rememberedVariant = "medium"),
        )
    }

    @Test
    fun `a mismatched provider leaves the chat on its remembered model`() {
        val request =
            PromptRequest(
                text = "hello",
                providerId = CodexModels.PROVIDER_ID,
                modelId = "gpt-5.2-codex",
                variant = "high",
                serviceTier = "priority",
            )

        assertEquals(
            ForwardedModel("sonnet", "low", null),
            request.forwardedModel(
                ClaudeModels.PROVIDER_ID,
                rememberedModel = "sonnet",
                rememberedVariant = "low",
            ),
        )
    }

    /** A schedule written by an agent may name Claude's models by their maker. */
    @Test
    fun `an alias of the target's provider is forwarded`() {
        val request = PromptRequest(text = "hello", providerId = "anthropic", modelId = "opus")

        assertEquals(
            ForwardedModel("opus", null, null),
            request.forwardedModel(ClaudeModels.PROVIDER_ID, providerAliases = setOf("anthropic")),
        )
    }
}
