package com.yugahashimoto.andcode.core.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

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
            val values = answers[i].filter(String::isNotBlank)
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
        val prompt = QuestionPrompt(
            header = schema.text("title") ?: key,
            question = schema.text("description") ?: key,
            options = choices.keys.map { QuestionOption(it) },
            multiple = type == "array",
            custom = choices.isEmpty(),
        )

        fun encode(values: List<String>): JsonElement? {
            if (values.isEmpty() || (choices.isNotEmpty() && values.any { it !in choices })) return null
            if (type == "array") {
                if (!within(values.size.toDouble(), "minItems", "maxItems")) return null
                return JsonArray(values.distinct().map { JsonPrimitive(choices.getValue(it)) })
            }
            val label = values.singleOrNull() ?: return null
            val value = choices[label] ?: label
            return when (type) {
                "boolean" -> value.toBooleanStrictOrNull()?.let { JsonPrimitive(it) }
                "integer" -> value.toLongOrNull()?.takeIf { within(it.toDouble()) }?.let { JsonPrimitive(it) }
                "number" -> value.toDoubleOrNull()?.takeIf { it.isFinite() && within(it) }?.let { JsonPrimitive(it) }
                else -> value.takeIf { within(it.codePointCount(0, it.length).toDouble(), "minLength", "maxLength") }?.let { JsonPrimitive(it) }
            }
        }

        private fun within(value: Double, min: String = "minimum", max: String = "maximum"): Boolean {
            val lower = (schema[min] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY
            val upper = (schema[max] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: Double.POSITIVE_INFINITY
            return value in lower..upper
        }
    }

    companion object {
        fun parse(body: JsonObject): McpElicitation? {
            val server = body.text("serverName") ?: return null
            val message = body.text("message") ?: return null
            val meta = body["_meta"] as? JsonObject
            val details = listOfNotNull(
                meta?.text("connector_name"),
                meta?.text("tool_name"),
                (meta?.get("tool_params_display") ?: meta?.get("tool_params"))?.takeUnless { it == JsonNull }?.toString(),
            ).joinToString("\n").ifBlank { null }
            return when (body.text("mode")) {
                "form" -> McpElicitation(server, message, details, null, fields(body["requestedSchema"] as? JsonObject ?: return null) ?: return null)
                "url" -> McpElicitation(server, message, details, body.text("url") ?: return null, emptyList())
                else -> null
            }
        }

        private fun fields(schema: JsonObject): List<Field>? {
            if (schema.text("type") != "object") return null
            val properties = schema["properties"] as? JsonObject ?: return null
            val required = (schema["required"] as? JsonArray).orEmpty().map { it.stringValue() ?: return null }
            if (!properties.keys.containsAll(required)) return null
            return properties.map { (key, element) ->
                val prop = element as? JsonObject ?: return null
                val choices = when (prop.text("type")) {
                    "boolean" -> mapOf("true" to "true", "false" to "false")
                    "integer", "number" -> emptyMap()
                    "string" -> options(prop, "oneOf") ?: return null
                    "array" -> options(prop["items"] as? JsonObject ?: return null, "anyOf")?.takeIf { it.isNotEmpty() } ?: return null
                    else -> return null
                }
                Field(key, key in required, prop, choices)
            }
        }

        private fun options(schema: JsonObject, key: String): Map<String, String>? {
            val data = schema[key] ?: schema["enum"] ?: return emptyMap()
            val entries = data as? JsonArray ?: return null
            val names = schema["enumNames"] as? JsonArray
            val options = mutableMapOf<String, String>()
            entries.forEachIndexed { index, entry ->
                val obj = entry as? JsonObject
                val value = obj?.text("const") ?: entry.stringValue() ?: return null
                val label = obj?.text("title") ?: names?.getOrNull(index)?.stringValue() ?: value
                if (options.put(label, value) != null) return null
            }
            return options.takeIf { it.isNotEmpty() }
        }
    }
}

private fun JsonElement.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.text(key: String): String? = get(key)?.stringValue()
