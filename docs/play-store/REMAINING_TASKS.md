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
   foreground, microphone, boot and exact-alarm behavior on API 36 and test older NSD discovery.
5. The prior x86_64 16 KB app build failed during Alpine startup with SIGBUS. A Play-only QEMU
   fallback and credential-free HTTP startup probe now pass the 11-test offline suite on x86_64
   API 35 and 36 and ARM64, but longer stability and other agent-feature verification remain.
   Verify each ELF and APK/AAB alignment, including PRoot, talloc, shmem, Vosk and JNA; test
   downloaded Linux binaries on 16 KB devices.
6. Validate runtime, auth, provider terms and trademarks; verify Antigravity provenance for each delivered version/ABI (both official 1.5.18 arm64 and x86_64
   archives matched their GitHub digests), redistribution rights and authentication terms. Audit browser automation, secrets and all data transfers.
7. Verify GitHub/F-Droid signing certificates and choose final Play ID and upload-key custody. The separate upload-key
   configuration is implemented, but no production key has been selected. Implement explicit export/import and ensure no unintentional cross-store upgrades.
8. Resolve the 32-bit native loader alignment findings. The PR gate treats them as failures and
   accepts unaligned x86_64 guest ELF only with verified QEMU packaging and successful 16 KB device
   tests; this does not prove every guest or downloaded binary works. A research-only 32-bit x86
   loader candidate passed a tiny 4 KB probe as the app UID through PRoot (see TEST_REPORT), but
   ARM32, 16 KB 32-bit execution and production readiness remain unverified. Run regression and
   device tests in TEST_REPORT.md. AGP 8.11.1 supports API 36; the impact of its upgrade
   on source-built F-Droid reproducibility still needs verification.
   The 2026-12-01 isolated research run did not close this item: the API 28 arm64
   `google_apis` image reported 4 KB kernel pages and an empty `ro.product.cpu.abilist32`.
   A 16 KB-aligned static ARM32 fixture was launched through pinned `emulator-5580`; the
   launch command then remained waiting, and the emulator stopped answering a separate
   `adb shell echo ALIVE` for at least 6 seconds. The parent Codex manually sent SIGTERM to
   the waiting host adb process after roughly 97 seconds, so `probe_rc=143` is manual
   termination, not a natural result or a 120-second timeout. No sentinel or conclusive
   `execve` error was observed, and whether the launch caused the unresponsiveness is
   unproven. The candidate loader was built, but neither it nor the original PRoot
   loader was tested, and no app was installed. The isolated emulator and SDK/AVD were
   removed; `emulator-5560` remains connected and disk space was restored. This image and
   host do not establish ARM32 compatibility or 16 KB device behavior. The GitHub Actions
   ARM research preflight at `85f1ab88` also failed in
   [run 46555558853, job 142329592840](https://github.com/yuga-hashimoto/and-code/actions/runs/46555558853/job/142329592840)
   at commit `3b0287df` (the same source tree as `85f1ab88`): it exited at
   `[ "$(sysctl -n kern.hv_support 2>/dev/null || true)" != 1 ]` and logged
   `Hypervisor.Framework is unavailable; the ARM64 emulator cannot be hardware-accelerated.`
   The preflight therefore failed before attempting an emulator or any loader test; the logs
   do not distinguish whether `sysctl` was absent or reported 0.
   The API 35 and 36 16 KB x86_64 CI images report `KernelPageSize=16384` but an empty
   `ro.product.cpu.abilist32`, so they cannot satisfy the required IA32 execution prerequisite.
   `scripts/run_play_proot_loader32_16k_research.sh` is a fail-closed, serial-pinned comparison of
   both x86 loaders, but it is not added to CI because the current images would fail before the
   test. See `LOADER32_16K_RESEARCH.md`. No production loader was replaced and the strict gate is
   unchanged. Host-side mapping analysis adds a second condition: PRoot's `enter.c` rounds guest
   `p_vaddr`/`p_offset` with the host page size, so a 4 KB guest is placed at a skew on a 16 KB
   host unless it is 16 KB congruent. A 16 KB-aligned loader alone is therefore necessary but not
   sufficient; the same document records the x86/ARM reproduction and the two possible fixes.
   The hosted `macos-15` arm64 runner is a VM without nested virtualization, so
   `kern.hv_support` is 0 and Hypervisor.Framework is not available there. That is not the
   only constraint: Apple Silicon does not implement AArch32, and the checked ARM64
   Android emulator images (API 24 through 28 Google APIs, plus the API 28 AOSP image) all
   advertise an empty `ro.product.cpu.abilist32`. Requiring HVF therefore could not have
   satisfied this test. The ARM research job now uses explicit software TCG
   (`ANDROID_I_WANT_MY_TCG=yes` with `-accel off`) on the same ARM64 host and the lighter
   API 28 AOSP arm64 image. The image's `kernel-ranchu` (SHA-256
   `92b3c23e83e4fdf2204b946ca8015d5007993615d60f5ca6e924c24a3ec0a900`) has
   `CONFIG_COMPAT=y`, `CONFIG_COMPAT_BINFMT_ELF=y` and `CONFIG_ARM64_4K_PAGES=y`, so the
   kernel path can execute an AArch32 ELF. The runner now proves that directly by executing
   the static ARM32 guest as the app UID before comparing either PRoot loader; an empty
   `abilist32` is recorded but is not treated as proof for or against execution. Every adb
   call and both loader runs are bounded by `scripts/run_with_timeout.py`.
   The revised job has not yet been observed in CI (no push was made in this session), so
   TCG boot and the ARM32 loader comparison remain unverified and this blocker stays open.
   If the direct AArch32 prerequisite or either loader sentinel fails, the job fails closed
   without a comparison. No production loader was replaced and the strict ELF gate is
   unchanged.
9. Update Play-specific privacy policy, Data safety and permissions declarations based on actual
   artifacts; fill REVIEW_GUIDE after the implementation is final.
10. Complete required independent pre-PR review, CI, and PR workflow. Play Console registration,
   review submission and release are explicitly outside this task.
11. Reduce and eventually remove the existing static-analysis baseline. Play CI now runs
    `detektPlaySources` against application code; the unrelated root task still reports `NO-SOURCE`.
12. Verify runtime identity across start and reconnection. `LocalRuntimeManager` can still treat a
    listening port as ready; neither that check nor the credential-free HTTP startup probe proves
    that the expected process owns the port. A malicious local listener could be marked ready and
    receive the Basic authentication secret in subsequent API requests. Investigate an
    Android-compatible identity mechanism and test port occupation without disrupting an existing
    live runtime. On the tested Android 16 KB emulator, app-UID reads of `/proc/net/tcp` and
    `/proc/net/tcp6` were denied, so those files cannot be assumed available for this check. Android's
    [`getConnectionOwnerUid`](https://developer.android.com/reference/android/net/ConnectivityManager#getConnectionOwnerUid(int,%20java.net.InetSocketAddress,%20java.net.InetSocketAddress))
    is restricted to the active VPN service; it is not a general-purpose replacement for this app.
    Direct TCP diagnostic netlink sockets are not a portable bypass: [AOSP's Android 16 SELinux
    app policy](https://android.googlesource.com/platform/system/sepolicy/+/android16-release/prebuilts/api/202404/public/app.te)
    explicitly forbids `netlink_tcpdiag_socket` for app domains other than the network stack.
