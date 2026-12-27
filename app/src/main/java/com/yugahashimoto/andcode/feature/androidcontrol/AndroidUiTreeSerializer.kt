package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Kotlin representation of an Android UI node so UI hierarchy serialization,
 * password redaction, and sensitive-app filtering can be unit-tested without Android.
 */
data class UiNodeSnapshot(
    val className: String?,
    val packageName: String?,
    val text: String?,
    val contentDescription: String?,
    val resourceId: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val isPassword: Boolean,
    val children: List<UiNodeSnapshot> = emptyList(),
)

/**
 * Security policy and compact serializer for on-device UI hierarchy snapshots.
 *
 * - Blocks UI capture on password managers and lock-screen packages by default.
 * - Redacts text from password fields (`isPassword == true`) so credentials never reach an agent.
 * - Caps traversal depth and node count to keep MCP token overhead bounded (inspired by mobile-mcp).
 */
object AndroidUiTreeSerializer {
    const val DEFAULT_MAX_NODES = 120
    const val MAX_NODES_LIMIT = 300
    const val DEFAULT_MAX_DEPTH = 14
    const val REDACTED_TEXT = "[REDACTED]"

    const val SELF_PACKAGE_PREFIX = "com.yugahashimoto.andcode"

    private val blockSelfPackageFlag = AtomicBoolean(false)

    private val BLOCKED_PACKAGE_PREFIXES =
        listOf(
            "com.android.systemui.keyguard",
            "com.onepassword.",
            "com.agilebits.onepassword",
            "com.x8bit.bitwarden",
            "com.lastpass.",
            "com.dashlane",
            "keepass2android.",
            "com.kunzisoft.keepass",
            "com.google.android.apps.authenticator2",
            "com.authy.authy",
        )

    /**
     * Enables or disables blocking AndCode's own package (`com.yugahashimoto.andcode*`).
     * Kept off while both root and Termux modes are disabled so agents can still inspect
     * debug builds of AndCode, and enabled whenever either privileged mode is active.
     */
    fun setBlockSelfPackage(blocked: Boolean) {
        blockSelfPackageFlag.set(blocked)
    }

    fun isSelfPackageBlocked(): Boolean = blockSelfPackageFlag.get()

    fun isPackageBlocked(
        packageName: String?,
        blockSelf: Boolean = blockSelfPackageFlag.get(),
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (blockSelf && pkg.startsWith(SELF_PACKAGE_PREFIX)) return true
        return BLOCKED_PACKAGE_PREFIXES.any { prefix -> pkg.startsWith(prefix) }
    }

    fun serialize(
        root: UiNodeSnapshot,
        maxNodes: Int = DEFAULT_MAX_NODES,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
    ): JSONObject {
        val packageName = root.packageName
        require(!isPackageBlocked(packageName)) {
            "UI capture is blocked for sensitive package: $packageName"
        }
        val cap = maxNodes.coerceIn(1, MAX_NODES_LIMIT)
        val elements = JSONArray()
        var index = 0
        var truncated = false

        fun visit(
            node: UiNodeSnapshot,
            depth: Int,
        ) {
            if (depth > maxDepth || isPackageBlocked(node.packageName)) return
            if (elements.length() >= cap) {
                truncated = true
                return
            }
            val safeText =
                when {
                    node.isPassword -> REDACTED_TEXT
                    else -> node.text?.takeIf(String::isNotBlank)
                }
            val safeDesc = if (node.isPassword) null else node.contentDescription?.takeIf(String::isNotBlank)
            val safeResId = node.resourceId?.takeIf(String::isNotBlank)
            val interactive = node.clickable || node.editable || node.scrollable
            val meaningful = interactive || safeText != null || safeDesc != null

            if (meaningful) {
                index++
                val obj =
                    JSONObject()
                        .put("ref", "@$index")
                        .put("bounds", JSONArray(listOf(node.left, node.top, node.right, node.bottom)))
                        .put("center", JSONArray(listOf((node.left + node.right) / 2, (node.top + node.bottom) / 2)))
                node.className?.substringAfterLast('.')?.takeIf(String::isNotBlank)?.let { obj.put("type", it) }
                safeText?.let { obj.put("text", it) }
                safeDesc?.let { obj.put("desc", it) }
                safeResId?.let { obj.put("id", it) }
                if (node.clickable) obj.put("clickable", true)
                if (node.editable) obj.put("editable", true)
                if (node.scrollable) obj.put("scrollable", true)
                if (node.checked) obj.put("checked", true)
                if (node.focused) obj.put("focused", true)
                if (node.isPassword) obj.put("password", true)
                elements.put(obj)
            }
            for (child in node.children) {
                if (elements.length() >= cap) {
                    truncated = true
                    break
                }
                visit(child, depth + 1)
            }
        }

        visit(root, 0)
        return JSONObject()
            .put("packageName", packageName ?: JSONObject.NULL)
            .put("count", elements.length())
            .put("truncated", truncated)
            .put("elements", elements)
    }
}
