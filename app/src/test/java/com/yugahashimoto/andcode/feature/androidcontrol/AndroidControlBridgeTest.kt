package com.yugahashimoto.andcode.feature.androidcontrol

import android.content.ContextWrapper
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayState
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayStatus
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidControlBridgeTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class FakeExecutor : AndroidControlExecutor {
        var calls = 0
        var clipboard: String? = "hello"
        var lastLaunched: String? = null
        var lastUrl: String? = null
        var lastShared: Pair<String, String?>? = null
        var lastNotification: Pair<String, String>? = null
        var lastTap: String? = null
        var lastSwipe: String? = null
        var lastInput: String? = null
        var lastGlobalAction: String? = null
        var lastReply: Pair<String, String>? = null
        var lastDismissed: String? = null
        var lastLogcat: Pair<Int, String?>? = null
        var lastApk: String? = null
        var agentDisplay = AgentDisplayStatus.OFF

        override fun capabilitiesStatus(): CapabilitiesStatus {
            calls++
            return CapabilitiesStatus(
                accessibilityConnected = true,
                notificationListenerConnected = true,
                adbConnected = true,
                adbPort = 41234,
                agentDisplay = agentDisplay,
            )
        }

        override fun deviceInfo(): JSONObject {
            calls++
            return JSONObject().put("model", "Pixel").put("batteryPercent", 85)
        }

        override fun clipboardGet(): String? {
            calls++
            return clipboard
        }

        override fun clipboardSet(
            text: String,
            label: String,
        ) {
            calls++
            clipboard = text
        }

        override fun listApps(
            query: String?,
            limit: Int,
        ): List<LaunchableAppInfo> {
            calls++
            val all =
                listOf(
                    LaunchableAppInfo("com.android.settings", "Settings"),
                    LaunchableAppInfo("com.example.demo", "Demo App"),
                )
            return all
                .filter { query.isNullOrBlank() || it.label.contains(query, ignoreCase = true) }
                .take(limit)
        }

        override fun launchApp(packageName: String) {
            calls++
            lastLaunched = packageName
        }

        override fun openUrl(url: String) {
            calls++
            lastUrl = url
        }

        override fun shareText(
            text: String,
            subject: String?,
        ) {
            calls++
            lastShared = text to subject
        }

        override fun postNotification(
            title: String,
            body: String,
        ): Int {
            calls++
            lastNotification = title to body
            return 41001
        }

        override fun uiSnapshot(maxNodes: Int): JSONObject {
            calls++
            return JSONObject().put("packageName", "com.example.demo").put("count", 1)
        }

        override fun uiTap(
            x: Float?,
            y: Float?,
            text: String?,
            contentDescription: String?,
            resourceId: String?,
        ): Boolean {
            calls++
            lastTap = "$x,$y,$text,$contentDescription,$resourceId"
            return true
        }

        override fun uiSwipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long,
        ): Boolean {
            calls++
            lastSwipe = "$startX,$startY->$endX,$endY($durationMs)"
            return true
        }

        override fun uiInputText(
            text: String,
            resourceId: String?,
            targetText: String?,
        ): Boolean {
            calls++
            lastInput = "$text|$resourceId|$targetText"
            return true
        }

        override fun uiGlobalAction(action: String): Boolean {
            calls++
            lastGlobalAction = action
            return true
        }

        override fun listNotifications(limit: Int): List<ActiveNotificationInfo> {
            calls++
            return listOf(
                ActiveNotificationInfo(
                    key = "0|com.chat|1|null|1000",
                    packageName = "com.chat",
                    title = "Alice",
                    text = "Hey!",
                    postTime = 1234L,
                    canReply = true,
                ),
            ).take(limit)
        }

        override fun replyNotification(
            key: String,
            text: String,
        ) {
            calls++
            lastReply = key to text
        }

        override fun dismissNotification(key: String) {
            calls++
            lastDismissed = key
        }

        override fun adbLogcat(
            lines: Int,
            filter: String?,
        ): String {
            calls++
            lastLogcat = lines to filter
            return "I/Demo: started"
        }

        override fun adbScreenshot(outputGuestPath: String): String {
            calls++
            return outputGuestPath
        }

        override fun adbInstallApk(apkGuestPath: String): String {
            calls++
            lastApk = apkGuestPath
            return "Success"
        }
    }

    private fun callBridge(
        bridge: AndroidControlBridge,
        op: String,
        args: JSONObject = JSONObject(),
        createdAtMs: Long = 1_000L,
    ): JSONObject {
        val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        val reqFile = File(pending, "req-1.json")
        reqFile.writeText(
            JSONObject()
                .put("op", op)
                .put("args", args)
                .put("createdAtMs", createdAtMs)
                .toString(),
        )
        bridge.pollOnce()
        assertFalse(reqFile.exists())
        val responseFile = File(bridge.bridgeDir, "responses/req-1.json")
        assertTrue(responseFile.isFile)
        val response = JSONObject(responseFile.readText())
        responseFile.delete()
        return response
    }

    @Test
    fun `when disabled every operation is rejected without invoking executor`() {
        val executor = FakeExecutor()
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { false },
                executor = executor,
                clock = { 2_000L },
            )

        listOf("deviceInfo", "uiSnapshot", "listNotifications", "adbLogcat").forEach { op ->
            val response = callBridge(bridge, op)
            assertFalse(op, response.getBoolean("ok"))
            assertEquals(AndroidControlBridge.DISABLED_ERROR, response.getString("error"))
        }
        assertEquals(0, executor.calls)
    }

    @Test
    fun `capabilities status reports the agent display, off by default`() {
        val executor = FakeExecutor()
        val bridge = AndroidControlBridge(workspaceDir = folder.root, isEnabled = { true }, executor = executor, clock = { 2_000L })

        val off = callBridge(bridge, "capabilitiesStatus").getJSONObject("data").getJSONObject("agentDisplay")
        assertFalse(off.getBoolean("enabled"))
        assertEquals("off", off.getString("state"))
        assertTrue(off.isNull("displayId"))
        assertTrue(off.isNull("reason"))

        executor.agentDisplay = AgentDisplayStatus(enabled = true, state = AgentDisplayState.Ready(7))
        val ready = callBridge(bridge, "capabilitiesStatus").getJSONObject("data").getJSONObject("agentDisplay")
        assertTrue(ready.getBoolean("enabled"))
        assertEquals("ready", ready.getString("state"))
        assertEquals(7, ready.getInt("displayId"))

        executor.agentDisplay = AgentDisplayStatus(enabled = true, state = AgentDisplayState.Lost("Wireless Debugging disconnected"))
        val lost = callBridge(bridge, "capabilitiesStatus").getJSONObject("data").getJSONObject("agentDisplay")
        assertEquals("lost", lost.getString("state"))
        assertEquals("Wireless Debugging disconnected", lost.getString("reason"))
        assertTrue(lost.isNull("displayId"))
    }

    @Test
    fun `when enabled phase 1 phase 2 and phase 3 operations execute cleanly`() {
        val executor = FakeExecutor()
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { true },
                executor = executor,
                isApkInstallEnabled = { true },
                clock = { 2_000L },
            )

        // Capabilities & Phase 1
        val cap = callBridge(bridge, "capabilitiesStatus")
        assertTrue(cap.getBoolean("ok"))
        assertEquals(41234, cap.getJSONObject("data").getInt("adbPort"))

        assertTrue(callBridge(bridge, "deviceInfo").getBoolean("ok"))
        assertTrue(callBridge(bridge, "clipboardSet", JSONObject().put("text", "copied")).getBoolean("ok"))
        assertEquals("copied", callBridge(bridge, "clipboardGet").getJSONObject("data").getString("text"))
        assertEquals(1, callBridge(bridge, "listApps", JSONObject().put("query", "settings")).getJSONObject("data").getInt("count"))
        assertTrue(callBridge(bridge, "launchApp", JSONObject().put("packageName", "com.android.settings")).getBoolean("ok"))
        assertTrue(callBridge(bridge, "openUrl", JSONObject().put("url", "https://example.com")).getBoolean("ok"))
        assertTrue(callBridge(bridge, "shareText", JSONObject().put("text", "hi").put("subject", "s")).getBoolean("ok"))
        val notifRes = callBridge(bridge, "postNotification", JSONObject().put("title", "T").put("body", "B"))
        assertEquals(41001, notifRes.getJSONObject("data").getInt("notificationId"))

        // Phase 2: Accessibility & Notifications
        val snap = callBridge(bridge, "uiSnapshot")
        assertTrue(snap.getBoolean("ok"))
        assertEquals("com.example.demo", snap.getJSONObject("data").getJSONObject("snapshot").getString("packageName"))

        assertTrue(callBridge(bridge, "uiTap", JSONObject().put("text", "Continue")).getBoolean("ok"))
        assertTrue(executor.lastTap!!.contains("Continue"))

        assertTrue(
            callBridge(
                bridge,
                "uiSwipe",
                JSONObject().put("startX", 100).put("startY", 800).put("endX", 100).put("endY", 200),
            ).getBoolean("ok"),
        )
        assertTrue(callBridge(bridge, "uiInputText", JSONObject().put("text", "hello")).getBoolean("ok"))
        assertTrue(callBridge(bridge, "uiGlobalAction", JSONObject().put("action", "back")).getBoolean("ok"))
        assertEquals("back", executor.lastGlobalAction)

        val notifs = callBridge(bridge, "listNotifications")
        assertEquals(1, notifs.getJSONObject("data").getInt("count"))
        assertTrue(callBridge(bridge, "replyNotification", JSONObject().put("key", "k1").put("text", "ok")).getBoolean("ok"))
        assertEquals("k1" to "ok", executor.lastReply)
        assertTrue(callBridge(bridge, "dismissNotification", JSONObject().put("key", "k1")).getBoolean("ok"))
        assertEquals("k1", executor.lastDismissed)

        // Phase 3: Wireless ADB
        val logcat = callBridge(bridge, "adbLogcat", JSONObject().put("lines", 50).put("filter", "Demo:I"))
        assertTrue(logcat.getBoolean("ok"))
        assertEquals(50 to "Demo:I", executor.lastLogcat)

        val shot = callBridge(bridge, "adbScreenshot")
        assertTrue(shot.getBoolean("ok"))
        assertTrue(shot.getJSONObject("data").getString("path").startsWith("/workspace/.and-code/android-bridge/screenshots/"))

        val apk = callBridge(bridge, "adbInstallApk", JSONObject().put("apkPath", "/workspace/app/build/outputs/apk/debug/app-debug.apk"))
        assertTrue(apk.getBoolean("ok"))
        assertEquals("/workspace/app/build/outputs/apk/debug/app-debug.apk", executor.lastApk)
    }

    @Test
    fun `apk install is refused until the user turns it on`() {
        val executor = FakeExecutor()
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { true },
                executor = executor,
                clock = { 2_000L },
            )

        val apk = callBridge(bridge, "adbInstallApk", JSONObject().put("apkPath", "/workspace/app-debug.apk"))
        assertFalse(apk.getBoolean("ok"))
        assertEquals(null, executor.lastApk)
    }

    @Test
    fun `unsafe urls apk paths logcat filters and expired requests are rejected`() {
        val executor = FakeExecutor()
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { true },
                executor = executor,
                isApkInstallEnabled = { true },
                clock = { 200_000L },
            )

        val badUrl = callBridge(bridge, "openUrl", JSONObject().put("url", "file:///etc/passwd"), createdAtMs = 199_000L)
        assertFalse(badUrl.getBoolean("ok"))
        val traversalApk =
            callBridge(bridge, "adbInstallApk", JSONObject().put("apkPath", "/workspace/../etc/evil.apk"), createdAtMs = 199_000L)
        assertFalse(traversalApk.getBoolean("ok"))
        val shellApk =
            callBridge(bridge, "adbInstallApk", JSONObject().put("apkPath", "/workspace/a.apk;rm -rf /"), createdAtMs = 199_000L)
        assertFalse(shellApk.getBoolean("ok"))
        val badFilter = callBridge(bridge, "adbLogcat", JSONObject().put("filter", "Tag;id"), createdAtMs = 199_000L)
        assertFalse(badFilter.getBoolean("ok"))
        val flagFilter = callBridge(bridge, "adbLogcat", JSONObject().put("filter", "-c"), createdAtMs = 199_000L)
        assertFalse(flagFilter.getBoolean("ok"))
        val negCoord = callBridge(bridge, "uiTap", JSONObject().put("x", -10).put("y", 20), createdAtMs = 199_000L)
        assertFalse(negCoord.getBoolean("ok"))
        assertFalse(callBridge(bridge, "uiTap", JSONObject(), createdAtMs = 199_000L).getBoolean("ok"))
        assertFalse(callBridge(bridge, "deviceInfo", createdAtMs = 1_000L).getBoolean("ok"))
        assertEquals(0, executor.calls)
    }

    @Test
    fun `symlinked pending directory outside bridge is ignored without deleting target files`() {
        val outsideDir = folder.newFolder("outside")
        val victim = File(outsideDir, "important.json").apply { writeText("""{"op":"deviceInfo"}""") }
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { false },
                executor = FakeExecutor(),
                clock = { 2_000L },
            )
        bridge.bridgeDir.mkdirs()
        java.nio.file.Files.createSymbolicLink(
            File(bridge.bridgeDir, "pending").toPath(),
            outsideDir.toPath(),
        )

        bridge.pollOnce()
        assertTrue(victim.exists())
    }

    @Test
    fun `a request that arrives between two polls is answered without waiting for the next one`() =
        runTest {
            val arrivals = Channel<Unit>(Channel.CONFLATED)
            val watched = mutableListOf<File>()
            val bridge =
                AndroidControlBridge(
                    workspaceDir = folder.root,
                    isEnabled = { true },
                    executor = FakeExecutor(),
                    clock = { 2_000L },
                    requestSignal =
                        object : PendingRequestSignal {
                            override val arrivals = arrivals

                            override fun watch(dir: File) {
                                watched += dir
                            }
                        },
                )
            val job = launch { bridge.run(MutableStateFlow(true)) }
            runCurrent()
            val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
            File(pending, "req-1.json").writeText("""{"op":"deviceInfo","createdAtMs":1000}""")

            arrivals.trySend(Unit)
            runCurrent()

            assertEquals(0L, testScheduler.currentTime)
            assertTrue(File(bridge.bridgeDir, "responses/req-1.json").isFile)
            assertEquals(listOf(pending, pending), watched)
            job.cancel()
        }

    @Test
    fun `screenshot command pulls the image from a device-side file`() {
        val command = adbScreenshotCommand("127.0.0.1:5555", "/workspace/.and-code/shot.png")

        assertTrue(command.contains("shell screencap -p /data/local/tmp/andcode-screenshot-\$\$.png"))
        assertTrue(
            command.contains(
                "exec-out cat /data/local/tmp/andcode-screenshot-\$\$.png > '/workspace/.and-code/shot.png'",
            ),
        )
        // screencap's stdout carries a display warning on Android 17, so the image must never be
        // redirected from it directly.
        assertFalse(command.contains("exec-out screencap"))
        assertTrue(command.contains("; status=\$?;"))
        assertTrue(command.trimEnd().endsWith("exit \$status"))
    }

    @Test
    fun `every adb tool connects first in the same shell as its command`() {
        // Each command runs in its own short-lived proot, so the adb server that made the
        // connection is gone by the next one: the connect must be part of the same command.
        val commands = mutableListOf<String>()
        val executor =
            AppAndroidControlExecutor(
                context = ContextWrapper(null),
                adbStateProvider = { AdbConnectionState.Connected(40097, observedSerial = "192.168.0.2:40097") },
                adbShellRunner =
                    AdbShellRunner { command, _ ->
                        commands += command
                        LocalRuntimeCommandResult(exitCode = 0, output = "ok")
                    },
            )

        executor.adbInstallApk("/workspace/app.apk")
        executor.adbScreenshot("/workspace/.and-code/shot.png")
        executor.adbLogcat(lines = 10, filter = null)

        assertEquals(3, commands.size)
        commands.forEach { command ->
            assertTrue(command, command.startsWith(withAdbConnect("192.168.0.2:40097", "")))
        }
        assertTrue(commands[0].endsWith("adb -s '192.168.0.2:40097' install -r '/workspace/app.apk'"))
        assertTrue(commands[1].contains("adb -s '192.168.0.2:40097' shell screencap -p"))
        assertTrue(commands[2].endsWith("adb -s '192.168.0.2:40097' logcat -d -t 10"))
    }

    @Test
    fun `the connect prefix keeps the command's own output and exit status`() {
        val command = withAdbConnect("127.0.0.1:5555", "adb -s '127.0.0.1:5555' get-state")

        // The connect's output is discarded and it is joined with `;`, so a failed connect neither
        // pollutes the result nor hides the real command's error. A connect that hits a stale session
        // is retried once when the device is still missing.
        assertEquals(
            "adb connect '127.0.0.1:5555' >/dev/null 2>&1; " +
                "adb -s '127.0.0.1:5555' get-state >/dev/null 2>&1 || adb connect '127.0.0.1:5555' >/dev/null 2>&1; " +
                "adb -s '127.0.0.1:5555' get-state",
            command,
        )
    }

    @Test
    fun `a failed install that the package manager shows as done is reported as installed`() {
        val commands = mutableListOf<String>()
        val executor =
            installExecutor(commands, checkOutput = "package:com.example.hello\n    lastUpdateTime=2026-12-09 18:39:50\n")

        val output = executor.adbInstallApk("/workspace/app.apk")

        assertTrue(output, output.startsWith("Installed com.example.hello."))
        assertTrue(
            commands[1].endsWith(
                "shell 'pm list packages com.example.hello; dumpsys package com.example.hello | grep -m1 lastUpdateTime='",
            ),
        )
    }

    @Test
    fun `a failed reinstall that left the old package in place is still a failure`() {
        val commands = mutableListOf<String>()
        // The package is there, but its last update predates this install.
        val executor =
            installExecutor(commands, checkOutput = "package:com.example.hello\n    lastUpdateTime=2026-12-09 17:00:00\n")

        val error = runCatching { executor.adbInstallApk("/workspace/app.apk") }.exceptionOrNull()

        assertTrue(error?.message.orEmpty(), error?.message.orEmpty().startsWith("The check timed out\nThe install may still finish"))
        // The install, then one check per attempt.
        assertEquals(1 + 5, commands.size)
    }

    @Test
    fun `an install committed a moment after adb gave up is still found`() {
        val commands = mutableListOf<String>()
        var checks = 0
        val executor =
            installExecutor(commands, checkOutput = "") { _ ->
                checks++
                // Not there on the first two checks, then updated.
                if (checks < 3) {
                    "package:com.example.hello\n    lastUpdateTime=2026-12-09 17:00:00\n"
                } else {
                    "package:com.example.hello\n    lastUpdateTime=2026-12-09 18:39:51\n"
                }
            }

        val output = executor.adbInstallApk("/workspace/app.apk")

        assertTrue(output, output.startsWith("Installed com.example.hello."))
        assertEquals(3, checks)
    }

    @Test
    fun `install time check needs the package listed and updated after the start`() {
        val zone = java.time.ZoneOffset.UTC
        val start = java.time.LocalDateTime.of(2026, 12, 9, 18, 39, 50, 400_000_000).atZone(zone).toInstant().toEpochMilli()
        val listed = "package:com.example.hello\nlastUpdateTime=2026-12-09 18:39:50"

        assertTrue(isInstalledSince(listed, "com.example.hello", start, zone))
        assertFalse(isInstalledSince(listed.replace("18:39:50", "18:39:48"), "com.example.hello", start, zone))
        assertFalse(isInstalledSince("lastUpdateTime=2026-12-09 18:39:50", "com.example.hello", start, zone))
        assertFalse(
            isInstalledSince("package:com.example.hello.other\nlastUpdateTime=2026-12-09 18:39:50", "com.example.hello", start, zone),
        )
    }

    private fun installExecutor(
        commands: MutableList<String>,
        checkOutput: String,
        check: (String) -> String = { checkOutput },
    ) = AppAndroidControlExecutor(
        context = ContextWrapper(null),
        adbStateProvider = { AdbConnectionState.Connected(40097) },
        adbShellRunner =
            AdbShellRunner { command, _ ->
                commands += command
                if (command.contains(" install -r ")) {
                    LocalRuntimeCommandResult(exitCode = 124, output = "The check timed out")
                } else {
                    LocalRuntimeCommandResult(exitCode = 0, output = check(command))
                }
            },
        apkPackageName = { "com.example.hello" },
        clock = { java.time.LocalDateTime.of(2026, 12, 9, 18, 39, 49).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() },
        sleep = {},
    )
}
