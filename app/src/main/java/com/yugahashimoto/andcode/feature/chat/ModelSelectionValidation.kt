package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogState
import com.yugahashimoto.andcode.data.settings.AppPreferences
import com.yugahashimoto.andcode.runtime.LocalAgent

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
    // A successful local disconnect can precede the server catalogue update.
    val disconnectedProviderIds: Set<String> = emptySet(),
)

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
    agent: LocalAgent?,
    catalogue: RuntimeModelCatalogue?,
): ModelSelection? {
    if (catalogue == null || catalogue.runtimeId != runtimeId) return null
    // A remote target has no local agent and speaks OpenCode.
    val openCode = agent == null || agent == LocalAgent.OPEN_CODE
    if (openCode && selection.providerId in catalogue.disconnectedProviderIds) return ModelSelection(null, null)
    if (catalogue.isRefreshing) return null
    val providers = catalogue.providers
    val missing = isModelMissingFromCatalogue(selection, providers)
    val removed = selection.providerId != null && providers.connected.isNotEmpty() && selection.providerId !in providers.connected
    val replace =
        when {
            openCode -> missing || removed
            // Codex can also list models while signed out. Only a connected model list is conclusive.
            agent == LocalAgent.CODEX -> missing && selection.providerId in providers.connected
            else -> false
        }
    return if (replace) savedPreferenceSelection(catalogue) else null
}

private fun savedPreferenceSelection(catalogue: RuntimeModelCatalogue): ModelSelection {
    val preferredProviderId = catalogue.preferredProviderId
    val preferredModelId = catalogue.preferredModelId
    if (preferredProviderId == null || preferredModelId == null || preferredProviderId in catalogue.disconnectedProviderIds) {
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
