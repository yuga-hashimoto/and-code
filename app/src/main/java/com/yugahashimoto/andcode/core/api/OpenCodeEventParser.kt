package com.yugahashimoto.andcode.core.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OpenCodeEventParser(
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        },
) {
    fun parse(raw: String): OpenCodeEvent {
        val envelope =
            runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: return OpenCodeEvent.Unknown("invalid", raw)
        // `/global/event` wraps each instance event as {directory, project, workspace, payload};
        // the per-instance `/event` stream emits the event object directly.
        val root = envelope["payload"] as? JsonObject ?: envelope
        val type = (root["type"] as? JsonPrimitive)?.content ?: return OpenCodeEvent.Unknown("missing-type", raw)
        val properties = root["properties"] as? JsonObject ?: JsonObject(emptyMap())

        return runCatching {
            when (type) {
                "server.connected" -> OpenCodeEvent.ServerConnected
                "message.updated" -> {
                    val info =
                        json.decodeFromJsonElement(
                            OpenCodeMessageInfo.serializer(),
                            properties["info"]!!.jsonObject,
                        )
                    OpenCodeEvent.MessageUpdated(info)
                }
                "message.part.updated" -> {
                    val part = json.decodeFromJsonElement(OpenCodePart.serializer(), properties["part"]!!.jsonObject)
                    OpenCodeEvent.MessagePartUpdated(part)
                }
                "message.part.delta" ->
                    OpenCodeEvent.MessagePartDelta(
                        sessionId = properties["sessionID"]!!.jsonPrimitive.content,
                        messageId = properties["messageID"]!!.jsonPrimitive.content,
                        partId = properties["partID"]!!.jsonPrimitive.content,
                        field = properties["field"]!!.jsonPrimitive.content,
                        delta = properties["delta"]!!.jsonPrimitive.content,
                    )
                "permission.asked" -> parsePermissionAsked(properties)
                "question.asked" -> parseQuestionAsked(envelope, properties)
                "permission.replied" ->
                    OpenCodeEvent.PermissionReplied(
                        sessionId = properties["sessionID"]!!.jsonPrimitive.content,
                        requestId = properties["requestID"]!!.jsonPrimitive.content,
                    )
                "question.replied", "question.rejected" -> parseQuestionReplied(properties)
                "session.idle" -> OpenCodeEvent.SessionIdle(properties["sessionID"]!!.jsonPrimitive.content)
                "session.created" -> {
                    val session =
                        json.decodeFromJsonElement(
                            OpenCodeSession.serializer(),
                            properties["info"]!!.jsonObject,
                        )
                    OpenCodeEvent.SessionCreated(session)
                }
                "session.updated" -> {
                    val session =
                        json.decodeFromJsonElement(
                            OpenCodeSession.serializer(),
                            properties["info"]!!.jsonObject,
                        )
                    OpenCodeEvent.SessionUpdated(session)
                }
                "session.status" -> parseSessionStatus(properties)
                "session.error" -> parseSessionError(properties)
                else -> OpenCodeEvent.Unknown(type, raw)
            }
        }.getOrElse { OpenCodeEvent.Unknown(type, raw) }
    }

    private fun parseSessionStatus(properties: JsonObject): OpenCodeEvent.SessionStatusChanged {
        val status = properties["status"]!!.jsonObject
        val statusType = status["type"]!!.jsonPrimitive.content
        return OpenCodeEvent.SessionStatusChanged(
            sessionId = properties["sessionID"]!!.jsonPrimitive.content,
            status = statusType,
            retry = if (statusType == "retry") parseRetry(status) else null,
        )
    }

    private fun parseSessionError(properties: JsonObject): OpenCodeEvent.SessionError {
        val errorObject = properties["error"] as? JsonObject
        return OpenCodeEvent.SessionError(
            sessionId = (properties["sessionID"] as? JsonPrimitive)?.content,
            message = describeError(properties["error"]),
            name = (errorObject?.get("name") as? JsonPrimitive)?.content,
        )
    }

    /**
     * `{"type":"retry","attempt":3,"message":"...","next":<epoch millis>}`. A retry status missing
     * its details is still a retry, so the fields fall back rather than the whole event being lost
     * to [OpenCodeEvent.Unknown]. `next` is not kept: a countdown rendered from it would sit stale
     * between events.
     */
    private fun parseRetry(status: JsonObject): RunRetry =
        RunRetry(
            attempt = (status["attempt"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(1) ?: 1,
            message = (status["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
        )

    /**
     * OpenCode reports session failures as a named error object, e.g.
     * `{"name":"ProviderAuthError","data":{"message":"..."}}`. Prefer the human-readable message
     * over dumping the raw JSON into the chat.
     */
    private fun describeError(element: kotlinx.serialization.json.JsonElement?): String? {
        if (element == null) return null
        (element as? JsonPrimitive)?.let { return it.content }
        val error = element as? JsonObject ?: return element.toString()
        val message =
            ((error["data"] as? JsonObject)?.get("message") as? JsonPrimitive)
                ?.content
                ?.takeIf { it.isNotBlank() }
        val name = (error["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        return when {
            message != null && name != null -> "$name: $message"
            message != null -> message
            name != null -> name
            else -> error.toString()
        }
    }

    private fun parseQuestionPrompt(element: kotlinx.serialization.json.JsonElement): QuestionPrompt? =
        when {
            element is JsonPrimitive && element.isString -> QuestionPrompt(question = element.content)
            element is JsonObject -> {
                val prompt = element
                val question = (prompt["question"] as? JsonPrimitive)?.content
                question?.let {
                    QuestionPrompt(
                        question = it,
                        header = (prompt["header"] as? JsonPrimitive)?.content,
                        options =
                            (prompt["options"] as? JsonArray)
                                ?.mapNotNull { option -> parseQuestionOption(option) }
                                .orEmpty(),
                        placeholder = (prompt["placeholder"] as? JsonPrimitive)?.content,
                        // Both flags belong to the individual prompt, not to the request.
                        multiple = (prompt["multiple"] as? JsonPrimitive)?.booleanOrNull ?: false,
                        custom = (prompt["custom"] as? JsonPrimitive)?.booleanOrNull ?: true,
                    )
                }
            }
            else -> null
        }

    private fun parsePermissionAsked(properties: JsonObject): OpenCodeEvent.PermissionAsked =
        OpenCodeEvent.PermissionAsked(
            PermissionRequest(
                id = properties["id"]!!.jsonPrimitive.content,
                sessionId = properties["sessionID"]!!.jsonPrimitive.content,
                permission = properties["permission"]!!.jsonPrimitive.content,
                patterns =
                    (properties["patterns"] as? JsonArray)
                        ?.mapNotNull { element -> (element as? JsonPrimitive)?.content }
                        .orEmpty(),
                metadata =
                    (properties["metadata"] as? JsonObject)
                        ?.entries
                        ?.associate { (key, value) -> key to value }
                        .orEmpty(),
            ),
        )

    private fun parseQuestionAsked(
        envelope: JsonObject,
        properties: JsonObject,
    ): OpenCodeEvent.QuestionAsked {
        val questions =
            (properties["questions"] as? JsonArray)
                ?.mapNotNull { element -> parseQuestionPrompt(element) }
                .orEmpty()
        require(questions.isNotEmpty()) { "question.asked requires at least one valid prompt" }
        return OpenCodeEvent.QuestionAsked(
            QuestionRequest(
                id = properties["id"]!!.jsonPrimitive.content,
                sessionId = properties["sessionID"]!!.jsonPrimitive.content,
                questions = questions,
                // Only `/global/event` carries the workspace, and answering needs it.
                directory = (envelope["directory"] as? JsonPrimitive)?.content,
            ),
        )
    }

    private fun parseQuestionReplied(properties: JsonObject): OpenCodeEvent.QuestionReplied {
        val sessionId =
            requireNotNull(properties["sessionID"]) { "question reply missing sessionID" }
                .jsonPrimitive.content
        val requestId =
            requireNotNull(properties["requestID"] ?: properties["id"]) {
                "question reply missing requestID"
            }.jsonPrimitive.content
        return OpenCodeEvent.QuestionReplied(
            sessionId = sessionId,
            requestId = requestId,
        )
    }

    private fun parseQuestionOption(element: kotlinx.serialization.json.JsonElement): QuestionOption? =
        when {
            element is JsonPrimitive && element.isString -> QuestionOption(label = element.content)
            element is JsonObject -> {
                val option = element
                val label = (option["label"] as? JsonPrimitive)?.content
                label?.let {
                    QuestionOption(
                        label = it,
                        description = (option["description"] as? JsonPrimitive)?.content,
                    )
                }
            }
            else -> null
        }
}
