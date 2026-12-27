# Claude Code on Android

Claude Code is a second local runtime target. It reuses the Alpine Linux rootfs, PRoot launcher,
`/workspace` bind mount, command environment and logs that the local OpenCode runtime already
installs. The APK does not contain or redistribute a Claude binary.

## Agents are selectable

The Alpine sandbox is shared, but the agents inside it are not. `LocalRuntimeMetadata.components`
records which of `opencode` / `claude-code` is provisioned, and `LocalRuntimeInstaller.install`
downloads the OpenCode binary only when OpenCode is among the requested agents — so a Claude
Code-only setup skips a download it would never use. Installing one agent later never removes the
other: requested agents are unioned with what is already recorded, and the Alpine rootfs's `/root`
(which holds the Claude Code, Codex and OpenCode credentials) is carried across the staging swap,
and so is the Debian rootfs's `/root` (when Antigravity is installed), which holds Antigravity's
sign-in token.

The setup guide asks for this choice in its first step; the Workspaces screen can add either agent
afterwards.

## Installation

The app adds Anthropic's official signed Alpine repository key and stable repository inside the
existing rootfs, then installs the package:

```sh
wget -qO /etc/apk/keys/claude-code.rsa.pub https://downloads.claude.ai/keys/claude-code.rsa.pub
# https://downloads.claude.ai/claude-code/apk/stable appended to /etc/apk/repositories, once
/sbin/apk update
/sbin/apk fix
/sbin/apk add --no-cache claude-code util-linux
```

Two details are load-bearing and were wrong in earlier revisions:

- **`apk` is invoked by absolute path.** The sandbox's `/etc/profile.d/and-code.sh` narrows
  `PATH` to `/usr/local/bin:/usr/bin:/bin`, which excludes `/sbin` where `apk` lives. The install
  script also runs under `sh -c` rather than `sh -lc` so that profile never applies.
- **The package installs `claude` to `/usr/bin`, not `/usr/local/bin`** (where the OpenCode binary is
  copied). `ClaudeCodeInstaller.CLAUDE_BINARY` is the single source of truth for the path.

Updates use `apk add --no-cache --upgrade claude-code`. `USE_BUILTIN_RIPGREP=0` is set because the
bundled ripgrep is a glibc build that cannot run on musl; the sandbox provides Alpine's ripgrep.

### Broken packages poison every later apk run

A package whose files or scripts failed to extract keeps an `f:f` / `f:s` flag in
`/lib/apk/db/installed` — which is how a package broken by PRoot's hard-link emulation was recorded.
apk counts one error per flagged package in **every** transaction it commits afterwards, even a `-s`
simulation and even when the flagged package has nothing to do with the request. The transaction then
exits non-zero having printed only:

```text
1 error; 2322.8 MiB in 392 packages
```

That is why an up-to-date sandbox could still fail to update, with no error naming anything. Two
consequences for these scripts:

- **`apk fix` runs with no arguments**, so it reinstalls exactly the flagged packages. `apk fix <pkg>`
  reinstalls that one and still trips over everybody else's flag, so it can never clear the failure —
  and under `set -e` its own exit code aborted the update before the upgrade was attempted.
- **A non-zero `apk` status is not by itself a failure.** The scripts verify what was asked for
  instead: `apk info -e` for a fresh install, and `apk version -q -l '<' claude-code` (a read-only
  query, so broken flags cannot skew it) for an update. Only if that check fails, or `claude
  --version` does not run, is the operation reported as failed.

The failure diagnostics list the flagged packages, since apk names a package when it breaks it but
never when it later refuses to work because of the flag.

### The card reports which version an update landed on

`apk` upgrades in place and reports nothing about the version, so an update that had nothing to do
and one that installed a new build were indistinguishable — the button stopped spinning either way.
`ClaudeCodeTarget.update` therefore reads `claude --version` on both sides of the upgrade and returns
a `ClaudeUpdateResult`: `Updated(from, to)` when the version moved, `AlreadyLatest(version)` when it
did not. The card shows the installed version next to the update button and the outcome underneath.

"Already up to date" is a claim the update script has verified, not an assumption: the script only
succeeds once `apk version -q -l '<' claude-code` reports nothing pending, so a version that did not
move means the repository has nothing newer.

## Execution

Prompts run through Claude Code's streaming-JSON protocol rather than its terminal UI:

```text
claude --print --input-format stream-json --output-format stream-json --verbose \
       --include-partial-messages --permission-mode <mode> \
       (--session-id <uuid> | --resume <claude-session-id>)
```

One process stays alive per chat session and exchanges newline-delimited JSON over stdin/stdout.
`system`, `assistant`, `user`, `stream_event` and `result` messages are mapped onto the existing chat
event model, so assistant text, reasoning, tool calls, tool results and streaming deltas render in
the normal UI. Conversation state lives in Claude Code's own session store, so a process that exits
is relaunched with `--resume` and history survives.

The CLI needs a few seconds to start, so a chat's process already starts while the user writes or
dictates the message (`ClaudeCodeRuntime.prepare`). A new chat takes the id that its process was
started with. Only one process waits like this at a time, and it ends three minutes after the last
such call.

The interactive TUI is deliberately not scraped: it is a full-screen renderer whose output has no
stable line structure, and the heuristics needed to read it misfire on ordinary assistant prose.

## Permissions

Per-tool approvals use Claude Code's **PermissionRequest hook** bridged to the Android approval UI
(chat chip + notification). AndCode installs `and-code-claude-permission-hook.sh` into the guest and
merges a `PermissionRequest` handler into `~/.claude/settings.json`. The hook writes a request under
`/root/.andcode/claude-bridge` (bind-mounted from the app runtime directory); the app responds with
allow/deny JSON the hook is polling for.

| Mode | CLI value | Effect |
| --- | --- | --- |
| Plan only | `plan` | Reads and plans; never edits or runs commands |
| Ask each time | `default` | Unmatched tools prompt in AndCode (requires the hook bridge) |
| Accept edits (default) | `acceptEdits` | Auto file ops; Bash pre-approved via `--allowedTools` |
| Full access | `bypassPermissions` | Runs any command without asking |

If the hook is missing (older install not yet re-provisioned), Ask mode falls back to Accept edits
for that process so the CLI cannot hang. `ClaudeCodeTarget.capabilities.permissions` / `questions`
are true only when the bridge is installed. "Always allow" stores a rule in the bridge's
`always-rules.json` so matching tools skip the UI on later turns.

See `docs/superpowers/specs/2026-08-08-claude-code-opencode-local-parity-design.md`.

## Sign-in

`claude auth login` is interactive: it prints an authorization URL, waits for browser approval, then
reads back the code the browser shows. There is no browser inside PRoot, so the app plays that role.
`ClaudeAuthCoordinator` runs the command under a pseudo-terminal (Alpine `util-linux`'s `script`,
required because the CLI only prints a pasteable URL when it believes a human is watching), captures
the URL, hands it to Android via `ACTION_VIEW`, and writes the pasted code back to the CLI's stdin.
Success is confirmed against `claude auth status`, not inferred from the exit code.

The app never creates or parses OAuth tokens itself — credentials stay in Claude Code's own store
under `/root` inside the sandbox. The app does handle that file as a file, for example when a runtime
rebuild copies `/root`; see
[Credential files](AUTHENTICATION_AND_DATA_FLOW.md#credential-files-rebuilds-and-file-browsing).

## Compatibility check against Claude Code 2.1.311

Checked against the real `claude 2.1.311`, not a live signed-in run:

- Every flag the app passes exists in `claude --help`: `--print`, `--input-format`, `--output-format`, `--verbose`, `--include-partial-messages`, `--permission-mode`, `--session-id`, `--resume`, `--append-system-prompt`, `--tools`, `--model`, `--effort`; `claude auth login|status|logout` also exist.
- 2.1.285 / 2.1.302 changed the default permission mode. The app is unaffected because it always passes an explicit `--permission-mode`.
- 2.1.268 made `PermissionRequest` hooks fire in `--print` mode — the mode the app uses.
- 2.1.300 / 2.1.323 / 2.1.328 tightened `updatedInput` validation (unknown keys dropped, invalid input denies the call).

**Not verified:** whether the `updatedInput` the app returns still reaches the tool. `ClaudePermissionBridge.answerQuestion` writes a `StoredResponse` with `decision = "allow"` and `updatedInput = {"questions": <the original questions array>, "answers": {<question>: <answer>}}` (the same map is also written in a separate `answers` field); since 2.1.300 Claude validates that input like its own tool input, so a live signed-in run is needed to confirm the answers still arrive.

## History and Events

Session metadata and normalized Claude messages are stored in the app-private runtime directory.
Writes are coalesced to turn boundaries rather than issued per streamed line.
