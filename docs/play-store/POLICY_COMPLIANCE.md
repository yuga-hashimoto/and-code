# Policy status

| Area | Status | Evidence and next step |
|---|---|---|
| Native downloaded code | Fix required / individual review | The Play app bundles the locked OpenCode and core Alpine environment, but optional native tools, CLI agents and package managers still execute external downloads. See the delivery decision below. |
| AI reporting | Individual review / partial implementation | The private, accountless receiver is implemented and tested but not deployed or configured. The fallback is a clearly labeled public GitHub issue requiring an account. Moderation and operations are not established. |
| Target 36 | Behavior verification required | Flavor target is 36 and builds with AGP 8.11.1; permission, background and other behavior changes still need end-to-end testing. |
| 16 KB | Insufficient information | 64-bit bundled libraries passed ELF checks, and the ARM64 and x86_64 16 KB emulator suites passed; both ARM32 and x86 32-bit probes have run successfully under 4 KB against an audited APK. This does not demonstrate 32-bit execution under 16 KB or verify the final release. |
| Storage, specialUse | Storage verified on debug; foreground service review open | Play removes broad storage permissions and uses SAF copies. Verify service starts, user-visible lifetime and each special-use declaration independently. |
| Microphone, alarms, boot | Insufficient information | Test permission denials and background restrictions. |
| User data, OAuth, security | Review required | Data flow documented but Play-specific policy and SDK audit incomplete. |
| Billing and IP | Individual review | Verify final commercial flow and licenses/trademarks. |
| Existing distribution regression | Insufficient information | GitHub/F-Droid debug builds and unit suites passed; source-built F-Droid reproducibility and complete release/device regression remain unverified. |

No row constitutes a Google decision. See [research](RESEARCH.md) and [blockers](REMAINING_TASKS.md).


## Play executable delivery decision

[Google Play's published Device and Network Abuse policy](https://support.google.com/googleplay/android-developer/answer/16559646)
restricts executable code downloads from sources other than Play and describes a limited
interpreter/virtual-machine exception. A verified signature or SHA-256 establishes origin or
integrity, not policy eligibility. Do not assume that a PRoot guest or a QEMU fallback makes
an external native download acceptable.

| Flow | Current implementation | Release gating decision |
|---|---|---|
| Alpine, mandatory development tools and OpenCode | Included in the Play app and verified against repository pins; OpenCode starts over a certificate-pinned local HTTPS connection. | Complete device evidence and corresponding-source obligations. Keep app-delivered OpenCode upgrades rather than an external executable updater. |
| Full development tools and shell package installs | Optional Alpine repositories are resolved at runtime; Debian guest and `apt` are used for selected paths. The terminal can also run downloaded binaries. | Verify eligibility with Google for the precise flows, deliver a curated set through Play, or explicitly scope the Play build separately. Bundling defaults alone does not stop other paths. |
| Local Claude Code, Codex, Antigravity | Their installers may acquire native client or rootfs assets outside Google Play independently of the OpenCode setup. | Review terms and redistribution separately for each provider. Without both policy eligibility and any needed rights, keep the local flow out of the Play submission and make the limitation clear, with a remote path where appropriate. |
| GitHub/F-Droid | Separate distribution paths retain existing functionality. | Avoid changing the standard non-Play APK to resolve a Play-specific condition. |
| Source and relink obligations | Locally generated Alpine and OpenCode/WebKit source evidence; QEMU provenance inventory. | Complete exact corresponding sources, the relink process where required, notices, and a recipient-accessible delivery method before distribution. |

A limited Play-local configuration with reviewed Play-delivered modules is the conservative
default to evaluate. It is not an implemented feature restriction or an approval decision.
No user-facing feature is removed by this document.
