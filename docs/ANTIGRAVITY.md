# Antigravity local runtime

The Android app provisions the official Google Antigravity CLI in the shared Alpine/PRoot environment. Install and update resolve Google's newest release from GitHub's `latest` API; every archive is downloaded through `VerifiedRuntimeDownloader` and SHA-256 checked before activation. `AntigravityManifest` (pinned at 1.5.27) is the offline fallback and the version assumed for a sandbox with no version marker.

## Versions and updates

`agy --version` boots the whole bundled language server before it prints anything — over a minute on
device — so the app does not ask the binary which release it is. `AntigravityInstaller` writes
`usr/local/share/and-code/antigravity-version` after the SHA-256-verified binary is swapped in, and
`AntigravityRuntime.version` reads that marker. Before the marker existed the app simply reported
`AntigravityManifest.VERSION` for any present binary, which went stale as soon as a new release was
pinned: the card claimed a version the guest was not running. A sandbox provisioned by one of those
builds has no marker and still falls back to the pinned version, since nothing recorded what it
installed.

Antigravity is resolved dynamically rather than installed from a package repository: `LocalRuntimeInstaller.install` (provisioning) and `LocalRuntimeInstaller.updateAntigravity` (the update card) both call `resolveAntigravityRelease`, which asks `AntigravityReleaseClient` for GitHub's `latest` release and accepts an asset only when GitHub reports a `sha256:` digest, an HTTPS download URL and a positive size. When that lookup fails — offline, rate-limited, or a payload without a usable digest — it degrades to the compiled-in `AntigravityManifest` pin, verified against hashes in this build. The resolved release is downloaded and the single `agy` binary is swapped in place, so an update does not rebuild the environment directory to replace one file. `shouldReplaceInstalledAntigravity` skips the download when the resolved release is not newer than the marker; an unknown marker always installs. The outcome is reported as `Updated(from, to)` or `AlreadyLatest(version)` so an update that changed nothing is distinguishable from one that did.

The Termux fork is reference material only. Its native-Termux wrapper and patched binaries are not bundled or used. The runtime uses Alpine `gcompat`, `util-linux`, and CA certificates; an ABI/loader failure is reported as unsupported instead of silently installing an unofficial binary.

OAuth is a remote PTY flow. The browser URL and one-time code are passed to the PTY, while credentials remain in `/root/.gemini` inside the Linux rootfs and are never copied into Android preferences. `AGY_CLI_DISABLE_AUTO_UPDATE=1` is set so updates remain verified and app-controlled.

## Compatibility with 1.5.x

The flags the app passes (`--print`, `--output-format`, `--conversation`, `--mode plan|accept-edits`, `--dangerously-skip-permissions`, `--model`, `--effort`) were checked against the real `agy 1.5.10 --help`, and all exist. 1.5.7 changed the default Agent Mode to Auto, but every invocation passes an explicit mode, so the app is unaffected. 1.5.0 made headless `-p` runs without `--print-timeout` wait for background tasks; the app does not pass `--print-timeout`, so this is a watch item only. The archives roughly doubled (92 MB arm64 / 100 MB x64, ~225 MB unpacked), so the installer's free-space gate was raised from 300 MB to 800 MB: the extra space needed at the peak is archive + extracted binary + `agy.new` copy, about 550 MB (backing up the old binary is a same-directory rename and needs no new space), and 800 MB adds headroom. The glibc assets are kept deliberately; the new `*_musl` builds are not used because the runtime is Debian Bookworm. Not yet device-validated for 1.5.x: install, sign-in, a smoke prompt, and the permission flow.

By 1.5.27 the archives are 101 MB (arm64) / 110 MB (x64) and the binary unpacks to ~300-320 MB, so the peak is about 750 MB and the free-space gate is now 1 GB. The official archive ships the binary as `antigravity`; the installer accepts that name as well as `agy`.

## Why the sign-in URL needs an explicit PTY window size

`agy` is a Bubble Tea full-screen program, and the sign-in chooser plus the OAuth URL are rendered
frames, not printed lines. `script` allocates a PTY but only inherits a window size from its own
controlling terminal; launched from `ProcessBuilder` it has pipes instead, so the slave PTY reports
`0 0` and the TUI paints an empty frame. The CLI then looks like it starts, logs `CLI ready for user
input` and `You are not logged into Antigravity`, and never emits a URL.

`AntigravitySandboxLauncher` therefore runs `stty rows/cols` inside the PTY before `exec`ing agy. The
column count is deliberately far wider than a phone screen: the CLI hard-wraps the ~520 character
URL to the terminal width, and a wide terminal keeps it on one line. `AntigravityAuthParser` still
stitches wrapped fragments back together so a narrower terminal cannot silently truncate the URL.

Two further conditions matter. Every agy invocation declares the session as a remote shell
(`SSH_CONNECTION`/`SSH_CLIENT`/`SSH_TTY`), because the token store is chosen per process: sign-in
writes a file-based token, so a later `agy models` started without those markers would look in a
keyring that does not exist in PRoot and report the user as signed out. And `settings.json` in the
guest is rewritten through the JSON serializer and repaired on every launch - a malformed file is
silently ignored by the CLI, which re-enables the alternate screen buffer and makes the transcript
much harder to parse.

Hook records use schema version 1 JSONL and contain only conversation/transcript paths, event type, tool metadata, step and stop reason. Tokens, prompts and environment variables must not be written to the hook bridge. Session records retain the app UUID, Antigravity conversation id, workspace and last step so a killed process can be resumed.

Image and PDF attachments are decoded into a turn-specific directory under `/workspace/.andcode-attachments` and passed to print mode through Antigravity's native `@path` context mentions. The original file parts are stored in the app transcript, matching the OpenCode and Claude Code targets, so attachments survive completion, reconnects and app restarts. Unsupported attachment types fail the send instead of appearing attached only in the Android UI.

Device acceptance still requires an x86_64 emulator and arm64 device: install and digest verification, `agy --version`, `models`, browser OAuth, a smoke prompt, file/tool use, permission/question flows, abort, session switching, network recovery and task-kill relaunch. An APK build or version command alone is not completion evidence.
