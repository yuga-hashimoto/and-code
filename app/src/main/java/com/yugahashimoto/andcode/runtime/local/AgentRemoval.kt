package com.yugahashimoto.andcode.runtime.local

/**
 * Where removing an agent from the device stands (#602), kept apart from the install status so a
 * failed removal is not shown as a failed install with a retry-install button under it.
 */
data class AgentRemoval(
    val removing: Boolean = false,
    /** Why the last removal failed; cleared when another one starts. */
    val error: String? = null,
)

/** The reason for a failed removal, with the underlying cause when it adds anything. */
internal fun Throwable.removalMessage(fallback: String): String {
    val detail = cause?.message?.takeIf { it.isNotBlank() && it != message }
    return listOfNotNull(message?.takeIf { it.isNotBlank() }, detail).joinToString(": ").ifBlank { fallback }
}
