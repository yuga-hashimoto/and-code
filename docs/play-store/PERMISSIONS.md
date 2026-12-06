# Permission review

The Play variant overrides the common storage permissions. Other permissions are still under review.

| Permission / component | Purpose / follow-up |
|---|---|
| MANAGE_EXTERNAL_STORAGE | Removed in Play. Workspaces use a private copy via the Storage Access Framework (SAF) rather than mounting shared storage in the runtime. |
| READ/WRITE_EXTERNAL_STORAGE | Removed in Play along with the legacy storage opt-out. GitHub/F-Droid keep their existing behavior. |
| INTERNET, network/Wi-Fi and multicast | Providers, remote hosts, and network discovery. OpenCode LAN discovery takes a scan-scoped multicast lock on Android versions below T extension 7 per [Android's NSD guidance](https://developer.android.com/reference/android/net/nsd/NsdManager). Verify legacy and current Wi-Fi behavior on device, including lock release when leaving or backgrounding the screen. Wireless ADB discovery is a separate flow. |
| FOREGROUND_SERVICE, SPECIAL_USE | Local runtime, Codex and schedules; verify visibility, lifetime, declared subtypes and exceptions. |
| RECORD_AUDIO, FOREGROUND_SERVICE_MICROPHONE | Explicit voice/wake word; while-in-use and boot restrictions apply. Check denial and revocation. |
| CAMERA | QR scanning; check denial. |
| POST_NOTIFICATIONS | Foreground and user notifications; check denied state. |
| SCHEDULE_EXACT_ALARM | User schedule precision. The inexact alarm fallback does not grant a background foreground-service start exemption; do not treat a denied exact-alarm permission as a working schedule. Verify that the UI explains denial and failures. |
| RECEIVE_BOOT_COMPLETED, WAKE_LOCK | Restore schedules/runtime and prevent sleep during user-requested work; test policy and lifetime. |

Source: `app/src/main/AndroidManifest.xml`. These descriptions do not imply approval.

The [audited Play debug APK](https://github.com/yuga-hashimoto/and-code/actions/runs/47557746659/job/145796305109)
at `fdba3b3` targets API 36, disallows app backup and declares neither broad storage access nor
the advertising-ID permission. Its binary manifest and DEX class definitions were inspected;
there is no Firebase initialization provider and no Firebase or Play Services class definition.
Disabled Firebase metadata from the shared manifest is not an installed SDK. AndroidX contributes
the app-scoped signature permission for non-exported receivers. CI also inspects the base
manifest extracted from the actual Play release bundle for package ID, target, storage, backup,
ad ID, Firebase initialization and debug tooling. These checks do not verify runtime behavior,
network collection, Play approval, or release signing.

A SAF folder can be copied into an app-private workspace without granting all-files access. The copy
is independent: subsequent edits do not automatically synchronize back to the selected folder. An
import with a colliding name now creates a separate workspace; invalid provider names are rejected
and failed imports remove their incomplete copy. The Play UI explains that the import is a copy and does not request all-files access or persist a new document-tree grant. Test provider denial, cancellation, and copies from local and cloud providers. Android may keep prior document-tree grants from earlier experimental installations until cleared by the user or on uninstall.
