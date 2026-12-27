package com.yugahashimoto.andcode.data.update

import android.content.Context
import android.content.SharedPreferences
import com.yugahashimoto.andcode.runtime.local.compareRuntimeVersions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** A newer release of AndCode on GitHub, and the page that has it. */
data class AppUpdate(
    val version: String,
    val url: String,
)

/** What the latest release on GitHub was, the last time it was looked up. */
internal data class LatestRelease(
    val tag: String,
    val url: String,
    val checkedAt: Long,
)

/**
 * Tells the GitHub build when a newer AndCode is out (#928). F-Droid and Play update the app
 * themselves, so only the GitHub build asks.
 *
 * It asks GitHub for the latest release at most once a day, sends nothing about the user, and keeps
 * quiet when the lookup fails: a missing notice costs less than a wrong one.
 */
class AppUpdateCheck internal constructor(
    private val store: SharedPreferences,
    private val currentVersion: String,
    private val fetchLatest: suspend () -> LatestRelease?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, currentVersion: String) : this(
        store = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        currentVersion = currentVersion,
        fetchLatest = { fetchLatestRelease(System.currentTimeMillis()) },
    )

    /** The newer release, or null when this is the latest, or when nothing could be learned. */
    suspend fun available(): AppUpdate? {
        val known = saved()?.takeIf { now() - it.checkedAt in 0 until CHECK_INTERVAL_MILLIS }
        // A lookup that failed is not tried again on every visit to Settings, only after a while.
        val triedLately = now() - store.getLong(KEY_ATTEMPTED_AT, Long.MIN_VALUE / 2) in 0 until RETRY_AFTER_FAILURE_MILLIS
        val latest =
            known ?: if (triedLately) {
                null
            } else {
                store.edit().putLong(KEY_ATTEMPTED_AT, now()).apply()
                try {
                    fetchLatest()?.also(::save)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    null
                }
            } ?: saved()
        return latest?.toUpdate(currentVersion)
    }

    private fun saved(): LatestRelease? {
        val tag = store.getString(KEY_TAG, null) ?: return null
        val url = store.getString(KEY_URL, null) ?: return null
        return LatestRelease(tag, url, store.getLong(KEY_CHECKED_AT, 0L))
    }

    private fun save(release: LatestRelease) {
        store.edit()
            .putString(KEY_TAG, release.tag)
            .putString(KEY_URL, release.url)
            .putLong(KEY_CHECKED_AT, release.checkedAt)
            .apply()
    }

    internal companion object {
        private const val PREFS_NAME = "app_update_check"
        private const val KEY_TAG = "latest_tag"
        private const val KEY_URL = "latest_url"
        private const val KEY_CHECKED_AT = "checked_at"
        private const val KEY_ATTEMPTED_AT = "attempted_at"
        private val CHECK_INTERVAL_MILLIS = TimeUnit.DAYS.toMillis(1)
        private val RETRY_AFTER_FAILURE_MILLIS = TimeUnit.HOURS.toMillis(1)
        private const val LATEST_RELEASE = "https://api.github.com/repos/yuga-hashimoto/and-code/releases/latest"

        /** Only pages of this repository's releases are opened, whatever the answer names. */
        const val RELEASES_PAGE = "https://github.com/yuga-hashimoto/and-code/releases/"

        private val json = Json { ignoreUnknownKeys = true }
        private val client by lazy {
            OkHttpClient.Builder().callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
        }
        private const val TIMEOUT_SECONDS = 15L

        @Serializable
        private data class ReleaseDto(
            @SerialName("tag_name") val tagName: String,
            @SerialName("html_url") val htmlUrl: String,
            @SerialName("draft") val draft: Boolean = false,
            @SerialName("prerelease") val prerelease: Boolean = false,
        )

        private suspend fun fetchLatestRelease(checkedAt: Long): LatestRelease? =
            withContext(Dispatchers.IO) {
                val request =
                    Request.Builder()
                        .url(LATEST_RELEASE)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "AndCode")
                        .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val release = json.decodeFromString<ReleaseDto>(response.body?.string().orEmpty())
                    if (release.draft || release.prerelease) return@withContext null
                    LatestRelease(release.tagName, release.htmlUrl, checkedAt)
                }
            }

        internal fun LatestRelease.toUpdate(currentVersion: String): AppUpdate? {
            val version = tag.removePrefix("v")
            if (!url.startsWith(RELEASES_PAGE)) return null
            return AppUpdate(version, url).takeIf { compareRuntimeVersions(version, currentVersion) > 0 }
        }
    }
}
