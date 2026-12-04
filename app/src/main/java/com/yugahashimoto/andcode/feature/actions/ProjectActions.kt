package com.yugahashimoto.andcode.feature.actions

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.runtime.local.AntigravitySandboxLauncher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Where an action was defined. Only [PROJECT] actions need the user's trust: they come from
 * whatever repository was cloned, while [GLOBAL] ones were typed into the app's own settings.
 */
enum class ProjectActionSource {
    PROJECT,
    GLOBAL,
}

/**
 * One named shell command shown as a row in the chat screen's Tools panel (issue #469).
 *
 * [command] is kept as written; `${project}` and `${path}` are only filled in when it runs, see
 * [ProjectActionCommand.resolve].
 */
data class ProjectAction(
    val label: String,
    val command: String,
    /** Ask before every run, for commands with side effects worth a second look. */
    val confirm: Boolean = false,
    /** Run in the Terminal instead of the output sheet, for commands that prompt or run long. */
    val interactive: Boolean = false,
    val source: ProjectActionSource = ProjectActionSource.PROJECT,
)

/** What reading a list of actions gave. */
sealed interface ProjectActionsParse {
    data class Parsed(val actions: List<ProjectAction>) : ProjectActionsParse

    /** The text is not the expected JSON; [reason] is for the log and the settings editor. */
    data class Malformed(val reason: String) : ProjectActionsParse
}

/**
 * Reads the action list format shared by a project's `.and-code/actions.json` and the global list in
 * Settings:
 * ```json
 * {"actions": [
 *   {"label": "Test", "command": "npm test"},
 *   {"label": "Send", "command": "handoff send ${project}", "confirm": true},
 *   {"label": "Resume", "command": "handoff resume ${project} --wait", "interactive": true}
 * ]}
 * ```
 * Unknown fields are ignored, so a file written for a newer AndCode still loads here. An entry
 * without a label or a command is skipped rather than failing the whole list: the rest of the file is
 * still useful. Text that is not this shape at all is [ProjectActionsParse.Malformed], which the Tools
 * panel shows as one short error row instead of silently showing nothing: the user wrote the file
 * and expects rows, so saying it could not be read is more helpful than an empty panel. Blank text is
 * an empty list, not an error.
 */
object ProjectActionsParser {
    /** Next to `.and-code/startup-commands.json`, which the runtime reads from the workspace root. */
    const val FILE_RELATIVE_PATH = ".and-code/actions.json"

    /** A panel row per action; a file listing hundreds is a mistake, not a menu. */
    const val MAX_ACTIONS = 50

    private val json =
        Json {
            ignoreUnknownKeys = true
        }

    fun parse(
        text: String,
        source: ProjectActionSource,
    ): ProjectActionsParse {
        if (text.isBlank()) return ProjectActionsParse.Parsed(emptyList())
        val file =
            try {
                json.decodeFromString<ActionsFile>(text)
            } catch (e: SerializationException) {
                return ProjectActionsParse.Malformed(e.message.orEmpty())
            } catch (e: IllegalArgumentException) {
                return ProjectActionsParse.Malformed(e.message.orEmpty())
            }
        val actions =
            file.actions.mapNotNull { entry ->
                val label = entry.label.trim()
                val command = entry.command.trim()
                if (label.isEmpty() || command.isEmpty()) return@mapNotNull null
                ProjectAction(
                    label = label,
                    command = command,
                    confirm = entry.confirm,
                    interactive = entry.interactive,
                    source = source,
                )
            }
        return ProjectActionsParse.Parsed(actions.take(MAX_ACTIONS))
    }

    @Serializable
    private data class ActionsFile(
        @SerialName("actions") val actions: List<ActionEntry> = emptyList(),
    )

    @Serializable
    private data class ActionEntry(
        @SerialName("label") val label: String = "",
        @SerialName("command") val command: String = "",
        @SerialName("confirm") val confirm: Boolean = false,
        @SerialName("interactive") val interactive: Boolean = false,
    )
}

/** Turns an action's command into what the shell runs for one project. */
object ProjectActionCommand {
    private val VARIABLE = Regex("""\$\{(project|path)\}""")

    /**
     * Replaces `${project}` (the folder name) and `${path}` (the absolute path in the sandbox) with
     * shell-quoted values, so a folder named `a b; rm -rf ~` is one harmless argument. Being quoted
     * already, the variables must not be put in quotes in the command. Both are replaced in one pass,
     * so a folder whose name contains `${path}` is not expanded a second time. Anything else that
     * looks like a variable, `${HOME}` for example, is left for the shell.
     */
    fun resolve(
        command: String,
        projectPath: String,
    ): String =
        VARIABLE.replace(command) { match ->
            val value = if (match.groupValues[1] == "project") projectName(projectPath) else projectPath
            // The lambda form takes its result literally, so `$` and `\` in a name need no escaping.
            AntigravitySandboxLauncher.shellQuote(value)
        }

    /** The folder name, the same way the Files row names a workspace it does not know. */
    fun projectName(projectPath: String): String = projectPath.trimEnd('/').substringAfterLast('/').ifBlank { projectPath }
}

/**
 * Remembers which version of each project's actions file the user agreed to run, like VS Code's
 * workspace trust. The key is the project path in the sandbox, the value the SHA-256 of the file's
 * bytes, so any change to the file (a `git pull` that edits a command) asks again.
 */
interface ProjectActionTrustStore {
    fun trustedHash(projectPath: String): String?

    fun trust(
        projectPath: String,
        hash: String,
    )
}

/** For tests and previews. */
class InMemoryProjectActionTrustStore : ProjectActionTrustStore {
    private val hashes = mutableMapOf<String, String>()

    override fun trustedHash(projectPath: String): String? = synchronized(hashes) { hashes[projectPath] }

    override fun trust(
        projectPath: String,
        hash: String,
    ) {
        synchronized(hashes) { hashes[projectPath] = hash }
    }
}

object ProjectActionTrust {
    fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Whether running [action] has to ask first. Global actions never do; a project's do until the
     * user accepted exactly the contents ([fileHash]) the action was read from.
     */
    fun needsPrompt(
        action: ProjectAction,
        fileHash: String?,
        trustedHash: String?,
    ): Boolean = action.source == ProjectActionSource.PROJECT && (fileHash == null || fileHash != trustedHash)
}

/** A project's actions file as read from the device: the raw bytes are what trust is given to. */
data class ProjectActionsFile(
    val bytes: ByteArray,
) {
    val hash: String by lazy { ProjectActionTrust.hash(bytes) }
    val text: String get() = bytes.decodeToString()

    override fun equals(other: Any?): Boolean = other is ProjectActionsFile && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()
}

/**
 * Finds a project's actions file on the app's side of the sandbox, so listing the rows needs no
 * guest process. A project lives in the shared workspace (`/workspace/...`), on device storage, or
 * elsewhere in the rootfs; each maps to a host directory the same way PRoot binds it.
 */
class ProjectActionsFileReader(
    private val workspaceHostDir: File,
    private val rootfsHostDir: () -> File?,
    private val deviceStorage: () -> DeviceStorage.Mounts = DeviceStorage::mounts,
) {
    /** The file's bytes, or null when the project has none or it cannot be read. */
    fun read(projectPath: String): ProjectActionsFile? =
        runCatching {
            val directory = hostDirectory(projectPath) ?: return null
            val file = File(directory, ProjectActionsParser.FILE_RELATIVE_PATH)
            // A link could point anywhere in the app's storage; the trust prompt is about this file only.
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) return null
            if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
            ProjectActionsFile(file.readBytes())
        }.getOrNull()

    internal fun hostDirectory(projectPath: String): File? {
        if (!projectPath.startsWith("/")) return null
        // A path that climbs out of its mount names something the sandbox would not show either.
        if (projectPath.split('/').any { it == ".." }) return null
        DeviceStorage.hostDirectory(deviceStorage(), projectPath)?.let { return it }
        val relative = projectPath.trim('/')
        return when {
            projectPath == WORKSPACE || projectPath.startsWith("$WORKSPACE/") ->
                File(workspaceHostDir, relative.removePrefix(WORKSPACE.trimStart('/')).trimStart('/'))
            else -> rootfsHostDir()?.let { File(it, relative) }
        }
    }

    private companion object {
        const val WORKSPACE = "/workspace"

        /** Generous for a list of commands; a bigger file is not one. */
        const val MAX_FILE_BYTES = 256L * 1024
    }
}
