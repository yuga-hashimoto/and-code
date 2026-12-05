# Test report — incomplete

Baseline: origin/main `22d633ea`; date: 2026-11-26. The first table describes the earlier build;
its artifact size and toolchain are superseded by the additional work below. An artifact build is not a policy or device
compatibility approval. SDK location was set via `ANDROID_HOME`; Java 21 was used locally.

| Check | Result |
|---|---|
| `./gradlew detekt spotlessCheck --offline --no-daemon` | `spotlessCheck` PASS; root `detekt` was `NO-SOURCE` and did not analyze app code. |
| `:app:assemblePlayDebug :app:assemblePlayRelease :app:bundlePlayRelease :app:testPlayDebugUnitTest :app:lintPlayDebug` | PASS together (5m 18s); AGP 8.5.2 warns compileSdk 36 is beyond its tested range. |
| `:app:testGithubDebugUnitTest :app:testFdroidDebugUnitTest --offline` | PASS; this does not prove release builds, reproducibility, or device behavior. |
| `python3 -m unittest discover -s scripts/tests -p 'test_check_android_elf_alignment.py'` | PASS (4 tests) |
| Play debug merged manifest | package `com.yugahashimoto.andcode.play`, target 36; still contains all-files, special-use and exact-alarm permissions. |
| AAB | ~16 MiB; unsigned (`jarsigner -verify`); bundletool 1.18.2 `validate` PASS; config reports `PAGE_ALIGNMENT_16K`. |
| Debug APK zip alignment | `zipalign -c -P 16 -v 4` PASS; compressed libraries are not proof of ELF alignment. |
| APK and AAB ELF LOAD alignment | All inspected 64-bit objects report >= 0x4000. Both packaged `libopencode_android_proot_loader32.so` ELF32 executables report 0x1000. The strict script fails. Impact on 16 KB devices and applicable 32-bit behavior remain unverified; do not declare compatibility. |
| 16 KB emulator smoke test | Android API 36 Google APIs arm64 image, `getconf PAGE_SIZE` = 16384: Play debug install and Activity launch PASS; Alpine/OpenCode 1.19.6 setup reached ready, and PRoot plus OpenCode processes and a listener on 127.0.0.1:4107 were observed. Agent authentication/chat and 32-bit loader execution were not tested. |
| Physical device smoke test | Android API 36, arm64, 4096-byte pages: new debug APK installation and Activity launch succeeded; permission prompt appeared. Experimental package was then removed. No setup or agent test was run. |

At the 2026-11-26 baseline, the then-updated workflow `.github/workflows/play-validation.yml` ran
on pull requests, failed on unaligned 64-bit ELF segments, and invoked the checker with
`--warn-elf32`, so the known 32-bit loader findings were warnings; the default strict checker also
failed on those loaders, and the workflow had not yet been run on GitHub Actions. Those statements
describe that time and are superseded. Since 2026-11-30 the workflow runs the check without
`--warn-elf32`, so the shipped 32-bit PRoot loaders are strict failures, not warnings. GitHub
Actions results are recorded below: [run 46430264973](https://github.com/yuga-hashimoto/and-code/actions/runs/46430264973)
passed the 4 KB 32-bit loader research job, and [run 46555558853](https://github.com/yuga-hashimoto/and-code/actions/runs/46555558853)
failed the ARM research preflight before any loader test. The x86_64 16 KB CI device tests recorded
below also passed; the strict ELF gate remains failing for the shipped 32-bit loaders. A successful
job is not release approval.

Not yet verified: complete onboarding, other agent installs, all provider auth/chat, sessions, edits, Git, diffs, MCP,
terminal, browser/automation, remote access, schedules, background/permission denial, app/device
restart, offline recovery, downloads and updates, data migration, 16 KB execution and x86_64
device operation. No Play submission or signing-key operation performed.

## Additional work (2026-11-27)

- A Play debug APK with bundled mandatory Alpine caches was installed on a fresh API 36 arm64
  16 KB emulator. With airplane mode enabled and `Active default network: none`, OpenCode 1.19.6,
  the Alpine rootfs, and 134 required package installation operations succeeded without pre-seeding
  app storage. PRoot and OpenCode processes started. An instrumented test independently verified
  offline installation and ran `git --version` and `opencode --version`.
- For each ABI, the lock records 142 package archives and two signed repository indexes. All 284
  package archives passed Alpine `apk verify`; a separate clean download produced identical cache
  archive SHA-256 values. The base-package and package metadata are checked against the pinned
  rootfs and indexes. The app's Play-only OSS notices include the generated source-recipe inventory.
- The optional full developer toolchain was simulated separately on arm64: 111 additional package
  operations require about 628.6 MiB compressed and 1,436.4 MiB installed. It is not bundled and
  its external download remains a Play policy blocker. Codex 0.172.0 archives were separately
  downloaded from npm and verified against npm SHA-512; extracting only the two binaries still
  produced about 147.1 MiB for arm64 and 145.3 MiB for x86_64. These are measurements, not a
  decision or license clearance to redistribute those binaries.
- After upgrading to AGP 8.11.1 and Gradle 8.13, the combined Play release APK/AAB, GitHub and
  F-Droid debug APK, three debug unit-test suites, Play lint and spotless checks passed. The root
  `detekt` task was `NO-SOURCE`; it is not evidence of app static analysis.
  Each flavor reported 1,879 unit tests with zero failures or errors. The unsigned Play AAB was
  approximately 174 MiB and passed bundletool validation. All checked 64-bit release APK ELF LOAD
  segments met 16 KB alignment; both 32-bit loaders remained warnings.
- After incorporating `origin/main` at `adfcfb70`, the same build, Play lint and format gates passed
  again; each flavor reported 1,886 unit tests with zero failures or errors. The generated Play
  assets were rebuilt from an absent directory and validated, and bundletool validated the new AAB.
- `:app:assembleFdroidRelease -Pandcode.fdroidBuild=true` passed without a GitHub client ID, using
  the normal pinned-mirror native assets. This does not test the separate source-built native
  dependencies or reproduce an F-Droid build server artifact.
- Play report dialog: two Android 16 arm64 emulator UI tests passed with a mocked submit callback.
  This is not a live GitHub report and does not establish accountless reporting.
- Play Alpine: after packaging, both `.tgz` assets matched the manifest SHA-256. On an Android 16
  arm64 4 KB emulator with Wi-Fi disabled, the app copied the bundled Alpine archive to its cache
  and its SHA-256 matched; OpenCode download then failed as expected. After Wi-Fi was restored and
  Retry was tapped, OpenCode 1.19.6 and PRoot started and listened on 127.0.0.1:4107.
- A pair of dummy keystores verified separation between existing distribution and Play release
  signing; incomplete Play credentials fail configuration. No production keys were used.
- All release and policy conclusions above remain provisional after these changes.

- The bundled Alpine APK also installed successfully on an Android 16 arm64 16 KB emulator; its
  cached SHA-256 matched the manifest and PRoot/OpenCode reached ready on port 4107. The emulator
  exposes no 32-bit ABI, so this does not test the 32-bit loader.
- With both Alpine and OpenCode bundled, on the same 16 KB emulator and with airplane mode enabled
  (`Active default network: none`), both arm64 archives were copied and matched the manifest
  SHA-256. Setup then failed while resolving the additional Alpine packages, as expected. After
  reconnecting, the first package attempt had an I/O error; going back and retrying succeeded,
  and PRoot plus OpenCode 1.19.6 started. This does not establish full offline setup or Play policy
  compliance for downloaded executable packages.
- Three instrumented tests passed on the 16 KB emulator: two report-dialog tests and one test
  opening and hashing all four bundled ABI/archive assets. Report submission was mocked. After
  moving the bundle test to `androidTestPlay`, the same three tests passed again, all three flavor
  test APKs built, and their dex files confirmed that the bundle test exists only in Play.

## Continuation: private report and offline cache (2026-11-27)

- On the API 36 arm64 16 KB emulator, five Play instrumented tests passed with no default network:
  bundled asset integrity, full mandatory-package offline installation with Git/OpenCode execution,
  and three report-dialog tests including the accountless private mode. Report submission was mocked.
- The optional receiver passed six unit tests, a Wrangler dry run, and a local workerd/D1 integration
  test covering report insertion, read denial and scheduled deletion of an expired synthetic report.
  No external receiver has been deployed or configured; actual moderation and deployed end-to-end
  operation remain open. Cloudflare processes connection metadata, and provider logs/backups can
  outlive report table entries.
- The Play debug APK, Play unit tests and Play lint passed after adding the report client. Three
  dummy-key tests confirmed that Play and existing-distribution signing remain isolated. The latest
  unsigned Play AAB with both mandatory package caches measured approximately 273 MiB; the earlier
  174 MiB measurement above predates those caches.
- The x86_64 16 KB emulator job has been added to CI; its result is not established by the arm64
  device tests above. The 32-bit PRoot loader and source/license completeness remain open.

- The complete local regression command passed after the report-client change: Play release
  APK/AAB and all three debug APKs built, Play lint and formatting passed, and each flavor ran
  1,891 unit tests with no failures or errors. The root detekt task remained `NO-SOURCE`.
- For the 20 Alpine recipe revisions selected by GPL/LGPL/MPL metadata, 189 APKBUILD-listed
  source files matched SHA-512 and 191 aports recipe files matched both Git blob identity and
  SHA-256. A fresh download into an empty cache produced a byte-identical archive with 381 regular-file entries
  including the manifest and SHA-256 `a3fdde4698b4f06dba9d1396e64ca01c82b911a0baeebec8719af3336d8afadb`.
  This local, unhosted Alpine subset does not establish complete license compliance.
- The x86_64 16 KB CI image booted and reported a 16,384-byte page size, but the first run stopped
  before instrumentation because the emulator action executed a multiline shell loop one line at a
  time. The workflow was corrected; the actual x86_64 runtime result must be verified on a
  subsequent run.
- The expanded Alpine source bundle covers all 62 pinned recipe revisions, with 315 recipe-listed
  source files and 320 packaging files. Every source matched its APKBUILD SHA-512 and every recipe
  file matched its pinned SHA-256 and Git blob identity. A fresh empty-cache download produced the
  same 636-entry archive, SHA-256 `02be386876384273e2bff013d2a77a04dbbf405d666477c4a50a178549af5118`.
  The archive is local and unhosted; it does not include OpenCode dependencies or settle all license
  obligations. Two downloads of the OpenCode `v1.19.6` source commit matched SHA-256
  `4fe1e51fba53e229bb50cab0065aa1def7306134f0ffa8bd4876b3db51bee0d0`; its MIT license matched the
  existing bundled OpenCode license text. This is not proof of a reproducible release binary.
- The next x86_64 CI run booted the 16 KB image, but the first test saw a default network after
  Gradle installed the APKs; a subsequent instrumentation process crash also needs diagnosis. The
  workflow now installs APKs first, waits for a stable offline state, runs instrumentation directly,
  and captures logcat on failure. The same runner passed both tests locally on the 16 KB arm64 image;
  an x86_64 pass must still be established.
- On the subsequent x86_64 16 KB GitHub emulator run, connectivity stayed disabled and the asset
  integrity test passed, but the offline installer failed while executing its first Alpine command:
  PRoot reported guest termination by signal 7 (`SIGBUS`). Inspection of the pinned x86_64 Alpine
  BusyBox, `apk`, musl loader and OpenCode ELF program headers found 4 KB (`0x1000`) LOAD alignment;
  in BusyBox and musl, at least one segment's file offset and virtual address are not congruent
  modulo 16 KB. This is a plausible cause, not a confirmed faulting instruction or complete root
  cause. The x86_64 16 KB local runtime remains broken and this CI gate must remain failing until
  the binaries or execution mechanism are fixed and the same test passes.
- The Play OSS notices were expanded with the upstream Bun 1.4.4 license information and the
  JavaScriptCore LGPL-2.0 and Bun-linked LGPL-2.1 texts. The Play asset-integrity instrumented test
  checks that the generated notice is present inside the APK; this is not a complete license audit.
- As a local execution experiment only, Termux `qemu-user-x86-64` 11.1.3 (aarch64 Termux package SHA-256
  `0ab9a9b0b1587c344eea1873cb2dd8c0d63f227fc5e5c3d4271adf9cb43e913f`) was run with PRoot on
  the ARM64 16 KB emulator against the x86_64 Alpine rootfs. The 134 required package operations
  completed offline and Git ran. The x86_64 OpenCode `--version` returned `1.19.6` only after
  setting `BUN_JSC_useJIT=false`; `opencode serve` answered one health request, then crashed
  with SIGSEGV within 10 seconds. The baseline release
  archive contained the same executable bytes and also crashed. This was an ARM-host cross-ABI
  experiment, not a fix, a Play-distributed component, or a substitute for the failing x86_64 test.
- A full scan of the generated Alpine minirootfs, mandatory APK cache and OpenCode archive found
  315 ELF files per ABI: 17 in the base, 297 in packages and one OpenCode executable. All 315 arm64
  files passed the 16 KB LOAD-alignment and offset/address congruence checks; all 315 x86_64 files
  had 4 KB LOAD alignment. `scripts/check_play_guest_elf_alignment.py` reproduces this audit and
  returns a failure on those x86_64 files. Later tests exercised the guest binaries via QEMU; the
  alignment finding alone does not establish whether that emulated path works.
- On the x86_64 16 KB CI emulator, the regular offline install still terminated with signal 7. The first shell-UID QEMU diagnostic stopped before package installation; it therefore did not establish whether QEMU works on that host. The next diagnostic forces PRoot to route same-architecture ELFs through QEMU and collects a native PRoot trace.
- `detektPlaySources` scans shared and Play Kotlin sources against a baseline rooted in the existing
  main branch. A synthetic file with excessive returns caused the task to fail as expected; this verifies
  the task detects new findings, not that baseline findings are resolved.
- After extracting report form components, `detektPlaySources`, `spotlessCheck` and all 1,891 Play
  unit tests passed. The report dialog's three instrumented tests passed on the ARM64 16 KB emulator.
- On the API 35 x86_64 16 KB CI emulator, forcing PRoot to use the diagnostic QEMU installed all
  134 required APK packages offline and `opencode --version` returned 1.19.6. A native PRoot BusyBox
  probe still terminated with SIGBUS. The QEMU OpenCode server printed its listening address but
  crashed with SIGSEGV before a successful health response. This shell-UID experiment is not an app
  implementation or a passing end-to-end test.
- The SAF importer was tested against an instrumented synthetic document provider: an existing
  same-named workspace remains intact, parent-traversal names are rejected, and a read failure
  removes only the incomplete new copy. Three SAF tests and three AI-report dialog tests passed on
  the ARM64 16 KB emulator.
- The expanded offline device runner passed all eight tests on the ARM64 16 KB emulator, including
  the actual offline runtime install, bundled assets, SAF safety and report dialog tests. The x86_64
  runtime failure remains unresolved.
- After propagating provider listing failures and rejecting unknown document types, the expanded
  offline runner passed 11 tests on the ARM64 16 KB emulator, including cursor and metadata errors.
- As a research-only APK experiment, 24 patched Android-native QEMU/dependency ELF files were
  installed with the debug app. On the ARM64 16 KB emulator the app UID ran PRoot/QEMU, installed
  all 134 x86_64 Alpine packages offline and served 12 consecutive OpenCode health checks over 60
  seconds. This cross-ABI prototype is not the Play implementation or a substitute for testing the
  actual x86_64 app. At that stage, the unmodified x86_64 app failed its offline installation.
- The integrated Play fallback selects QEMU only for x86_64 Android with pages larger than 4 KB.
  An ARM64 16 KB device test with the updated app passed 11 offline tests, including a real OpenCode
  server launched through `LocalRuntimeProcessLauncher` and repeated authenticated health checks.
  The 24 QEMU ELF files in the debug APK passed 16 KB alignment; the existing 32-bit PRoot loaders
  still require separate investigation. At that stage, the integrated x86_64 fallback still
  required CI device testing; later results are recorded below.
- The first x86_64 integrated-app CI attempt did not reach an app test: the emulator ran low on
  memory, Android `system_server` crashed, and `adb install` failed with a broken pipe. This is an
  infrastructure failure, not evidence that the fallback passed or failed. The retry stops Gradle
  daemons before launch and allocates 4 GB of guest RAM.

- Bundletool 1.18.2 `get-size total` estimated 263,964,557 compressed bytes on an ARM64 API 36
  English device configuration and 270,349,565 bytes on x86_64 API 35. The local split APKs were
  signed with the standard debug key solely for this measurement; no Play Console upload occurred.
- A research build of both 32-bit PRoot loaders using NDK 28.2 and 16 KB LOAD alignment succeeded.
  The local ARM64 emulator reports no 32-bit ABI and refused to execute the ARM32 loader, so these
  prototypes are not shipped and do not establish 32-bit guest compatibility.
- With the QEMU packaging changes, local `detektPlaySources`, Spotless, all 1,895 Play unit tests,
  release APK/AAB assembly, Play lint and bundletool validation passed. Native ELF checks passed
  for the 64-bit libraries; both pre-existing 32-bit PRoot loaders remain 4 KB-aligned warnings.
  GitHub and F-Droid each passed 1,895 unit tests and debug APK builds; neither APK contains QEMU.
- A later x86_64 16 KB app test reached the fallback but QEMU's Android linker could not find
  `libc.so`. An ARM64 app-UID reproduction isolated this to combining the existing `/system` bind
  with QEMU; adding an `/apex` bind only for QEMU allowed offline package installation and OpenCode
  startup. The fix needs verification in the integrated x86_64 CI test.
- The ARM64 offline device test also created, read and deleted a synthetic OpenCode session after
  authenticated health checks, with network connectivity disabled.
- On the x86_64 16 KB emulator, the integrated app installed the offline packages and launched
  OpenCode after the `/apex` fix, but an authenticated health request timed out. The process log
  showed the server listening; the emulator also reported memory pressure and an Android ART crash.
  The same run's shell-UID diagnostic answered health checks, so it does not establish the cause.
  A new diagnostic tests PRoot and QEMU together as well as QEMU alone. On the ARM64 16 KB emulator,
  that diagnostic answered repeated health checks for 30 seconds with both layers enabled.
- A rerun on the API 35 x86_64 16 KB emulator was aborted when Android `system_server` threw an
  exception under memory pressure, before the app's runtime result was available. CI now also runs
  the same test on the official API 36 16 KB x86_64 image; API 35 remains in the test matrix.
- The API 35 and 36 matrix both completed 11 app tests with one failure each: the first OpenCode
  HTTP health request timed out. After each failure, shell-UID QEMU answered health checks for
  60 seconds and shell-UID PRoot plus QEMU answered for 30 seconds. These results do not prove
  that the app-UID runtime works. The failure path now records the result of a raw HTTP request
  from the same app process to help distinguish the HTTP client from the server execution path.
- On API 36, the added diagnostic received `HTTP/1.1 200 OK` from a raw authenticated request
  in the app process after `HttpURLConnection` timed out; the server process was still alive.
  A later ARM64 run also timed out once; its immediate `HttpURLConnection` retry and the app's
  OkHttp client both returned `200`. The offline test now uses the same OkHttp configuration as
  the app for six health checks and session operations. The OkHttp-based test passed once on
  ARM64, but later timed out on ARM64 and on both x86_64 images. An HTTP-version comparison has
  been added to the failure diagnostics; the root cause and sustained reliability remain open.
- On ARM64, the first OkHttp request timed out while fresh authenticated raw HTTP/1.0, HTTP/1.1,
  gzip and a new OkHttp request all succeeded. In a controlled comparison, replacing the initial
  TCP-only startup probe with an authenticated HTTP health probe passed the offline runtime and
  session test three times; the TCP-only control timed out. An initial implementation also passed
  all 11 ARM64 tests and all 11 tests on each x86_64 API 35 and 36 image, but an independent review
  found that sending credentials to a port before verifying its owner could leak them. The replacement
  sends no credentials and waits for complete HTTP 401 headers. The corrected implementation passed
  all 11 offline tests on ARM64 16 KB and on both API 35 and API 36 x86_64 16 KB CI emulators,
  including authenticated OkHttp health checks and session create/read/delete. Other flavors retain
  the TCP probe. An HTTP response alone cannot authenticate the process that owns the port.
- The expanded offline test also ran Python with `json` and `zlib` and spawned Git from Python.
  It passed all 11 tests on ARM64 and on both API 35 and 36 x86_64 16 KB emulators, with the
  x86_64 test explicitly asserting that the packaged QEMU was selected. The CI requires both
  x86_64 jobs before it accepts emulated guest ELF.
- [OpenCode issue #46437](https://github.com/anomalyco/opencode/issues/46437) reports a similar
  first-request dispatch stall between TCP bind and HTTP handler readiness on OpenCode 1.x/Bun.
  Its reported environment and versions differ, so it is supporting evidence rather than proof
  of the cause on Android or with this pinned OpenCode build.
- The shell diagnostic now detects occupied test ports and terminates its own QEMU and PRoot
  processes. A previous local diagnostic was invalidated by a process left from an earlier run;
  after cleanup, the ARM64 16 KB emulator passed the 60-second direct QEMU check and the
  30-second PRoot/QEMU check, including an initial connect-and-close probe, with no process left.
- On GitHub Actions [run 46430264973](https://github.com/yuga-hashimoto/and-code/actions/runs/46430264973)
  at commit [`bd787adb`](https://github.com/yuga-hashimoto/and-code/commit/bd787adb), the
  `research-loader32-x86-4k` job passed on an Android 9 (API 28) x86_64 emulator with 4 KB pages.
  Running as the Play app UID through PRoot, it executed a tiny 32-bit x86 probe twice: once with
  the APK's original loader and once with the candidate built from the pinned Termux PRoot source
  with 16 KB ELF alignment. Both runs printed `andcode-loader32-ok`. The candidate remains research
  only and is not included in the Play APK/AAB. This does not verify ARM32, 16 KB Android 32-bit
  execution, all workloads or production readiness, and the strict native ELF CI still fails for
  the shipped 32-bit loaders.

## ARM32 static-ELF probe (2026-11-30)

Two shell-UID experiments on `emulator-5560` (arm64-v8a, `uname -m` aarch64, `getconf PAGE_SIZE`
16384) tested whether an aligned static 32-bit ARM executable can run on this 16 KB host. The
evidence is in the local, git-ignored build artifacts `build/play-research/arm32-probe/run.log`
and `run-kernel-exec.log`.

- The probe was built with NDK 28.2.13676358 `armv7a-linux-androideabi21-clang` as a static,
  non-PIE ELF32 ARM executable using `-Wl,-z,max-page-size=16384` and
  `-Wl,-z,common-page-size=16384`. `llvm-readelf` reported two `PT_LOAD` segments, both with
  `p_align` `0x4000`; each segment's file offset and virtual address are congruent modulo 16 KB.
  The probe has no `PT_INTERP` and no dynamic section.
- After `adb push` into a unique shell-owned directory under `/data/local/tmp` and `chmod`, the
  remote SHA-256 `428c8d4a3d66a93d9683f73c64d30645866a39a837979c1b318fe8af50973279` matched the
  local artifact.
- Running `./probe` as shell UID 2000 failed with
  `/system/bin/sh: ./probe: not executable: 32-bit ELF file` and exit status 1.
- To bypass the Android shell's own check, a statically linked AArch64 launcher called `execve`
  directly on the probe. It returned errno 8 (`ENOEXEC`); the same launcher's control
  `execve("/system/bin/true")` returned 0.
- Both unique temporary directories were removed after the runs, and their absence was verified.

This establishes only that this emulator and shell UID rejected the aligned static ARM32 ELF both
through Android shell and through a direct kernel `execve`. It does not test the candidate 32-bit
PRoot loader, the app UID, other ARM hardware, or all 16 KB Android devices, and it does not
establish the kernel or policy mechanism or any root cause. ARM32 runtime verification and the
shipped 32-bit loader alignment findings remain open blockers.

## Isolated API 28 arm64 ARM32 research (2026-12-01)

A disposable Android 9 (API 28) `google_apis` arm64 emulator was created from
`system-images;android-28;google_apis;arm64-v8a`, using an isolated SDK and AVD. It booted
as `emulator-5580`; device interaction was explicitly pinned with `adb -s emulator-5580`.
The existing `emulator-5560` remained connected and was not targeted. The device reported
`ro.build.version.sdk=28`, `ro.build.version.release=9`, `ro.product.cpu.abi=arm64-v8a`,
`ro.product.cpu.abilist=arm64-v8a`, an empty `ro.product.cpu.abilist32`, and `uname -m`
`aarch64`. `/proc/self/smaps` reported `KernelPageSize` 4 KB; `getconf` is absent on this
image. Evidence is in `build/play-research/codex-api28-arm64-20261201-evidence/`
(`device-props.txt`, `cpuinfo.txt`, `image-build.prop`, `emulator.log`).

The fixture was built from `scripts/tests/fixtures/proot_loader32_arm.S` with NDK
28.2.13676358 `armv7a-linux-androideabi26-clang` as a static, non-PIE 32-bit ARM ELF with
16 KB LOAD alignment. `scripts/check_play_arm32_probe.py` passed locally. The 852-byte
fixture had SHA-256
`79fc9f330d9468a7cc4791f2b17839ef37393b8639d16f59d7bcbeaf317d01d2`; it was pushed to
`/data/local/tmp/codex-arm32-static-1796089888/guest32-arm`, chmod 700, and its remote
SHA-256 matched (`arm32-static-probe.txt`).

Launching the 16 KB-aligned static ARM32 fixture through the pinned
`adb -s emulator-5580 shell` command left the command waiting. The emulator then stopped
answering even a separate `adb -s emulator-5580 shell echo ALIVE` for at least 6 seconds.
After roughly 97 seconds, the parent Codex manually sent SIGTERM to the waiting host adb
process. The recorded `probe_rc=143` is that manual termination, not a natural probe result,
and must not be described as a 120-second test timeout. No `andcode-loader32-arm-ok` sentinel
or conclusive `execve` error was observed; the cause of the unresponsiveness remains
unproven.

The candidate loader was built from the pinned `build/play-research/proot.zip` with
`scripts/prepare_play_proot_loader32.py` and NDK 28.2.13676358. It is retained as
`build/play-research/codex-api28-arm64-20261201-evidence/libopencode_android_proot_loader32.so`
with SHA-256 `43e897ab85a0828f004b51410078673b772ecf92d20640e4e6757c4c7df75025`. Neither
the candidate nor the original loader was tested in this run, and the original was not
extracted. No app was installed.

The isolated emulator and its SDK/AVD were removed; `emulator-5560` remains connected and
disk space was restored. This image and this host do not establish ARM32 compatibility or
16 KB device behavior. Separately, the GitHub Actions ARM research preflight at `85f1ab88` failed in
[run 46555558853, job 142329592840](https://github.com/yuga-hashimoto/and-code/actions/runs/46555558853/job/142329592840)
at commit [`3b0287df`](https://github.com/yuga-hashimoto/and-code/commit/3b0287df) (the same
source tree as `85f1ab88`). The job exited at
`[ "$(sysctl -n kern.hv_support 2>/dev/null || true)" != 1 ]` and logged
`Hypervisor.Framework is unavailable; the ARM64 emulator cannot be hardware-accelerated.`
The preflight therefore failed before attempting an emulator or running any loader test. The
logs do not distinguish whether `sysctl` was absent or reported 0.

## ARM32 software-TCG CI correction (2026-12-02)

The ARM32 preflight failure in
[run 46555558853, job 142329592840](https://github.com/yuga-hashimoto/and-code/actions/runs/46555558853/job/142329592840)
was not a loader result. The hosted `macos-15` arm64 runner is a VM without nested
virtualization, so `kern.hv_support` is 0 and Hypervisor.Framework is unavailable. Hardware
acceleration was also not sufficient for this test: Apple Silicon does not implement AArch32,
and the checked API 24 through 28 arm64 Google APIs images and the API 28 AOSP image
all advertise an empty `ro.product.cpu.abilist32`. The earlier `google_apis` API 28 image
therefore could not satisfy the runner even if HVF had been present.

The lighter API 28 AOSP arm64 image (`arm64-v8a-28_r02.zip`) was inspected without booting a
VM. Its `kernel-ranchu` has SHA-256
`92b3c23e83e4fdf2204b946ca8015d5007993615d60f5ca6e924c24a3ec0a900`; the embedded kernel
configuration contains `CONFIG_COMPAT=y`, `CONFIG_COMPAT_BINFMT_ELF=y`,
`CONFIG_ARM64_4K_PAGES=y` and `CONFIG_ARM64_VA_BITS=39`. The two `CONFIG_COMPAT*` symbols
only show that the AArch32 compatibility code, including the ELF binary-format handler, was
compiled into this kernel; they are static build configuration and do not prove that an
AArch32 `execve` succeeds at run time. The image `build.prop` reports
`ro.product.cpu.abilist=arm64-v8a` and an empty `ro.product.cpu.abilist32`. Emulator 37.3.10
documents that `-accel off` is accepted only with `ANDROID_I_WANT_MY_TCG=yes` and forces TCG.
These observations establish only that the compatibility code is built in and that explicit
software TCG is available. The image was not booted and no loader was executed, so whether an
AArch32 `execve` actually succeeds, whether the emulator boots, and whether PRoot works
remain unverified.

The CI job now runs the API 28 AOSP arm64 image (4 KB guest kernel) on the same ARM64 host with
`ANDROID_I_WANT_MY_TCG=yes` and `-accel off`, 1 vCPU, 4 GB RAM and a 2400-second boot timeout.
It fails before boot if the host is not ARM64, the TCG opt-in is missing, or the installed
emulator does not document that opt-in. It records `abilist32` but no longer treats the
advertised property as the gate. Instead it requires proof of AArch32 execution by running
the static ARM32 guest as the app UID and requiring the exact `andcode-loader32-arm-ok`
sentinel before any loader comparison. Only then does it run the shipped and candidate
loaders through PRoot, requiring the same exact sentinel from both. Every adb call and
both on-device executions are bounded by `scripts/run_with_timeout.py`; the serial is pinned
to `emulator-NNNN`, the target must report `ro.kernel.qemu=1`, the guest page size must be
4 KB, and cleanup removes only the generated app-cache directory.

Local verification for this change: `bash -n` on the runner, the 23 runner tests, the 5
`check_play_arm32_probe` tests and the 5 loader-builder tests pass. The rebuilt source-pinned
candidate and guest match the previously recorded SHA-256 values
(`43e897ab85a0828f004b51410078673b772ecf92d20640e4e6757c4c7df75025` and
`79fc9f330d9468a7cc4791f2b17839ef37393b8639d16f59d7bcbeaf317d01d2`). The runner tests cover
empty/non-advertised `abilist32`, direct AArch32 failure and sentinel mismatch, execution
timeout, malformed serial, missing emulator identity, invalid timeouts, and cleanup. The CI job
itself has not been observed (this session did not push), so TCG boot and the actual ARM32
loader comparison remain unverified. If boot, the direct prerequisite, or either sentinel
fails, the job fails closed. No production loader was replaced and the strict 16 KB ELF gate is
unchanged.

## x86_64 16 KB 32-bit loader feasibility (2026-12-02)

The existing API 35 and 36 x86_64 16 KB CI images report a 16,384-byte kernel page size but
an empty `ro.product.cpu.abilist32`; their device spec advertises only `x86_64`. They therefore
do not satisfy the advertised IA32 prerequisite for executing either the shipped or rebuilt
32-bit x86 PRoot loader. No loader was executed on a 16 KB target in this session.

A separate fail-closed runner, `scripts/run_play_proot_loader32_16k_research.sh`, now validates
the two loaders and a 16 KB guest, requires a strict `emulator-NNNN` serial and a pinned
`ro.kernel.qemu=1` identity, and pins every post-discovery adb call to that serial. It requires
the exact page size/ABI, refuses if the Play package already exists, installs fresh without `-r`,
never uninstalls, proves app-UID 32-bit execution before the loader comparison, requires the exact
`andcode-loader32-ok` sentinel from both loaders, and cleans up only its generated directory.
Every adb call and both guest/PRoot executions have a hard timeout implemented by
`scripts/run_with_timeout.py`; a timed-out execution exits with status 124, cleanup uses the same
bounded serial-pinned calls, and a cleanup timeout fails the run. Its host negative suite covers
malformed/physical serials,
missing emulator identity, a connected physical-device fallback, a preexisting package, direct
execution and PRoot timeouts, bounded cleanup, wrong page size/ABI, absent 32-bit support,
sentinel failures and unsafe APK paths. The passed 4 KB runner and its CI job were not changed.
See `LOADER32_16K_RESEARCH.md` for the evidence and the reason it is not added to the 16 KB CI
matrix. No production loader was replaced, nothing was published, and the strict 16 KB ELF gate
still fails for the shipped 32-bit loaders.

A host-only follow-up found a second, independent condition: PRoot's `enter.c` uses the host page
size to round the guest's `p_vaddr` and `p_offset`, so a 4 KB guest is mapped with a `-0x1000`
skew on a 16 KB host unless it is 16 KB congruent. Controlled x86 and ARM fixtures reproduced
this with both a static model and a real `mmap` probe; the 16 KB variants passed, and the bundled
x86_64 BusyBox/musl RW segments showed the same skew. The 16 KB-aligned loader is necessary but
does not by itself make existing 4 KB guests work. The reproduction and the two possible fixes
are in `LOADER32_16K_RESEARCH.md`.

## Native artifact source and notice mapping (2026-12-02)

- `python3 scripts/check_play_native_sources.py --apk app/build/outputs/apk/play/debug/app-play-debug.apk`
  passed against the rebuilt Play debug APK. It verified every native library and the OpenCode
  executable against `runtime_tools/play-native-artifacts.lock.json` and the generated inputs,
  checked all 24 x86_64 QEMU shipped names and their package/ELF ownership from the hash-verified
  debs, verified the Alpine/OpenCode archives against the checked-in runtime manifest, compared
  each of the 142 Alpine cache package bodies and both signed indexes per ABI directly with the
  fixed SHA-256 values in the lock, and kept the base rootfs package database check.
- The review reproduced four false passes in the first version of this check; the regression tests
  now fail closed for each one:
  - an APK-embedded manifest/hash aligned to fake content is ignored in favour of the checked-in
    manifest and locks;
  - a fake `apk-cache.tgz` member with unchanged metadata and an updated self-declared archive hash
    is rejected by the per-member SHA-256 check;
  - fake native-library and OpenCode bytes are rejected by the fixed native artifact hashes (a
    missing or `unverified` entry is an explicit failure, not a pass);
  - an inventory that swaps the `argp` and `libdw` original-ELF ownership is rejected using the
    hash-verified debs.
- `python3 -m unittest discover -s scripts/tests -p 'test_check_play_native_sources.py'` passed
  23 tests. Regression coverage also proves that checked-in inventory validation is independent of
  an empty `build/play-qemu-downloads` cache, that a missing/empty deb cache fails closed for the
  explicit ownership check, and that `--skip-payload-check` reports SKIP/UNVERIFIED instead of a
  PASS QEMU mapping while still requiring deb ownership. The earlier wider offline scripts suite
  ran 181 tests; only the three existing Gradle signing tests failed because the sandbox cannot
  write the wrapper lock under `~/.gradle`.
- A concrete mismatch was found and fixed: the generated in-app QEMU notice cited Termux recipe
  commit `7251e3f37e348a6b9bb30951d7649b83f84d4c14`, while `QEMU_SOURCE_INVENTORY.md` linked
  `1dc30cb612ec83c50f8679c0322deae0c304e758`. The locked glib, libffi, libgnutls, libiconv,
  p11-kit, zlib and zstd versions match `1dc30cb…`; `7251e3f…` has older versions. The notice
  generator now uses the matching candidate snapshot, the Play notice was regenerated, and a
  regression test checks the generator and inventory agree.
- Added `NATIVE_ARTIFACT_SOURCES.md` for the per-artifact APK map and extended the native notice
  table with JNA and AndroidX graphics-path. JNA's LGPL-2.1 option, the individual QEMU dependency
  notices, corresponding source and relinking obligations remain unverified; this work does not
  assert license compliance.
- `:app:assemblePlayDebug` passed. `python3 -m unittest discover -s scripts/tests` passed 170
  tests when the signing tests were given a workspace-local `GRADLE_USER_HOME`; the default
  wrapper path failed only because the sandbox cannot write `~/.gradle`.
  `:app:testPlayDebugUnitTest --tests com.yugahashimoto.andcode.compliance.LegalDisclosureComplianceTest`
  passed. No device, VM, upload, merge or commit was performed.
