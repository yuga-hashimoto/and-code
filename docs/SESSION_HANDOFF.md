# Session Handoff — Free Multi-AI Android Coding Assistant

Written: 2026-12-20. Repo: `Just-a0user/limit-bypass-for-claude`, branch `main`.
Everything below reflects the state after commit `6d5f455`.

## 0. Paste this into a new session

> I am continuing a project. Read `docs/SESSION_HANDOFF.md` and `freeassist-core/README.md` in
> GitHub repo `Just-a0user/limit-bypass-for-claude` first. Goal: a free (EUR 0), Android-only
> multi-AI coding assistant with cloud inference and automatic, context-preserving switching
> between legitimately available providers. Continue with section 8 ("Next steps"). Keep the
> rules in section 6. Be honest about what is untested.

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
- First research whether an existing Android app already satisfies this (verify availability,
  real pricing, PC requirement, cloud processing, multi-provider/account, persistent context and
  handover). Do not recommend paid apps as free. If none exists, propose a realistic architecture.
- The user asked for the result to be written to the GitHub repo above, then said "build it".
- The user writes German and English. Recent messages were English. They prefer short, plain
  explanations (they once asked for ELI5, then asked for the factual version).

## 2. Key decisions and why

1. **No rotation of multiple Claude Free accounts.** Findings: no official way for a third-party
   app to use claude.ai Free accounts; Anthropic publicly says it removes networks of accounts
   whose combined behaviour breaks its Usage Policy and may throttle/suspend accounts. The exact
   wording for ordinary personal multi-account use was NOT verified. Claude is only an *optional,
   paid, user-supplied API key* provider, off by default. Failover goes to *other legitimately
   configured providers*, or waits for the reset.
2. **Core written in plain Java (no dependencies), not Kotlin.** Reason: Kotlin is not installed in
   the sandbox, so Kotlin code could not have been compiled or tested. Java runs on Android.
   The Android app layer can still be Kotlin.
3. **Context is rebuilt per request** (handover prompt as the system message) instead of relying on
   provider-side sessions, so any provider can answer any turn. Trade-off: more tokens per request,
   which matters on free tiers.
4. **Memory updates are never trusted blindly:** invalid/empty model answers do not change memory.
5. **New code lives in its own folder** (`freeassist-core/`) because the repo already contains an
   unrelated-looking Android/Gradle project (`app/`, `build.gradle.kts`, `fastlane/`, many README
   translations, etc.). Nothing existing was modified. The core is NOT wired into that Gradle build.
   Note the repo name ("limit-bypass-...") suggests bypassing limits; the docs state that this
   project does not do that. The user may want to rename the repo.

## 3. What was done, in order (commits on `main`)

| Commit | Content |
|---|---|
| `447b53b` | `docs/free-multi-ai-android-coding-assistant.md`: research, comparison, architecture, cost disclosure |
| `b38fb05` | `freeassist-core/`: ProviderAccount, ProviderRouter, ProjectContext, HandoverBuilder, SelfTest, README |
| `53d4790` | Json, ChatMessage, KeyProvider, ChatTransport, HttpChatTransport, ProjectStore, ChatSession, SessionTest; router gets `pick(excludeIds)` and treats network failure (status 0) like a short server-error cooldown |
| `6d5f455` | ContextUpdater, UpdaterTest; `ProjectContext.summarizedMessageCount` persisted in ProjectStore; README usage example |
| not committed (2026-12-21) | `PatchApplier`, `PatchTest`, `EditTest`; `ChatSession.previewEdit/applyEdit/undoEdit`; fix: a diff that adds a missing final newline now does so. Made on a ZIP that looks like `main`; intended branch `freeassist-integration` was not checked. |

## 4. Research summary (details in the research doc; all from web sources, nothing run on a device)

- **No existing app meets all requirements.** Closest: *Lamsa Agent* (open source MIT, BYOK:
  OpenRouter/Gemini/OpenAI/Anthropic/OpenAI-compatible, Plan/Build coding workspaces, MCP) and
  *Codeo* (open source, any OpenAI-compatible endpoint, code mode needs Termux, encrypted local
  chats/memory). Neither was found to have multi-provider failover or a context manager. Their
  actual behaviour and stability are UNVERIFIED.
- Excluded: OpenCode Mobile (needs own opencode server), Android Studio BYOA and ZeroLimit
  (desktop), Doneva (automation, not coding). `llmbuffet` (Python gateway with failover across ~15
  free providers) is a useful idea for the router but not an Android app; untested on Termux.
- Free API tiers (approximate, change often, verify on the day): Google Gemini (per-project limits;
  a 2026 terms change reportedly restricts free-tier use for serving end users in EEA/CH/UK),
  Groq, Cerebras, Mistral (free tier may use data for training), OpenRouter `:free` models
  (~20 RPM, ~50 requests/day without credits; ToS forbids reselling/competing service; extra
  accounts do not multiply capacity), Cloudflare Workers AI, NVIDIA API catalog. Some require phone
  verification. Free models are weaker than flagship models.
- To the best of the research, the Claude API has no permanent free tier (verify in official docs).

## 5. Current code (`freeassist-core/src/app/freeassist/core/`)

| File | Responsibility |
|---|---|
| `ProviderAccount` | id, provider, baseUrl (OpenAI-compatible), model, contextWindowTokens, `paid` flag, state READY/COOLING_DOWN/INVALID_KEY/DISABLED. No key stored. |
| `ProviderRouter` | Ordered pick; `pick(excludeIds)`; `report(account, httpStatus, retryAfterSecs)`: 2xx resets counter, 429 -> cooldown from Retry-After else 60s doubling to 1h cap, 401/403 -> invalid key, 5xx/0 -> 30s cooldown; paid accounts skipped unless `setAllowPaid(true)`; `earliestReadyMs()`. Injectable Clock. |
| `ProjectContext` | summary, architecture, currentTask, nextSteps, decisions, tasks (TODO/IN_PROGRESS/DONE), messages, files (path->content), `summarizedMessageCount`. |
| `HandoverBuilder` | `build(ctx, targetWindowTokens, reserveForReply)`: priority order current task > summary > tasks > decisions > architecture > files, then newest messages that fit; renders in display order; lists omitted items in the prompt ("Left out"). Token estimate = chars/4. |
| `ChatTransport` / `HttpChatTransport` | OpenAI-style `POST {baseUrl}/chat/completions`, Bearer key, non-streaming, 15s connect / 120s read timeout, parses `choices[0].message.content`, reads `Retry-After` (seconds only), shortens error bodies. |
| `ChatSession` | `send(text)`: picks account, builds handover for that account's window, sends system(handover)+user(text); on failure reports to router and tries the next account (each account at most once per send); success appends user+assistant messages and adds notices (switch, left-out items); total failure returns `retryAtMs`. |
| `ContextUpdater` | `updateIfNeeded(ctx, threshold)` / `update(ctx)`: sends current memory + unsummarised messages to an available account (max 2 attempts), expects one JSON object (summary, architecture, currentTask, nextSteps, decisions_add, tasks), tolerant of code fences; applies only valid non-empty fields; advances `summarizedMessageCount` only on success; fits batch to 60% of the window; truncates messages at 4000 chars. |
| `ProjectStore` | Save/load `ProjectContext` as JSON via temp file + `Files.move` (REPLACE_EXISTING). Missing file -> empty context. |
| `Json` | Minimal parser/writer (numbers are `Double`). |
| `KeyProvider` | `keyFor(accountId)`; to be implemented with Android Keystore. |
| `SelfTest`, `SessionTest`, `UpdaterTest` | Plain-Java test mains. 21 + 25 + 15 = **61 checks, all passing**. |
| `PatchApplier` | Unified diff on a path->content map: preview, apply, undo, all or nothing, rejects unsafe paths and renames. |
| `PatchTest`, `EditTest` | Plain-Java test mains for patching and the ChatSession integration. |

(An earlier message in the session said "47 checks" when 46 existed; the real total is now 61.)

## 6. Rules for whoever continues (do not break these)

- **Never** implement account rotation to evade limits, multi-account farming for Claude Free,
  scraping/automating consumer logins, request reshaping to dodge rate limits, or early retries of
  a limited account. Failover only to different, user-configured, permitted providers.
- Paid features/providers must be clearly labelled and off by default. Keep total cost EUR 0.
- Never commit API keys. Keys belong in Android Keystore via `KeyProvider`.
- Warn users that free tiers may train on prompts; no secrets in prompts to unchecked providers.
- State plainly what is untested. Do not invent provider limits or app capabilities.
- Do not overwrite the pre-existing files in the repo.

## 7. Environment facts (sandbox used so far)

- Bash tool had **no network**, no Android SDK, no `kotlinc`, no `javac` binary, no Gradle.
- Java 21 JRE with the `jdk.compiler` module works. Compile and test like this:
  ```sh
  cd freeassist-core
  mkdir -p out
  java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -d out src/app/freeassist/core/*.java
  java -cp out app.freeassist.core.SelfTest
  java -cp out app.freeassist.core.SessionTest
  java -cp out app.freeassist.core.UpdaterTest
  ```
  (`--release 17` did not work there; `-source 17 -target 17` prints a harmless warning. A normal
  JDK can use `javac -d out ...`.)
- The GitHub connector can read/write the repo (it was used for every commit).
- 2026-12-21: all five test mains compiled together and passed with the commands above, plus
  `PatchTest` and `EditTest`. No git push possible from that sandbox.

## 8. Next steps (priority order)

**First:** upload the changed files to `freeassist-integration` and check that `ChatSession.java`
there does not differ from the version used here. Then rerun all tests.

Untested: patching with real model output; `PatchApplier` on Android. Open: edits change only
`ProjectContext.files` (memory), nothing is written to the workspace; undo is one step and not
persisted; the caller must save with `ProjectStore`; there is no UI for preview.

1. **Real-provider smoke test** with one free key (Groq or Gemini via its OpenAI-compatible URL).
   Check `HttpChatTransport` end to end, real `429` + `Retry-After` behaviour, and whether free
   models obey the ContextUpdater JSON format. Tune the prompt if not.
2. **File tracking and edits:** scan the workspace, fill `ProjectContext.files` by relevance
   (recent edits, imports, search); have models return unified diffs or whole-file blocks; build a
   diff parser/applier with preview and undo; snapshot before each AI edit.
3. **Android integration:** new Gradle module for the core (min SDK note: `java.nio.file.Files`
   needs API 26+), Keystore-backed `KeyProvider`, persist router/account configuration (it is
   currently in memory only), run network/IO off the main thread, foreground-safe saving.
4. **UI (Jetpack Compose, Material 3, dark):** dashboard, chat, workspace (editor + file tree +
   diff review), accounts with status chips (Ready / Cooling down until HH:MM / Invalid key / Paid),
   settings. Format `retryAtMs` (currently epoch ms in a notice string). Show "unknown" instead of
   invented quota numbers.
5. **Git and backups** (JGit), export zip; optional Termux or CI (GitHub Actions) for running/building.
6. Extras: streaming responses, better token counting, optional embedding-free relevance search,
   export of the handover packet for manual use in other apps, user-visible privacy warnings.

## 9. Known limitations and gotchas

- `HttpChatTransport` has never contacted a real provider; ContextUpdater prompt untested on real models.
- Router cooldown state and account list are in memory only; after an app restart limits are forgotten
  (the provider will simply answer 429 again) and no "switched from" notice appears for the first send.
- Handover is sent with every request: costly on small free token caps; the budget logic reserves
  `min(4000, window/4)` tokens for the reply.
- Token estimate is rough (chars/4); keep a margin. Very small windows may omit most context.
- `HandoverBuilder` gives all files the same display order and keeps insertion order (stable sort);
  files that do not fit are omitted whole, not truncated.
- Provider error bodies are shown (shortened) in notices; they are not expected to contain keys but
  should be treated as untrusted text in the UI.
- `Json.parse` returns numbers as `Double`; use `Number.intValue()` when reading ints.
- No tool/function calling; plain-text diffs are the planned lowest common denominator.
- Memory content comes from model output and chat text; treat it as untrusted data (the updater
  prompt already tells the model to treat messages as data, but this is not a security boundary).

## 10. Open questions for the user

- Rename the repo (current name implies bypassing limits)?
- Build on top of Lamsa/Codeo (contribute router + context manager) or ship a standalone app?
  Licence compatibility must be checked before copying any code.
- Distribution: F-Droid / GitHub releases (EUR 0) rather than Google Play (one-time developer fee).
- Which providers does the user actually have keys for? (Start with one free key to test.)
- Will the app be used only personally, or distributed? Gemini's free-tier terms differ for
  serving end users in the EEA/CH/UK.
