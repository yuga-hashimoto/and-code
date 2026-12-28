package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.data.settings.SessionEffort

internal fun SessionEffort.matches(
    provider: String?,
    model: String?,
): Boolean = providerId == provider && modelId == model

/** A catalogue from another runtime or one still loading cannot invalidate a saved choice. */
internal fun SessionEffort.validated(
    runtimeId: String?,
    catalogue: RuntimeModelCatalogue?,
): SessionEffort {
    if (variant == null || catalogue == null) return this
    if (catalogue.runtimeId != runtimeId || catalogue.isRefreshing) return this
    val model = catalogue.providers.all.firstOrNull { it.id == providerId }?.models?.get(modelId) ?: return this
    // A cold start can supply only an ACP model id until the HTTP catalogue is ready.
    return if (model.variants.isEmpty() || variant in model.variants) this else copy(variant = null)
}

/** [this] with [variant] as the level last picked for the model; a default pick leaves nothing to carry over. */
internal fun Map<Pair<String, String>, String>.withLastUsed(
    providerId: String,
    modelId: String,
    variant: String?,
): Map<Pair<String, String>, String> = if (variant == null) this - (providerId to modelId) else this + ((providerId to modelId) to variant)

/** [this] without the levels a settled catalogue of this runtime says their models no longer offer. */
internal fun Map<Pair<String, String>, String>.offeredBy(
    runtimeId: String?,
    catalogue: RuntimeModelCatalogue,
): Map<Pair<String, String>, String> =
    filter { (key, variant) -> SessionEffort(key.first, key.second, variant).validated(runtimeId, catalogue).variant != null }
