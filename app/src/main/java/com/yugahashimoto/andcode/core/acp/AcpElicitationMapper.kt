package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.core.api.QuestionOption
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

data class AcpElicitationField(
    val key: String,
    val otherKey: String? = null,
    val isArray: Boolean = false,
    val titleToConst: Map<String, String> = emptyMap(),
)

data class ParsedAcpElicitation(
    val requestId: JsonPrimitive,
    val acpSessionId: String,
    val questionRequest: QuestionRequest,
    val fields: List<AcpElicitationField>,
)

/**
 * Translates ACP `elicitation/create` form schemas to/from AndCode's [QuestionRequest] UI model
 * and resolves `session/request_permission` option lists against [PermissionResponse].
 */
object AcpElicitationMapper {
    fun requestKey(requestId: JsonPrimitive): String = if (requestId.isString) "s:${requestId.content}" else requestId.content

    fun parseElicitation(
        requestId: JsonPrimitive,
        params: JsonObject?,
        sessionIdOverride: String? = null,
    ): ParsedAcpElicitation? {
        val acpSessionId = params?.string("sessionId")
        val properties = (params?.get("requestedSchema") as? JsonObject)?.get("properties") as? JsonObject
        if (acpSessionId == null || properties == null) return null
        val fallbackMessage = params.string("message").orEmpty()
        val otherKeys = properties.keys.filter { it.endsWith(OTHER_SUFFIX) }.toSet()

        val prompts = mutableListOf<QuestionPrompt>()
        val fields = mutableListOf<AcpElicitationField>()
        properties.entries.forEach { (key, value) ->
            if (key in otherKeys && key.removeSuffix(OTHER_SUFFIX) in properties) return@forEach
            val prop = value as? JsonObject ?: return@forEach
            val otherKey = "$key$OTHER_SUFFIX".takeIf { it in properties }
            val parsed = parseField(key, prop, otherKey, fallbackMessage)
            prompts += parsed.first
            fields += parsed.second
        }
        if (prompts.isEmpty()) return null

        val id = requestKey(requestId)
        val request =
            QuestionRequest(
                id = id,
                sessionId = sessionIdOverride ?: acpSessionId,
                questions = prompts,
            )
        return ParsedAcpElicitation(
            requestId = requestId,
            acpSessionId = acpSessionId,
            questionRequest = request,
            fields = fields,
        )
    }

    fun buildResponseContent(
        fields: List<AcpElicitationField>,
        answers: List<List<String>>,
    ): JsonObject =
        buildJsonObject {
            fields.forEachIndexed { index, field ->
                val selected = answers.getOrNull(index).orEmpty().map(String::trim).filter(String::isNotEmpty)
                if (selected.isEmpty()) return@forEachIndexed
                if (field.isArray) {
                    writeArrayAnswer(field, selected)
                } else {
                    writeScalarAnswer(field, selected.first())
                }
            }
        }

    private const val KIND_ALLOW_ONCE = "allow_once"
    private const val KIND_ALLOW_ALWAYS = "allow_always"
    private const val KIND_REJECT_ONCE = "reject_once"
    private const val KIND_REJECT_ALWAYS = "reject_always"

    fun parsePermissionOptions(params: JsonObject?): List<AcpPermissionOption> {
        val array = params?.get("options") as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val optionId = obj.string("optionId") ?: return@mapNotNull null
            AcpPermissionOption(
                optionId = optionId,
                name = obj.string("name") ?: optionId,
                kind = obj.string("kind") ?: KIND_ALLOW_ONCE,
            )
        }
    }

    /**
     * Picks the best ACP permission `optionId` for [response] / [remember], or null to cancel.
     */
    fun selectPermissionOptionId(
        options: List<AcpPermissionOption>,
        response: PermissionResponse,
        remember: Boolean,
    ): String? {
        if (options.isEmpty()) return null
        val preferredKinds =
            when {
                response == PermissionResponse.REJECT && remember -> listOf(KIND_REJECT_ALWAYS, KIND_REJECT_ONCE)
                response == PermissionResponse.REJECT -> listOf(KIND_REJECT_ONCE, KIND_REJECT_ALWAYS)
                response == PermissionResponse.ALWAYS || remember -> listOf(KIND_ALLOW_ALWAYS, KIND_ALLOW_ONCE)
                else -> listOf(KIND_ALLOW_ONCE, KIND_ALLOW_ALWAYS)
            }
        for (kind in preferredKinds) {
            options.firstOrNull { it.kind.equals(kind, ignoreCase = true) }?.let { return it.optionId }
        }
        return null
    }

    private fun parseField(
        key: String,
        prop: JsonObject,
        otherKey: String?,
        fallbackMessage: String,
    ): Pair<QuestionPrompt, AcpElicitationField> {
        val type = prop.string("type") ?: "string"
        val isArray = type == "array"
        val title = prop.string("title")?.takeIf { it.isNotBlank() } ?: prop.string("description") ?: fallbackMessage.ifBlank { key }
        val entries = extractChoices(prop, isArray)
        val titleToConst = entries.associate { it.title to it.constValue }
        val options = entries.map { QuestionOption(label = it.title, description = it.description) }
        val prompt =
            QuestionPrompt(
                question = title,
                header = key.uppercase(),
                options = options,
                multiple = isArray,
                custom = otherKey != null || options.isEmpty(),
            )
        val field =
            AcpElicitationField(
                key = key,
                otherKey = otherKey,
                isArray = isArray,
                titleToConst = titleToConst,
            )
        return prompt to field
    }

    private fun extractChoices(
        prop: JsonObject,
        isArray: Boolean,
    ): List<ChoiceEntry> {
        val choiceArray =
            if (isArray) {
                val items = prop["items"] as? JsonObject
                (items?.get("anyOf") as? JsonArray)
                    ?: (items?.get("oneOf") as? JsonArray)
                    ?: (items?.get("enum") as? JsonArray)
            } else {
                (prop["oneOf"] as? JsonArray)
                    ?: (prop["anyOf"] as? JsonArray)
                    ?: (prop["enum"] as? JsonArray)
            } ?: return emptyList()
        return choiceArray.mapNotNull { element ->
            when (element) {
                is JsonObject -> {
                    val constVal = element.string("const") ?: return@mapNotNull null
                    val label = element.string("title") ?: constVal
                    ChoiceEntry(constVal, label, element.string("description"))
                }
                is JsonPrimitive ->
                    element.contentOrNull?.let { ChoiceEntry(it, it, null) }
                else -> null
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.writeArrayAnswer(
        field: AcpElicitationField,
        selected: List<String>,
    ) {
        if (field.titleToConst.isEmpty()) {
            put(field.key, buildJsonArray { selected.forEach { add(JsonPrimitive(it)) } })
            return
        }
        val matched = mutableListOf<String>()
        val custom = mutableListOf<String>()
        selected.forEach { value ->
            val mapped = field.titleToConst[value]
            if (mapped != null) matched += mapped else custom += value
        }
        if (matched.isNotEmpty()) {
            put(field.key, buildJsonArray { matched.forEach { add(JsonPrimitive(it)) } })
        }
        if (custom.isNotEmpty() && field.otherKey != null) {
            put(field.otherKey, custom.joinToString(", "))
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.writeScalarAnswer(
        field: AcpElicitationField,
        value: String,
    ) {
        val mapped = field.titleToConst[value]
        when {
            mapped != null -> put(field.key, mapped)
            field.otherKey != null -> put(field.otherKey, value)
            else -> put(field.key, value)
        }
    }

    private data class ChoiceEntry(
        val constValue: String,
        val title: String,
        val description: String?,
    )

    private const val OTHER_SUFFIX = "_other"
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
