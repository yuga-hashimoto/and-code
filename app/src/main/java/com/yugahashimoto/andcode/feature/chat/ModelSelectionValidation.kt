package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogState
import com.yugahashimoto.andcode.data.settings.AppPreferences

/** Provider/model pair a chat sends with its next prompt. Nulls mean "let the runtime choose". */
internal data class ModelSelection(
    val providerId: String?,
    val modelId: String?,
)

/**
 * A snapshot of the model catalogue, but only when it can be trusted for one runtime.
 *
 * [runtimeId] and [isRefreshing] are what make ownership explicit: a chat opened while the previous
 * runtime's catalogue is still on screen, or while a refresh is half-written, must not be validated
 * against it. [preferredProviderId]/[preferredModelId] are the saved preference the fallback uses,
 * the same one the composer's preference effect validates.
 */
data class RuntimeModelCatalogue(
    val runtimeId: String,
    val providers: ProviderCatalog,
    val isRefreshing: Boolean,
    val preferredProviderId: String? = null,
    val preferredModelId: String? = null,
    // The picker also knows about local disconnections still present in the server cache.
    val availableProviderIds: Set<String>? = null,
) {
    fun providerUnavailable(providerId: String?): Boolean {
        if (providerId == null) return false
        availableProviderIds?.let { return providerId !in it }
        return providers.all.isNotEmpty() && providers.all.none { it.id == providerId }
    }
}

/**
 * The app's catalogue as a chat may validate against it, or null when it does not belong to the
 * selected runtime.
 *
 * Callers pass the current values of the app's own state holders each time. The chat's ViewModel
 * outlives the screen, so a Compose state captured when it was built would go stale after the
 * screen is recreated.
 */
fun runtimeModelCatalogue(
    catalog: RuntimeCatalogState,
    selectedRuntimeId: String?,
    preferences: AppPreferences,
): RuntimeModelCatalogue? {
    val runtime = catalog.runtime ?: return null
    if (runtime.id != selectedRuntimeId) return null
    return RuntimeModelCatalogue(
        runtimeId = runtime.id,
        providers = catalog.providers,
        isRefreshing = catalog.isRefreshing,
        preferredProviderId = preferences.providerId,
        preferredModelId = preferences.modelId,
    )
}

/**
 * True only when the catalogue positively proves the selection is gone: it lists the provider with
 * at least one model, and that non-empty map does not contain [ModelSelection.modelId].
 *
 * A missing provider, an empty model map, or a blank id is unconfirmed, not missing. An empty map
 * can be a provider whose models are still loading; clearing on it would wipe a valid selection.
 */
internal fun isModelMissingFromCatalogue(
    selection: ModelSelection,
    providers: ProviderCatalog,
): Boolean {
    val providerId = selection.providerId ?: return false
    val modelId = selection.modelId ?: return false
    val provider = providers.all.firstOrNull { it.id == providerId } ?: return false
    return provider.models.isNotEmpty() && !provider.models.containsKey(modelId)
}

/**
 * The selection a chat should use when [catalogue] owns [runtimeId] and the current [selection] is
 * positively missing from it, or null when the selection must be left alone.
 *
 * The replacement mirrors the composer's saved-preference effect: use the saved provider/model only
 * when that provider is connected and lists the model, otherwise clear both and let the runtime
 * choose its default.
 */
internal fun selectionAfterCatalogueValidation(
    selection: ModelSelection,
    runtimeId: String?,
    isOpenCodeRuntime: Boolean,
    catalogue: RuntimeModelCatalogue?,
): ModelSelection? {
    if (!isOpenCodeRuntime || runtimeId == null) return null
    if (catalogue == null || catalogue.runtimeId != runtimeId || catalogue.isRefreshing) return null
    val removed = catalogue.providerUnavailable(selection.providerId)
    if (!removed && !isModelMissingFromCatalogue(selection, catalogue.providers)) return null
    return savedPreferenceSelection(catalogue)
}

private fun savedPreferenceSelection(catalogue: RuntimeModelCatalogue): ModelSelection {
    val preferredProviderId = catalogue.preferredProviderId
    val preferredModelId = catalogue.preferredModelId
    if (preferredProviderId == null || preferredModelId == null || catalogue.providerUnavailable(preferredProviderId)) {
        return ModelSelection(null, null)
    }
    val provider =
        catalogue.providers.all.firstOrNull {
            it.id == preferredProviderId && it.id in catalogue.providers.connected
        }
    return if (provider?.models?.containsKey(preferredModelId) == true) {
        ModelSelection(preferredProviderId, preferredModelId)
    } else {
        ModelSelection(null, null)
    }
}
