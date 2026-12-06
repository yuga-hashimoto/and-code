package com.yugahashimoto.andcode.feature.androidcontrol

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.util.pollWhileActive
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class LaunchableAppInfo(
    val packageName: String,
    val label: String,
)

/**
 * Port that lets [AndroidControlBridge] execute Android device operations without requiring
 * the Android framework in unit tests.
 */
interface AndroidControlExecutor {
    fun deviceInfo(): JSONObject

    fun clipboardGet(): String?

    fun clipboardSet(
        text: String,
        label: String,
    )

    fun listApps(
        query: String?,
        limit: Int,
    ): List<LaunchableAppInfo>

    fun launchApp(packageName: String)

    fun openUrl(url: String)

    fun shareText(
        text: String,
        subject: String?,
    )

    fun postNotification(
        title: String,
        body: String,
    ): Int
}

/**
 * Real Android implementation of [AndroidControlExecutor] using standard Android APIs and Intents.
 */
class AppAndroidControlExecutor(
    private val context: Context,
) : AndroidControlExecutor {
    private val notificationIds = AtomicInteger(NOTIFICATION_ID_BASE)

    override fun deviceInfo(): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) (level * PERCENT_MAX) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenInteractive = powerManager?.isInteractive ?: false

        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("batteryPercent", batteryPct)
            .put("charging", charging)
            .put("network", currentNetworkType())
            .put("screenInteractive", screenInteractive)
    }

    private fun currentNetworkType(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }

    override fun clipboardGet(): String? =
        runOnMainThread {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).coerceToText(context)?.toString()
        }

    override fun clipboardSet(
        text: String,
        label: String,
    ) {
        runOnMainThread {
            val cm =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: error("ClipboardManager unavailable")
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
        }
    }

    override fun listApps(
        query: String?,
        limit: Int,
    ): List<LaunchableAppInfo> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(launcherIntent, 0)
        val filter = query?.trim()?.lowercase().orEmpty()
        return activities
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString().orEmpty().ifBlank { pkg }
                LaunchableAppInfo(packageName = pkg, label = label)
            }
            .distinctBy { it.packageName }
            .filter { app ->
                filter.isEmpty() ||
                    app.label.lowercase().contains(filter) ||
                    app.packageName.lowercase().contains(filter)
            }
            .sortedBy { it.label.lowercase() }
            .take(limit)
    }

    override fun launchApp(packageName: String) {
        val intent =
            context.packageManager.getLaunchIntentForPackage(packageName)
                ?: throw IllegalArgumentException("no launchable activity found for package: $packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    override fun openUrl(url: String) {
        val intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(intent)
    }

    override fun shareText(
        text: String,
        subject: String?,
    ) {
        val sendIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                if (!subject.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            }
        val chooser =
            Intent.createChooser(sendIntent, null).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(chooser)
    }

    override fun postNotification(
        title: String,
        body: String,
    ): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted =
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            check(granted) { "POST_NOTIFICATIONS permission is not granted" }
        }
        ensureNotificationChannel()
        val id = notificationIds.incrementAndGet()
        val notification =
            NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
        NotificationManagerCompat.from(context).notify(id, notification)
        return id
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                NOTIFICATION_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        nm.createNotificationChannel(channel)
    }

    private fun <T> runOnMainThread(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val result = AtomicReference<Result<T>>()
        Handler(Looper.getMainLooper()).post {
            result.set(runCatching(block))
            latch.countDown()
        }
        check(latch.await(MAIN_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "timed out waiting for main thread"
        }
        return result.get().getOrThrow()
    }

    companion object {
        private const val PERCENT_MAX = 100
        private const val NOTIFICATION_ID_BASE = 41_000
        private const val MAIN_THREAD_TIMEOUT_SECONDS = 5L
        private const val NOTIFICATION_CHANNEL_ID = "andcode_agent_android_control"
        private const val NOTIFICATION_CHANNEL_NAME = "Agent Notifications"
    }
}

/**
 * Request/response file bridge between the guest `and-code-android` MCP server and the Android host.
 *
 * Follows the same protocol as [com.yugahashimoto.andcode.feature.settings.AgentSettingsBridge]:
 * the guest MCP server writes `pending/<id>.json` under `[workspaceDir]/.and-code/android-bridge`,
 * and [pollOnce]/[run] execute it and write `responses/<id>.json`.
 *
 * When [isEnabled] returns `false` (default), every request is rejected immediately without
 * touching [executor].
 */
class AndroidControlBridge(
    private val workspaceDir: File,
    private val isEnabled: () -> Boolean,
    private val executor: AndroidControlExecutor,
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val staleAfterMillis: Long = STALE_AFTER_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val bridgeDir: File = File(workspaceDir, BRIDGE_RELATIVE_PATH)

    suspend fun run(active: Flow<Boolean>) {
        active.pollWhileActive(pollIntervalMillis) { runCatching { pollOnce() } }
    }

    fun pollOnce() {
        if (!bridgeDir.isDirectory) return
        val pendingDir = File(bridgeDir, "pending")
        val responsesDir = File(bridgeDir, "responses")
        val now = clock()
        for (file in pendingDir.listFiles().orEmpty().filter { it.extension == "json" }.sortedBy { it.name }) {
            handlePending(file, responsesDir, now)
        }
        pruneStale(pendingDir, now)
        pruneStale(responsesDir, now)
    }

    private fun handlePending(
        file: File,
        responsesDir: File,
        now: Long,
    ) {
        val requestId = file.nameWithoutExtension
        val request = runCatching { JSONObject(file.readText()) }.getOrNull()
        if (request == null) {
            file.delete()
            writeResponse(responsesDir, requestId, errorResponse("Malformed request"), now)
            return
        }
        val createdAtMs = request.optLong("createdAtMs", 0L)
        if (createdAtMs > 0L && now - createdAtMs > REQUEST_EXPIRES_AFTER_MILLIS) {
            file.delete()
            writeResponse(responsesDir, requestId, errorResponse("Request expired before the AndCode app could handle it"), now)
            return
        }
        val response =
            if (!isEnabled()) {
                errorResponse(DISABLED_ERROR)
            } else {
                try {
                    execute(request)
                } catch (error: Exception) {
                    errorResponse(error.message ?: error::class.simpleName.orEmpty())
                }
            }
        file.delete()
        writeResponse(responsesDir, requestId, response, now)
    }

    private fun execute(request: JSONObject): JSONObject {
        val args = request.optJSONObject("args") ?: JSONObject()
        return when (val op = request.optString("op", "")) {
            "deviceInfo" -> ok("device" to executor.deviceInfo())
            "clipboardGet" -> {
                val text = executor.clipboardGet()
                val data = JSONObject().put("text", text ?: JSONObject.NULL)
                JSONObject().put("ok", true).put("data", data)
            }
            "clipboardSet" -> {
                val text = requiredStringAllowEmpty(args, "text")
                val label = optionalString(args, "label").orEmpty().ifBlank { "AndCode" }
                executor.clipboardSet(text, label)
                ok("copied" to true, "length" to text.length)
            }
            "listApps" -> listApps(args)
            "launchApp" -> {
                val pkg = requiredString(args, "packageName")
                executor.launchApp(pkg)
                ok("launched" to pkg)
            }
            "openUrl" -> {
                val url = requiredString(args, "url")
                require(url.startsWith("http://") || url.startsWith("https://")) {
                    "url must start with http:// or https://"
                }
                executor.openUrl(url)
                ok("opened" to url)
            }
            "shareText" -> {
                val text = requiredString(args, "text")
                val subject = optionalString(args, "subject")
                executor.shareText(text, subject)
                ok("shared" to true)
            }
            "postNotification" -> {
                val title = requiredString(args, "title")
                val body = requiredString(args, "body")
                val id = executor.postNotification(title, body)
                ok("notificationId" to id)
            }
            else -> throw IllegalArgumentException("unknown operation: $op")
        }
    }

    private fun listApps(args: JSONObject): JSONObject {
        val query = optionalString(args, "query")
        val rawLimit = if (hasValue(args, "limit")) args.optInt("limit", DEFAULT_APP_LIMIT) else DEFAULT_APP_LIMIT
        val limit = rawLimit.coerceIn(1, MAX_APP_LIMIT)
        val apps = executor.listApps(query, limit)
        val array = JSONArray()
        apps.forEach { app ->
            array.put(JSONObject().put("packageName", app.packageName).put("label", app.label))
        }
        return ok("apps" to array, "count" to apps.size)
    }

    private fun writeResponse(
        responsesDir: File,
        requestId: String,
        payload: JSONObject,
        now: Long,
    ) {
        responsesDir.mkdirs()
        val target = File(responsesDir, "$requestId.json")
        val tmp = File(responsesDir, "$requestId.json.tmp")
        tmp.writeText(payload.put("at", now).toString())
        if (!tmp.renameTo(target)) {
            target.writeText(payload.toString())
            tmp.delete()
        }
    }

    private fun pruneStale(
        dir: File,
        now: Long,
    ) {
        for (file in dir.listFiles().orEmpty().filter { it.name.endsWith(".json") || it.name.endsWith(".json.tmp") }) {
            if (now - file.lastModified() > staleAfterMillis) file.delete()
        }
    }

    private fun ok(vararg pairs: Pair<String, Any>): JSONObject {
        val data = JSONObject().apply { pairs.forEach { (key, value) -> put(key, value) } }
        return JSONObject().put("ok", true).put("data", data)
    }

    private fun errorResponse(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    private fun requiredString(
        args: JSONObject,
        key: String,
    ): String {
        require(hasValue(args, key)) { "$key is required" }
        return (args.get(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("$key must be a non-empty string")
    }

    private fun requiredStringAllowEmpty(
        args: JSONObject,
        key: String,
    ): String {
        require(hasValue(args, key)) { "$key is required" }
        return args.get(key) as? String ?: throw IllegalArgumentException("$key must be a string")
    }

    private fun optionalString(
        args: JSONObject,
        key: String,
    ): String? {
        if (!hasValue(args, key)) return null
        return args.get(key) as? String ?: throw IllegalArgumentException("$key must be a string")
    }

    private fun hasValue(
        args: JSONObject,
        key: String,
    ): Boolean = args.has(key) && !args.isNull(key)

    companion object {
        const val BRIDGE_RELATIVE_PATH = ".and-code/android-bridge"
        const val POLL_INTERVAL_MILLIS = 800L
        const val STALE_AFTER_MILLIS = 15 * 60_000L

        /** Just past the guest's 90 s reply timeout (`RESPONSE_TIMEOUT_S` in andcode-android-mcp.py; keep in step). */
        const val REQUEST_EXPIRES_AFTER_MILLIS = 95_000L

        const val DEFAULT_APP_LIMIT = 50
        const val MAX_APP_LIMIT = 200
        const val DISABLED_ERROR =
            "Android device control MCP is turned off. Enable \"Let the agent control this Android device\" in AndCode Settings first."
    }
}
