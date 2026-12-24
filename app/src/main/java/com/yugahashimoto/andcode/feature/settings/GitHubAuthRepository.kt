package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.UnknownHostException

/** Attempts before [retryOnUnknownHost] gives up and lets the [UnknownHostException] through. */
private const val DNS_RETRY_ATTEMPTS = 3
private const val DNS_RETRY_DELAY_MS = 800L

/**
 * Returns [raw] trimmed if it is safe to place in an HTTP `Authorization: Bearer` header, or null
 * otherwise.
 *
 * OkHttp rejects control characters and non-ASCII bytes in header values with an
 * [IllegalArgumentException] whose message quotes the raw header value — which would leak a pasted
 * personal access token into the error banner (#860).
 */
internal fun normalizeGitHubToken(raw: String?): String? =
    raw?.trim()?.takeIf { token -> token.isNotEmpty() && token.all { it in '\u0021'..'\u007e' } }

/** Builds an authenticated GitHub API request, or returns null if [accessToken] is missing or invalid. */
internal fun buildGitHubBearerRequest(
    url: String,
    accessToken: String?,
): Request? {
    val normalized = normalizeGitHubToken(accessToken) ?: return null
    return Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $normalized")
        .header("Accept", "application/vnd.github+json")
        .build()
}

/**
 * Retries [block] when it fails with [UnknownHostException] - a transient DNS resolution blip.
 *
 * Confirmed on a real device: connecting GitHub failed with "Unable to resolve host github.com:
 * No address associated with hostname" on the first attempt, then succeeded moments later with no
 * other change - a DNS lookup that failed once but would have worked if retried. Without this, a
 * user had to notice the failure and tap "Connect" again themselves; this absorbs that blip
 * automatically instead. Retrying is only safe for this specific exception: an HTTP error (checked
 * separately via `response.isSuccessful`) or any other failure is a real problem and must not be
 * retried.
 */
internal suspend fun <T> retryOnUnknownHost(
    attempts: Int = DNS_RETRY_ATTEMPTS,
    delayMillis: Long = DNS_RETRY_DELAY_MS,
    block: () -> T,
): T {
    repeat(attempts - 1) {
        try {
            return block()
        } catch (_: UnknownHostException) {
            delay(delayMillis)
        }
    }
    return block()
}

@Serializable
data class GitHubDeviceCode(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("interval") val intervalSeconds: Long = 5L,
    @SerialName("expires_in") val expiresInSeconds: Long = 900L,
)

@Serializable
data class GitHubAccount(val login: String, val name: String? = null)

@Serializable
data class GitHubRepo(
    val name: String,
    @SerialName("full_name") val fullName: String,
    @SerialName("clone_url") val cloneUrl: String,
    @SerialName("private") val isPrivate: Boolean = false,
    @SerialName("updated_at") val updatedAt: String? = null,
)

class GitHubAuthRepository(
    private val settings: SecureSettingsRepository,
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        },
    private val clientId: String,
) {
    val isConfigured: Boolean get() = clientId.isNotBlank()
    val token: String? get() = settings.githubToken
    val accountLogin: String? get() = settings.githubLogin

    suspend fun requestDeviceCode(): GitHubDeviceCode =
        withContext(Dispatchers.IO) {
            require(isConfigured) { "GitHub client ID is not configured" }
            // repo: git push, PR creation, private repos. workflow: push/modify .github/workflows.
            // read:org: org repo visibility. gist: log/output sharing. notifications: PR updates.
            val body =
                FormBody.Builder().add(
                    "client_id",
                    clientId,
                ).add("scope", "read:user read:org repo workflow gist notifications").build()
            executeJson("https://github.com/login/device/code", body)
        }

    suspend fun pollToken(
        deviceCode: String,
        intervalSeconds: Long,
        expiresInSeconds: Long,
    ): String =
        withContext(Dispatchers.IO) {
            require(isConfigured) { "GitHub client ID is not configured" }
            val body =
                FormBody.Builder()
                    .add("client_id", clientId)
                    .add("device_code", deviceCode)
                    .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                    .build()
            var delaySeconds = intervalSeconds.coerceAtLeast(1L)
            val deadline = System.currentTimeMillis() + expiresInSeconds.coerceAtLeast(1L) * 1000L
            while (System.currentTimeMillis() < deadline) {
                val request =
                    Request.Builder().url(
                        "https://github.com/login/oauth/access_token",
                    ).post(body).header("Accept", "application/json").build()
                val responseBody =
                    retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                        check(response.isSuccessful) { "GitHub request failed: ${response.code}" }
                        response.body?.string().orEmpty()
                    }
                val responseJson = json.parseToJsonElement(responseBody).jsonObject
                val accessToken = responseJson["access_token"]?.jsonPrimitive?.content
                if (!accessToken.isNullOrBlank()) {
                    return@withContext accessToken
                }
                when (responseJson["error"]?.jsonPrimitive?.content) {
                    null, "authorization_pending" -> Unit
                    "slow_down" -> delaySeconds += 5L
                    "access_denied" -> error("GitHub authorization was denied")
                    "expired_token" -> error("GitHub authorization expired")
                    else -> error("GitHub authorization failed")
                }
                delaySeconds =
                    (responseJson["interval"]?.jsonPrimitive?.content?.toLongOrNull() ?: delaySeconds)
                        .coerceAtLeast(1L)
                delay(delaySeconds * 1000L)
            }
            error("GitHub authorization timed out")
        }

    suspend fun refreshAccount(accessToken: String? = token): GitHubAccount? =
        withContext(Dispatchers.IO) {
            val request = buildGitHubBearerRequest("https://api.github.com/user", accessToken) ?: return@withContext null
            retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) return@withContext null
                val account = json.decodeFromString<GitHubAccount>(response.body?.string().orEmpty())
                settings.githubLogin = account.login
                account
            }
        }

    suspend fun listRepos(): List<GitHubRepo> =
        withContext(Dispatchers.IO) {
            val request =
                buildGitHubBearerRequest(
                    "https://api.github.com/user/repos?sort=updated&per_page=100&affiliation=owner,collaborator,organization_member",
                    token,
                ) ?: return@withContext emptyList()
            retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                json.decodeFromString<List<GitHubRepo>>(response.body?.string().orEmpty())
            }
        }

    fun saveToken(value: String) {
        val normalized = normalizeGitHubToken(value)
        if (normalized != settings.githubToken) invalidateStarVerification()
        settings.githubToken = normalized
    }

    fun disconnect() {
        settings.githubToken = null
        settings.githubLogin = null
        invalidateStarVerification()
    }

    private fun invalidateStarVerification() {
        settings.githubStarredCache = null
        settings.githubStarStatusCheckedAt = 0L
    }

    private suspend inline fun <reified T> executeJson(
        url: String,
        body: FormBody,
    ): T {
        val request = Request.Builder().url(url).post(body).header("Accept", "application/json").build()
        retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
            check(response.isSuccessful) { "GitHub request failed: ${response.code}" }
            return json.decodeFromString<T>(response.body?.string().orEmpty())
        }
    }
}
