package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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

        val response = callBridge(bridge, "deviceInfo")
        assertFalse(response.getBoolean("ok"))
        assertEquals(AndroidControlBridge.DISABLED_ERROR, response.getString("error"))
        assertEquals(0, executor.calls)
    }

    @Test
    fun `when enabled all phase 1 operations execute and return structured data`() {
        val executor = FakeExecutor()
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { true },
                executor = executor,
                clock = { 2_000L },
            )

        val info = callBridge(bridge, "deviceInfo")
        assertTrue(info.getBoolean("ok"))
        assertEquals("Pixel", info.getJSONObject("data").getJSONObject("device").getString("model"))

        val clipSet = callBridge(bridge, "clipboardSet", JSONObject().put("text", "copied text"))
        assertTrue(clipSet.getBoolean("ok"))
        assertEquals("copied text", executor.clipboard)

        val clipGet = callBridge(bridge, "clipboardGet")
        assertTrue(clipGet.getBoolean("ok"))
        assertEquals("copied text", clipGet.getJSONObject("data").getString("text"))

        val apps = callBridge(bridge, "listApps", JSONObject().put("query", "settings"))
        assertTrue(apps.getBoolean("ok"))
        assertEquals(1, apps.getJSONObject("data").getInt("count"))
        assertEquals(
            "com.android.settings",
            apps.getJSONObject("data").getJSONArray("apps").getJSONObject(0).getString("packageName"),
        )

        val launch = callBridge(bridge, "launchApp", JSONObject().put("packageName", "com.android.settings"))
        assertTrue(launch.getBoolean("ok"))
        assertEquals("com.android.settings", executor.lastLaunched)

        val openUrl = callBridge(bridge, "openUrl", JSONObject().put("url", "https://example.com"))
        assertTrue(openUrl.getBoolean("ok"))
        assertEquals("https://example.com", executor.lastUrl)

        val share = callBridge(bridge, "shareText", JSONObject().put("text", "hi").put("subject", "subj"))
        assertTrue(share.getBoolean("ok"))
        assertEquals("hi" to "subj", executor.lastShared)

        val notif = callBridge(bridge, "postNotification", JSONObject().put("title", "Done").put("body", "Build passed"))
        assertTrue(notif.getBoolean("ok"))
        assertEquals(41001, notif.getJSONObject("data").getInt("notificationId"))
        assertEquals("Done" to "Build passed", executor.lastNotification)
    }

    @Test
    fun `invalid url scheme and expired requests are rejected`() {
        val executor = FakeExecutor()
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { true },
                executor = executor,
                clock = { 200_000L },
            )

        val badUrl = callBridge(bridge, "openUrl", JSONObject().put("url", "file:///etc/passwd"), createdAtMs = 199_000L)
        assertFalse(badUrl.getBoolean("ok"))
        assertTrue(badUrl.getString("error").contains("http"))

        val expired = callBridge(bridge, "deviceInfo", createdAtMs = 1_000L)
        assertFalse(expired.getBoolean("ok"))
        assertTrue(expired.getString("error").contains("expired"))
        assertEquals(0, executor.calls)
    }
}
