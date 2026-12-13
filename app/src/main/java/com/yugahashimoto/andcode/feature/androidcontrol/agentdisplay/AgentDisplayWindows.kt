package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import com.yugahashimoto.andcode.feature.androidcontrol.AndroidUiTreeSerializer

/**
 * What the filter needs to know about one accessibility window, without framework types so the
 * filter runs on the JVM. [id] is the framework's window ID, which the adapter maps back to the
 * real window.
 */
data class AgentWindow(
    val id: Int,
    val displayId: Int,
    val layer: Int,
)

object AgentDisplayWindows {
    /**
     * The windows of display [displayId] and no others, topmost first.
     *
     * An absent or empty display gives an empty list. That is a result, not a reason to look
     * elsewhere: the answer never includes another display, and in particular never the user's
     * screen. An entry whose own [AgentWindow.displayId] disagrees with the key it is filed under
     * is dropped too, so a mistake in the adapter cannot leak another display.
     */
    fun select(
        windowsByDisplay: Map<Int, List<AgentWindow>>,
        displayId: Int,
    ): List<AgentWindow> =
        windowsByDisplay[displayId]
            .orEmpty()
            .filter { it.displayId == displayId }
            .sortedByDescending { it.layer }
}

/** What the agent may touch on the agent display, decided from package names alone. */
object AgentDisplayPolicy {
    /** [roots] without those whose package is on the sensitive-app blocklist, order kept. */
    fun <T> dropBlocked(
        roots: List<T>,
        packageOf: (T) -> String?,
    ): List<T> = roots.filterNot { AndroidUiTreeSerializer.isPackageBlocked(packageOf(it)) }

    /** A gesture is refused when the topmost window's app is blocked, because the touch would land in it. */
    fun gestureAllowed(topmostPackage: String?): Boolean = !AndroidUiTreeSerializer.isPackageBlocked(topmostPackage)
}
