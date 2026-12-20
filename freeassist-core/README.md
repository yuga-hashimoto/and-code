# freeassist-core

Platform-independent core for the free multi-AI Android coding assistant described in
`docs/free-multi-ai-android-coding-assistant.md`.

Pure Java, no dependencies, so it runs on Android and on a plain JVM.

## What exists

| Class | Purpose |
|---|---|
| `ProviderAccount` | One configured account (provider, model, context window, paid flag, state). Keys are NOT stored here. |
| `ProviderRouter` | Picks the next usable account in the user's priority order. Respects `429` + `Retry-After`, exponential backoff without it, marks `401/403` keys invalid, short cooldown on `5xx`/network errors, never uses paid accounts unless the user opted in. |
| `ProjectContext` | Project memory: summary, architecture, decisions, tasks, messages, relevant files. |
| `HandoverBuilder` | Builds the handover prompt for a new AI session, sized to the target model's context window. Reports what did not fit instead of dropping it silently. |
| `ChatSession` | One conversation: sends a request with the handover context, fails over to the next account on errors, tells the UI what happened, keeps history clean on failure. |
| `ChatTransport` / `HttpChatTransport` | OpenAI-compatible `/chat/completions` over `HttpURLConnection`. Interface allows fakes in tests. |
| `ProjectStore` | Saves/loads `ProjectContext` as JSON (temp file + move, so a crash cannot corrupt it). |
| `Json` | Small JSON reader/writer, no dependency. |
| `KeyProvider` | Interface; the Android app implements it with the Keystore. |
| `SelfTest`, `SessionTest` | 21 + 26 checks, no test framework needed. |

## What does NOT exist yet

- No Android UI, no editor, no git integration.
- `HttpChatTransport` has never talked to a real provider (tests use a scripted fake). Try it with one real free key first.
- No LLM-based summarisation: `summary`, `architecture` and `decisions` must be filled by the
  caller. The next step is a small updater that asks a free model to refresh them.
- No streaming responses; no tool/function calling (plain-text diffs are the planned format).
- Token counting is a rough estimate (about 4 characters per token). Keep a safety margin.
- Not yet compiled inside an Android project.

## By design, the router does not

- retry a rate-limited account before its reset time,
- rotate extra accounts to get around a provider's limits,
- use paid accounts unless explicitly allowed.

## Run the tests

```sh
mkdir out
javac -d out src/app/freeassist/core/*.java
java -cp out app.freeassist.core.SelfTest
java -cp out app.freeassist.core.SessionTest
```

(Tested with OpenJDK 21 compiling for Java 17.)
