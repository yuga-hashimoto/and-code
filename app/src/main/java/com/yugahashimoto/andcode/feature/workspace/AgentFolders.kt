package com.yugahashimoto.andcode.feature.workspace

import java.io.File

/**
 * The agents' skill, plugin, command and agent folders in the Linux environment, offered next to
 * the workspace in the file picker (#905).
 *
 * Only these folders are listed, never the agents' home folders around them, because those also
 * hold the sign-in tokens. Each folder is its own [WorkspaceDocumentTree], so a link inside one that
 * points at a token file is neither listed nor opened. The skills folders are created when their
 * agent is set up, so there is somewhere to put the first skill.
 */
internal class AgentFolders(
    private val rootfs: File,
) {
    enum class Kind { SKILLS, PLUGINS, COMMANDS, AGENTS }

    /**
     * One folder: [key] goes into its document ids, [agent] names who reads it, and [path] is where
     * it lives in the environment. [createIn] is the agent's own folder: when that exists and this
     * one does not, it is created.
     */
    data class Entry(
        val key: String,
        val agent: String,
        val kind: Kind,
        val path: String,
        val createIn: String? = null,
    )

    val exists: Boolean get() = File(rootfs, HOME).isDirectory

    /** The folders that exist, creating the skills folders of the agents that are set up. */
    fun entries(): List<Entry> {
        ENTRIES.forEach { entry ->
            val parent = entry.createIn?.let { File(rootfs, it) }
            if (parent != null && parent.isDirectory && !isRedirected(entry)) File(rootfs, entry.path).mkdirs()
        }
        return ENTRIES.filter { File(rootfs, it.path).isDirectory && !isRedirected(it) }
    }

    /** The tree behind a document id of one of the folders, or null when the id names none. */
    fun treeFor(documentId: String): Pair<Entry, WorkspaceDocumentTree>? {
        if (!documentId.startsWith(ROOT_ID) || documentId == ROOT_ID) return null
        val key = documentId.removePrefix(ROOT_ID).substringBefore('/')
        val entry = ENTRIES.firstOrNull { it.key == key }?.takeUnless(::isRedirected) ?: return null
        return entry to WorkspaceDocumentTree(File(rootfs, entry.path), "$ROOT_ID$key/")
    }

    /**
     * True when the folder, or a folder above it, is a link: a skills folder that points at `.` or at
     * the agent's home would make that whole folder, sign-in tokens included, the tree's boundary.
     */
    private fun isRedirected(entry: Entry): Boolean {
        val expected = File(rootfs.canonicalFile, entry.path).path
        val real = runCatching { File(rootfs, entry.path).canonicalPath }.getOrNull() ?: return true
        return real != expected
    }

    /** The id of [entry]'s own folder. */
    fun idOf(entry: Entry): String = "$ROOT_ID${entry.key}/"

    companion object {
        /** The id of the folder that lists the agents' folders. */
        const val ROOT_ID = "agents:"
        private const val HOME = "root"
        private const val CLAUDE = "root/.claude"
        private const val CODEX = "root/.codex"
        private const val OPENCODE = "root/.config/opencode"

        val ENTRIES =
            listOf(
                Entry("claude-skills", "Claude Code", Kind.SKILLS, "$CLAUDE/skills", createIn = CLAUDE),
                Entry("claude-plugins", "Claude Code", Kind.PLUGINS, "$CLAUDE/plugins"),
                Entry("claude-commands", "Claude Code", Kind.COMMANDS, "$CLAUDE/commands"),
                Entry("claude-agents", "Claude Code", Kind.AGENTS, "$CLAUDE/agents"),
                Entry("codex-skills", "Codex", Kind.SKILLS, "$CODEX/skills", createIn = CODEX),
                Entry("opencode-skills", "OpenCode", Kind.SKILLS, "$OPENCODE/skills", createIn = OPENCODE),
                Entry("opencode-plugins", "OpenCode", Kind.PLUGINS, "$OPENCODE/plugins"),
                Entry("opencode-commands", "OpenCode", Kind.COMMANDS, "$OPENCODE/commands"),
                Entry("opencode-agents", "OpenCode", Kind.AGENTS, "$OPENCODE/agents"),
                Entry("shared-skills", ".agents", Kind.SKILLS, "$HOME/.agents/skills", createIn = HOME),
            )
    }
}
