# Build and release investigation

The Play flavor is experimental and must not be uploaded or published. From the repository root:

```sh
./gradlew :app:assemblePlayDebug :app:assemblePlayRelease :app:bundlePlayRelease \
  :app:testPlayDebugUnitTest :app:lintPlayDebug
./gradlew detektPlaySources spotlessCheck
./gradlew :app:testGithubDebugUnitTest :app:testFdroidDebugUnitTest
```

For artifacts that need GitHub sign-in, set the public OAuth App client ID as `GITHUB_CLIENT_ID`
in the build environment (or as an untracked Gradle property) before building. The Play workflow
uses the repository variable `AND_CODE_GITHUB_CLIENT_ID`, as the existing GitHub release workflow
does. If it is absent, the build still works for experimentation but GitHub sign-in and the
current GitHub-based reporting flow are unavailable; CI emits a warning. Verify the chosen OAuth
application and device-flow authorization for the Play distribution before release.

The Play build downloads the mandatory Alpine packages from the official CDN and verifies every
archive against `runtime_tools/play-apk-cache.lock.json`; checked-in signed indexes are also
verified. Alpine mirrors can remove older package builds. If a pinned URL or checksum stops working,
refresh both ABI locks from verified signed indexes, audit the changed source and licenses, and
regenerate the in-app inventory with `python3 scripts/generate_play_apk_inventory.py`. Do not
silently fall back to unpinned packages or network installation on the device.

Set `ANDROID_HOME` to the installed SDK if necessary. The existing GitHub/F-Droid signing configuration uses `AND_CODE_STORE_FILE`,
`AND_CODE_STORE_PASSWORD`, `AND_CODE_KEY_ALIAS`, and `AND_CODE_KEY_PASSWORD`. The Play release
uses only `AND_CODE_PLAY_STORE_FILE`, `AND_CODE_PLAY_STORE_PASSWORD`, `AND_CODE_PLAY_KEY_ALIAS`,
and `AND_CODE_PLAY_KEY_PASSWORD`; with no Play credentials, it remains unsigned even when the
existing release credentials are present. Supply all four through the local environment or
untracked Gradle properties; do not commit credentials. Use a dedicated upload key after deciding
Play App Signing and keep the app-signing key and upload key distinct. Verify the actual signer.


The experimental workflow runs on pull requests and fails on both 32-bit and 64-bit native ELF
alignment errors. The guest audit independently requires 16 KB alignment for ARM64, and checks
that x86_64 guests are the supported 64-bit architecture and that the hash-verified QEMU dependency
closure is present, aligned and identical in the APK and AAB. The x86_64 16 KB device matrix must
pass before validation runs. Both audits report their findings even if one fails. The currently
bundled 32-bit native loaders still fail the native gate; emulation does not waive that failure.

`scripts/prepare_play_proot_loader32.py` is a research-only builder for both 32-bit loaders. It
verifies the pinned Termux PRoot source archive and builds with NDK 28.2.13676358. Its output is
not packaged into Play. The `research-loader32-x86-4k` CI job compares the existing and rebuilt
loaders with a 32-bit x86 guest on a disposable Android 28 emulator; this checks behavior on a 4 KB
kernel and does not prove that a device with both 16 KB pages and a 32-bit ABI can execute it. In
[run 46430264973](https://github.com/yuga-hashimoto/and-code/actions/runs/46430264973) at commit
[`bd787adb`](https://github.com/yuga-hashimoto/and-code/commit/bd787adb), the job passed on an
Android 9 (API 28) x86_64 4 KB-page emulator: as the Play app UID through PRoot, the original
packaged loader and the candidate built with 16 KB ELF alignment each executed a tiny 32-bit x86
probe, and both printed `andcode-loader32-ok`. The candidate remains research only and is not
included in the Play APK/AAB. This does not establish ARM32, 16 KB Android 32-bit execution,
all workloads or production readiness; the strict native ELF CI still fails for the shipped 32-bit
loaders. The project's API 35/36 16 KB x86_64 emulator images have an empty
`ro.product.cpu.abilist32`, so the 16 KB comparison cannot run there; the fail-closed runner and
evidence are in `LOADER32_16K_RESEARCH.md`.
Use `bundletool validate --bundle=<path>` and build split APKs; verify manifests, ELF program
headers and `zipalign -c -P 16 -v 4 <apk>` and test on both ABI/page-size combinations. Bundletool
validation alone does not prove policy or runtime compatibility. No automatic Play upload is set up.

### Play x86_64 QEMU toolchain

The Play build obtains hash-pinned Termux packages, compiles a hash-verified patchelf 0.18.0 host
utility using `c++`, and produces isolated 16 KB-aligned x86_64 native libraries. A local cache in
`build/play-qemu-downloads` reuses packages only after rechecking their SHA-256 hashes; CI caches this
directory by lockfile digest. Termux removes old package versions from its rolling mirror, and CI
caches can expire, so long-term source and binary availability and reproducible rebuilds still need
a durable solution before distribution. QEMU and its dependencies also require completed license
and corresponding-source review.

`docs/play-store/NATIVE_ARTIFACT_SOURCES.md` maps each native library and bundled runtime archive in
the Play APK to its lock, build/packaging script, and notice entry. The QEMU section of that map
uses the per-file table in `QEMU_SOURCE_INVENTORY.md`. CI runs
`python3 scripts/check_play_native_sources.py --apk <play-apk>` after building the APK; the check
uses the checked-in runtime manifest and locks rather than hashes embedded in the APK, verifies
native/OpenCode bytes against `play-native-artifacts.lock.json` and their generated inputs, checks
each Alpine cache package/index hash directly, and derives QEMU package/ELF ownership from the
hash-verified debs. A missing, empty, partial or hash-mismatched deb cache is a failure. The check
fails closed for any artifact without a fixed hash. `--skip-payload-check` skips only the generated
QEMU payload comparison and reports that mapping as SKIP/UNVERIFIED, never as a QEMU mapping pass;
deb ownership remains mandatory. It does not download sources and does not establish that any
package build is reproducible.

### Play static analysis baseline

`detektPlaySources` scans the shared application and Play-specific Kotlin source sets. Its baseline
`config/detekt/play-baseline.xml` was generated from `origin/main` at
`6ae7b5ba214d486ceab0db54e7606b24a5ec27e3`; six existing large-function findings whose signatures
or complexity changed on this branch were retained as baseline debt. New findings still fail the task.
After merging `main` at `ebec5ccdf9b0fc6c20ed29f59a7a010f172e21e5`, the baseline was refreshed for
the ten findings in the unchanged upstream `CodexHistory.kt` and `SpeechTranscriptAccumulator.kt`;
five obsolete signatures were removed.
The baseline does not mean its existing findings were fixed. The pre-existing root `detekt` task is
unchanged for other workflows and currently has no application source configured.

### Optional private report endpoint

The default experimental build uses the explicitly labeled public GitHub issue flow. The optional
private, accountless receiver is implemented in `services/play-report-worker` but is not deployed.
An operator with a reviewed Cloudflare deployment and moderation process can build Play with
`AND_CODE_PLAY_REPORT_ENDPOINT=https://example.invalid/v1/reports`; substitute the actual service
host. The URL is public configuration, not a secret. The build rejects non-HTTPS endpoints and URLs
containing credentials, a query, or a fragment. A failed private submission does not fall back to a
public report. See the receiver README for retention, operational requirements and local tests.

### Recreate the Alpine package source bundle

Run the following to collect the pinned Alpine build recipes and all sources listed in their
`sha512sums` for every bundled Alpine package origin:

```sh
python3 scripts/prepare_play_alpine_sources.py \
  --cache build/play-alpine-source-cache \
  --output build/play-alpine-sources.tar.gz
```

The generator checks that its source groups match the bundled package lock, downloads from the
pinned Alpine source mirror or the specific aports revision, validates recipe SHA-256 and Git blob
identities, checks each upstream source SHA-512 against the recipe, and creates a deterministic
archive. The source archive is a local build artifact and is neither shipped in the app nor hosted.
It is not a complete corresponding-source offer or license notice: OpenCode and other
dependencies, toolchain/build instructions, license-specific conditions, durable
source availability and the actual distribution method still require review and implementation.

### Pinned OpenCode upstream source snapshot

The bundled OpenCode release reports version `1.19.6`. Its upstream `v1.19.6` tag was resolved
on 2026-11-27 to commit `f4e363c8295fa90a03dddc451882fffe8fbce357`. The unmodified upstream source
snapshot can be obtained and checked as follows:

```sh
curl -fL https://codeload.github.com/anomalyco/opencode/tar.gz/f4e363c8295fa90a03dddc451882fffe8fbce357 -o opencode-1.19.6-source.tar.gz
printf '%s  %s\n' 4fe1e51fba53e229bb50cab0065aa1def7306134f0ffa8bd4876b3db51bee0d0 opencode-1.19.6-source.tar.gz | shasum -a 256 -c -
```

The snapshot includes upstream's MIT license and source lockfile, but it is not evidence that the
release binaries were reproducibly built from the snapshot, and does not include all build tools or
third-party dependency source and notices. Those still require examination before distribution.

The OpenCode release binary identifies Bun 1.4.4. The matching upstream Bun tag resolves to commit
`38afee6c84fcf48c0edb2466aa4b27d287a59c30`; an upstream source snapshot downloaded from
`https://codeload.github.com/oven-sh/bun/tar.gz/38afee6c84fcf48c0edb2466aa4b27d287a59c30`
had SHA-256 `64c0d268a6fa9f5e6e5ac40761dacb6b0825b2092f02cd07d772a9018f39e520`.
Bun's source declares default WebKit revision `d6375c72affe0f70222cdcb45012b10f0bf3a9d5`; the
exact revision and relinking materials for the delivered OpenCode executable still need verification.
