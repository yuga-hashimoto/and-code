# Authentication & Data Flow

This document describes, for each supported agent, exactly what AndCode's code does: where the
binary comes from, where it is installed, how it is launched, how sign-in works, what crosses from
the Linux/Debian runtime into the Android app, and what does not. It is written from the classes
that implement each flow, not from how the feature is expected to behave.

## OpenCode

- **Binary source:** the official OpenCode release archive, downloaded from
  `https://github.com/anomalyco/opencode/releases/download/v<version>/opencode-linux-<arch>-musl.tar.gz`,
  pinned per architecture in
  [`app/src/main/assets/local-runtime-manifest.json`](../app/src/main/assets/local-runtime-manifest.json)
  (`openCodeUrl`, `sha256`).
- **Update lookup:** newer releases are found by `LocalRuntimeReleaseClient`, which asks GitHub's
  `https://api.github.com/repos/anomalyco/opencode/releases/latest` for the newest release. That
  request is made when you open **Settings → Agents → OpenCode** (and again each time a runtime
  install, start, update or rollback finishes while that screen is open), when you tap its update
  check, and when the app restarts the local runtime on its own — after a crash, a service restore
  or the watchdog, not a manual Start — while the installed version is older than the one bundled
  in this app build (for example right after an app update). In that last case the lookup, and the
  update to the release it finds, run without you opening the screen. The update archive is the asset
  GitHub names in that response, downloaded over HTTPS and installed only if it matches the
  SHA-256 digest GitHub reports for it. See [Release and update lookups](#release-and-update-lookups).
- **Install location:** extracted into the app's private on-device Alpine rootfs by
  `LocalRuntimeInstaller`/`LocalOpenCodeBackend`, after SHA-256 verification.
- **Launch:** started on demand as a child process (`opencode acp`) inside the Alpine PRoot
  sandbox (`LocalOpenCodeAcpRuntime`/`LocalOpenCodeBackend`); AndCode communicates with it over
  stdin/stdout JSON-RPC (ACP) without opening a local HTTP port. `OPENCODE_DISABLE_AUTOUPDATE=true` is set so version updates stay app-controlled
  instead of OpenCode updating itself. For **remote OpenCode**, AndCode instead connects to an OpenCode server you already
  run on your own PC/Mac/Linux (`RemoteOpenCodeBackend`), given a URL/username/password you supply.
- **Authentication:** OpenCode's own provider authentication (for example, an Anthropic or OpenAI
  API key, or a provider's own OAuth flow) is handled by the OpenCode server itself. AndCode's
  `ProviderAuthDialog`/`SettingsViewModel` call the OpenCode API's `providerAuthMethods` /
  `authorizeProvider` / `completeProviderOAuth` endpoints and render whatever method, URL, or input
  prompts the server returns — the credential exchange itself happens between the OpenCode process
  and the provider, not inside AndCode.
- **Auth URL / code handling:** if a provider's auth method opens a browser URL, AndCode opens it
  via an Android `Intent.ACTION_VIEW` and forwards any code you type back to the OpenCode API. Full
  authorization URLs are not written to persistent logs (query strings are stripped by
  `SecretRedaction.redactUrlQuery` before a URL is logged).
- **Where OAuth/API-key material is stored — three distinct paths, not one:**
  1. A provider API key typed into AndCode's own UI (**Settings → Providers**) for the **local**
     on-device runtime is stored in `EncryptedSharedPreferences`, *and* AndCode's own
     `LocalProviderCredentialStore.syncToRuntime()` writes it into
     `root/.local/share/opencode/auth.json` inside the on-device Alpine rootfs — the plaintext JSON
     format the local OpenCode process reads. AndCode is the one writing that file in this path, not
     merely relaying to a process that manages it independently.
  2. Provider OAuth obtained through OpenCode's own API (flow above) is managed by the OpenCode
     process once obtained, the same way flow 1's synced file ends up managed by OpenCode afterward.
  3. For a **remote** OpenCode server, AndCode stores only the **connection profile** (server URL,
     username, password) in `EncryptedSharedPreferences` (`SecureSettingsRepository`); provider
     credentials live on the remote machine and are never synced to the Android app.
- **What AndCode reads:** session/message/tool-call data over OpenCode's REST/SSE API, so it can
  render the chat UI, and the provider list/connection status.
- **What AndCode does not read:** the contents of an already-existing `auth.json` beyond what it
  needs to merge in the managed provider keys from path 1 above (it also
  [copies the file, or shows it to you](#credential-files-rebuilds-and-file-browsing), without
  parsing it); for a remote server, AndCode does not open that server's on-disk credential files on
  its own, though if you browse to one in the file browser it shows what the server returns.
- **Prompt/response data flow:** typed directly between the Android app and the OpenCode server
  (local loopback or your remote host) over HTTP/SSE; from there, OpenCode talks to whatever model
  provider you configured. No AndCode-operated server is in this path.
- **Logout:** disconnecting a provider (`disconnectProvider`) or a remote connection removes the
  credential from `EncryptedSharedPreferences` and/or asks OpenCode to drop the provider auth; it
  does not touch other agents' credentials.
- **AndCode-owned server:** none.

## Claude Code

- **Binary source:** the official Claude Code package repository at
  `https://downloads.claude.ai/claude-code/apk/latest`, verified against Anthropic's signing key
  (`https://downloads.claude.ai/keys/claude-code.rsa.pub`) — see `ClaudeCodeInstaller`.
- **Release lookups:** there is no version lookup in AndCode's own code for this agent. Installing
  or updating Claude Code (**Settings → Agents → Claude Code**, the setup guide, or a runtime
  install that includes it) runs `wget` and `apk` inside the PRoot sandbox: `wget` downloads the
  signing key (on every update, not only at install), and `apk update` / `apk add` read the package
  index and download the package from `https://downloads.claude.ai/claude-code/apk/latest`. Because
  `apk update` refreshes every repository the sandbox has configured, the Alpine package
  repositories the sandbox is set up with (`dl-cdn.alpinelinux.org`) are contacted in the same
  step, and a first install also fetches `util-linux` and `jq` from them. These requests come from
  the sandbox's own tools, not from AndCode's HTTP client, so they carry those tools' own
  `User-Agent`, not `AndCode`. See [Release and update lookups](#release-and-update-lookups).
- **Install location:** installed inside the on-device Alpine Linux rootfs (the same rootfs OpenCode
  uses), via `apk add`.
- **Launch:** run as a child process inside the PRoot sandbox by `ClaudeSandboxLauncher`, with a PTY
  when interactive input/output is needed (for example, during sign-in).
  `CLAUDE_CODE_DISABLE_AUTOUPDATER=1` is set so version updates stay app-controlled instead of the
  CLI updating itself.
- **Authentication start:** `ClaudeAuthCoordinator.begin()` launches the official CLI with
  `claude auth login` — the same command you would run in a terminal. AndCode does not implement its
  own OAuth client for Claude.
- **Auth URL / code handling:** the coordinator scans the CLI's own terminal output for the
  Anthropic/Claude sign-in URL it prints, opens it in the Android browser (via `onOpenUrl` →
  `Intent.ACTION_VIEW`), and writes the confirmation code you paste back into the CLI's PTY stdin
  (`submitCode`) — exactly what happens if you typed it into a real terminal. AndCode never sees or
  needs the underlying OAuth token to do this.
- **Where the OAuth token is stored:** entirely inside the Claude Code CLI's own credential store,
  inside the on-device Alpine rootfs, written by the CLI itself the same way it would be on any
  Linux machine. AndCode's code does not parse this file or use what is in it. For the model list
  lookup below it checks only whether `root/.claude/.credentials.json` exists and when it was last
  modified. The app does copy the file when it rebuilds the Linux environment, and its file browser
  can show it — see
  [Credential files: rebuilds and file browsing](#credential-files-rebuilds-and-file-browsing).
- **What AndCode reads:** the CLI's terminal output (to detect the sign-in URL, confirmation code
  prompt, and success/failure), the result of `claude auth status --text` to display which
  account is signed in (`signedInAccount()`), and the model entries returned by the model list
  lookup.
- **What AndCode does not read:** the token file's contents (other than as bytes it
  [copies or shows you](#credential-files-rebuilds-and-file-browsing)), or any request Claude Code
  itself makes to Anthropic once sign-in is complete. The model list answer also carries account
  details; AndCode takes only the model entries and does not use, save, or log those details.
- **Prompt/response data flow:** once signed in, Claude Code is driven per-session as a child process
  in streaming-JSON mode; prompts and the file/tool context they need go from that process directly
  to Anthropic (or your configured provider), and responses stream back to AndCode's chat UI over
  the same process's stdout. No AndCode-operated server sits in between.
- **Start while you write:** the CLI needs a few seconds to start, so AndCode starts a chat's process
  as soon as you write or dictate a message in it, not only when you send the message. The process
  gets the message only when you send it. Until then it does what the CLI does at every start: it
  can connect to Anthropic (or your configured provider), run your hooks for the start of a session
  and start your MCP servers. Only one process waits like this at a time. If you send nothing,
  AndCode ends it within about three minutes of your last input.
- **Model list lookup:** so the model picker can offer the models your account can use,
  `ClaudeCodeRuntime` starts the CLI in the background, in `/workspace` inside the sandbox
  (`claude --print --input-format stream-json --output-format stream-json --verbose
  --no-session-persistence --strict-mcp-config --settings '{"disableAllHooks":true}'`), sends it one
  `initialize` control request, and then asks for the model list again (`list_models`) every half
  second, up to six times, because models your account adds can arrive after the first answer. It
  uses the first answer that differs from the `initialize` list. If none does, if the CLI rejects the
  request, or if it gives no answer within 2 seconds after the sixth request, it uses the
  `initialize` list. The CLI is ended once the list is settled, and in any case after 60 seconds.
  The extra requests go to the CLI process only: AndCode makes no network request of its own for
  them, and the CLI asks for your account's models when it starts, whether or not AndCode waits for
  the answer. AndCode sends no prompt and asks for no session to be saved.
  - **When:** after a sign-in made in the app, and after an install or update started from Claude
    Code's own controls (**Settings → Agents → Claude Code**, or the setup guide when no other agent
    is selected). It also runs when the saved list is missing, is 6 hours old or older, or the
    sign-in file has changed (including appearing or disappearing) since the list was fetched, and
    the app either refreshes Claude Code's state while you are signed in or reads Claude Code's
    model list (signed in or not). The state refresh also happens whenever the app starts, including
    when its process starts without a screen (for example after a device restart, an app update or
    for a scheduled run). The lookup has no timer of its own, and a runtime install or reinstall
    that includes Claude Code does not start it by itself.
  - **What the CLI does while it runs:** the last two flags are there so that this start does not
    run your hooks or start your MCP servers. `disableAllHooks` turns off the hooks in your user,
    project and local settings and in plugins. `--strict-mcp-config`, with no `--mcp-config` beside
    it, leaves out the configured MCP servers, including the ones AndCode registers in
    `root/.claude.json`, and the CLI connects to none of your claude.ai connectors. Hooks set by an
    administrator's managed settings may still run: those in `/etc/claude-code` in the sandbox (which
    AndCode does not create), and any your organization delivers to your account as server-managed
    settings. With a managed MCP configuration (`managed-mcp.json`), the CLI can refuse
    `--strict-mcp-config`, and the lookup then fails. The rest of the CLI's configuration applies as
    usual: a provider set through `env` is used, and a configured `apiKeyHelper` command can run. The
    CLI may contact Anthropic (or your configured provider) even when you are signed out, and that
    network access is the CLI's own.
  - **What is saved:** the model entries (value, display name, description, resolved model id) go to
    `claude-models.json` in the app's private storage, with the time of the lookup and the sign-in
    file's modification time. The CLI's error output from the lookup is appended to
    `logs/claude-stderr.log` in the same storage.
- **Chat title:** Claude Code gives AndCode no name for a chat started in the app. So after the first
  message of a new chat, `ClaudeCodeRuntime` starts the CLI once more in the background, in
  `/workspace` inside the sandbox (`claude --print --model haiku --tools "" --no-session-persistence
  --strict-mcp-config --settings '{"disableAllHooks":true}'` and the request), and asks for a short
  title. The request holds the first 500 characters of that message, without any `@`, so that the
  CLI does not attach a file that the message names. The CLI sends it to Anthropic (or your
  configured provider) as it does with the message itself, and its answer becomes the chat's name in
  AndCode. A chat that already has a name is left out. As in the model list lookup, this start does
  not run your hooks or start your MCP servers, no session is saved, and the CLI's error output is
  appended to `logs/claude-stderr.log`. The CLI is ended if it gives no answer within 45 seconds.
- **Logout:** `signOut()` runs `claude auth logout` inside the runtime, which is the official CLI's
  own sign-out — it removes the CLI's local credential, not something AndCode manages separately.
  AndCode also deletes its saved model list. If a list was saved and Claude Code is the selected
  agent, reloading the model list can start a new, signed-out lookup right away.
- **AndCode-owned server:** none.

## Google Antigravity

- **Binary source:** the official `agy` CLI release archive, downloaded from
  `https://github.com/google-antigravity/antigravity-cli/releases/download/<version>/agy_cli_linux_<arch>.tar.gz`.
  The newest release is resolved at install/update time from GitHub's
  `https://api.github.com/repos/google-antigravity/antigravity-cli/releases/latest`
  (`AntigravityReleaseClient`); the SHA-256 digest GitHub reports for the asset is checked by
  `VerifiedRuntimeDownloader`. If that lookup fails, the release pinned in `AntigravityManifest`
  (with hashes compiled into the app) is used instead. The lookup is made only when Antigravity is
  installed or updated (**Settings → Agents → Antigravity**, the setup guide, or a runtime install
  that includes it) — there is no background check. See
  [Release and update lookups](#release-and-update-lookups).
- **Install location:** extracted into a dedicated **Debian Bookworm** rootfs at
  `usr/local/bin/agy` (Antigravity needs glibc, unlike OpenCode/Claude Code's Alpine/musl
  environment) — see `AntigravityInstaller`, `DebianRootfsInstaller`.
- **Launch:** run as a PTY child process inside the Debian PRoot sandbox by
  `AntigravitySandboxLauncher`. `AGY_CLI_DISABLE_AUTO_UPDATE=1` is set so version updates stay
  app-controlled instead of the CLI updating itself.
- **Authentication start:** `AntigravityAuthCoordinator.start()` launches the official `agy` binary
  with no arguments (its documented first-run flow), waits for its login chooser TUI, and sends
  Enter to accept the preselected "Google OAuth" option — again, the same choice you would make
  running `agy` in a terminal yourself.
- **Auth URL / code handling:** the coordinator parses the CLI's TUI output (via
  `AntigravityAuthParser`) for the `accounts.google.com` sign-in URL, opens it in the Android
  browser, and writes the code you paste back into the CLI's PTY. Everything painted by the TUI
  *after* the code field becomes visible is treated as potentially containing that code and is never
  surfaced to the UI or a log (`codeFieldLive` gate in `AntigravityAuthCoordinator`); diagnostic
  transcript text is passed through `AntigravityAuthParser.redact` before being shown or logged.
- **Where the OAuth token is stored:** inside the guest `$HOME` of the Debian rootfs, at
  `root/.gemini/antigravity-cli/antigravity-oauth-token` — written by the official CLI itself.
  AndCode's sign-out (`logout()`) deletes this file directly (it does not extract or read its
  contents first) because the interactive `/logout` TUI command proved unreliable to drive
  automatically; this still only removes the local credential and copies nothing anywhere. A
  [rebuild of the Linux environment](#credential-files-rebuilds-and-file-browsing) copies this
  file into the new Debian rootfs, so you stay signed in.
- **What AndCode reads:** the CLI's TUI transcript (to detect the login chooser, the sign-in URL,
  and the awaiting-code state), and the output of `agy models` (used as an out-of-band signed-in
  check, since the CLI process stays running after a successful exchange rather than exiting).
- **What AndCode does not read:** the OAuth token file's contents (other than as bytes it
  [copies](#credential-files-rebuilds-and-file-browsing) when it rebuilds the Linux environment), or
  Google's response payload during the token exchange itself (that exchange happens entirely inside
  the `agy` process).
- **Prompt/response data flow:** once signed in, `agy` is driven per-session as a child process;
  prompts and responses flow directly between that process and Google. No AndCode-operated server is
  in this path.
- **Logout:** `logout()` deletes the guest token file described above, then calls
  `AntigravityGuestSettings.repair()` to restore the guest config to a consistent state, and sets the
  in-app state directly to `Idle`. It does **not** run an `agy models` check to confirm the CLI now
  reports itself signed out (that out-of-band check is only used during sign-in, in `verifyModels()`,
  described above) — logout is confirmed by removing the credential file, not by re-querying the CLI.
- **AndCode-owned server:** none.

## OpenAI Codex

- **Binary source:** the official `@openai/codex` package from the public npm registry. AndCode
  installs Codex from npm rather than from an Alpine package or a GitHub release, so
  `CodexReleaseClient` makes two lookups against `https://registry.npmjs.org/`: `@openai/codex/latest` (the newest version), then
  `@openai/codex/<version>-linux-arm64` or `@openai/codex/<version>-linux-x64` (that platform's
  tarball URL and its SHA-512 `integrity` string). `CodexInstaller` downloads the tarball from the
  URL the registry reports (HTTPS required; in practice `registry.npmjs.org/@openai/codex/-/…`),
  checks it against that SHA-512 integrity, and extracts only the `codex` and
  `codex-code-mode-host` binaries. The lookups are made only when Codex is installed or
  reinstalled (**Settings → Agents → Codex**, the setup guide, or a runtime install that includes
  it) — there is no background check. See [Release and update lookups](#release-and-update-lookups).
- **Install location:** `usr/local/bin` inside the on-device Alpine rootfs — the same rootfs
  OpenCode and Claude Code use (Codex's native binary targets musl, so no second rootfs is needed);
  see `CodexInstaller`.
- **Launch:** `codex app-server` runs as one long-lived child process inside the PRoot sandbox
  (`CodexSandboxLauncher`, `CodexRuntime`) with `CODEX_HOME=/root/.codex`; AndCode talks to it over
  JSON-RPC 2.0 on stdio (`CodexJsonRpcClient`). Unlike OpenCode, Claude Code and Antigravity,
  AndCode sets no flag to switch off Codex's own update behavior; whatever network access the Codex
  CLI makes by itself is the CLI's own and not something AndCode relays or controls.
- **Authentication start:** the same provider dialog OpenCode uses offers two methods
  (`CodexTarget.providerAuthMethods`). **ChatGPT account:** `account/login/start` returns a sign-in
  URL, which AndCode opens in the Android browser; the browser then lands on a callback Codex
  itself serves on `localhost:1455`, and completion arrives as an `account/login/completed`
  notification — nothing has to be pasted back. **API key:** the key you type is written to the
  stdin of `codex login --with-api-key`.
- **Where the credential is stored:** inside Codex's own credential store under `CODEX_HOME`
  (`/root/.codex`) in the on-device Alpine rootfs, written by the CLI itself. AndCode's code does
  not parse it or use what is in it; the app does copy it when it rebuilds the Linux environment,
  and its file browser can show it — see
  [Credential files: rebuilds and file browsing](#credential-files-rebuilds-and-file-browsing). An
  API key typed into the dialog lives only in that dialog's in-memory state until it is handed to
  `codex login`; it is not saved to `EncryptedSharedPreferences`.
- **What AndCode reads:** the JSON-RPC stream (threads, turns, items, the model list, approval
  requests), and the result of `account/read` only to tell whether an account is signed in.
- **What AndCode does not read:** the credential file's contents (other than as bytes it
  [copies or shows you](#credential-files-rebuilds-and-file-browsing)), or the token exchange
  itself (that happens entirely inside the `codex` process).
- **Prompt/response data flow:** prompts and the file/tool context they need go from the `codex`
  process directly to OpenAI (or whichever provider the Codex CLI itself is configured for), and
  responses stream back to AndCode's chat UI over the same process's stdout. No AndCode-operated
  server sits in between.
- **Logout:** `logout()` runs `codex logout` inside the runtime — the official CLI's own sign-out,
  which removes the CLI's local credential.
- **AndCode-owned server:** none.

## Credential files: rebuilds and file browsing

The agents keep their credential files inside the on-device Linux environments, in the app's
private storage. Apart from merging its managed provider keys into OpenCode's `auth.json`, AndCode's
code does not parse those files or use what is in them. (It does read and rewrite the agents'
configuration files to manage MCP servers — `root/.claude.json`,
`root/.config/opencode/opencode.json` and `root/.gemini/config/mcp_config.json` — and those can hold
secrets of their own, such as an MCP server's environment variables or headers.) It does handle the
credential files as files:

- **Rebuilding the Linux environment.** **Settings → Local runtime → Repair and set up again**, and
  any other install that goes through the full runtime installer (`LocalRuntimeInstaller.install`,
  for example installing Antigravity), builds new Linux environments next to the current ones and
  then swaps them in. Before the swap, the app copies the whole `/root` directory of the current
  Alpine rootfs into the new one, so that you stay signed in. That includes Claude Code's
  `root/.claude/.credentials.json`, Codex's files under `root/.codex` and OpenCode's
  `root/.local/share/opencode/auth.json`. The copy is byte for byte and nothing in it is parsed.
  Symbolic links are recreated as links and not followed, so this step does not copy what a link
  points to outside `/root`. The old environment is deleted after the swap, which removes symbolic
  links without following them. The copy is best effort: an entry that cannot be copied is skipped,
  the install goes on, and the entry is deleted with the old environment.
- **Antigravity's Debian rootfs is carried over the same way.** Antigravity runs in its own Debian
  rootfs, which a full install builds from scratch. When Antigravity is part of the install, the app
  also copies the whole `/root` directory of the current Debian rootfs into the new one before the
  swap, so that you stay signed in to Antigravity too. That includes the token at
  `root/.gemini/antigravity-cli/antigravity-oauth-token` and Antigravity's other files under
  `root/.gemini`, such as the MCP servers you added in `root/.gemini/config/mcp_config.json`. As
  with the Alpine copy, it is byte for byte, nothing in it is parsed, and symbolic links are
  recreated as links and not followed. One file is deliberately left out:
  `root/.gemini/antigravity-cli/settings.json`, which AndCode writes itself, so the new rootfs keeps
  the fresh one. AndCode then re-registers its own built-in MCP servers in the carried MCP
  configuration. This copy is best effort too: an entry that cannot be copied is skipped, the
  install goes on, and the entry is deleted with the old environment. The first time Antigravity is
  installed there is no Debian rootfs to copy.
- **Browsing files.** The app's file browser is not limited to the workspace: from any workspace you
  can move up to `/` and into `/root`, and open whatever is there, credential files included. File
  search and editing work only inside the selected workspace folder, so they can reach these files
  when that folder contains them (for example `/root`). For Claude Code, Codex and Antigravity these
  screens read the Alpine rootfs directly (`ClaudeWorkspaceFiles`), so Antigravity's token in the
  Debian rootfs does not appear there. For OpenCode, listing, opening and search ask the OpenCode
  server, while editing a file of the local runtime reads and writes it directly on the device.

## Release and update lookups

AndCode — not the agent CLIs — asks the sources below which release to install, and downloads it.
It does so with its own HTTP client, except for Claude Code, whose install runs `wget` and `apk`
inside the sandbox. Each row names the code that does it; the agent sections above say when.

| Agent | Destination | What is requested | Verified against |
|---|---|---|---|
| OpenCode | `api.github.com` | `GET /repos/anomalyco/opencode/releases/latest` (`LocalRuntimeReleaseClient`), then the release asset GitHub names (served from `github.com`) | SHA-256 digest GitHub reports for the asset |
| Antigravity | `api.github.com` | `GET /repos/google-antigravity/antigravity-cli/releases/latest` (`AntigravityReleaseClient`), then the release asset GitHub names (served from `github.com`) | SHA-256 digest GitHub reports for the asset; falls back to the build's pinned release and compiled-in hashes if the lookup fails |
| Codex | `registry.npmjs.org` | `GET /@openai/codex/latest`, `GET /@openai/codex/<version>-linux-<arch>` (`CodexReleaseClient`), then the tarball URL the registry reports | SHA-512 `integrity` the registry records |
| Claude Code | `downloads.claude.ai` (and the sandbox's Alpine package repositories) | `wget` of `keys/claude-code.rsa.pub`, then `apk update` / `apk add` against `claude-code/apk/latest` — run by the sandbox's own tools, not AndCode's HTTP client | Anthropic's APK signing key |
| Gradle (Android and Java tool group) | `services.gradle.org`, redirected to GitHub release assets | `GET /distributions/gradle-8.14.4-bin.zip` (`GradleInstaller`) | SHA-256 pinned in the app |

For the requests AndCode's own HTTP client makes (OpenCode, Antigravity, Codex and Gradle):

- **What is sent:** unauthenticated HTTPS `GET`s. The lookups carry `User-Agent: AndCode` (plus
  GitHub's `Accept: application/vnd.github+json` media type for the two GitHub lookups) and the
  standard headers HTTP libraries add, and so does the Codex tarball download. The OpenCode,
  Antigravity and Gradle archive downloads are plain requests with the HTTP library's default `User-Agent`
  (`okhttp/…`) and, only when an interrupted download is resumed, a `Range` header. None of them
  has an `Authorization` header — the GitHub token used for pull requests (**Settings → GitHub**)
  is not attached to them, even when it is connected — and none includes a prompt, code, workspace
  path, account identifier, or credential.
- **What the destination can see:** as with any HTTPS request, the operator of the server (GitHub,
  npm, Anthropic, Gradle) sees your IP address, the time of the request, and which release was requested.
  The lookups identify the client as `AndCode`; the GitHub archive downloads and the Gradle download
  identify it only as the HTTP library; the `apk`/`wget` requests made for Claude Code show those tools' own
  `User-Agent`.
- **Redirects:** GitHub release downloads (`github.com/<owner>/<repo>/releases/download/…`) may be
  redirected by GitHub to its own asset-storage hosts (for example
  `release-assets.githubusercontent.com`), which GitHub operates.
- **Failure behavior:** Antigravity falls back to its pinned release when its lookup fails. For
  OpenCode and Codex a failed lookup is reported as a failed check or install; no other
  destination is tried.
- **No AndCode server:** none of these requests go to a server AndCode operates.
- **When:** only on the actions the agent sections describe; there is no periodic polling job. The
  OpenCode check is the one that can run unattended: besides opening **Settings → Agents →
  OpenCode** and tapping its update check, it also runs when the app automatically restarts an
  out-of-date local runtime (after a crash, a service restore or the watchdog), as the OpenCode
  section describes. OpenCode's first install and reinstall fetch the release archive pinned in the
  app (see the OpenCode section) from `github.com` without a lookup. Gradle is downloaded only when
  the Android and Java development tool group (or all development tools during first setup) is
  installed, or an environment that has it is rebuilt.

## Common properties across all four agents

- AndCode does not run its own authentication server, token-issuing service, or API proxy for any
  of the four agents. Every browser hand-off is a plain Android `Intent.ACTION_VIEW`; every code
  submission writes into the *existing* CLI process's own stdin/PTY.
- AndCode does not take OAuth tokens for Claude Code, Codex or Antigravity out of the on-device
  Linux environments: it does not copy them into Android
  `SharedPreferences`/`EncryptedSharedPreferences`, send them to a server on its own, or hand one
  agent's credential to another (an Antigravity credential cannot be reused to authenticate Claude
  Code, Codex or OpenCode, and vice versa). They do not always stay in the rootfs they were written
  into: a [rebuild](#credential-files-rebuilds-and-file-browsing) copies the Claude Code and Codex
  files into the new Alpine rootfs and Antigravity's into the new Debian rootfs. Claude Code, Codex
  and OpenCode also share the Alpine rootfs, so a command run by one of them can reach another's
  credential file, subject to that agent's own permission settings.
- Full authorization URLs (which can carry a `code`/`state` query parameter) are not written to
  persistent logs; see `SecretRedaction.redactUrlQuery` and `AntigravityAuthParser.redact`.
