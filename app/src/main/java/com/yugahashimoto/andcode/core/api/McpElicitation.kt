package com.yugahashimoto.andcode.core.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

private const val BOOLEAN_TYPE = "boolean"
private const val ARRAY_TYPE = "array"

enum class McpDecision { ACCEPT, DECLINE, CANCEL }

/** App-server confirmations use an empty object schema. They still require a human decision. */
class McpElicitation private constructor(
    val server: String,
    val message: String,
    val details: String?,
    val url: String?,
    private val fields: List<Field>,
) {
    val questions = fields.map { it.prompt }

    fun isBoolean(index: Int): Boolean = fields[index].type == BOOLEAN_TYPE

    fun required(index: Int): Boolean = fields[index].required

    fun response(
        decision: McpDecision,
        answers: List<List<String>>,
    ): JsonObject? {
        val content = if (decision == McpDecision.ACCEPT && url == null) encode(answers) ?: return null else JsonNull
        return buildJsonObject {
            put("action", JsonPrimitive(decision.name.lowercase()))
            put("content", content)
        }
    }

    private fun encode(answers: List<List<String>>): JsonObject? {
        if (answers.size != fields.size) return null
        val content = mutableMapOf<String, JsonElement>()
        fields.forEachIndexed { i, field ->
            val values = answers[i]
            if (values.isNotEmpty() || field.required) content[field.key] = field.encode(values) ?: return null
        }
        return JsonObject(content)
    }

    private class Field(
        val key: String,
        val required: Boolean,
        val schema: JsonObject,
        val choices: Map<String, String>,
    ) {
        val type = schema.text("type")
        val prompt =
            QuestionPrompt(
                header = schema.text("title") ?: key,
                question = schema.text("description") ?: key,
                options = choices.keys.map { QuestionOption(it) },
                multiple = type == ARRAY_TYPE,
                custom = choices.isEmpty(),
            )

        fun encode(values: List<String>): JsonElement? {
            if (choices.isNotEmpty() && values.any { it !in choices }) return null
            if (type == ARRAY_TYPE) {
                return JsonArray(values.distinct().map { JsonPrimitive(choices.getValue(it)) })
                    .takeIf { within(it.size.toDouble(), "minItems", "maxItems") }
            }
            // A required key can still permit an empty string or an empty selection.
            if (values.isEmpty() && choices.isEmpty()) return encodeScalar("")
            val label = values.singleOrNull() ?: return null
            return encodeScalar(choices[label] ?: label)
        }

        private fun encodeScalar(value: String): JsonPrimitive? =
            when (type) {
                BOOLEAN_TYPE -> value.toBooleanStrictOrNull()?.let { JsonPrimitive(it) }
                "integer" -> value.toLongOrNull()?.takeIf { within(it.toDouble()) }?.let { JsonPrimitive(it) }
                "number" -> value.toDoubleOrNull()?.takeIf { it.isFinite() && within(it) }?.let { JsonPrimitive(it) }
                else ->
                    value.takeIf {
                        within(
                            it.codePointCount(0, it.length).toDouble(),
                            "minLength",
                            "maxLength",
                        )
                    }?.let { JsonPrimitive(it) }
            }

        private fun within(
            value: Double,
            min: String = "minimum",
            max: String = "maximum",
        ): Boolean {
            val lower = (schema[min] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY
            val upper = (schema[max] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: Double.POSITIVE_INFINITY
            return value in lower..upper
        }
    }

    companion object {
        fun parse(body: JsonObject): McpElicitation? =
            try {
                parseRequest(body)
            } catch (_: IllegalArgumentException) {
                // Never drop a malformed field and leave behind a valid-looking approval.
                null
            }

        private fun parseRequest(body: JsonObject): McpElicitation? {
            val server = requireNotNull(body.text("serverName"))
            val message = requireNotNull(body.text("message"))
            val meta = body["_meta"] as? JsonObject
            val details =
                listOfNotNull(
                    meta?.text("connector_name"),
                    meta?.text("tool_name"),
                    listOf(meta?.get("tool_params_display"), meta?.get("tool_params"))
                        .firstOrNull { it != null && it != JsonNull && it != JsonArray(emptyList()) }?.toString(),
                ).joinToString("\n").ifBlank { null }
            return when (body.text("mode")) {
                "form" ->
                    McpElicitation(
                        server,
                        message,
                        details,
                        null,
                        fields(requireNotNull(body["requestedSchema"] as? JsonObject)),
                    )
                "url" -> McpElicitation(server, message, details, requireNotNull(body.text("url")), emptyList())
                else -> null
            }
        }

        private fun fields(schema: JsonObject): List<Field> {
            require(schema.text("type") == "object")
            val properties = requireNotNull(schema["properties"] as? JsonObject)
            val required =
                schema["required"]?.takeUnless {
                    it == JsonNull
                }?.let { requireNotNull(it as? JsonArray) }.orEmpty().map { requireNotNull(it.stringValue()) }
            require(properties.keys.containsAll(required))
            return properties.map { (key, element) ->
                val prop = requireNotNull(element as? JsonObject)
                val choices =
                    when (prop.text("type")) {
                        BOOLEAN_TYPE -> mapOf("true" to "true", "false" to "false")
                        "integer", "number" -> emptyMap()
                        "string" -> options(prop, "oneOf")
                        ARRAY_TYPE -> options(requireNotNull(prop["items"] as? JsonObject), "anyOf").also { require(it.isNotEmpty()) }
                        else -> throw IllegalArgumentException("Unsupported MCP field")
                    }
                Field(key, key in required, prop, choices)
            }
        }

        private fun options(
            schema: JsonObject,
            key: String,
        ): Map<String, String> {
            val data = schema[key] ?: schema["enum"] ?: return emptyMap()
            val entries = requireNotNull(data as? JsonArray)
            val names = schema["enumNames"] as? JsonArray
            val options = mutableMapOf<String, String>()
            entries.forEachIndexed { index, entry ->
                val obj = entry as? JsonObject
                val value = requireNotNull(obj?.text("const") ?: entry.stringValue())
                val label = obj?.text("title") ?: names?.getOrNull(index)?.stringValue() ?: value
                require(options.put(label, value) == null)
            }
            return options.also { require(it.isNotEmpty()) }
        }
    }
}

private fun JsonElement.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.text(key: String): String? = get(key)?.stringValue()
