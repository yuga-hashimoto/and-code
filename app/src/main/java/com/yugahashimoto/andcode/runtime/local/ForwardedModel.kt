package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.PromptRequest

/**
 * What one target may forward from a [PromptRequest].
 *
 * A stored model belongs to the provider that listed it. The voice assistant and schedules can
 * carry that pair over to whatever runtime handles the next prompt, so a Claude alias such as
 * `fable` used to reach Codex and fail as an unsupported model. When the request names another
 * provider the target ignores that model, its variant and its service tier, and behaves as if no
 * model had been chosen: the chat keeps what it already uses, or the agent's own default.
 * [providerAliases] are other ids that name the target's own models.
 */
internal data class ForwardedModel(
    val modelId: String?,
    val variant: String?,
    val serviceTier: String?,
)

internal fun PromptRequest.forwardedModel(
    targetProviderId: String,
    rememberedModel: String? = null,
    rememberedVariant: String? = null,
    providerAliases: Set<String> = emptySet(),
): ForwardedModel {
    if (providerId != null && providerId != targetProviderId && providerId !in providerAliases) {
        return ForwardedModel(modelId = rememberedModel, variant = rememberedVariant, serviceTier = null)
    }
    return ForwardedModel(
        modelId = modelId ?: rememberedModel,
        variant = variant ?: rememberedVariant,
        serviceTier = serviceTier,
    )
}
