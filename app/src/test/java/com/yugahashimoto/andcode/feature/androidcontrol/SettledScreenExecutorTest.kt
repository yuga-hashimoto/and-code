package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class SettledScreenExecutorTest {
    private var now = 10_000L
    private var reads = 0
    private var performed = true

    /** What is on the screen, given the milliseconds since the last action, or 0 before the first one. */
    private var screen: (Long) -> JSONObject = { page("Settings", "Display") }
    private var actedAt: Long? = null
    private val sinceAction get() = actedAt?.let { now - it } ?: 0L

    private val phone =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AndroidControlExecutor::class.java)) { _, method, arguments ->
            when (method.name) {
                "uiSnapshot" -> {
                    reads++
                    cut(screen(sinceAction), arguments[0] as Int).also { now += READ_MILLIS }
                }
                "uiTap", "uiSwipe", "uiInputText", "uiGlobalAction" -> performed.also { actedAt = now }
                "launchApp", "openUrl", "shareText" -> null.also { actedAt = now }
                "adbScreenshotWithNote" -> ScreenshotResult(title(screen(sinceAction)))
                else -> error("unexpected ${method.name}")
            }
        } as AndroidControlExecutor

    private val executor = SettledScreenExecutor(phone, ownPackage = CHAT, clock = { now }, sleep = { now += it })

    @Test
    fun `a read without an action before it is not held up`() {
        repeat(2) { assertEquals("Settings", title(executor.uiSnapshot(50))) }

        assertEquals(2, reads)
    }

    @Test
    fun `a read right after a tap returns the page that the tap opened`() {
        executor.uiSnapshot(200)
        screen = { sinceTap ->
            when {
                sinceTap < 400 -> page("Settings", "Display")
                sinceTap < 550 -> page()
                sinceTap < 850 -> page("Display")
                else -> page("Display", "Brightness", "Dark mode")
            }
        }

        tap()

        assertEquals(3, executor.uiSnapshot(50).getInt("count"))
        assertTrue("took $sinceAction ms", sinceAction < 1_500)
    }

    @Test
    fun `a tap that changes nothing costs about two seconds`() {
        executor.uiSnapshot(50)

        tap()

        assertEquals("Settings", title(executor.uiSnapshot(50)))
        assertTrue("took $sinceAction ms", sinceAction in 2_000..2_300)
    }

    @Test
    fun `a screen that never stands still is returned after about two seconds`() {
        executor.uiSnapshot(50)
        screen = { sinceTap -> page("Video", "$sinceTap") }

        tap()

        assertEquals("Video", title(executor.uiSnapshot(50)))
        assertTrue("took $sinceAction ms", sinceAction in 2_000..2_300)
    }

    @Test
    fun `a read right after a launch waits for the app to open`() {
        screen = { sinceLaunch -> if (sinceLaunch < 700) error("Nothing is open") else page("Settings", "Display") }

        executor.launchApp("com.android.settings")

        assertEquals("Settings", title(executor.uiSnapshot(50)))
    }

    @Test
    fun `a chat that changes while an app opens does not pass for the app`() {
        val actions =
            mapOf(
                "launchApp" to { executor.launchApp("com.android.settings") },
                "openUrl" to { executor.openUrl("https://example.com") },
                "shareText" to { executor.shareText("Hello", null) },
            )
        actions.forEach { (name, open) ->
            actedAt = null
            screen = { sinceOpen ->
                when {
                    sinceOpen < 200 -> page("Chat", "Running 00:14", app = CHAT)
                    sinceOpen < 1_000 -> page("Chat", "Running 00:15", app = CHAT)
                    else -> page("Settings", "Display", app = "com.android.settings")
                }
            }

            open()

            assertEquals(name, "Settings", title(executor.uiSnapshot(50)))
        }
    }

    @Test
    fun `a link that opens in the browser in front does not wait for another app`() {
        screen = { sinceOpen -> if (sinceOpen < 400) page("Cats", app = "browser") else page("Dogs", app = "browser") }

        executor.openUrl("https://example.com/dogs")

        assertEquals("Dogs", title(executor.uiSnapshot(50)))
        assertTrue("took $sinceAction ms", sinceAction < 1_000)
    }

    @Test
    fun `a launch of the app that is in front already is over when its page changes`() {
        screen = { sinceLaunch -> if (sinceLaunch < 300) page("Display", "Brightness") else page("Settings", "Display") }

        executor.launchApp(APP)

        assertEquals("Settings", title(executor.uiSnapshot(50)))
        assertTrue("took $sinceAction ms", sinceAction < 1_000)
    }

    @Test
    fun `every action on the screen makes the next read wait for the new page`() {
        val actions =
            mapOf(
                "uiTap" to { tap() },
                "uiSwipe" to { executor.uiSwipe(500f, 1_500f, 500f, 500f, 300) },
                "uiInputText" to { executor.uiInputText("cats", null, null) },
                "uiGlobalAction" to { executor.uiGlobalAction("back") },
            )
        screen = { sinceAction -> if (sinceAction < 500) page("Settings", "Display") else page("Display", "Brightness") }
        actions.forEach { (name, act) ->
            actedAt = null

            act()

            assertEquals(name, "Display", title(executor.uiSnapshot(50)))
        }
    }

    @Test
    fun `a screenshot of an app without readable elements waits only a second`() {
        screen = { page() }
        executor.uiSnapshot(50)

        tap()
        executor.adbScreenshotWithNote("/workspace/a.jpg")

        assertTrue("took $sinceAction ms", sinceAction in 1_000..1_300)
    }

    @Test
    fun `a screen that was empty only for a moment is waited for as long as any other`() {
        screen = { sinceTap ->
            when {
                sinceTap < 800 -> page()
                sinceTap < 1_150 -> page("Results")
                else -> page("Results", "A cat")
            }
        }

        tap()

        assertEquals(2, executor.uiSnapshot(50).getInt("count"))
    }

    @Test
    fun `an app opened from one without readable elements is waited for as long as any other`() {
        screen = { sinceLaunch -> if (sinceLaunch < 1_300) page(app = "game") else page("Settings", "Display") }

        executor.launchApp("com.android.settings")

        assertEquals("Settings", title(executor.uiSnapshot(50)))
    }

    @Test
    fun `a read still says why it failed when nothing opens`() {
        screen = { error("Nothing is open") }
        executor.launchApp("com.example.gone")

        val failure = assertThrows(IllegalStateException::class.java) { executor.uiSnapshot(50) }

        assertEquals("Nothing is open", failure.message)
    }

    @Test
    fun `a short read is not longer than asked and does not take the old page for a new one`() {
        executor.uiSnapshot(200)
        screen = { sinceTap -> if (sinceTap < 500) page("Settings", "Display") else page("Display", "Brightness") }

        tap()
        val read = executor.uiSnapshot(1)

        assertEquals("Display", title(read))
        assertEquals(1, read.getInt("count"))
    }

    @Test
    fun `a change below the part that a short read shows ends the wait too`() {
        executor.uiSnapshot(200)
        screen = { sinceTap -> if (sinceTap < 300) page("Shop", "0 in basket") else page("Shop", "1 in basket") }

        tap()

        assertEquals("Shop", title(executor.uiSnapshot(1)))
        assertTrue("took $sinceAction ms", sinceAction < 1_000)
    }

    @Test
    fun `a page that loaded more since the last read does not pass for a new page`() {
        screen = { page("Shop") }
        executor.uiSnapshot(50)
        screen = { sinceTap -> if (sinceTap < 500) page("Shop", "Offers") else page("Basket", "Pay") }

        tap()

        assertEquals("Basket", title(executor.uiSnapshot(50)))
    }

    @Test
    fun `a screenshot right after a tap shows the page that the tap opened`() {
        screen = { sinceTap -> if (sinceTap < 500) page("Settings", "Display") else page("Display", "Brightness") }

        tap()

        assertEquals("Display", executor.adbScreenshotWithNote("/workspace/a.jpg").path)
    }

    @Test
    fun `a read after several actions waits for the last one`() {
        executor.uiSnapshot(50)
        tap()
        screen = { page("Search", "cats") }
        tap()
        screen = { sinceTap -> if (sinceTap < 500) page("Search", "cats") else page("Results", "A cat") }

        assertEquals("Results", title(executor.uiSnapshot(50)))
    }

    @Test
    fun `a tap that found nothing to press does not hold up the next read`() {
        executor.uiSnapshot(50)
        performed = false

        tap()
        reads = 0
        executor.uiSnapshot(50)

        assertEquals(1, reads)
    }

    @Test
    fun `only the first read after an action waits`() {
        executor.uiSnapshot(50)
        tap()
        executor.uiSnapshot(50)
        reads = 0

        executor.uiSnapshot(50)

        assertEquals(1, reads)
    }

    private fun tap() = executor.uiTap(10f, 400f, null, null, null)

    private fun title(read: JSONObject) = read.getJSONArray("elements").optJSONObject(0)?.getString("text").orEmpty()

    private fun page(
        vararg texts: String,
        app: String = APP,
    ): JSONObject =
        JSONObject()
            .put("packageName", app)
            .put("elements", JSONArray(texts.map { JSONObject().put("text", it) }))
            .put("count", texts.size)

    private fun cut(
        page: JSONObject,
        maxNodes: Int,
    ): JSONObject {
        val texts = page.getJSONArray("elements").let { all -> List(all.length()) { all.getJSONObject(it).getString("text") } }
        val app = page.getString("packageName")
        return page(*texts.take(maxNodes).toTypedArray(), app = app).put("truncated", texts.size > maxNodes)
    }

    private companion object {
        const val APP = "com.android.settings"
        const val CHAT = "com.yugahashimoto.andcode"
        const val READ_MILLIS = 80L
    }
}
