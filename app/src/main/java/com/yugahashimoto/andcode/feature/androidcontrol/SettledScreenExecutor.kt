package com.yugahashimoto.andcode.feature.androidcontrol

import android.os.SystemClock
import org.json.JSONObject

/**
 * Makes a read that follows an action show what the action did.
 *
 * Agents send an action and the next read together, so the read ran before the screen had reacted. It returned
 * the page from before the action, an empty one, or an error because an app that was just launched had no window
 * yet, and the model spent another turn on reading again.
 *
 * The first read or screenshot after an action therefore waits until the screen differs from the one before the
 * action and has then stayed the same for [STABLE_MILLIS]. Some actions change nothing, and some screens never stand
 * still, so [LIMIT_MILLIS] after the action it takes what is there, or after [BLIND_MILLIS] where nothing can be read,
 * as in most games. Without a recent action nothing waits.
 *
 * A page that changes by itself, such as a running stopwatch, can pass for the page that a tap opened. That matters most
 * when an app is opened from the chat in which the agent works, because that chat changes all the time. An action that
 * leaves the app in front therefore counts only once another one is there.
 */
internal class SettledScreenExecutor(
    private val delegate: AndroidControlExecutor,
    private val ownPackage: String,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : AndroidControlExecutor by delegate {
    /** The screen just before the last action, null when it could not be read. */
    private var before: Screen? = null

    /** The app that the last action leaves, null when it may stay in the same one. */
    private var leftApp: String? = null

    /** When the last action was done, null once a read has waited for it. */
    private var actedAt: Long? = null

    override fun launchApp(packageName: String) = act(leaves = { it != packageName }) { delegate.launchApp(packageName) }

    // A link may open in the app that is in front already, but not in the chat.
    override fun openUrl(url: String) = act(leaves = { it == ownPackage }) { delegate.openUrl(url) }

    override fun shareText(
        text: String,
        subject: String?,
    ) = act(leaves = { it == ownPackage }) { delegate.shareText(text, subject) }

    override fun uiTap(
        x: Float?,
        y: Float?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): Boolean = act { delegate.uiTap(x, y, text, contentDescription, resourceId) }

    override fun uiSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean = act { delegate.uiSwipe(startX, startY, endX, endY, durationMs) }

    override fun uiInputText(
        text: String,
        resourceId: String?,
        targetText: String?,
    ): Boolean = act { delegate.uiInputText(text, resourceId, targetText) }

    override fun uiGlobalAction(action: String): Boolean = act { delegate.uiGlobalAction(action) }

    override fun uiSnapshot(maxNodes: Int): JSONObject =
        settledScreen()?.takeIf { it.elements.size <= maxNodes }?.read ?: delegate.uiSnapshot(maxNodes)

    override fun adbScreenshotWithNote(outputGuestPath: String): ScreenshotResult {
        settledScreen()
        return delegate.adbScreenshotWithNote(outputGuestPath)
    }

    /** [leaves] says whether the action opens another app than the one in front, which it gets. */
    private fun <T> act(
        leaves: (inFront: String) -> Boolean = { false },
        action: () -> T,
    ): T {
        // Not what the agent saw last: the page may have loaded more since then.
        val current = screenOrNull()
        return action().also { performed ->
            if (performed != false) {
                before = current
                leftApp = current?.app?.takeIf(leaves)
                actedAt = clock()
            }
        }
    }

    /** Null when there was no recent action, or the screen did not settle in time. */
    private fun settledScreen(): Screen? {
        val start = actedAt ?: return null
        actedAt = null
        var previous: Screen? = null
        var sameSince = 0L
        var readable = leftApp != null || before?.elements?.isEmpty() != true
        while (clock() - start < if (readable) LIMIT_MILLIS else BLIND_MILLIS) {
            val screen = screenOrNull()
            val now = clock()
            if (screen == null || !screen.isSameAs(previous)) sameSince = now
            if (screen != null && hasReacted(screen) && now - sameSince >= STABLE_MILLIS) return screen
            readable = readable || screen?.elements?.isNotEmpty() == true
            previous = screen
            sleep(PAUSE_MILLIS)
        }
        return null
    }

    private fun hasReacted(screen: Screen) =
        screen.elements.isNotEmpty() && if (leftApp == null) !screen.isSameAs(before) else screen.app != leftApp

    /** Always reads as much as possible, so that two reads can be compared. */
    private fun screenOrNull(): Screen? = runCatching { Screen(delegate.uiSnapshot(AndroidUiTreeSerializer.MAX_NODES_LIMIT)) }.getOrNull()

    /** What [uiSnapshot] returned, with its elements as text to compare them. */
    private class Screen(val read: JSONObject) {
        val app: String = read.optString("packageName")
        val elements = read.getJSONArray("elements").let { all -> List(all.length()) { all.get(it).toString() } }

        fun isSameAs(other: Screen?) = app == other?.app && elements == other.elements
    }

    private companion object {
        const val LIMIT_MILLIS = 2_000L
        const val BLIND_MILLIS = 1_000L
        const val STABLE_MILLIS = 200L
        const val PAUSE_MILLIS = 100L
    }
}
