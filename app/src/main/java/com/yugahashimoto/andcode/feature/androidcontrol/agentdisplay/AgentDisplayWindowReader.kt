package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.os.Build
import android.util.SparseArray
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.yugahashimoto.andcode.feature.androidcontrol.UiNodeSnapshot

/**
 * The thin layer between the framework's windows and [AgentDisplayWindows.select], which does the
 * filtering. [windowsOnAllDisplays] is the accessibility service's `getWindowsOnAllDisplays()`.
 *
 * Android lists every display's windows in one call, so the user's screen is in the result too.
 * Only each window's ID, display and layer go into the filter, and no window outside the selection
 * is asked for its root, so nothing about the user's screen is read.
 */
class AgentDisplayWindowReader(
    private val windowsOnAllDisplays: () -> SparseArray<List<AccessibilityWindowInfo>>,
) {
    /**
     * Throws [IllegalStateException] unless display [displayId] has a window and its topmost
     * readable window is not a sensitive app (see [AgentDisplayPolicy.gestureAllowed]). A gesture
     * goes to whatever is on top, so this is the check before every one.
     */
    fun requireGestureAllowed(displayId: Int) {
        val roots = allRoots(displayId)
        try {
            val topmost = roots.firstOrNull()?.packageName?.toString()
            check(roots.isNotEmpty()) { UNREADABLE }
            check(AgentDisplayPolicy.gestureAllowed(topmost)) { blockedMessage(topmost) }
        } finally {
            roots.forEach(::recycle)
        }
    }

    /**
     * Roots of the windows of display [displayId], without the sensitive apps' (so no operation
     * built on this can read or click inside one). The caller recycles them. Throws when there are
     * none, or when every window is a sensitive app's.
     */
    fun roots(displayId: Int): List<AccessibilityNodeInfo> {
        val all = allRoots(displayId)
        check(all.isNotEmpty()) { UNREADABLE }
        val firstPackage = all.first().packageName?.toString()
        val allowed = AgentDisplayPolicy.dropBlocked(all) { it.packageName?.toString() }
        all.filterNot { it in allowed }.forEach(::recycle)
        check(allowed.isNotEmpty()) { blockedMessage(firstPackage) }
        return allowed
    }

    private fun allRoots(displayId: Int): List<AccessibilityNodeInfo> {
        val windows = windows(displayId)
        try {
            return windows.mapNotNull { it.root }
        } finally {
            windows.forEach(::recycle)
        }
    }

    private fun blockedMessage(packageName: String?) = AgentDisplayMessages.blockedPackage(packageName)

    /** The package of the topmost readable window of display [displayId]. Throws when there is none. */
    fun topmostPackage(displayId: Int): String? {
        val roots = allRoots(displayId)
        try {
            check(roots.isNotEmpty()) { UNREADABLE }
            return roots.first().packageName?.toString()
        } finally {
            roots.forEach(::recycle)
        }
    }

    /**
     * The package of the window with focus on the user's screen, to tell whether a permission
     * dialog is up there. Nothing else about that screen is read. Null when unknown.
     */
    fun mainScreenFocusedPackage(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val windows = windowsOnAllDisplays()[MAIN_DISPLAY_ID].orEmpty()
        val focused = windows.firstOrNull { it.isFocused } ?: windows.firstOrNull { it.isActive }
        val root = focused?.root ?: return null
        val packageName = root.packageName?.toString()
        recycle(root)
        return packageName
    }

    private fun windows(displayId: Int): List<AccessibilityWindowInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowsApi30(displayId)
        } else {
            error("the agent display needs Android 11")
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun windowsApi30(displayId: Int): List<AccessibilityWindowInfo> {
        val all = windowsOnAllDisplays()
        val byId = HashMap<Int, AccessibilityWindowInfo>()
        val byDisplay = HashMap<Int, List<AgentWindow>>()
        for (index in 0 until all.size()) {
            val display = all.keyAt(index)
            byDisplay[display] =
                all.valueAt(index).orEmpty().map { window ->
                    byId[window.id] = window
                    AgentWindow(id = window.id, displayId = display, layer = window.layer)
                }
        }
        val selected = AgentDisplayWindows.select(byDisplay, displayId).mapNotNull { byId[it.id] }
        byId.values.filterNot { it in selected }.forEach(::recycle)
        check(selected.isNotEmpty()) { AgentDisplayMessages.APP_MOVED }
        return selected
    }

    @Suppress("DEPRECATION")
    private fun recycle(window: AccessibilityWindowInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) runCatching { window.recycle() }
    }

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) runCatching { node.recycle() }
    }

    companion object {
        private const val UNREADABLE = "The agent display has windows, but none can be read yet. Try again in a moment."

        /** One node holding the roots of several windows, so a snapshot can carry all of them. */
        fun windowsContainer(windows: List<UiNodeSnapshot>): UiNodeSnapshot =
            UiNodeSnapshot(
                className = "Windows",
                packageName = windows.first().packageName,
                text = null,
                contentDescription = null,
                resourceId = null,
                left = windows.minOf { it.left },
                top = windows.minOf { it.top },
                right = windows.maxOf { it.right },
                bottom = windows.maxOf { it.bottom },
                clickable = false,
                editable = false,
                scrollable = false,
                checked = false,
                focused = false,
                isPassword = false,
                children = windows,
            )
    }
}
