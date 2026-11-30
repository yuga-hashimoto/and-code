# Permission review

The Play variant currently inherits the common manifest, not a completed minimization.

| Permission / component | Purpose / follow-up |
|---|---|
| MANAGE_EXTERNAL_STORAGE | Direct paths to user-selected workspace files for Linux processes. Requires declaration and Play approval; SAF/copied workspace alternative must be evaluated. |
| READ/WRITE_EXTERNAL_STORAGE | Legacy Android access (max SDK 32/29); verify denial path. |
| INTERNET, network/Wi-Fi and multicast | Providers, remote hosts, and NSD discovery. `LanDiscovery` and wireless ADB discovery use `NsdManager`; neither currently acquires a Wi-Fi multicast lock. [Android's NSD documentation](https://developer.android.com/reference/android/net/nsd/NsdManager) says apps need a `WifiManager.MulticastLock` for mDNS on Wi-Fi before T extensions 7, including Android 12 and older. Do not remove `CHANGE_WIFI_MULTICAST_STATE` based only on the lack of current calls: first implement and test a discovery-scoped lock that is reliably released when discovery stops, including cancellation and errors. Test on older devices. The current discovery behavior on those devices is not verified. |
| FOREGROUND_SERVICE, SPECIAL_USE | Local runtime, Codex and schedules; verify visibility, lifetime, declared subtypes and exceptions. |
| RECORD_AUDIO, FOREGROUND_SERVICE_MICROPHONE | Explicit voice/wake word; while-in-use and boot restrictions apply. Check denial and revocation. |
| CAMERA | QR scanning; check denial. |
| POST_NOTIFICATIONS | Foreground and user notifications; check denied state. |
| SCHEDULE_EXACT_ALARM | User schedule precision; `ScheduleManager` has inexact fallback. |
| RECEIVE_BOOT_COMPLETED, WAKE_LOCK | Restore schedules/runtime and prevent sleep during user-requested work; test policy and lifetime. |

Source: `app/src/main/AndroidManifest.xml`. These descriptions do not imply approval.

A SAF folder can be copied into an app-private workspace without granting all-files access. The copy
is independent: subsequent edits do not automatically synchronize back to the selected folder. An
import with a colliding name now creates a separate workspace; invalid provider names are rejected
and failed imports remove their incomplete copy. The current UI still inherits the all-files request
and does not yet provide a complete replacement or permission-minimization strategy.
