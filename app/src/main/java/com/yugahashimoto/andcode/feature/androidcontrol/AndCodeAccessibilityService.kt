package com.yugahashimoto.andcode.feature.androidcontrol

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.SparseArray
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayMessages
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayWindowReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in AccessibilityService that lets the `and-code-android` MCP server inspect the active
 * screen and perform UI actions (tap, swipe, text input, global navigation) when the user has
 * enabled both Android device control in AndCode Settings and this Accessibility Service in
 * Android system settings.
 */
class AndCodeAccessibilityService : AccessibilityService() {
    /**
     * Reads the windows of one display; see [AgentDisplayWindowReader]. Below API 30 there is no
     * per-display window list, and the routing never sends a call to the agent display there, so
     * an empty list is enough.
     */
    val displayWindows =
        AgentDisplayWindowReader {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) windowsOnAllDisplays else SparseArray()
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.set(this)
    }

    override fun onInterrupt() {
        // No-op: queries are driven on demand by AndroidControlBridge.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand rootInActiveWindow queries avoid background CPU churn.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance.compareAndSet(this, null)
    }

    /**
     * The tree of the active window, or, with [displayId], of the windows on that display only.
     * With a display the user's screen is never read, and `rootInActiveWindow` is not used.
     */
    fun captureSnapshot(
        maxNodes: Int = AndroidUiTreeSerializer.DEFAULT_MAX_NODES,
        displayId: Int? = null,
    ): UiNodeSnapshot? {
        ensureScreenAllowed(displayId)
        return withRoots(displayId) { roots ->
            val rawBudget = AtomicInteger(maxNodes.coerceIn(1, AndroidUiTreeSerializer.MAX_NODES_LIMIT) * RAW_NODE_BUDGET_MULTIPLIER)
            val maxDepth = AndroidUiTreeSerializer.DEFAULT_MAX_DEPTH
            if (displayId == null) {
                roots.firstOrNull()?.let { toSnapshot(it, depth = 0, maxDepth = maxDepth, remainingBudget = rawBudget) }
            } else {
                val snapshots =
                    roots
                        .filterNot { AndroidUiTreeSerializer.isPackageBlocked(it.packageName?.toString()) }
                        .map { toSnapshot(it, depth = 0, maxDepth = maxDepth, remainingBudget = rawBudget) }
                when (snapshots.size) {
                    0 -> error("UI access is blocked for the sensitive app on the agent display")
                    1 -> snapshots.first()
                    else -> AgentDisplayWindowReader.windowsContainer(snapshots)
                }
            }
        }
    }

    fun performTapAt(
        x: Float,
        y: Float,
        durationMs: Long = DEFAULT_TAP_DURATION_MS,
        displayId: Int? = null,
    ): Boolean {
        ensureScreenAllowed(displayId)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS))
        return dispatchBlocking(gestureOn(displayId, stroke))
    }

    fun performSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS,
        displayId: Int? = null,
    ): Boolean {
        ensureScreenAllowed(displayId)
        val path =
            Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS))
        return dispatchBlocking(gestureOn(displayId, stroke))
    }

    fun clickNode(
        text: String?,
        contentDescription: String?,
        resourceId: String?,
        displayId: Int? = null,
    ): Boolean {
        ensureScreenAllowed(displayId)
        return withRoots(displayId) { roots ->
            roots.any { root -> clickInRoot(root, text, contentDescription, resourceId, displayId) }
        }
    }

    private fun clickInRoot(
        root: AccessibilityNodeInfo,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
        displayId: Int?,
    ): Boolean {
        val target = findNode(root, text, contentDescription, resourceId) ?: return false
        return try {
            if (clickClickableAncestor(target)) return true
            val rect = Rect()
            target.getBoundsInScreen(rect)
            val cx = rect.exactCenterX()
            val cy = rect.exactCenterY()
            if (rect.isEmpty || cx < 0f || cy < 0f) return false
            performTapAt(cx, cy, displayId = displayId)
        } finally {
            if (target !== root) recycleCompat(target)
        }
    }

    fun inputText(
        text: String,
        resourceId: String?,
        hintOrText: String?,
        displayId: Int? = null,
    ): Boolean {
        ensureScreenAllowed(displayId)
        return withRoots(displayId) { roots ->
            roots.any { root -> inputInRoot(root, text, resourceId, hintOrText) }
        }
    }

    private fun inputInRoot(
        root: AccessibilityNodeInfo,
        text: String,
        resourceId: String?,
        hintOrText: String?,
    ): Boolean {
        val target =
            if (!resourceId.isNullOrBlank() || !hintOrText.isNullOrBlank()) {
                findNode(root, hintOrText, hintOrText, resourceId)
            } else {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
            } ?: return false
        return try {
            if (target.isPassword || AndroidUiTreeSerializer.isPackageBlocked(target.packageName?.toString())) {
                return false
            }
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            if (target !== root) recycleCompat(target)
        }
    }

    fun performGlobal(action: String): Boolean {
        ensureScreenUnlocked()
        val code =
            when (action.lowercase()) {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
                else -> throw IllegalArgumentException(
                    "unknown global action: $action (use back, home, recents, notifications, or quick_settings)",
                )
            }
        return performGlobalAction(code)
    }

    private fun ensureScreenUnlocked() {
        check(!isScreenLocked()) { AgentDisplayMessages.LOCKED }
    }

    fun isScreenLocked(): Boolean = (getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true

    /**
     * The checks before a UI tool touches the screen. The lock screen check applies everywhere: the
     * agent acting while the phone is locked is not something the user has agreed to. The
     * foreground-app check is about the user's screen (display 0) and is skipped for the agent
     * display; there the sensitive-package check is made on each window root
     * ([AgentDisplayWindowReader.roots]) and, for gestures, on the topmost window.
     */
    private fun ensureScreenAllowed(displayId: Int? = null) {
        ensureScreenUnlocked()
        if (displayId != null) return
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString()
        recycleCompat(root)
        check(!AndroidUiTreeSerializer.isPackageBlocked(pkg)) {
            "UI access is blocked for sensitive package: $pkg"
        }
    }

    /**
     * The roots to search: the active window's, or with [displayId] those of that display's
     * windows. Recycles them afterwards. With a display this never touches `rootInActiveWindow`.
     */
    private fun <T> withRoots(
        displayId: Int?,
        block: (List<AccessibilityNodeInfo>) -> T,
    ): T {
        val roots = if (displayId == null) listOfNotNull(rootInActiveWindow) else displayWindows.roots(displayId)
        try {
            return block(roots)
        } finally {
            roots.forEach(::recycleCompat)
        }
    }

    private fun gestureOn(
        displayId: Int?,
        stroke: GestureDescription.StrokeDescription,
    ): GestureDescription {
        val builder = GestureDescription.Builder().addStroke(stroke)
        if (displayId != null) {
            // Fail on an empty display rather than let Android pick another one.
            displayWindows.requireGestureAllowed(displayId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setDisplayId(displayId)
            } else {
                error("gestures on another display need Android 11")
            }
        }
        return builder.build()
    }

    private fun clickClickableAncestor(target: AccessibilityNodeInfo): Boolean {
        if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var current = target.parent
        while (current != null) {
            val clicked = current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val next = if (clicked) null else current.parent
            recycleCompat(current)
            if (clicked) return true
            current = next
        }
        return false
    }

    private fun dispatchBlocking(gesture: GestureDescription): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper()) { "dispatchGesture cannot block on the main thread" }
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val dispatched =
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        completed.set(true)
                        latch.countDown()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        completed.set(false)
                        latch.countDown()
                    }
                },
                null,
            )
        if (!dispatched) return false
        latch.await(GESTURE_WAIT_SECONDS, TimeUnit.SECONDS)
        return completed.get()
    }

    private fun toSnapshot(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int,
        remainingBudget: AtomicInteger,
    ): UiNodeSnapshot {
        remainingBudget.decrementAndGet()
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val children = mutableListOf<UiNodeSnapshot>()
        if (depth < maxDepth && remainingBudget.get() > 0) {
            for (i in 0 until node.childCount) {
                if (remainingBudget.get() <= 0) break
                val child = node.getChild(i) ?: continue
                try {
                    if (!AndroidUiTreeSerializer.isPackageBlocked(child.packageName?.toString())) {
                        children.add(toSnapshot(child, depth + 1, maxDepth, remainingBudget))
                    }
                } finally {
                    recycleCompat(child)
                }
            }
        }
        return UiNodeSnapshot(
            className = node.className?.toString(),
            packageName = node.packageName?.toString(),
            text = if (node.isPassword) null else node.text?.toString(),
            contentDescription = if (node.isPassword) null else node.contentDescription?.toString(),
            resourceId = node.viewIdResourceName,
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            clickable = node.isClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            checked = node.isChecked,
            focused = node.isFocused,
            isPassword = node.isPassword,
            children = children,
        )
    }

    private fun findNode(
        node: AccessibilityNodeInfo,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): AccessibilityNodeInfo? {
        if (AndroidUiTreeSerializer.isPackageBlocked(node.packageName?.toString())) return null
        val idMatch =
            !resourceId.isNullOrBlank() &&
                node.viewIdResourceName?.endsWith(resourceId, ignoreCase = true) == true
        // Never match text/contentDescription on password nodes to prevent character-oracle extraction.
        val textMatch =
            !node.isPassword &&
                !text.isNullOrBlank() &&
                node.text?.toString()?.contains(text, ignoreCase = true) == true
        val descMatch =
            !node.isPassword &&
                !contentDescription.isNullOrBlank() &&
                node.contentDescription?.toString()?.contains(contentDescription, ignoreCase = true) == true
        if (idMatch || textMatch || descMatch) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNode(child, text, contentDescription, resourceId)
            if (found != null) {
                if (found !== child) recycleCompat(child)
                return found
            }
            recycleCompat(child)
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (AndroidUiTreeSerializer.isPackageBlocked(node.packageName?.toString())) return null
        if (node.isEditable && !node.isPassword) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) {
                if (found !== child) recycleCompat(child)
                return found
            }
            recycleCompat(child)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun recycleCompat(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }

    companion object {
        private const val DEFAULT_TAP_DURATION_MS = 60L
        private const val DEFAULT_SWIPE_DURATION_MS = 300L
        private const val MIN_GESTURE_MS = 20L
        private const val MAX_GESTURE_MS = 3_000L
        private const val GESTURE_WAIT_SECONDS = 5L
        private const val RAW_NODE_BUDGET_MULTIPLIER = 4

        private val instance = AtomicReference<AndCodeAccessibilityService?>(null)

        fun currentInstance(): AndCodeAccessibilityService? = instance.get()

        fun isRunning(): Boolean = instance.get() != null
    }
}
