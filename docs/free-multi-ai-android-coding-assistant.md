# Free Multi-AI Android Coding Assistant — Research & Architecture

Status: research draft, December 2026. Everything below comes from public web sources
(project READMEs, store listings, provider docs, third-party summaries). **Nothing was
installed or tested on a device.** Free-tier limits change often; always re-check the
provider's own docs before relying on a number.

## 1. Summary

- **No existing Android app was found that meets all requirements.** Several apps cover parts
  (BYOK chat, coding agent, Termux integration), but none was found that combines
  multi-provider failover, a dedicated context-manager agent and automatic session handover
  on a €0 budget.
- **Claude Free accounts cannot be used this way.** There is no official way for a third-party
  app to use claude.ai Free accounts, and Anthropic publicly describes coordinated
  multi-account usage as abuse. Rotating several free Claude accounts to get around usage
  limits is therefore **not part of this design**. See section 4.
- **A realistic €0 solution** is a BYOK (bring your own key) Android app that uses the
  *free API tiers* of other providers (Gemini, Groq, Cerebras, Mistral, OpenRouter `:free`
  models, ...), plus a local context manager that builds a handover packet on every switch.
  Claude can be added as an optional provider **only with a user-supplied API key, which is
  paid** (clearly labelled).

## 2. Existing apps compared

| Project | Android | Price (verified from listing) | PC needed? | Cloud AI? | Multi-provider | Multi-account | Persistent context + auto handover | Verdict |
|---|---|---|---|---|---|---|---|---|
| **Lamsa Agent** (open source, MIT) | Yes | App free; you pay your provider (OpenRouter, Gemini, OpenAI, Anthropic, OpenAI-compatible) | No | Yes | Yes (BYOK) | Not documented | Not documented | Closest general fit. Has Plan/Build coding workspaces and MCP. No failover or context manager found. |
| **Codeo** (formerly Kryptx; open source) | Yes (APK) | App free; BYOK, any OpenAI-compatible endpoint | No, but "Code mode" needs Termux | Yes | Any OpenAI-compatible endpoint | Not documented | Chats/memory stored encrypted on device; no handover found | Good base for chat + agent. Single active provider. |
| **ai_code_her** (Termux scripts) | Via Termux | Free scripts; provider keys are yours | No | Yes | Claude, ChatGPT, Gemini, DeepSeek, Mistral CLIs | Per key | No | CLI wrappers, not a polished app. Hugging Face page had broken metadata; unverified quality. |
| **OpenCode Mobile** | Yes (Play Store) | Free, MIT | **Yes, needs your own opencode server** | Via your server | Whatever the server supports | n/a | Server-side sessions | Fails the "no server/PC" requirement. |
| **Doneva** | Yes | Free, open source | No | Yes | Several (Groq free recommended) | n/a | n/a | Phone *automation*, not a coding assistant. |
| **llmbuffet** (Python package) | Only through Termux (untested) | Free | No | Yes | Pools ~15 free providers with failover and quota tracking | Keys per provider | Failover only, no project context | Useful building block / idea for the router. Not an Android app. |
| **Android Studio "Bring Your Own Agent"** | **No (desktop IDE)** | Free IDE; agents need own sign-in/key | Yes | Yes | Yes | Yes | Yes | Excluded: requires a PC. |
| **ZeroLimit** | Desktop dashboard | n/a | Yes | n/a | Quota dashboard for several providers | Yes | No | Excluded: desktop; only monitors quotas. |

Notes on how to read this table:

- "Free" always means the **app** is free. LLM usage is billed by the provider unless you use
  a free tier. Anthropic, OpenAI and similar flagship APIs are paid.
- "Not documented" means I could not find it in the project's public description. It may
  exist; verify in the repository before ruling it out.
- Android-only paid products and subscription chat apps were deliberately not listed as
  alternatives.

## 3. Free provider options (API, no credit card unless noted)

Limits below are approximate, taken from third-party comparison pages and provider docs in
2026, and **vary by model and change frequently**. Treat them as ceilings and read the
rate-limit headers / dashboard in practice.

| Provider | What is free | Typical limits (verify) | Catches |
|---|---|---|---|
| Google Gemini API (AI Studio) | Flash-class and some Pro models on a free tier | Per-project RPM/RPD, shown in AI Studio | Limits are per *project*, not per key. A 2026 terms change reportedly restricts free-tier use for serving end users in the EEA/CH/UK. Check before distributing an app. |
| Groq | Open models (Llama, GPT-OSS, ...) | Roughly 10-30 RPM, 100-1,000+ requests/day, plus token caps | Phone verification may be required. Token caps bind quickly on long contexts. |
| Cerebras | Open models, very fast | Reported ~1M tokens/day, ~30 RPM | Model list changes and old models get deprecated. |
| Mistral ("Experiment"/Free) | Several Mistral models | Dashboard-defined | Phone verification; free tier may use data for training. |
| OpenRouter `:free` models | Rotating set of free models, one API | ~20 RPM, ~50 requests/day without credits | Free set changes. ToS prohibits reselling access or building a competing service. Extra accounts do not multiply capacity. |
| Cloudflare Workers AI, NVIDIA API catalog | Free allowances | Provider-defined | Smaller models, per-request caps. |

Other facts that matter:

- Free tiers can train on your prompts (provider-specific). **Do not send secrets or private
  code to a provider you have not checked.**
- Free models are generally weaker than flagship models. Expect worse multi-file edits and
  tool use than with paid Claude/GPT-class models.

## 4. Claude specifically (honest limitations)

- claude.ai (the chat app, including Free) and the Claude API are separate products. As far
  as I could determine, the API has no permanent free tier. Verify at the official docs.
- I found no official mechanism that lets a third-party app log into a claude.ai Free
  account and use it programmatically. Scraping or automating a consumer login would be
  unsupported and risks account removal.
- Anthropic has published that it detects and removes networks of accounts whose
  *combined* behaviour violates its Usage Policy, and its policy allows warning, throttling,
  suspending or terminating accounts. I did not verify the exact wording for ordinary
  personal use of more than one account.
- **Design decision:** the app will **not** rotate multiple Claude Free accounts to avoid
  limits, and will not retry or reshape requests to evade rate limiting. When a Claude-based
  provider is exhausted, the app tells the user and fails over to a *different, legitimately
  configured provider*, or waits for the reset.
- Using Claude inside the official Claude app remains fine for manual work. The context
  manager can export a handover packet the user pastes there themselves.
- Claude via API with the user's own key is supported as an **optional, paid** provider and
  is never enabled by default.

(Note on this repository's name: the project does not implement or recommend bypassing any
provider's limits. "Failover" here means switching to another provider the user is allowed
to use, never circumventing a restriction.)

## 5. Proposed architecture

Goal: Android-only, cloud inference only, €0 to run.

```
┌────────────────────────── Android app (Kotlin, Jetpack Compose) ───────────────────────┐
│ UI: Projects · Chats · Editor · Accounts/Providers · Settings                           │
│                                                                                        │
│  ┌───────────────┐   ┌────────────────────┐   ┌────────────────────────────────────┐   │
│  │ Workspace     │   │ Context Manager    │   │ Provider Router                    │   │
│  │ files, git,   │──▶│ (independent)      │──▶│ health, quota, failover policy     │   │
│  │ diffs, runs   │   │ project memory     │   │ OpenAI-compatible adapters         │   │
│  └───────────────┘   └────────────────────┘   └───────────────┬────────────────────┘   │
│        Room/SQLite + Android Keystore (encrypted keys)        │ HTTPS                   │
└────────────────────────────────────────────────────────────────┼────────────────────────┘
                                                                 ▼
                  Gemini · Groq · Cerebras · Mistral · OpenRouter :free · (optional paid APIs)
```

### 5.1 Provider router
- One adapter interface; most providers are OpenAI-compatible (base URL + key + model).
- Per-account state: key (stored in Android Keystore), provider, model, last status.
- Reads `429`/`Retry-After` and rate-limit headers; marks an account *cooling down* until
  the reset time. No retry loops that hammer the API.
- Failover policy: ordered list chosen by the user; skips providers flagged as
  paid/disabled/non-compliant; shows a clear banner "Switched from A to B because A is rate
  limited until 14:30".
- One account per provider by default. Additional accounts of the same provider are allowed
  only if the user confirms it is permitted by that provider's terms. The app never creates
  accounts or shares quota between users.

### 5.2 Context manager (the key component)
Runs independently of any coding chat and is **mostly deterministic, to save free tokens**.

| Piece | Source | LLM needed? |
|---|---|---|
| Full message log | Local database, every provider's turns | No |
| File tree, hashes, changed files | Workspace scan + git | No |
| Diffs and commit history | git | No |
| Dependency list | Parse build files | No |
| Task board (done / in progress / next) | Updated from structured output of the coding model | Light |
| Architecture notes (`ARCHITECTURE.md`) | Incrementally updated summary | Yes, occasional |
| Decision log (`DECISIONS.md`) | One entry per decision, with reason | Yes, small |
| Rolling project summary (`PROJECT_STATE.md`) | Re-summarised when the log grows | Yes, occasional |

These documents live in the project (and can be committed to git), so any provider, or a
human, can read them.

### 5.3 Handover packet
Built when a provider is rate limited (or on demand), sized to the *target* model's context
window:

1. System prompt with role + rules + output format.
2. `PROJECT_STATE.md` (summary), `ARCHITECTURE.md`, `DECISIONS.md`.
3. Current task, acceptance criteria, next steps.
4. Files relevant to the task (selected by recent edits, imports, search), diffs since the
   last stable commit.
5. The last N raw messages, plus a compressed summary of older ones.
6. Open problems: failing build/test output, TODOs.

Limits to state plainly in the UI:
- Handover quality depends on the receiving model. A weaker model may misunderstand
  complex code.
- Small free context windows force trimming. The app should show what was left out.
- Models differ in tool/function-calling support. Use plain-text diff/patch output as the
  lowest common denominator.
- A packet is a reconstruction, not memory. Exact wording of old chats may be lost.

### 5.4 Coding workspace
- Editor: embed an existing open-source editor component (e.g. Sora Editor or Rosemoi
  Code Editor) rather than writing one. Verify licences.
- Multi-file edits: model returns unified diffs or whole-file blocks; the app shows a
  review screen and applies with undo. Never auto-apply without a preview.
- Git: JGit (pure Java, free) for local repos; push/pull to GitHub with a user token.
- History/backups: git commits plus automatic snapshots before every AI edit; optional
  export to a zip.
- Running code: two €0 options, both with limits: (a) Termux for on-device shell (needs
  the F-Droid build and manual setup), (b) CI on GitHub Actions for builds/tests (free
  allowances exist but are limited; check current terms). No paid sandbox is assumed.
  If neither is available, the feature is simply off.

### 5.5 UI
- Jetpack Compose + Material 3, dark theme by default, animated transitions.
- Screens: Dashboard (projects, status), Chat, Workspace (editor + file tree + diff),
  Accounts (status chips: Ready / Cooling down until HH:MM / Invalid key / Paid), Settings.
- Account status uses real data (HTTP status, headers, local request counters). Do not
  display precise "remaining quota" where the provider does not report it; show
  "unknown".

## 6. Cost disclosure

| Item | Cost |
|---|---|
| Android app, open-source libraries, JGit | €0 |
| Free API tiers (section 3) | €0, rate limited, no guarantees |
| Termux, GitHub public repos | €0 |
| Claude API / other flagship paid APIs | **Paid**, optional, off by default |
| Claude Free accounts as a backend | **Not supported** (no official access, policy risk) |
| Google Play developer account (only if publishing on Play) | **Paid** one-time fee; avoid by distributing via F-Droid / GitHub releases |

## 7. Suggested path

1. **Fastest, no new code:** use Lamsa Agent or Codeo with a Gemini/Groq/Cerebras free key.
   Keep a hand-written `PROJECT_STATE.md` in the repo as manual context. Verify what each
   app actually does before committing to it.
2. **Add failover:** contribute a router (llmbuffet-style, quota/`Retry-After` aware) to one
   of those open-source apps instead of starting from zero.
3. **Add the context manager** as a module that writes the project documents in 5.2 and
   builds the handover packet in 5.3. This is the part no existing app was found to have.
4. Only then build custom UI polish.

## 8. Open questions / not verified

- Real behaviour of Lamsa Agent and Codeo on a device (stability, features, privacy).
- Whether either already has multi-provider failover or project memory.
- Exact current free-tier numbers for each provider on the day of use.
- Exact Anthropic terms for personal multi-account use. Check the current Usage Policy and
  Terms before any decision involving more than one Claude account.
- Gemini free-tier terms for users in the EEA/CH/UK if the app is distributed to others.

## 9. Sources consulted

- Project pages: Lamsa Agent site, Codeo (DEV Community article), OpenCode Mobile (Google
  Play listing), Doneva (GitHub), ai_code_her (Hugging Face), llmbuffet (PyPI), ZeroLimit docs.
- Android Studio Rabbit 2 release notes (BYOA feature).
- Free-LLM-API comparison lists and wikis on GitHub and the OpenRouter blog (October 2026
  and earlier; community-maintained, may be stale).
- Anthropic: Usage Policy pages, "Societal impacts" (Clio) post, distillation-attacks post.
