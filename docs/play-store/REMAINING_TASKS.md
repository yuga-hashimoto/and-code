# Release blockers and remaining work

Do not submit the experimental Play flavor.

1. Resolve downloaded ELF/rootfs/package-manager policy with Google using exact flows. The Play
   build now bundles Alpine, its mandatory tool packages, and OpenCode, but optional developer
   tools, Debian, other CLI binaries and user-installed packages still need a policy-compatible
   solution without silently downgrading the local experience.
2. The optional private, accountless report receiver and client are implemented locally but are not
   deployed or configured. Establish a staffed moderation process and service operations, validate
   the actual deployed endpoint end to end and with Google, and evaluate restricted-content prevention.
   The unconfigured build offers a clearly labeled public GitHub issue requiring an account.
3. Complete the source and notice obligations for GPL and other packages in bundled Alpine and
   transitive components in the bundled OpenCode binaries before distribution. The exact Alpine
   package, license and recipe inventory is available in `ALPINE_PACKAGE_INVENTORY.md`. The source
   generator can recreate the bundled Alpine recipe sources locally, but this archive is neither
   a complete corresponding-source offer nor hosted for recipients. The pinned OpenCode binary
   identifies Bun 1.4.4, whose upstream license documents statically linked LGPL JavaScriptCore;
   investigate exact build provenance, notices, source availability and user relinking of the
   distributed executable. Complete QEMU 11.1.3 and its native dependencies' license notices,
   exact Termux build provenance, corresponding sources and any relinking obligations as well.
   `QEMU_SOURCE_INVENTORY.md` maps shipped QEMU ELFs to their locked packages and candidate
   source recipes; the inventory is not proof of corresponding source or license compliance.
   `NATIVE_ARTIFACT_SOURCES.md` and `scripts/check_play_native_sources.py` verify that the
   native files and runtime archives actually present in the APK are mapped to build inputs and
   notice entries, but that check does not establish license compliance or reproducible source.
4. Play removes all-files/legacy storage grants and uses a SAF copy for importing workspaces.
   Verify the merged Play manifest, the no-mount device test, and provider/denial behavior. Review
   foreground, microphone, boot and exact-alarm behavior on API 36. OpenCode LAN discovery now
   scopes the Wi-Fi multicast lock to visible scans on Android versions below T extension 7,
   per the [NsdManager API guidance](https://developer.android.com/reference/android/net/nsd/NsdManager).
   On a legacy Wi-Fi device, test that the host is discovered in both connection dialogs and the
   lock is released when the dialog closes, the activity backgrounds, or the scan times out. On a
   current device, verify discovery without an app-owned lock. Manual address entry must still work.
5. The prior x86_64 16 KB app build failed during Alpine startup with SIGBUS. A Play-only QEMU
   fallback and credential-free HTTP startup probe now pass the 11-test offline suite on x86_64
   API 35 and 36 and ARM64, but longer stability and other agent-feature verification remain.
   Verify each ELF and APK/AAB alignment, including PRoot, talloc, shmem, Vosk and JNA; test
   downloaded Linux binaries on 16 KB devices.
6. Validate runtime, auth, provider terms and trademarks; verify Antigravity provenance for each delivered version/ABI (both official 1.5.18 arm64 and x86_64
   archives matched their GitHub digests), redistribution rights and authentication terms. Audit browser automation, secrets and all data transfers.
7. Verify GitHub/F-Droid signing certificates and choose final Play ID and upload-key custody. The separate upload-key
   configuration is implemented, but no production key has been selected. Implement explicit export/import and ensure no unintentional cross-store upgrades.
8. Finish ARM32 execution verification. [Play CI #51](https://github.com/yuga-hashimoto/and-code/actions/runs/47454047221)
   passed strict 16 KB native ELF alignment and the pinned loader hash checks on the Play APK/AAB,
   both x86_64 16 KB offline suites, and actual 32-bit x86 execution on the 4 KB emulator.
   The ARM research probe did not execute: the independently built macOS APK differed from the
   release hash lock. [Play CI #52](https://github.com/yuga-hashimoto/and-code/actions/runs/47464155306)
   passed the Android and Play artifact checks and both 16 KB suites, but its separate x86
   research build stopped at KSP resolution before ARM research could start. Both research jobs
   now consume artifacts from the audited Linux Play build in the same run. The ARM probe keeps
   the exact locked native bytes and still requires direct AArch32 execution and both PRoot
   sentinels. [Play CI #53](https://github.com/yuga-hashimoto/and-code/actions/runs/47470391812)
   passed the x86 comparison and installed the verified ARM probe, but stopped while locating its
   extracted native libraries, before the AArch32 sentinel. The runner now reports listing errors
   explicitly and matches the installed loader bytes to the verified APK before executing either
   loader. [Play CI #54](https://github.com/yuga-hashimoto/and-code/actions/runs/47474759358)
   stopped before API 35 instrumentation when the phone service was unavailable. On an image
   without that service, the offline gate still requires ten consecutive reads with no default
   network and the complete twelve-test instrumentation pass. That API 35 gate passed on
   [Play CI #55](https://github.com/yuga-hashimoto/and-code/actions/runs/47479430578).
   The API 36 gate on the same run stopped after Android's low-memory killer terminated the
   instrumented app before the test suite reported results. API 36 CI now allocates 6 GiB guest
   RAM instead of 4 GiB while keeping the same tests and pass condition. Low-RAM device
   behavior remains unverified. This ARM research is a 4 KB compatibility check, not proof of
   32-bit guest execution on 16 KB Android.
   The API 35 and 36 x86_64 16 KB CI images do not advertise IA32, so the dedicated 16 KB
   32-bit research comparison is not runnable there. A 16 KB-aligned loader by itself does not
   fix incompatible 4 KB guest LOAD segment layouts. See `LOADER32_16K_RESEARCH.md`
   and `TEST_REPORT.md` for the device and mapping evidence.
   The ARM research runner uses explicit software TCG because the hosted macOS VM does not
   expose the hardware acceleration needed for this AArch32 test. Its isolated API 28 AOSP
   arm64 kernel has the AArch32 compat path; the CI still requires an actual app-UID guest
   sentinel and does not treat the advertised ABI list as runtime evidence.
   In [Play CI #56](https://github.com/yuga-hashimoto/and-code/actions/runs/47481269327),
   both 16 KB suites, the APK/AAB audits and the x86 comparison passed. ARM32 stopped after
   APK transfer during software emulation; the guest log showed a SystemUI ANR near boot.
   The ARM emulator now uses two virtual cores, requires three successful package-manager
   probes after the boot property, and preserves the complete install result on failure.
   Neither a booted device nor a successful install counts as an AArch32 test pass.
   [Play CI #57](https://github.com/yuga-hashimoto/and-code/actions/runs/47487575808)
   passed every job. The API 28 ARM job compared the extracted loader to the audited APK
   and printed the real app-UID AArch32 sentinel directly and with both PRoot loaders.
   This verifies 4 KB execution; it does not establish 32-bit execution on 16 KB Android.
   In [run 47621567480](https://github.com/yuga-hashimoto/and-code/actions/runs/47621567480),
   the audited APK/AAB, both 16 KB x86_64 suites and the x86 4 KB comparison passed. The ARM
   API 28 emulator still hit the Android framework's geofence watchdog before package
   installation finished, even with the emulator log confirming GPS was disabled. The new
   ARM job selects API 30 AOSP and checks the actual guest API and 4 KB page size. It still
   requires byte verification, direct AArch32 execution and both app-UID PRoot sentinels.
   The newer image is not considered a fix until that job passes.
   [Run 47627132376](https://github.com/yuga-hashimoto/and-code/actions/runs/47627132376)
   also stopped at package installation: API 30 had reported boot complete while user
   storage initialization was still running, and `system_server` subsequently exited.
   Require user 0 to be `RUNNING_UNLOCKED` and PackageManager to stay responsive for at
   least 90 seconds on the same framework PID before attempting installation. This only
   changes runner readiness; the actual guest and loader checks are still mandatory.
   API 35 16 KB jobs in [run 47503223455](https://github.com/yuga-hashimoto/and-code/actions/runs/47503223455)
   and [run 47504353986](https://github.com/yuga-hashimoto/and-code/actions/runs/47504353986)
   showed guest low-memory kills and a native `system_server` crash; the crashes occurred around
   boot/installation and during instrumentation, respectively. Both corresponding API 36
   suites passed. Give API 35 the same 6 GiB guest budget as API 36, without changing any
   instrumentation case or counting an incomplete suite as successful. The logs do not
   establish that memory pressure caused the framework crash or that this change fixes it.
   Re-test the impact of AGP 8.11.1 on F-Droid build reproducibility separately.
9. Update Play-specific privacy policy, Data safety and permissions declarations based on actual
   artifacts; fill REVIEW_GUIDE after the implementation is final.
10. Complete required independent pre-PR review, CI, and PR workflow. Play Console registration,
   review submission and release are explicitly outside this task.
11. Reduce and eventually remove the existing static-analysis baseline. Play CI now runs
    `detektPlaySources` against application code; the unrelated root task still reports `NO-SOURCE`.
12. Verify runtime identity in production-like cases. Play now starts a source-built OpenCode
    executable and pins the per-install HTTPS certificate before sending credentials. A same-version
    installation is migrated by replacing only the digest-checked OpenCode executable; a failed bind
    or an unverified peer does not fall back to plaintext. In [Play CI 47538149100](https://github.com/yuga-hashimoto/and-code/actions/runs/47538149100),
    API 35 and 36 x86_64 each passed all 13 offline 16 KB cases, including migration preserving a
    guest file, occupied-port rejection without sending application bytes, authenticated health,
    session create/read/delete and event streaming. APK/AAB audit and both 4 KB loader probes also
    passed. The first API 35 attempt crashed in ART JIT code while drawing the report dialog; the
    same suite passed on a fresh retry. This is not 16 KB ARM32 support or a physical-device fleet
    result. Verify ARM64 Play HTTPS and app/service process-death reconnect on physical devices,
    plus adverse upgrade and old-listener cases. The certificate isolates the connection from
    other Android UIDs; it is not an isolation boundary from processes running under the app UID.
