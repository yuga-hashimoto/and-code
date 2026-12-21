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
| `ContextUpdater` | Keeps the project memory current. After N new messages it asks an available account to update summary, architecture, decisions and tasks. Invalid or empty answers never overwrite memory; messages count as summarised only after a successful update. |
| `ChatTransport` / `HttpChatTransport` | OpenAI-compatible `/chat/completions` over `HttpURLConnection`. Interface allows fakes in tests. |
| `ProjectStore` | Saves/loads `ProjectContext` as JSON (temp file + move, so a crash cannot corrupt it). |
| `Json` | Small JSON reader/writer, no dependency. |
| `KeyProvider` | Interface; the Android app implements it with the Keystore. |
| `SelfTest`, `SessionTest`, `UpdaterTest` | 21 + 25 + 15 = 61 checks, no test framework needed. |

## Integration into the AndCode app (in progress)

The repo is the open-source Android app AndCode (MIT) plus this folder. Instead of a second UI,
the memory idea is being ported to Kotlin inside the app, in
`app/src/main/java/com/yugahashimoto/andcode/feature/chat/`:

| Kotlin | Port of | State |
|---|---|---|
| `FreeAssistMemory` (+ JSON) | subset of `ProjectContext` | written, **not compiled or run yet** |
| `renderMemoryBlock` | `HandoverBuilder` (priority order, size budget, "Left out") | written, untested by CI |
| `FreeAssistMemoryStore` | `ProjectStore` | written, untested by CI |
| `buildHandoffContext(..., memory)` in `SessionHandoff.kt` | handover prompt | optional parameter; no caller passes memory yet |

Also: Settings > "Project memory" screen (`ProjectMemoryScreen`) to view/edit the memory by hand.
The chat loads the store when it builds a handoff. Not done yet: automatic AI memory writing, automatic memory updates (the `ContextUpdater`
idea), provider status in the UI. See `docs/SESSION_HANDOFF.md` for the exact next steps.

## Typical use

```java
ProviderRouter router = new ProviderRouter(System::currentTimeMillis);   // Clock
router.add(new ProviderAccount("groq1", "groq", "https://api.groq.com/openai/v1", "<model>", 128000, false));
router.add(new ProviderAccount("gem1", "gemini", "https://generativelanguage.googleapis.com/v1beta/openai/", "<model>", 1000000, false));

ProjectContext ctx = ProjectStore.load(file);
ChatTransport http = new HttpChatTransport();
ChatSession session = new ChatSession(ctx, router, http, keyProvider);
ContextUpdater updater = new ContextUpdater(router, http, keyProvider);

ChatSession.Result r = session.send("Add a password reset screen");   // fails over automatically
updater.updateIfNeeded(ctx, 6);                                       // refresh memory every ~6 messages
ProjectStore.save(ctx, file);
```

Model names and context sizes above are placeholders: check each provider's current docs.

## What does NOT exist yet

- No Android UI, no editor, no git integration.
- `HttpChatTransport` has never talked to a real provider (tests use a scripted fake). Try it with one real free key first.
- The updater's prompt has not been tried with real models. Free models may answer in the wrong format; the code then keeps the old memory, but the prompt may need tuning.
- No automatic file tracking yet: `ProjectContext.files` must be filled by the caller.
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
java -cp out app.freeassist.core.UpdaterTest
```

(Tested with OpenJDK 21 compiling for Java 17.)
