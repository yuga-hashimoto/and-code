package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Owns `~/.gemini/antigravity-cli/settings.json` inside the guest rootfs.
 *
 * The file is built with the JSON serializer rather than a string literal, and it is repaired on
 * every sign-in rather than only at install time: a rootfs written by an older build can carry a
 * malformed file, and the official CLI then logs `settings file is malformed` and silently falls
 * back to defaults - which re-enables the alternate screen buffer and makes the sign-in transcript
 * far harder to read.
 */
object AntigravityGuestSettings {
    internal const val RELATIVE_PATH = "root/.gemini/antigravity-cli/settings.json"
    private const val TRUSTED_WORKSPACES_KEY = "trustedWorkspaces"

    /**
     * The one-shot `--print` bridge has no channel to answer per-tool review prompts, so
     * `request-review` makes agy treat every tool call - `read_file`, `list_dir`, shell - as
     * denied by the user. The session's `--mode` flag is what scopes what the agent may do;
     * this setting only has to stop the unanswerable prompts.
     */
    const val TOOL_PERMISSION = "always-proceed"

    private val json = Json { prettyPrint = true }

    private val defaultSettings: JsonObject =
        JsonObject(
            mapOf(
                "altScreenMode" to JsonPrimitive("never"),
                "notifications" to JsonPrimitive(false),
                "enableTelemetry" to JsonPrimitive(false),
                "toolPermission" to JsonPrimitive(TOOL_PERMISSION),
                TRUSTED_WORKSPACES_KEY to JsonArray(listOf(JsonPrimitive(WorkspaceFolders.WORKSPACE_ROOT))),
            ),
        )

    val content: String = json.encodeToString(JsonObject.serializer(), defaultSettings) + "\n"

    @Synchronized
    fun write(rootfs: File) {
        writeAtomically(File(rootfs, RELATIVE_PATH), defaultSettings)
    }

    @Synchronized
    fun repair(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspace: String? = null,
    ) {
        val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
        runCatching {
            val settings = File(rootfs, RELATIVE_PATH)
            val parsed =
                if (settings.isFile) {
                    runCatching { Json.parseToJsonElement(settings.readText()) }.getOrNull() as? JsonObject
                } else {
                    null
                }
            val validParsed = parsed?.takeIf(::isValid)
            val alreadyValid = validParsed != null
            val base = validParsed ?: defaultSettings
            val targetWorkspace = workspace?.trim()?.takeIf { it.isNotEmpty() }?.let(WorkspaceFolders::normalize)
            if (targetWorkspace == null) {
                if (!alreadyValid) writeAtomically(settings, defaultSettings)
                return@runCatching
            }
            val trustedArray = base[TRUSTED_WORKSPACES_KEY] as? JsonArray
            val existingTrusted =
                trustedArray
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
                    ?: listOf(WorkspaceFolders.WORKSPACE_ROOT)
            if (alreadyValid && trustedArray != null && targetWorkspace in existingTrusted) return@runCatching
            val updatedTrusted = (existingTrusted + targetWorkspace).distinct()
            val updated =
                JsonObject(
                    base + (TRUSTED_WORKSPACES_KEY to JsonArray(updatedTrusted.map(::JsonPrimitive))),
                )
            writeAtomically(settings, updated)
        }
    }

    private fun writeAtomically(
        file: File,
        settingsObject: JsonObject,
    ) {
        file.parentFile?.mkdirs()
        val serialized = json.encodeToString(JsonObject.serializer(), settingsObject) + "\n"
        val staged = File(file.parentFile, "${file.name}.tmp-${System.nanoTime()}")
        try {
            staged.writeText(serialized)
            check(staged.renameTo(file)) { "Unable to update ${file.name}" }
        } finally {
            if (staged.exists()) staged.delete()
        }
    }

    /**
     * Valid means usable by the current build, not merely parseable: installs provisioned before
     * the tool-permission fix still carry a parseable `request-review` file that denies every tool
     * call, so the value itself has to be checked for [repair] to ever heal them.
     */
    private fun isValid(parsed: JsonObject): Boolean =
        parsed["toolPermission"]?.let { it is JsonPrimitive && it.content == TOOL_PERMISSION } == true
}
