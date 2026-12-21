# Session Handoff — Free Multi-AI Android Coding Assistant

Updated: 2026-12-21 22:40 (Europe/Berlin), end of session 3. **This section is the current state
and wins over anything older below.**

## CURRENT STATE (read first)

- Work branch: `feature/freeassist-memory-v2` (pull request into `main` is open). **Not merged; do
  not merge until Android CI is green.** `feature/freeassist-memory` and `docs/session-handoff-3`
  are obsolete.
- `main` has the libtalloc 2.6.0 fix (PR #1, `816b370`); its PR CI passed.
- Built (in Kotlin, inside AndCode): `FreeAssistMemory` + store, memory block with a "verify this"
  notice in the handoff, `MemoryKeeper` (separate AI writes memory after turns; off until a key is
  set), Settings > "Project memory" screen.
- CI on `66f525e`: Android CI **was still running** when this was written. i18n passed.
  Earlier commit `4d574db` failed only spotless (fixed in `66f525e`); its compile and test jobs were
  cancelled, so **Kotlin compile and unit tests have never completed**.
- Commit Lint is red because of two `merge:` commit subjects. Harmless; "Squash and merge" removes it.
- Never tested on a device or against a real model provider.

### Next steps
1. Read the Android CI run of the latest commit; fix compile, test, spotless and lint errors.
2. When green: user squash-merges, installs the APK from CI, adds a free key + model name under
   Settings > Project memory, chats 2+ turns, switches agent, checks the handoff.
3. Then: provider status in the UI, project picker on the memory screen, task editing.

### How to work with this user
- Writes short, informal messages, on a phone. Keep replies short and plain.
- Dislikes long waits and frequent progress notes: do not `sleep` for minutes; check CI once and report.
- Give them exact links/buttons for anything they must do on GitHub.

### Tooling notes
- `git push` to branches works; `gh` is invalid (user opens/merges PRs).
- CI is readable without auth: `curl https://api.github.com/repos/Just-a0user/limit-bypass-for-claude/actions/runs?branch=...`,
  then `.../runs/<id>/jobs` and `.../jobs/<id>/logs` (curl -L). CI logs call the repo
  `Just-a0user/claude` (probably renamed; the old URL still works).
- Most hosts (e.g. Termux) are blocked in the sandbox. A safety check refused pushing a new CI
  workflow used to look up checksums; do not add it without the user asking for it by name.
- Commit subjects must be Conventional Commits (`feat:`, `fix:`, `docs:`, `style:` ...).

## 0. Paste this into a new session

> I am continuing a project. Read `docs/SESSION_HANDOFF.md` and `freeassist-core/README.md` in
> GitHub repo `Just-a0user/limit-bypass-for-claude` first. The repo IS the open-source Android app
> AndCode (MIT) plus our `freeassist-core/` folder. Goal: a free (EUR 0), Android-only multi-AI
> coding assistant. Plan: integrate our context manager (project memory + handover) and provider
> failover into AndCode instead of building a new UI. Continue with section 8 ("Next steps"). Keep
> the rules in section 6. Be honest about what is untested.

## 1. The user's goal (original requirements, condensed)

- Android only. No PC, laptop or self-hosted server. No local models; all inference in the cloud.
- Total budget EUR 0. No paid APIs or subscriptions; free tiers are fine. Any paid feature must be
  clearly labelled. Open source preferred.
- Multiple AI accounts/providers, user-managed. Automatically use another available provider when
  one reaches its limit. **Never bypass provider restrictions or rate limits.**
- **Most important:** an independent context manager that keeps full project context (history,
  files, architecture, decisions, done/open tasks, rolling summary) so that when one session hits
  its limit, another receives everything and continues immediately without the user re-explaining.
- Coding features: editor, project/file management, AI code generation, multi-file edits,
  debugging, explanations, terminal or safe cloud execution if available, git, history/backups.
- UI: modern premium dark UI, smooth animations, clean chat, account switching with status and
  limit indicators, project dashboard, workspace; chats/projects/accounts/settings separated.
- First research whether an existing Android app already satisfies this. Do not recommend paid apps
  as free. If none exists, propose a realistic architecture.
- The user writes German and English. In session 2 they wrote German (short, informal, impatient
  with long explanations). Reply in the language of their latest message, keep it short and plain.
- Session 2: the user said "do what you need / what is good for the goal, but UPDATE SESSION
  HANDOFF at the end". They agreed to use the existing app as the base. They call the app
  "andcore"; it is **AndCode**. Our folder is `freeassist-core`.

## 2. Key decisions and why

1. **No rotation of multiple Claude Free accounts.** Findings: no official way for a third-party
   app to use claude.ai Free accounts; Anthropic publicly says it removes networks of accounts
   whose combined behaviour breaks its Usage Policy and may throttle/suspend accounts. The exact
   wording for ordinary personal multi-account use was NOT verified. Claude is only an *optional,
   paid, user-supplied API key* provider, off by default. Failover goes to *other legitimately
   configured providers*, or waits for the reset.
2. **Core written in plain Java (no dependencies), not Kotlin.** Reason: Kotlin is not installed in
   the sandbox, so Kotlin code could not have been compiled or tested. AndCode is Kotlin, so
   integration needs a Kotlin port or direct use of the Java classes (Java is callable from Kotlin;
   `java.nio.file.Files` needs API 26+, check AndCode's min SDK).
3. **Context is rebuilt per request** (handover prompt as the system message) instead of relying on
   provider-side sessions, so any provider can answer any turn. Trade-off: more tokens per request,
   which matters on free tiers.
4. **Memory updates are never trusted blindly:** invalid/empty model answers do not change memory.
5. **CORRECTED in session 2: the pre-existing project in the repo is not unrelated.** It is
   **AndCode** (upstream `yuga-hashimoto/and-code`, MIT licence, package
   `com.yugahashimoto.andcode`): a mature open-source Android coding-agent app (Kotlin, Jetpack
   Compose, Material 3). Session 1 wrongly called it "unrelated-looking". Decision: **use AndCode as
   the base and integrate `freeassist-core` into it, rather than build a new UI.** Do not build a
   second UI. Keep AndCode's `LICENSE`, `THIRD_PARTY_*` notices and README attribution intact.
6. **Do not copy code from GPL apps** (e.g. GPT Mobile is GPL-3.0). MIT apps (AndCode, Agora,
   MultiGPT) are licence-compatible; Agent Studio's licence was not found, so do not copy from it.
7. The repo name ("limit-bypass-...") suggests bypassing limits; the docs state this project does
   not do that. The user may want to rename the repo.

## 3. What was done, in order (commits on `main`)

| Commit | Content |
|---|---|
| `447b53b` | `docs/free-multi-ai-android-coding-assistant.md`: research, comparison, architecture, cost disclosure |
| `b38fb05` | `freeassist-core/`: ProviderAccount, ProviderRouter, ProjectContext, HandoverBuilder, SelfTest, README |
| `53d4790` | Json, ChatMessage, KeyProvider, ChatTransport, HttpChatTransport, ProjectStore, ChatSession, SessionTest; router gets `pick(excludeIds)` and treats network failure (status 0) like a short server-error cooldown |
| `6d5f455` | ContextUpdater, UpdaterTest; `ProjectContext.summarizedMessageCount` persisted in ProjectStore; README usage example |

Session 2 (no commits): confirmed the files from section 5a exist on `main` (listing only; the
tests were NOT re-run, the "61 checks" are still the session 1 claim); researched open-source UI
bases; discovered AndCode; read `SessionHandoff.kt`; branch creation and file writes failed with 403.

Session 3 (branch `feature/freeassist-memory`, based on `docs/session-handoff-3`; NOT on `main`):
- Added `app/src/main/java/com/yugahashimoto/andcode/feature/chat/FreeAssistMemory.kt`:
  `FreeAssistMemory` (summary, currentTask, nextSteps, decisions, tasks), `toJson`/`fromJson`
  (`org.json`, never throws), `renderMemoryBlock(memory, maxChars = 3000)` (priority: current task,
  summary, tasks, decisions, next steps; whole sections dropped and named in "Left out").
- `SessionHandoff.kt`: `buildHandoffContext(..., memory: FreeAssistMemory? = null)` puts the memory
  block inside the handoff frame before the transcript (escaped like the transcript, so it is
  stripped by `stripHandoffContext`). Default `null` = old behaviour; **no caller passes memory
  yet**, so the app behaves exactly as before.
- Added `FreeAssistMemoryStore` (one `<key>.json` per key in a directory, temp file + move, unsafe
  key characters replaced by `_`). Not yet used by `ChatViewModel`.
- Wired (read side only): `ChatViewModel` has a new optional ctor param `memoryStore`
  (`FreeAssistMemoryStore`), private `memoryFor(directory)`; the 3 `buildHandoffContext` calls pass
  `memory = memoryFor(<project directory>)`. Store dir: `filesDir/freeassist-memory`, key = project
  directory path. Constructed in `di/ViewModelModule.kt` and `ui/AndCodeApp.kt`. Classes made
  public (an internal type in a public ctor would not compile). **Nothing writes memory yet**, so
  handoffs are unchanged until a writer exists.
- User decision (session 3): memory is written by a dedicated AI model call; at handoff the new
  agent gets the latest memory plus an instruction to VERIFY it (the block heading now says so).
  Added pure functions `buildMemoryUpdatePrompt(memory, messages)` and
  `applyMemoryUpdate(old, reply)` (tolerant JSON, invalid reply = no change). **Still missing:** the
  transport that actually calls a model (needs a user free API key, e.g. Groq/Gemini, stored via
  AndCode's Keystore settings) and the trigger (every N messages and/or when a rate-limit card
  shows). Until then memory stays empty.
- Added `app/src/test/.../feature/chat/FreeAssistMemoryTest.kt` (8 tests + 3 store tests, JUnit).
- `freeassist-core/README.md` got an "Integration into the AndCode app" section.
- **None of this was compiled or run** (no Kotlin/Gradle here). It must pass CI
  (`./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest ...`). If
  spotless/detekt fail, run `./gradlew spotlessApply` or paste the log to the next session.
- No PR could be opened (`gh` token invalid). The user must open one (AGENTS.md: pre-pr-review
  skill first; never merge by Claude).


### Memory writer (added late 2026-12-21)
- `MemoryKeeper.kt`: after a turn ends (run-state transition in `ChatViewModel`), if 4+ new
  messages and a key is set, calls an OpenAI-compatible `/chat/completions` and saves the update.
  Honours 429 `Retry-After`. Off by default. Settings (URL default Groq, model, key) are in
  encrypted preferences and edited on the Project memory screen. The user must enter a model name.
- Untested against a real provider. 4 unit tests with a fake OkHttp interceptor (uncompiled).
- The memory screen pre-fills the last project chatted in (`last-project.txt` in the store dir).
- `fix/termux-lock` CI passed (all 3 runs). It is NOT merged into main or into this branch.

### Session 3 UI work (unverified, uncompiled)
- New `feature/settings/ProjectMemoryScreen.kt`: Settings > "Project memory" row (route
  `ROUTE_SETTINGS_PROJECT_MEMORY`, wired in `SettingsNavGraph.kt` and `SettingsScreenV2.kt`).
  The user types a project folder path, loads, and edits current task / summary / next steps /
  decisions, then saves to `FreeAssistMemoryStore` (tasks are not editable there; the AI update
  keeps them). Weakness: the user must type the same path the chat uses (`directory` of the
  session); a project picker would be better.
- Strings are in `res/values/freeassist_strings.xml`, all `translatable="false"` (English only) so
  the `i18n-check` workflow (it only checks `strings.xml`, `ui_cleanup_strings.xml`,
  `star_support.xml`) and lint do not demand translations.
- Tests: `app/src/test/.../feature/settings/ProjectMemoryScreenTest.kt`.

### Session 3 addendum: parallel work found on `main` (2026-12-21 evening)
Another session (a different AI, working from a ZIP) uploaded to `main` via the web UI
("Add files via upload"): `freeassist-core` `PatchApplier` (unified diff on a path->content map:
preview/apply/undo, all or nothing, rejects unsafe paths and renames), `PatchTest`, `EditTest`,
`ChatSession.previewEdit/applyEdit/undoEdit`, and a workflow for a standalone test APK that builds
the Java core into a tiny Activity (`MainActivity`, Keystore + keys, no AndCode).
That workflow is named `.github/workflows/freeassist-apk(1).yml` (upload duplicate suffix); its own
`paths:` filter refers to `freeassist-apk.yml`, and it only triggers on branch `freeassist-integration`
or manually (`workflow_dispatch`). Rename it to `freeassist-apk.yml`. Its claim "61 + patch tests
pass" was not re-run by session 3.
**Two directions now exist:** (A) standalone `freeassist-core` + test APK (that session), and
(B) integration into AndCode in Kotlin (session 3, this branch). Per the decision in section 2.5,
B is the main line; A is useful as a Java test bed and `PatchApplier` may be reused (AndCode
already has diffs; check before duplicating). Do not build a second UI.
Branch note: this handoff was rebased onto `main` `98b815f`; the other session's handoff text
(PatchApplier row, "first: upload to freeassist-integration") was merged into this version.

## 4. Research summary (all from web sources, nothing run on a device)

- **No existing app meets all requirements.** Closest: *Lamsa Agent* (MIT, BYOK, Plan/Build
  workspaces, MCP) and *Codeo* (open source, OpenAI-compatible, code mode needs Termux). Neither was
  found to have multi-provider failover or a context manager. Behaviour and stability UNVERIFIED.
- **Session 2 candidates for a UI base** (from READMEs/search snippets, not run):
  - **AndCode** (this repo, MIT): native GUI for coding agents (OpenCode, Claude Code, Codex,
    Antigravity) running on-device via PRoot, or against a remote OpenCode server; file browser with
    syntax highlighting, diff viewer, git status/diffs, embedded terminal, tool approvals, sessions,
    schedules, Keystore-encrypted credentials, GitHub Actions CI, F-Droid. Has a "handoff" to switch
    agent mid-chat, also offered from rate-limit error cards (see 5b). Chosen as the base.
  - **Agora** (MIT): BYOK, many/custom providers, file I/O; large (llama.cpp JNI, remote shell).
  - **GPT Mobile** (GPL-3.0): multi-model chat, Material 3. Copyleft, so no code reuse.
  - **MultiGPT** (MIT): simple multi-model chat, not coding-oriented.
  - **Agent Studio** (licence not found): Keystore, skills, GitHub browser. Do not copy code.
- Excluded earlier: OpenCode Mobile (needs own opencode server), Android Studio BYOA and ZeroLimit
  (desktop), Doneva (automation). `llmbuffet` (Python gateway with failover across ~15 free
  providers) is a useful idea for the router but not an Android app.
- Free API tiers (approximate, change often, verify on the day): Google Gemini (a 2026 terms change
  reportedly restricts free-tier use for serving end users in EEA/CH/UK), Groq, Cerebras, Mistral
  (free tier may use data for training), OpenRouter `:free` models (~20 RPM, ~50 requests/day without
  credits; extra accounts do not multiply capacity), Cloudflare Workers AI, NVIDIA API catalog.
  Free models are weaker than flagship models.
- To the best of the research, the Claude API has no permanent free tier (verify in official docs).
- **Cost caveat for AndCode:** it launches official CLIs (Claude Code, Codex, ...) that need the
  user's own accounts, partly paid. EUR 0 only holds with free providers (e.g. OpenCode with a free
  key). Mark paid agents clearly in the UI.

## 5. Current code

### 5a. `freeassist-core/src/app/freeassist/core/` (plain Java, from session 1)

| File | Responsibility |
|---|---|
| `ProviderAccount` | id, provider, baseUrl (OpenAI-compatible), model, contextWindowTokens, `paid` flag, state READY/COOLING_DOWN/INVALID_KEY/DISABLED. No key stored. |
| `ProviderRouter` | Ordered pick; `pick(excludeIds)`; `report(account, httpStatus, retryAfterSecs)`: 2xx resets counter, 429 -> cooldown from Retry-After else 60s doubling to 1h cap, 401/403 -> invalid key, 5xx/0 -> 30s cooldown; paid accounts skipped unless `setAllowPaid(true)`; `earliestReadyMs()`. Injectable Clock. |
| `ProjectContext` | summary, architecture, currentTask, nextSteps, decisions, tasks (TODO/IN_PROGRESS/DONE), messages, files (path->content), `summarizedMessageCount`. |
| `HandoverBuilder` | `build(ctx, targetWindowTokens, reserveForReply)`: priority order current task > summary > tasks > decisions > architecture > files, then newest messages that fit; renders in display order; lists omitted items ("Left out"). Token estimate = chars/4. |
| `ChatTransport` / `HttpChatTransport` | OpenAI-style `POST {baseUrl}/chat/completions`, Bearer key, non-streaming, 15s connect / 120s read timeout, parses `choices[0].message.content`, reads `Retry-After` (seconds only), shortens error bodies. |
| `ChatSession` | `send(text)`: picks account, builds handover for that account's window, sends system(handover)+user(text); on failure reports to router and tries the next account (each at most once per send); success appends messages and adds notices; total failure returns `retryAtMs`. |
| `ContextUpdater` | `updateIfNeeded(ctx, threshold)` / `update(ctx)`: sends current memory + unsummarised messages to an available account (max 2 attempts), expects one JSON object (summary, architecture, currentTask, nextSteps, decisions_add, tasks), tolerant of code fences; applies only valid non-empty fields; advances `summarizedMessageCount` only on success; fits batch to 60% of the window; truncates messages at 4000 chars. |
| `ProjectStore` | Save/load `ProjectContext` as JSON via temp file + `Files.move`. Missing file -> empty context. |
| `Json` | Minimal parser/writer (numbers are `Double`). |
| `KeyProvider` | `keyFor(accountId)`; to be implemented with Android Keystore (AndCode already has Keystore-encrypted storage; reuse it). |
| `SelfTest`, `SessionTest`, `UpdaterTest` | Plain-Java test mains. 21 + 25 + 15 = **61 checks, passing as of session 1** (not re-run in session 2). |

### 5b. AndCode: the integration point found in session 2

- Package root: `app/src/main/java/com/yugahashimoto/andcode/` with `core/`, `data/`, `di/`,
  `feature/` (chat, workspace, terminal, settings, schedule, usage, ...), `runtime/`, `ui/`.
- `feature/chat/SessionHandoff.kt` (blob sha `d23d0802a5abdcaff4e03ad57087ebab4c70179a` when read):
  `buildHandoffPrompt(messages, maxChars = 6000)` and `buildHandoffContext(messages, sourceLabel,
  maxChars = 6000)` produce a plain **transcript** (newest messages that fit in 6000 chars, no
  summary/tasks/decisions), wrapped in `[AndCode handoff context ...]` markers that are stripped
  again before display (`stripHandoffContext`). `appendHandoffContext` prefixes it to the user's
  next prompt. **This is where our handover should plug in.**
- **Call sites found in session 3** (via `grep` on a local clone), all in
  `feature/chat/ChatViewModel.kt` (use `sed -n` ranges, the file is ~250 KB):
  - ~l.963: initial `pendingHandoffContext` from `continuation.messages` (agent switch).
  - ~l.1636: `pendingHandoffContext` rebuilt from `continuityStore?.load(...)` records
    (`transcriptPrefix`), only if `!delivered`.
  - ~l.2123: `pendingHandoffContext` from `seedMessages` when a continuation is applied.
  - ~l.3235: `promptRequest(...)` does `appendHandoffContext(handoffContext, prompt.text)`, i.e. the
    block is prefixed to the first prompt on the new agent.
  Best hook: inside `buildHandoffContext` (one place covers all three builders) or a wrapper that
  adds the memory block before the transcript. Other relevant files: `RateLimitIndicator.kt`,
  `ChatErrorPresentation.kt`, `ModelAndRuntimePickerSheet.kt`, `ChatHomeScreen.kt` (~139 KB).
- `AGENTS.md` (read in session 3): ALWAYS create a worktree with `scripts/new-worktree.sh <branch>`
  (never `git worktree add`; based on `origin/main`); work only inside it; keep the todo list in
  sync; before a PR run the `pre-pr-review` skill (`repo-reviewer` subagent must `APPROVE`); open a
  PR against `main`, wait for CI, and **never merge it yourself**. `CONTRIBUTING.md` (~2.5 KB) was
  not read yet.
- CI (per README) runs `./gradlew detekt spotlessCheck :app:lintGithubDebug
  :app:testGithubDebugUnitTest :app:assembleGithubDebug :app:assembleGithubRelease` (Gradle
  flavor `github`). New Kotlin must pass detekt/spotless/lint, which cannot be checked here.

## 6. Rules for whoever continues (do not break these)

- **Never** implement account rotation to evade limits, multi-account farming for Claude Free,
  scraping/automating consumer logins, request reshaping to dodge rate limits, or early retries of
  a limited account. Failover only to different, user-configured, permitted providers.
- Paid features/providers must be clearly labelled and off by default. Keep total cost EUR 0.
- Never commit API keys. Keys belong in Android Keystore via `KeyProvider`.
- Warn users that free tiers may train on prompts; no secrets in prompts to unchecked providers.
- State plainly what is untested. Do not invent provider limits or app capabilities.
- Changes to existing AndCode files must be minimal and additive (prefer new files plus one small
  hook). Keep `LICENSE` (MIT) and `THIRD_PARTY_*` files. **Do not commit unbuilt Kotlin directly to
  `main`**: a compile error would break the user's app build. Use a branch (see section 7).

## 7. Environment facts

- Bash tool had **no network**, no Android SDK, no `kotlinc`, no `javac` binary, no Gradle.
  Android/Kotlin code can NOT be compiled or tested in the sandbox. Builds must run in GitHub
  Actions (free for public repos); the user must paste failing logs back.
- Java 21 JRE with the `jdk.compiler` module works for the plain-Java core:
  ```sh
  cd freeassist-core
  mkdir -p out
  java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -d out src/app/freeassist/core/*.java
  java -cp out app.freeassist.core.SelfTest
  java -cp out app.freeassist.core.SessionTest
  java -cp out app.freeassist.core.UpdaterTest
  ```
  (`--release 17` did not work there; `-source 17 -target 17` prints a harmless warning.)
- Session 3: shallow `git clone` works; `git push` of a new branch worked even though `add_repo`
  said `refused`; the `gh` CLI token was invalid (no PR creation). A local clone at `/home/claude/limit-bypass-for-claude` is
  sandbox-only and may disappear.
- GitHub connector: in session 1 it could write to `main` (every commit). **In session 2 it was
  read-only in practice:** `create_branch` and `create_or_update_file` both failed with
  `403 Resource not accessible by integration` (cause not investigated; probably the connector's
  repository permissions or token scope). Reads and directory listings worked. `search_code`
  returned nothing for this repo. Fix: the user should grant the connector write access (Contents:
  read and write) for this repo, or upload files by hand. Workaround for branches: the user creates
  an empty branch `freeassist-integration` in the GitHub web UI.

## 8. Next steps (priority order)

See "CURRENT STATE" at the top.

## 9. Known limitations and gotchas

- `HttpChatTransport` has never contacted a real provider; ContextUpdater prompt untested on real models.
- Router cooldown state and account list are in memory only; limits are forgotten after restart.
- Handover is sent with every request: costly on small free token caps; the budget logic reserves
  `min(4000, window/4)` tokens for the reply.
- Token estimate is rough (chars/4); keep a margin. Very small windows may omit most context.
- `HandoverBuilder` keeps files in insertion order; files that do not fit are omitted whole.
- Provider error bodies are shown (shortened) in notices; treat them as untrusted text in the UI.
- `Json.parse` returns numbers as `Double`; use `Number.intValue()` when reading ints.
- No tool/function calling; plain-text diffs are the lowest common denominator.
- Memory content comes from model output and chat text; treat it as untrusted data.
- AndCode's own handoff marker text must keep being stripped from the UI (`stripHandoffContext`);
  any new block must be inside that frame or stripped the same way.
- AndCode's README lists pinned runtime versions and "Beta" status for Claude Code, Codex and
  Antigravity; their real behaviour here is UNVERIFIED.

## 10. Open questions for the user

- Rename the repo (current name implies bypassing limits)? Note AndCode's upstream is a separate
  project; keep attribution.
- Will the user grant the connector write access, or create the branch and upload files by hand?
- Memory updates: own free API key (works when the agent is limited) or via the active agent?
- Which providers does the user actually have keys for? (Start with one free key to test.)
- Personal use only, or distribution (F-Droid / GitHub releases are EUR 0; Google Play has a fee)?
  Gemini's free-tier terms differ for serving end users in the EEA/CH/UK.