package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlBridge
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlExecutor
import com.yugahashimoto.andcode.feature.androidcontrol.CapabilitiesStatus
import com.yugahashimoto.andcode.feature.androidcontrol.ScreenshotResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class AgentDisplayRoutingExecutorTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** The main-screen executor: records every call and answers with an empty value of the right type. */
    private val baseCalls = mutableListOf<String>()
    private val base: AndroidControlExecutor =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AndroidControlExecutor::class.java)) { _, method, _ ->
            baseCalls += method.name
            when (method.returnType) {
                java.lang.Boolean.TYPE -> true
                JSONObject::class.java -> JSONObject()
                CapabilitiesStatus::class.java -> CapabilitiesStatus(false, false, false, null)
                String::class.java -> "/workspace/main-screen.png"
                else -> null
            }
        } as AndroidControlExecutor

    private class RecordingTools : AgentDisplayTools {
        val calls = mutableListOf<String>()
        var focusedPackage: String? = null
        var urlHandler: String? = null
        var screenshotNote: String? = null

        override fun launchApp(
            displayId: Int,
            packageName: String,
        ) {
            calls += "launchApp $displayId $packageName"
        }

        override fun openUrl(
            displayId: Int,
            url: String,
        ) {
            calls += "openUrl $displayId $url"
        }

        override fun uiSnapshot(
            displayId: Int,
            maxNodes: Int,
        ): JSONObject {
            calls += "uiSnapshot $displayId"
            return JSONObject().put("count", 0)
        }

        override fun uiTap(
            displayId: Int,
            x: Float?,
            y: Float?,
            text: String?,
            contentDescription: String?,
            resourceId: String?,
        ): Boolean {
            calls += "uiTap $displayId $x $y $text"
            return true
        }

        override fun uiSwipe(
            displayId: Int,
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long,
        ): Boolean {
            calls += "uiSwipe $displayId"
            return true
        }

        override fun uiInputText(
            displayId: Int,
            text: String,
            resourceId: String?,
            targetText: String?,
        ): Boolean {
            calls += "uiInputText $displayId $text"
            return true
        }

        override fun keyEvent(
            displayId: Int,
            keyCode: Int,
        ): Boolean {
            calls += "keyEvent $displayId $keyCode"
            return true
        }

        override fun screenshot(
            displayId: Int,
            outputGuestPath: String,
        ): ScreenshotResult {
            calls += "screenshot $displayId $outputGuestPath"
            return ScreenshotResult(outputGuestPath, screenshotNote)
        }

        override fun urlHandlerPackage(url: String): String? = urlHandler

        override fun mainScreenFocusedPackage(): String? = focusedPackage
    }

    private val tools = RecordingTools()

    private fun bridge(route: AgentDisplayRoute) =
        AndroidControlBridge(
            workspaceDir = folder.root,
            isEnabled = { true },
            executor = AgentDisplayRoutingExecutor(base, { route }, tools),
            clock = { 2_000L },
        )

    private fun call(
        bridge: AndroidControlBridge,
        op: String,
        args: JSONObject = JSONObject(),
    ): JSONObject {
        val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        File(pending, "req-1.json").writeText(
            JSONObject().put("op", op).put("args", args).put("createdAtMs", 1_000L).toString(),
        )
        bridge.pollOnce()
        val responseFile = File(bridge.bridgeDir, "responses/req-1.json")
        return JSONObject(responseFile.readText()).also { responseFile.delete() }
    }

    private val uiRequests =
        listOf(
            "launchApp" to JSONObject().put("packageName", "com.example.hello"),
            "openUrl" to JSONObject().put("url", "https://example.com"),
            "uiSnapshot" to JSONObject(),
            "uiTap" to JSONObject().put("text", "OK"),
            "uiTap" to JSONObject().put("x", 10).put("y", 20),
            "uiSwipe" to JSONObject().put("startX", 1).put("startY", 2).put("endX", 3).put("endY", 4),
            "uiInputText" to JSONObject().put("text", "hi"),
            "uiGlobalAction" to JSONObject().put("action", "back"),
            "uiGlobalAction" to JSONObject().put("action", "home"),
        )

    @Test
    fun `with the display lost every UI tool fails and nothing is reached`() {
        val message = AgentDisplayMessages.notRunning("Wireless Debugging disconnected")
        val bridge = bridge(AgentDisplayRoute.Unavailable(message))

        uiRequests.forEach { (op, args) ->
            val response = call(bridge, op, args)
            assertFalse(op, response.getBoolean("ok"))
            assertEquals(op, message, response.getString("error"))
        }
        assertTrue(baseCalls.toString(), baseCalls.isEmpty())
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }

    @Test
    fun `with the display ready every UI tool acts on it and the main screen is not touched`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))

        uiRequests.forEach { (op, args) ->
            val ok = call(bridge, op, args).getBoolean("ok")
            // Home has no meaning on the agent display and is refused.
            assertEquals(op + args, args.optString("action") != "home", ok)
        }
        assertEquals(
            listOf(
                "launchApp 7 com.example.hello",
                "openUrl 7 https://example.com",
                "uiSnapshot 7",
                "uiTap 7 null null OK",
                "uiTap 7 10.0 20.0 null",
                "uiSwipe 7",
                "uiInputText 7 hi",
                "keyEvent 7 4",
            ),
            tools.calls,
        )
        assertTrue(baseCalls.toString(), baseCalls.isEmpty())
    }

    @Test
    fun `with the setting off the tools go to the main screen executor as before`() {
        val bridge = bridge(AgentDisplayRoute.MainScreen)

        uiRequests.forEach { (op, args) ->
            assertTrue(op, call(bridge, op, args).getBoolean("ok"))
        }
        assertEquals(
            listOf(
                "launchApp",
                "openUrl",
                "uiSnapshot",
                "uiTap",
                "uiTap",
                "uiSwipe",
                "uiInputText",
                "uiGlobalAction",
                "uiGlobalAction",
            ),
            baseCalls,
        )
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }

    @Test
    fun `home is refused on the agent display with an explanation and sends nothing`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))

        val response = call(bridge, "uiGlobalAction", JSONObject().put("action", "home"))
        assertFalse(response.getBoolean("ok"))
        assertEquals(AgentDisplayMessages.NO_HOME, response.getString("error"))
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }

    @Test
    fun `launching the app that is open on the main screen is refused`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))
        tools.focusedPackage = "com.android.settings"

        val response = call(bridge, "launchApp", JSONObject().put("packageName", "com.android.settings"))
        assertFalse(response.getBoolean("ok"))
        assertEquals(AgentDisplayMessages.openOnYourScreen("com.android.settings"), response.getString("error"))
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }

    @Test
    fun `opening a url whose handler is open on the main screen is refused`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))
        tools.focusedPackage = "org.browser"
        tools.urlHandler = "org.browser"

        val response = call(bridge, "openUrl", JSONObject().put("url", "https://example.com"))
        assertFalse(response.getBoolean("ok"))
        assertEquals(AgentDisplayMessages.openOnYourScreen("org.browser"), response.getString("error"))
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }

    @Test
    fun `an app that is not in front on the main screen may be launched`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))
        tools.focusedPackage = "com.android.settings"

        assertTrue(call(bridge, "launchApp", JSONObject().put("packageName", "com.example.hello")).getBoolean("ok"))
        assertEquals(listOf("launchApp 7 com.example.hello"), tools.calls)
    }

    @Test
    fun `with the setting off a launch is not checked against the main screen`() {
        val bridge = bridge(AgentDisplayRoute.MainScreen)
        tools.focusedPackage = "com.android.settings"

        assertTrue(call(bridge, "launchApp", JSONObject().put("packageName", "com.android.settings")).getBoolean("ok"))
        assertEquals(listOf("launchApp"), baseCalls)
    }

    @Test
    fun `recents, notifications and quick settings are refused on the agent display and send nothing`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))

        listOf("recents", "notifications", "quick_settings").forEach { action ->
            val response = call(bridge, "uiGlobalAction", JSONObject().put("action", action))
            assertFalse(action, response.getBoolean("ok"))
            assertTrue(response.getString("error"), response.getString("error").contains("only exists on the user's screen"))
        }
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
        assertTrue(baseCalls.toString(), baseCalls.isEmpty())
    }

    @Test
    fun `tools that never touch the screen are not routed, even with the display lost`() {
        val bridge = bridge(AgentDisplayRoute.Unavailable("gone"))

        listOf("deviceInfo", "clipboardGet", "capabilitiesStatus").forEach { op ->
            assertTrue(op, call(bridge, op).getBoolean("ok"))
        }
        assertEquals(listOf("deviceInfo", "clipboardGet", "capabilitiesStatus"), baseCalls)
    }

    @Test
    fun `a snapshot carries a note when the main screen shows a permission dialog`() {
        val bridge = bridge(AgentDisplayRoute.AgentDisplay(7))

        tools.focusedPackage = "com.google.android.permissioncontroller"
        val withDialog = call(bridge, "uiSnapshot").getJSONObject("data").getJSONObject("snapshot")
        assertEquals(AgentDisplayMessages.PERMISSION_NOTE, withDialog.getString("note"))

        tools.focusedPackage = "com.example.other"
        val without = call(bridge, "uiSnapshot").getJSONObject("data").getJSONObject("snapshot")
        assertFalse(without.has("note"))
    }

    private val shotPath = "/workspace/.and-code/android-bridge/screenshots/screen-2000.png"

    @Test
    fun `with the setting off the screenshot is the main screen one, unchanged`() {
        val response = call(bridge(AgentDisplayRoute.MainScreen), "adbScreenshot")

        assertTrue(response.getBoolean("ok"))
        assertEquals("/workspace/main-screen.png", response.getJSONObject("data").getString("path"))
        assertFalse(response.getJSONObject("data").has("note"))
        assertEquals(listOf("adbScreenshot"), baseCalls)
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }

    @Test
    fun `with the display ready the screenshot is taken from it and the main screen is not touched`() {
        val response = call(bridge(AgentDisplayRoute.AgentDisplay(7)), "adbScreenshot")

        assertTrue(response.getBoolean("ok"))
        assertEquals(shotPath, response.getJSONObject("data").getString("path"))
        assertFalse(response.getJSONObject("data").has("note"))
        assertEquals(listOf("screenshot 7 $shotPath"), tools.calls)
        assertTrue(baseCalls.toString(), baseCalls.isEmpty())
    }

    @Test
    fun `a black frame note reaches the agent`() {
        tools.screenshotNote = AgentDisplayMessages.BLACK_FRAME

        val response = call(bridge(AgentDisplayRoute.AgentDisplay(7)), "adbScreenshot")

        assertTrue(response.getBoolean("ok"))
        assertEquals(shotPath, response.getJSONObject("data").getString("path"))
        assertEquals(
            "The frame is black. The app may use FLAG_SECURE, or nothing has drawn yet.",
            response.getJSONObject("data").getString("note"),
        )
    }

    @Test
    fun `with the display lost the screenshot fails and neither screencap nor the capture is reached`() {
        val message = AgentDisplayMessages.notRunning("Wireless Debugging disconnected")

        val response = call(bridge(AgentDisplayRoute.Unavailable(message)), "adbScreenshot")

        assertFalse(response.getBoolean("ok"))
        assertEquals(message, response.getString("error"))
        assertTrue(baseCalls.toString(), baseCalls.isEmpty())
        assertTrue(tools.calls.toString(), tools.calls.isEmpty())
    }
}
