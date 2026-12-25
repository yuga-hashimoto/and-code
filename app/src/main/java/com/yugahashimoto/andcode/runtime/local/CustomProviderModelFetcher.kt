package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/**
 * Lists the model ids an OpenAI-compatible endpoint serves, via its `GET <baseURL>/models`.
 *
 * Typing every model id of a custom provider by hand is error-prone, and gateways that proxy many
 * vendors expose dozens of them. The response shape is OpenAI's `{"data":[{"id":"..."}]}`; a bare
 * array and a `models` field are accepted too, since several self-hosted servers answer that way.
 */
class CustomProviderModelFetcher(
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
) {
    init {
        require(maxResponseBytes > 0L) { "maxResponseBytes must be positive" }
    }

    suspend fun fetch(
        baseUrl: String,
        apiKey: String?,
    ): List<String> =
        withContext(Dispatchers.IO) {
            val url = modelsUrl(baseUrl)
            val normalizedKey =
                apiKey?.trim()?.takeIf(String::isNotEmpty)?.also { key ->
                    require(key.all { it in '\u0021'..'\u007e' }) { "API key contains unsupported characters" }
                }
            val request =
                Request.Builder()
                    .url(url)
                    .cacheControl(NO_STORE_NO_CACHE)
                    .header("Accept", "application/json")
                    .apply {
                        normalizedKey?.let { header("Authorization", "Bearer $it") }
                    }
                    .get()
                    .build()
            client.newCall(request).await().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code} from $url" }
                chatModelIds(parseModelIds(readBoundedUtf8(response, maxResponseBytes), json))
            }
        }

    companion object {
        internal const val DEFAULT_MAX_RESPONSE_BYTES = 4L * 1024L * 1024L
        private val NO_STORE_NO_CACHE = CacheControl.Builder().noStore().noCache().build()

        /** `<baseURL>/models`, tolerating a trailing slash; fails on anything that is not an http(s) URL. */
        fun modelsUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            requireNotNull(trimmed.toHttpUrlOrNull()) { "Invalid base URL: $baseUrl" }
            return "$trimmed/models"
        }

        internal fun readBoundedUtf8(
            response: Response,
            maxBytes: Long,
        ): String {
            require(maxBytes > 0L) { "maxBytes must be positive" }
            val body = response.body ?: return ""
            val declared = body.contentLength()
            check(declared == -1L || declared <= maxBytes) { responseTooLargeMessage(maxBytes) }
            val source = body.source()
            val buffer = Buffer()
            try {
                var total = 0L
                while (true) {
                    val toRead = minOf(maxBytes - total, Long.MAX_VALUE - 1L) + 1L
                    val read = source.read(buffer, toRead)
                    if (read == -1L) break
                    total += read
                    check(total <= maxBytes) { responseTooLargeMessage(maxBytes) }
                }
                return buffer.readUtf8()
            } finally {
                buffer.clear()
            }
        }

        private fun responseTooLargeMessage(maxBytes: Long): String = "Model list response exceeds $maxBytes bytes"

        fun parseModelIds(
            body: String,
            json: Json = Json { ignoreUnknownKeys = true },
        ): List<String> {
            val root =
                runCatching { json.parseToJsonElement(body) }
                    .getOrElse { throw IllegalStateException("Response is not JSON", it) }
            val entries: JsonArray =
                when (root) {
                    is JsonArray -> root
                    is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: JsonArray(emptyList())
                    else -> throw IllegalStateException("Expected a model list object or array")
                }
            return entries
                .mapNotNull(::modelId)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .sorted()
        }

        /**
         * Kinds of model a chat cannot use, matched as a whole segment of the id (#821). A server
         * such as LocalAI lists every model it hosts under `/models`, embeddings and speech too,
         * and choosing one of those in the chat only fails.
         */
        private val nonChatModel =
            Regex(
                """(^|[-_./:])(embed|embeds|embedding|embeddings|rerank|reranker|whisper|tts|transcribe|moderation|dall-e)([-_./:]|$)""",
                RegexOption.IGNORE_CASE,
            )

        /**
         * Drops the ids that are plainly not chat models. If that would leave nothing, the list is
         * kept whole: a server whose ids all look that way is better shown than reported empty.
         */
        fun chatModelIds(ids: List<String>): List<String> {
            val chat = ids.filterNot { nonChatModel.containsMatchIn(it) }
            return chat.ifEmpty { ids }
        }

        private fun modelId(entry: JsonElement): String? =
            when (entry) {
                is JsonPrimitive -> entry.contentOrNull
                is JsonObject -> (entry["id"] as? JsonPrimitive)?.contentOrNull ?: (entry["name"] as? JsonPrimitive)?.contentOrNull
                else -> null
            }
    }
}
