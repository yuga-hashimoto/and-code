package com.yugahashimoto.andcode.runtime

/** Capabilities exposed by a runtime so the UI never guesses from an implementation class. */
data class RuntimeCapabilities(
    val permissions: Boolean = false,
    val questions: Boolean = false,
    val toolEvents: Boolean = false,
    val providerModelList: Boolean = false,
    val resume: Boolean = false,
    /**
     * True when sending a message while a turn is running must always queue behind it rather than
     * interrupt it, regardless of the user's send-behavior setting.
     *
     * Some runtimes (Antigravity) run each turn as a brand-new one-shot process; "interrupting" it
     * means killing that process outright, which surfaces as a crash rather than a cancellation. See
     * [com.yugahashimoto.andcode.runtime.local.AntigravityRuntime.send] for the failure this avoids.
     */
    val forcesQueue: Boolean = false,
    /** Accepts additional input without cancelling the current run. */
    val supportsSteering: Boolean = false,
    /**
     * True when interrupting a running turn means aborting it before the new prompt is sent, because
     * the runtime silently drops a prompt that arrives while a turn is still in flight.
     *
     * OpenCode's `prompt_async` stores the message and then asks its session runner to run; when the
     * runner is already running it attaches to the run in flight instead of starting one for the new
     * message. If that run is wedged (a tool that never returns) or is already unwinding, the stored
     * prompt is never picked up: the server answers `204 No Content` and the chat waits forever.
     * Aborting first puts the runner back to idle so the prompt starts a run of its own.
     */
    val abortsBeforeInterrupt: Boolean = false,
    /**
     * True when the backend can delete a message (and its parts) out of a session's transcript via
     * [com.yugahashimoto.andcode.runtime.OpenCodeBackend.deleteMessage].
     *
     * Only the OpenCode-backed targets (local and remote) support this today: it maps directly to
     * OpenCode's `DELETE /session/:id/message/:messageId` route, which removes the message without
     * touching file state. Claude Code and Antigravity are driven as CLI processes with no
     * equivalent server-side operation, so they leave this false and the chat UI hides the "edit
     * last message" action rather than fake a local-only edit that would desync from what the
     * runtime actually ran.
     */
    val editMessages: Boolean = false,
    /** Whether the backend can fork an existing session into a new chat via [OpenCodeBackend.forkSession]. */
    val forkSessions: Boolean = false,
    /**
     * True when [com.yugahashimoto.andcode.runtime.OpenCodeBackend.sessionDiff] can return real diff
     * content for this backend, so the chat UI can fetch and render one when a turn changes files.
     *
     * Every on-device agent (OpenCode, Claude Code, Codex, Antigravity) reads the workspace's git
     * state from the shared sandbox, and a remote OpenCode server answers over HTTP, so this is
     * optimistic per backend rather than per workspace — a given workspace might not actually be a
     * git repo, in which case [sessionDiff] itself returns nothing and the UI falls back to a
     * file-list-only view.
     */
    val diffCapable: Boolean = false,
    /**
     * True when the runtime accepts general configuration writes over the API (for example, the
     * raw config editor). OpenCode V2 only takes shell settings over HTTP, so its targets set this
     * false and the settings screens hide those entry points rather than letting the write fail.
     */
    val configEditing: Boolean = false,
    /**
     * True when custom OpenAI-compatible providers can be added, edited, and removed — either via
     * the V1 config patch API ([configEditing]) or by syncing `opencode.json` and restarting the
     * on-device runtime. Remote OpenCode V2 targets leave this false because the app cannot edit
     * config files on another machine.
     */
    val customProviders: Boolean = false,
    /**
     * False when the runtime is known to offer no MCP OAuth endpoints. OpenCode V2 handles MCP
     * sign-in outside its REST API, so its targets turn this off and the MCP screen hides the
     * authenticate/remove-auth actions. Defaults to true so runtimes that never report it keep the
     * per-agent decision the MCP screen already makes.
     */
    val mcpOAuth: Boolean = true,
    /**
     * True when [com.yugahashimoto.andcode.runtime.OpenCodeBackend.writeFile] works, so the code
     * viewer can offer to edit a file.
     *
     * Only the targets whose workspace is a directory on this device can: the on-device agents
     * (OpenCode, Claude Code, Codex, Antigravity) write through the host path of the guest folder.
     * A remote OpenCode server has no write endpoint, so remote targets leave this false and the
     * viewer stays read-only rather than offering an edit that could only fail.
     */
    val fileEditing: Boolean = false,
)
