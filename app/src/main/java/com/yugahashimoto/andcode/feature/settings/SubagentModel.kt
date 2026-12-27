package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.putJsonObject

/** A model the sub-agents can run on, as `provider/model`. */
data class SubagentModelChoice(
    val id: String,
    val label: String,
)

/** Reads and sets the model OpenCode's own sub-agents run on (#929). */
interface SubagentModelStore {
    /** The model the sub-agents are set to, or null when they run on the chat's model. */
    suspend fun current(): String?

    suspend fun choices(): List<SubagentModelChoice>

    /** Null sets them back to the chat's model. */
    suspend fun set(model: String?)
}

/**
 * OpenCode's built-in sub-agents take the model of the chat that starts them unless the config names
 * one for them, so the model is written into each one's entry in the config.
 */
internal object SubagentModelConfig {
    val AGENTS = listOf("general", "explore")

    fun current(config: JsonElement): String? {
        val agents = (config as? JsonObject)?.get("agent") as? JsonObject ?: return null
        val general = agents[AGENTS.first()] as? JsonObject ?: return null
        return (general["model"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
    }

    fun patch(model: String?): JsonObject =
        buildJsonObject {
            putJsonObject("agent") {
                AGENTS.forEach { agent ->
                    putJsonObject(agent) { put("model", model?.let(::JsonPrimitive) ?: JsonNull) }
                }
            }
        }

    /** The models of the providers that are signed in, by provider and then by name. */
    fun choices(catalog: ProviderCatalog): List<SubagentModelChoice> =
        catalog.all
            .filter { it.id in catalog.connected }
            .sortedBy { it.name.lowercase() }
            .flatMap { provider ->
                provider.models.values
                    // As in the chat's own model picker.
                    .filter { it.status != "deprecated" }
                    .sortedBy { it.name.lowercase() }
                    .map { model -> SubagentModelChoice("${provider.id}/${model.id}", "${provider.name} · ${model.name}") }
            }
}

/** The label of [model] among [choices], or the bare id when the list is not loaded or no longer has it. */
internal fun subagentModelLabel(
    model: String?,
    choices: List<SubagentModelChoice>?,
): String? = model?.let { id -> choices?.firstOrNull { it.id == id }?.label ?: id }

/** Picks the sub-agents' model: the chat's own, or one of the signed-in providers' models. */
@Composable
internal fun SubagentModelDialog(
    selected: String?,
    choices: List<SubagentModelChoice>?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subagent_model_row)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.subagent_model_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (choices == null) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        item { SubagentModelOption(stringResource(R.string.subagent_model_same), selected == null) { onSelect(null) } }
                        items(choices, key = { it.id }) { choice ->
                            SubagentModelOption(choice.label, selected == choice.id) { onSelect(choice.id) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun SubagentModelOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** What the agent screen does with the sub-agents' model row and its picker. */
data class SubagentModelActions(
    val onOpen: () -> Unit,
    val onSelect: (String?) -> Unit,
    val onDismiss: () -> Unit,
)

/** The sub-agents' model in the on-device OpenCode's config, or null while that agent is not set up. */
internal fun openCodeSubagentModels(registry: RuntimeRegistry): SubagentModelStore? =
    registry.target(LocalAgent.OPEN_CODE.targetId)?.let { target ->
        object : SubagentModelStore {
            override suspend fun current(): String? = SubagentModelConfig.current(target.config())

            override suspend fun choices(): List<SubagentModelChoice> = SubagentModelConfig.choices(target.listProviders())

            override suspend fun set(model: String?) {
                target.updateConfig(SubagentModelConfig.patch(model))
            }
        }
    }
