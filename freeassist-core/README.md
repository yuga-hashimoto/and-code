# freeassist-core

Platform-independent core for the free multi-AI Android coding assistant described in
`docs/free-multi-ai-android-coding-assistant.md`.

Pure Java, no dependencies, so it runs on Android and on a plain JVM.

## What exists

| Class | Purpose |
|---|---|
| `ProviderAccount` | One configured account (provider, model, context window, paid flag, state). Keys are NOT stored here. |
| `ProviderRouter` | Picks the next usable account in the user's priority order. Respects `429` + `Retry-After`, exponential backoff without it, marks `401/403` keys invalid, never uses paid accounts unless the user opted in. |
| `ProjectContext` | Project memory: summary, architecture, decisions, tasks, messages, relevant files. |
| `HandoverBuilder` | Builds the handover prompt for a new AI session, sized to the target model's context window. Reports what did not fit instead of dropping it silently. |
| `SelfTest` | 21 checks, no test framework needed. |

## What does NOT exist yet

- No Android UI, no editor, no git integration.
- No HTTP client: nothing calls any AI provider yet.
- No persistence: `ProjectContext` is in memory only.
- No LLM-based summarisation: `summary`, `architecture` and `decisions` must be filled by the
  caller. The next step is a small updater that asks a free model to refresh them.
- Token counting is a rough estimate (about 4 characters per token). Keep a safety margin.

## By design, the router does not

- retry a rate-limited account before its reset time,
- rotate extra accounts to get around a provider's limits,
- use paid accounts unless explicitly allowed.

## Run the tests

```sh
mkdir out
javac -d out src/app/freeassist/core/*.java
java -cp out app.freeassist.core.SelfTest
```

(Tested with OpenJDK 21 compiling for Java 17. Not yet compiled in an Android project.)
