# Agent Client Protocol (ACP) Support

AndCode is adding support for the [Agent Client Protocol (ACP)](https://agentclientprotocol.com/) so any ACP-compliant coding agent CLI can be driven through a single JSON-RPC 2.0 over stdio harness instead of building a bespoke protocol adapter per agent.

## Protocol Layer (`core/acp`)

- **`AcpModels.kt`**: Typed JSON-RPC 2.0 and ACP payloads (`initialize`, `session/new`, `session/prompt`, `session/cancel`, `session/update`, `session/request_permission`).
- **`AcpProtocolCodec.kt`**: Newline-delimited JSON-RPC 2.0 encoder/decoder and `session/update` parser handling `agent_message_chunk`, `agent_thought_chunk`, `tool_call`, `tool_call_update`, `current_mode_update`, and forward-compatible `Unknown` events.
- **`AcpStdioClient.kt`**: Bidirectional JSON-RPC 2.0 over stdio transport with serialized writes, request-ID correlation (`CompletableDeferred`), `session/update` dispatch, `session/request_permission` callbacks, automatic `-32601` fallback for unsupported server requests, and clean EOF failure propagation.
- **`AcpEventTranslator.kt`**: Translates ACP `session/update` notifications and permission requests directly into AndCode's native `OpenCodeEvent` stream (`MessageUpdated`, `MessagePartUpdated`, `PermissionAsked`, `SessionIdle`).
- **`AcpAgentConfig.kt`**: Serializable configuration model for registering arbitrary ACP-compliant CLIs (`fx`, `grok-build`, `kimi`, `gemini`, `goose`, etc.) inside PRoot.

## Lifecycle

1. Launch the ACP agent binary inside the on-device PRoot sandbox with piped `stdin` / `stdout`.
2. Send `initialize` (protocol version `1`, client capabilities, and `and-code` client info).
3. Create a workspace-scoped session with `session/new` (`cwd` + configured MCP servers).
4. Stream user turns via `session/prompt` and consume `session/update` notifications into the chat timeline.
5. Surface `session/request_permission` server requests through AndCode's existing tool-approval UI and respond with the selected option or cancellation.
6. Support mid-turn interruption via `session/cancel`.

## Next Integration Steps

- Add an `AcpRuntimeTarget : RuntimeTarget` backed by `AcpProtocolCodec` and a PRoot stdio process supervisor (mirroring `CodexTarget`).
- Expose custom ACP agent configuration in **Settings → Agents** so users can register any ACP-compatible binary installed in the local Linux environment.
