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
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayStatus
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.PrivilegedExecController
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class LaunchableAppInfo(
    val packageName: String,
    val label: String,
)

/** A saved screenshot. [note] is something the agent should know about it, such as a black frame. */
data class ScreenshotResult(
    val path: String,
    val note: String? = null,
)

data class CapabilitiesStatus(
    val accessibilityConnected: Boolean,
    val notificationListenerConnected: Boolean,
    val adbConnected: Boolean,
    val adbPort: Int?,
    /** The agent display's state, for the agent to check before it relies on that mode. */
    val agentDisplay: AgentDisplayStatus = AgentDisplayStatus.OFF,
)

/**
 * Port that lets [AndroidControlBridge] execute Android device operations (Phase 1 standard APIs,
 * Phase 2 Accessibility/Notifications, Phase 3 Wireless ADB) without requiring the Android
 * framework in unit tests.
 */
@Suppress("TooManyFunctions")
interface AndroidControlExecutor {
    fun capabilitiesStatus(): CapabilitiesStatus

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

    fun uiSnapshot(maxNodes: Int): JSONObject

    fun uiTap(
        x: Float?,
        y: Float?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): Boolean

    fun uiSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean

    fun uiInputText(
        text: String,
        resourceId: String?,
        targetText: String?,
    ): Boolean

    fun uiGlobalAction(action: String): Boolean

    fun listNotifications(limit: Int): List<ActiveNotificationInfo>

    fun replyNotification(
        key: String,
        text: String,
    )

    fun dismissNotification(key: String)

    fun adbLogcat(
        lines: Int,
        filter: String?,
    ): String

    /** Saves a picture and returns its guest path: [outputGuestPath], or the same with another image extension. */
    fun adbScreenshot(outputGuestPath: String): String

    /** [adbScreenshot] plus a note for the agent. Only the agent display can have one. */
    fun adbScreenshotWithNote(outputGuestPath: String): ScreenshotResult = ScreenshotResult(adbScreenshot(outputGuestPath))

    fun adbInstallApk(apkGuestPath: String): String
}

/**
 * Real Android implementation of [AndroidControlExecutor] combining standard Android APIs,
 * opt-in [AndCodeAccessibilityService], opt-in [AndCodeNotificationListenerService], and
 * AndCode's existing Wireless Debugging [AdbShellRunner].
 */
@Suppress("TooManyFunctions")
class AppAndroidControlExecutor(
    private val context: Context,
    private val adbStateProvider: () -> AdbConnectionState = { AdbConnectionState.Disconnected },
    private val adbShellRunner: AdbShellRunner? = null,
    /** Package name inside the APK at a `/workspace` path, or null when it cannot be read. */
    private val apkPackageName: (apkGuestPath: String) -> String? = { null },
    private val agentDisplayStatus: () -> AgentDisplayStatus = { AgentDisplayStatus.OFF },
    /** A faster way to a picture of the screen, tried before adb. */
    private val mainScreenScreenshot: MainScreenScreenshot? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : AndroidControlExecutor {
    private val notificationIds = AtomicInteger(NOTIFICATION_ID_BASE)

    override fun capabilitiesStatus(): CapabilitiesStatus {
        val adbState = adbStateProvider()
        val connected = adbState as? AdbConnectionState.Connected
        return CapabilitiesStatus(
            accessibilityConnected = AndCodeAccessibilityService.isRunning(),
            notificationListenerConnected = AndCodeNotificationListenerService.isRunning(),
            adbConnected = connected != null,
            adbPort = connected?.port,
            agentDisplay = agentDisplayStatus(),
        )
    }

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

    override fun uiSnapshot(maxNodes: Int): JSONObject {
        val service = requireAccessibilityService()
        val snapshot = service.captureSnapshot(maxNodes) ?: error("no active window available")
        return AndroidUiTreeSerializer.serialize(snapshot, maxNodes = maxNodes)
    }

    override fun uiTap(
        x: Float?,
        y: Float?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): Boolean {
        val service = requireAccessibilityService()
        return if (x != null && y != null) {
            service.performTapAt(x, y)
        } else {
            service.clickNode(text = text, contentDescription = contentDescription, resourceId = resourceId)
        }
    }

    override fun uiSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean = requireAccessibilityService().performSwipe(startX, startY, endX, endY, durationMs)

    override fun uiInputText(
        text: String,
        resourceId: String?,
        targetText: String?,
    ): Boolean = requireAccessibilityService().inputText(text = text, resourceId = resourceId, hintOrText = targetText)

    override fun uiGlobalAction(action: String): Boolean = requireAccessibilityService().performGlobal(action)

    override fun listNotifications(limit: Int): List<ActiveNotificationInfo> = AndCodeNotificationListenerService.listActive(limit)

    override fun replyNotification(
        key: String,
        text: String,
    ) {
        AndCodeNotificationListenerService.reply(key, text)
    }

    override fun dismissNotification(key: String) {
        AndCodeNotificationListenerService.dismiss(key)
    }

    override fun adbLogcat(
        lines: Int,
        filter: String?,
    ): String {
        val target = requireConnectedAdbTarget()
        val filterArg = if (!filter.isNullOrBlank()) " -s -- '$filter'" else ""
        val result = runAdbCommand(target, "adb -s '$target' logcat -d -t $lines$filterArg", ADB_LOGCAT_TIMEOUT_SECONDS)
        check(result.exitCode == 0) { result.output.ifBlank { "adb logcat failed (exit ${result.exitCode})" } }
        return result.output
    }

    /** Needs the adb connection even when adb is not used: that is what the user allowed screenshots with. */
    override fun adbScreenshot(outputGuestPath: String): String {
        val target = requireConnectedAdbTarget()
        mainScreenScreenshot?.capture(outputGuestPath)?.let { return it }
        val result = runAdbCommand(target, adbScreenshotCommand(target, outputGuestPath), ADB_SCREENSHOT_TIMEOUT_SECONDS)
        check(result.exitCode == 0) { result.output.ifBlank { "adb screencap failed (exit ${result.exitCode})" } }
        return outputGuestPath
    }

    override fun adbInstallApk(apkGuestPath: String): String {
        val target = requireConnectedAdbTarget()
        val startedAtMillis = clock()
        val result = runAdbCommand(target, "adb -s '$target' install -r '$apkGuestPath'", ADB_INSTALL_TIMEOUT_SECONDS)
        if (result.exitCode == 0) return result.output.trim()
        // `adb install` can fail or hang although the package manager installs the APK: on a
        // Samsung phone (over both USB and wireless debugging) the install was committed a second or
        // two after the stuck adb client was stopped. Check a few times before reporting a failure.
        var confirmation: String? = null
        for (attempt in 1..INSTALL_CHECK_ATTEMPTS) {
            confirmation = confirmInstalledSince(target, apkGuestPath, startedAtMillis)
            if (confirmation != null || attempt == INSTALL_CHECK_ATTEMPTS) break
            sleep(INSTALL_CHECK_INTERVAL_MILLIS)
        }
        check(confirmation != null) {
            result.output.ifBlank { "adb install failed (exit ${result.exitCode})" } + INSTALL_FAILURE_HINT
        }
        return confirmation
    }

    private fun confirmInstalledSince(
        target: String,
        apkGuestPath: String,
        startedAtMillis: Long,
    ): String? {
        val packageName =
            runCatching { apkPackageName(apkGuestPath) }.getOrNull()?.takeIf(PACKAGE_NAME_PATTERN::matches) ?: return null
        val result =
            runAdbCommand(
                target,
                "adb -s '$target' shell 'pm list packages $packageName; dumpsys package $packageName | grep -m1 lastUpdateTime='",
                ADB_INSTALL_CHECK_TIMEOUT_SECONDS,
            )
        if (result.exitCode != 0 || !isInstalledSince(result.output, packageName, startedAtMillis)) return null
        return "Installed $packageName. adb install did not report success, but the package manager shows the package " +
            "was updated during this install."
    }

    private fun requireAccessibilityService(): AndCodeAccessibilityService =
        AndCodeAccessibilityService.currentInstance()
            ?: error("AndCode Accessibility Service is not enabled. Enable it in Android Settings -> Accessibility.")

    private fun requireConnectedAdbTarget(): String {
        val state =
            adbStateProvider() as? AdbConnectionState.Connected
                ?: error("Wireless ADB is not connected. Pair and connect Wireless Debugging in AndCode Settings first.")
        return state.target
    }

    private fun runAdbCommand(
        target: String,
        command: String,
        timeoutSeconds: Long,
    ) = (adbShellRunner ?: error("ADB shell runner is unavailable")).runShell(withAdbConnect(target, command), timeoutSeconds)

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
        private const val ADB_LOGCAT_TIMEOUT_SECONDS = 15L
        private const val ADB_SCREENSHOT_TIMEOUT_SECONDS = 30L
        private const val ADB_INSTALL_TIMEOUT_SECONDS = 60L
        private const val ADB_INSTALL_CHECK_TIMEOUT_SECONDS = 20L
        private const val INSTALL_CHECK_ATTEMPTS = 5
        private const val INSTALL_CHECK_INTERVAL_MILLIS = 2_000L
        private const val INSTALL_FAILURE_HINT =
            "\nThe install may still finish: Google Play Protect can hold an unknown app until the user answers " +
                "its prompt on the device. Check with android_list_apps before installing again."
        internal val PACKAGE_NAME_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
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
    /** Separate user-only opt-in: `adb install` shows no confirmation on the device. */
    private val isApkInstallEnabled: () -> Boolean = { false },
    /** Optional privileged execution handler (`android_su_exec`, `android_root_status`, etc.). */
    private val privilegedExec: PrivilegedExecController? = null,
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val staleAfterMillis: Long = STALE_AFTER_MILLIS,
    private val requestSignal: PendingRequestSignal = FileObserverRequestSignal(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val bridgeDir: File = File(workspaceDir, BRIDGE_RELATIVE_PATH)

    suspend fun run(active: Flow<Boolean>) {
        active.pollWhileActive(pollIntervalMillis, requestSignal.arrivals) {
            // Before the poll, so that a request can only arrive where one of the two sees it.
            runCatching { requestSignal.watch(File(bridgeDir, "pending")) }
            runCatching { pollOnce() }
        }
    }

    fun pollOnce() {
        if (!bridgeDir.isDirectory) return
        val canonicalBridge = bridgeDir.canonicalFile
        val pendingDir = File(bridgeDir, "pending")
        val responsesDir = File(bridgeDir, "responses")
        val now = clock()
        if (pendingDir.isDirectory) {
            val canonicalPending = pendingDir.canonicalFile
            if (canonicalPending.path.startsWith(canonicalBridge.path + File.separator)) {
                val pendingPrefix = canonicalPending.path + File.separator
                for (file in canonicalPending.listFiles().orEmpty().filter { it.extension == "json" }.sortedBy { it.name }) {
                    if (file.canonicalFile.path.startsWith(pendingPrefix)) {
                        handlePending(file, responsesDir, now)
                    }
                }
            }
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
        val op = request.optString("op", "")
        val args = request.optJSONObject("args") ?: JSONObject()
        val response =
            if (!isEnabled()) {
                errorResponse(DISABLED_ERROR)
            } else if (privilegedExec != null && privilegedExec.handles(op)) {
                try {
                    privilegedExec.handle(op, args)
                } catch (error: Exception) {
                    errorResponse(error.message ?: error::class.simpleName.orEmpty())
                }
            } else {
                try {
                    execute(request, now)
                } catch (error: Exception) {
                    errorResponse(error.message ?: error::class.simpleName.orEmpty())
                }
            }
        file.delete()
        writeResponse(responsesDir, requestId, response, clock())
    }

    private fun execute(
        request: JSONObject,
        now: Long,
    ): JSONObject {
        val op = request.optString("op", "")
        val args = request.optJSONObject("args") ?: JSONObject()
        return executeDeviceOp(op, args)
            ?: executeUiOp(op, args)
            ?: executeNotificationOp(op, args)
            ?: executeAdbOp(op, args, now)
            ?: throw IllegalArgumentException("unknown operation: $op")
    }

    private fun executeDeviceOp(
        op: String,
        args: JSONObject,
    ): JSONObject? =
        when (op) {
            "capabilitiesStatus" -> capabilitiesStatus()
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
            else -> null
        }

    private fun executeUiOp(
        op: String,
        args: JSONObject,
    ): JSONObject? =
        when (op) {
            "uiSnapshot" -> {
                val maxNodes =
                    if (hasValue(args, "maxNodes")) {
                        args.optInt("maxNodes", AndroidUiTreeSerializer.DEFAULT_MAX_NODES)
                    } else {
                        AndroidUiTreeSerializer.DEFAULT_MAX_NODES
                    }.coerceIn(1, AndroidUiTreeSerializer.MAX_NODES_LIMIT)
                ok("snapshot" to executor.uiSnapshot(maxNodes))
            }
            "uiTap" -> uiTap(args)
            "uiSwipe" -> {
                val startX = requireNonNegativeFinite(requiredFloat(args, "startX"), "startX")
                val startY = requireNonNegativeFinite(requiredFloat(args, "startY"), "startY")
                val endX = requireNonNegativeFinite(requiredFloat(args, "endX"), "endX")
                val endY = requireNonNegativeFinite(requiredFloat(args, "endY"), "endY")
                val durationMs =
                    if (hasValue(args, "durationMs")) args.optLong("durationMs", DEFAULT_SWIPE_DURATION_MS) else DEFAULT_SWIPE_DURATION_MS
                val performed = executor.uiSwipe(startX, startY, endX, endY, durationMs)
                ok("performed" to performed)
            }
            "uiInputText" -> {
                val text = requiredStringAllowEmpty(args, "text")
                val resourceId = optionalString(args, "resourceId")
                val targetText = optionalString(args, "targetText")
                val performed = executor.uiInputText(text, resourceId, targetText)
                ok("performed" to performed)
            }
            "uiGlobalAction" -> {
                val action = requiredString(args, "action")
                val performed = executor.uiGlobalAction(action)
                ok("action" to action, "performed" to performed)
            }
            else -> null
        }

    private fun executeNotificationOp(
        op: String,
        args: JSONObject,
    ): JSONObject? =
        when (op) {
            "listNotifications" -> {
                val rawLimit =
                    if (hasValue(args, "limit")) args.optInt("limit", DEFAULT_NOTIFICATION_LIMIT) else DEFAULT_NOTIFICATION_LIMIT
                val limit = rawLimit.coerceIn(1, MAX_NOTIFICATION_LIMIT)
                val items = executor.listNotifications(limit)
                val array = JSONArray()
                items.forEach { n ->
                    array.put(
                        JSONObject()
                            .put("key", n.key)
                            .put("packageName", n.packageName)
                            .put("title", n.title)
                            .put("text", n.text)
                            .put("postTime", n.postTime)
                            .put("canReply", n.canReply),
                    )
                }
                ok("notifications" to array, "count" to items.size)
            }
            "replyNotification" -> {
                val key = requiredString(args, "key")
                val text = requiredString(args, "text")
                executor.replyNotification(key, text)
                ok("replied" to true, "key" to key)
            }
            "dismissNotification" -> {
                val key = requiredString(args, "key")
                executor.dismissNotification(key)
                ok("dismissed" to true, "key" to key)
            }
            else -> null
        }

    private fun executeAdbOp(
        op: String,
        args: JSONObject,
        now: Long,
    ): JSONObject? =
        when (op) {
            "adbLogcat" -> {
                val rawLines = if (hasValue(args, "lines")) args.optInt("lines", DEFAULT_LOGCAT_LINES) else DEFAULT_LOGCAT_LINES
                val lines = rawLines.coerceIn(1, MAX_LOGCAT_LINES)
                val filter = optionalString(args, "filter")?.trim()?.takeIf(String::isNotEmpty)
                if (filter != null) {
                    require(LOGCAT_FILTER_PATTERN.matches(filter)) {
                        "filter may only contain letters, digits, '_', '.', ':', '*', and '-'"
                    }
                }
                val output = executor.adbLogcat(lines, filter)
                ok("lines" to lines, "output" to output)
            }
            "adbScreenshot" -> {
                val guestPath = "/workspace/$BRIDGE_RELATIVE_PATH/screenshots/screen-$now.png"
                val shot = executor.adbScreenshotWithNote(guestPath)
                if (shot.note == null) ok("path" to shot.path) else ok("path" to shot.path, "note" to shot.note)
            }
            "adbInstallApk" -> {
                check(isApkInstallEnabled()) {
                    "APK install is turned off. The user can turn on \"Allow APK install\" under Android device control in Settings."
                }
                val apkPath = requiredString(args, "apkPath")
                require(isSafeWorkspaceApkPath(apkPath)) {
                    "apkPath must be a .apk file under /workspace/ without path traversal or shell metacharacters"
                }
                val hostFile = File(workspaceDir, apkPath.removePrefix("/workspace/")).canonicalFile
                val workspaceRoot = workspaceDir.canonicalFile
                require(hostFile.path.startsWith(workspaceRoot.path + File.separator)) {
                    "apkPath resolves outside /workspace"
                }
                val output = executor.adbInstallApk(apkPath)
                ok("installed" to apkPath, "output" to output)
            }
            else -> null
        }

    private fun capabilitiesStatus(): JSONObject {
        val status = executor.capabilitiesStatus()
        val data =
            JSONObject()
                .put("masterEnabled", true)
                .put("accessibilityConnected", status.accessibilityConnected)
                .put("notificationListenerConnected", status.notificationListenerConnected)
                .put("adbConnected", status.adbConnected)
                .put("adbPort", status.adbPort ?: JSONObject.NULL)
                .put("agentDisplay", status.agentDisplay.toJson())
        return JSONObject().put("ok", true).put("data", data)
    }

    private fun uiTap(args: JSONObject): JSONObject {
        val x = optionalFloat(args, "x")?.let { requireNonNegativeFinite(it, "x") }
        val y = optionalFloat(args, "y")?.let { requireNonNegativeFinite(it, "y") }
        val text = optionalString(args, "text")
        val desc = optionalString(args, "contentDescription")
        val resId = optionalString(args, "resourceId")
        val hasCoords = x != null && y != null
        val hasSelector = !text.isNullOrBlank() || !desc.isNullOrBlank() || !resId.isNullOrBlank()
        require(hasCoords || hasSelector) {
            "provide either (x, y) coordinates or one of text, contentDescription, resourceId"
        }
        val performed = executor.uiTap(x, y, text, desc, resId)
        return ok("performed" to performed)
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
        val canonicalBridge = bridgeDir.canonicalFile
        val canonicalResponses = responsesDir.canonicalFile
        if (!canonicalResponses.path.startsWith(canonicalBridge.path + File.separator)) return
        val target = File(canonicalResponses, "$requestId.json")
        val tmp = File(canonicalResponses, "$requestId.json.tmp")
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
        if (!dir.isDirectory) return
        val canonicalBridge = bridgeDir.canonicalFile
        val canonicalDir = dir.canonicalFile
        if (!canonicalDir.path.startsWith(canonicalBridge.path + File.separator)) return
        for (file in canonicalDir.listFiles().orEmpty().filter { it.name.endsWith(".json") || it.name.endsWith(".json.tmp") }) {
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

    private fun requiredFloat(
        args: JSONObject,
        key: String,
    ): Float = optionalFloat(args, key) ?: throw IllegalArgumentException("$key is required")

    private fun optionalFloat(
        args: JSONObject,
        key: String,
    ): Float? {
        if (!hasValue(args, key)) return null
        val raw = args.get(key)
        return (raw as? Number)?.toFloat() ?: throw IllegalArgumentException("$key must be a number")
    }

    private fun requireNonNegativeFinite(
        value: Float,
        key: String,
    ): Float {
        require(value.isFinite() && value >= 0f) { "$key must be a finite non-negative number" }
        return value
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
        const val DEFAULT_NOTIFICATION_LIMIT = 30
        const val MAX_NOTIFICATION_LIMIT = 100
        const val DEFAULT_LOGCAT_LINES = 100
        const val MAX_LOGCAT_LINES = 500
        const val DEFAULT_SWIPE_DURATION_MS = 300L
        const val DISABLED_ERROR =
            "Android device control MCP is turned off. Enable \"Let the agent control this Android device\" in AndCode Settings first."

        private val LOGCAT_FILTER_PATTERN = Regex("[A-Za-z0-9_.*][A-Za-z0-9_.:*-]{0,127}")
        private val SAFE_APK_PATH_PATTERN = Regex("/workspace/[A-Za-z0-9_./-]+\\.apk")

        fun isSafeWorkspaceApkPath(path: String): Boolean = SAFE_APK_PATH_PATTERN.matches(path) && !path.contains("..")
    }
}

/**
 * Shell command behind [AndroidControlExecutor.adbScreenshot].
 *
 * screencap on Android 17 prints a "multiple displays" warning to stdout, which lands in front of
 * the PNG and corrupts it when stdout is redirected straight to the output file. Writing to a
 * device-side file and pulling it with `exec-out cat` keeps the image clean on every version. The
 * name carries the shell's PID so concurrent calls cannot overwrite each other, and cleanup runs
 * even when the pull fails, so a failed capture does not leave a file behind.
 */
internal fun adbScreenshotCommand(
    target: String,
    outputGuestPath: String,
): String {
    val remotePath = "/data/local/tmp/andcode-screenshot-\$\$.png"
    return "mkdir -p \"\$(dirname '$outputGuestPath')\" && " +
        "adb -s '$target' shell screencap -p $remotePath && " +
        "adb -s '$target' exec-out cat $remotePath > '$outputGuestPath'; " +
        "status=\$?; adb -s '$target' shell rm -f $remotePath; exit \$status"
}

/**
 * Prefixes [command] with `adb connect` to [target], so both run in the same guest shell.
 *
 * Each command runs in its own proot started with `--kill-on-exit`, and the adb server that holds
 * the wireless connection is a child of it: when the command ends, the server and its connection
 * end too, and the next command starts a fresh server that knows no device. Connecting first is
 * cheap ("already connected" when the server is still alive) and its output is discarded, so the
 * command's own output and exit status are unchanged. The first connect after a stalled session can
 * fail with a protocol fault, so it is retried once when the device is still not there.
 */
internal fun withAdbConnect(
    target: String,
    command: String,
): String =
    "adb connect '$target' >/dev/null 2>&1; " +
        "adb -s '$target' get-state >/dev/null 2>&1 || adb connect '$target' >/dev/null 2>&1; " +
        command

/**
 * Whether `pm list packages <id>; dumpsys package <id> | grep lastUpdateTime=` [output] shows
 * [packageName] installed and updated at or after [startedAtMillis]. dumpsys prints the time to the
 * second in the device's zone, which is also this app's zone, so a second of slack covers rounding.
 */
internal fun isInstalledSince(
    output: String,
    packageName: String,
    startedAtMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Boolean {
    val lines = output.lines().map(String::trim)
    if ("package:$packageName" !in lines) return false
    val updated =
        lines.firstNotNullOfOrNull { line ->
            line.substringAfter("lastUpdateTime=", "").takeIf(String::isNotBlank)?.let { text ->
                runCatching { LocalDateTime.parse(text, DUMPSYS_TIME_FORMAT) }.getOrNull()
            }
        } ?: return false
    return updated.atZone(zone).toInstant().toEpochMilli() >= startedAtMillis - INSTALL_TIME_SLACK_MILLIS
}

/** Package name of the APK at a `/workspace` guest path, read on the host side of [workspaceDir]. */
fun apkArchivePackageName(
    context: Context,
    workspaceDir: File,
    apkGuestPath: String,
): String? {
    val hostFile = File(workspaceDir, apkGuestPath.removePrefix("/workspace/"))
    if (!hostFile.isFile) return null
    return context.packageManager.getPackageArchiveInfo(hostFile.path, 0)?.packageName
}

private val DUMPSYS_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private const val INSTALL_TIME_SLACK_MILLIS = 1_000L
