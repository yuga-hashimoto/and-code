package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

data class LocalRuntimeReleaseAsset(
    val name: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
) {
    val requiredFreeBytes: Long
        get() = sizeBytes * SPACE_MULTIPLIER + UPDATE_SAFETY_BYTES

    companion object {
        private const val SPACE_MULTIPLIER = 4L
        private const val UPDATE_SAFETY_BYTES = 64L * 1024L * 1024L
    }
}

data class LocalRuntimeRelease(
    val version: String,
    val releaseNotes: String,
    val asset: LocalRuntimeReleaseAsset,
)

sealed interface LocalRuntimeUpdateCheck {
    val currentVersion: String

    data class UpToDate(
        override val currentVersion: String,
        val latestVersion: String,
    ) : LocalRuntimeUpdateCheck

    data class Available(
        override val currentVersion: String,
        val release: LocalRuntimeRelease,
    ) : LocalRuntimeUpdateCheck
}

class LocalRuntimeReleaseClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val endpoint: HttpUrl = OFFICIAL_RELEASE_ENDPOINT.toHttpUrl(),
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        },
    private val maxReleaseNotesCharacters: Int = 12_000,
    private val tokenProvider: () -> String? = { null },
) {
    init {
        require(endpoint.isHttps || endpoint.host in LOOPBACK_HOSTS) {
            "OpenCode release API must use HTTPS"
        }
        require(maxReleaseNotesCharacters >= 0) { "Release note limit must not be negative" }
    }

    suspend fun check(
        currentVersion: String,
        abi: String,
    ): LocalRuntimeUpdateCheck =
        withContext(Dispatchers.IO) {
            val assetName =
                requireNotNull(ASSET_NAME_BY_ABI[abi]) {
                    "Unsupported Android ABI for OpenCode updates: $abi"
                }
            val normalizedCurrent = normalizeRuntimeVersion(currentVersion)
            // GitHub allows 60 anonymous API calls an hour per IP, which a shared carrier IP
            // often has used up, so send the user's GitHub token when they saved one.
            val token = tokenProvider()?.trim()?.takeIf { it.isNotEmpty() && sendsTokenTo(endpoint) }
            // A revoked or expired token must not break a check that works anonymously.
            val releaseDto =
                fetchRelease(token)
                    ?: fetchRelease(null)
                    ?: error("OpenCode release check failed with HTTP 401")
            val latestVersion = normalizeRuntimeVersion(releaseDto.tagName)
            val assetDto =
                requireNotNull(releaseDto.assets.firstOrNull { it.name == assetName }) {
                    "OpenCode release $latestVersion does not contain $assetName"
                }
            val digest = assetDto.digest
            require(digest != null && SHA256_DIGEST.matches(digest)) {
                "OpenCode release asset is missing a valid SHA-256 digest"
            }
            val assetUrl = assetDto.downloadUrl.toHttpUrl()
            require(assetUrl.isHttps) { "OpenCode release asset URL must use HTTPS" }
            require(assetDto.size > 0L) { "OpenCode release asset size must be positive" }

            val release =
                LocalRuntimeRelease(
                    version = latestVersion,
                    releaseNotes = releaseDto.body.orEmpty().take(maxReleaseNotesCharacters),
                    asset =
                        LocalRuntimeReleaseAsset(
                            name = assetDto.name,
                            url = assetUrl.toString(),
                            sha256 = digest.removePrefix(SHA256_PREFIX),
                            sizeBytes = assetDto.size,
                        ),
                )
            if (compareRuntimeVersions(latestVersion, normalizedCurrent) > 0) {
                LocalRuntimeUpdateCheck.Available(normalizedCurrent, release)
            } else {
                LocalRuntimeUpdateCheck.UpToDate(normalizedCurrent, latestVersion)
            }
        }

    /** Returns null when the server rejected [token] as unauthorized. */
    private fun fetchRelease(token: String?): GitHubReleaseDto? {
        val request =
            Request.Builder()
                .url(endpoint)
                .header("Accept", GITHUB_ACCEPT)
                .header("User-Agent", USER_AGENT)
                .apply { if (token != null) header("Authorization", "Bearer $token") }
                .get()
                .build()
        return httpClient.newCall(request).execute().use { response ->
            if (response.code == HTTP_UNAUTHORIZED && token != null) return@use null
            require(response.isSuccessful) {
                "OpenCode release check failed with HTTP ${response.code}"
            }
            val body =
                requireNotNull(response.body) {
                    "OpenCode release response had no body"
                }
            json.decodeFromString<GitHubReleaseDto>(body.string())
        }
    }

    private fun sendsTokenTo(url: HttpUrl): Boolean = url.host == GITHUB_API_HOST || url.host in LOOPBACK_HOSTS

    @Serializable
    private data class GitHubReleaseDto(
        @SerialName("tag_name") val tagName: String,
        @SerialName("body") val body: String?,
        @SerialName("assets") val assets: List<GitHubReleaseAssetDto> = emptyList(),
    )

    @Serializable
    private data class GitHubReleaseAssetDto(
        @SerialName("name") val name: String,
        @SerialName("size") val size: Long,
        @SerialName("browser_download_url") val downloadUrl: String,
        @SerialName("digest") val digest: String?,
    )

    companion object {
        const val OFFICIAL_RELEASE_ENDPOINT =
            "https://api.github.com/repos/anomalyco/opencode/releases/latest"
        private const val GITHUB_ACCEPT = "application/vnd.github+json"
        private const val USER_AGENT = "AndCode"
        private const val GITHUB_API_HOST = "api.github.com"
        private const val HTTP_UNAUTHORIZED = 401
        private const val SHA256_PREFIX = "sha256:"
        private val SHA256_DIGEST = Regex("^sha256:[a-f0-9]{64}$")
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")
        private val ASSET_NAME_BY_ABI =
            mapOf(
                "arm64-v8a" to "opencode-linux-arm64-musl.tar.gz",
                "x86_64" to "opencode-linux-x64-musl.tar.gz",
            )
    }
}

internal fun compareRuntimeVersions(
    left: String,
    right: String,
): Int {
    val leftParts = parseRuntimeVersion(left)
    val rightParts = parseRuntimeVersion(right)
    repeat(maxOf(leftParts.size, rightParts.size)) { index ->
        val comparison =
            (leftParts.getOrElse(index) { 0 })
                .compareTo(rightParts.getOrElse(index) { 0 })
        if (comparison != 0) return comparison
    }
    return 0
}

internal fun normalizeRuntimeVersion(version: String): String = parseRuntimeVersion(version).joinToString(".")

private fun parseRuntimeVersion(version: String): List<Int> {
    // `opencode --version` output varies by release: a bare "1.19.6", "opencode v2.4.4",
    // "2.5.1 (abc123)", ANSI colour codes, or warning lines printed before the version.
    // A line that starts with the version wins over a version-like number inside a warning.
    val lines =
        version.lineSequence()
            .map { line -> line.replace(ANSI_ESCAPE, "").trim().replace(PROGRAM_NAME_PREFIX, "").removePrefix("v") }
            .filter(String::isNotEmpty)
            .toList()
    val match =
        lines.firstNotNullOfOrNull { line -> LEADING_VERSION_NUMBER.find(line) }
            ?: lines.firstNotNullOfOrNull { line -> VERSION_NUMBER.find(line) }
    require(match != null) { "Invalid OpenCode version: $version" }
    return match.value.split('.').map { component -> component.toInt() }
}

private val VERSION_NUMBER = Regex("[0-9]+(?:\\.[0-9]+){1,3}")

private val LEADING_VERSION_NUMBER = Regex("^[0-9]+(?:\\.[0-9]+){1,3}")

private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;]*[A-Za-z]")

private val PROGRAM_NAME_PREFIX = Regex("^opencode\\s+", RegexOption.IGNORE_CASE)
