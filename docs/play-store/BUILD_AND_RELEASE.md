# Build and release investigation

The Play flavor is experimental and must not be uploaded or published. Install the Android SDK
and the pinned NDK (`sdkmanager "ndk;28.2.13676358"`), then run this from the repository root:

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
pass before validation runs. Both audits report their findings even if one fails.

Play builds and packages both 32-bit PRoot loaders from the hash-pinned Termux PRoot 5.1.107.104
source archive using NDK 28.2.13676358 and 16 KB linker alignment. The pinned hashes in
`play-native-artifacts.lock.json` cover the stripped binaries. GitHub and F-Droid retain their
existing native runtime preparation. On a 4 KB Android 9 x86_64 emulator, prior
[CI run 46430264973](https://github.com/yuga-hashimoto/and-code/actions/runs/46430264973)
passed a tiny 32-bit guest as the app UID with both the original and the rebuilt loader.
The current CI exercises the newly packaged loader and a separately built reference. The ARM
research job uses a probe APK made from the Linux-built Play APK in the same workflow.
Its native files must match the release hash lock before the probe is signed; the macOS job
checks the probe checksum and still builds its own independent reference loader and guest. A passing
ELF audit alone does not establish 32-bit guest execution on a 16 KB kernel: current API 35/36
16 KB CI images do not advertise IA32 support, and 4 KB guest program segments can still require
a different mapping path. The ARM32 execution prerequisites and 16 KB limits are documented in
`LOADER32_16K_RESEARCH.md`.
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
A later refresh against main `de23148bb628b692553834630ffb10e6913a9ad0` retains 18 findings
reproduced with the exact same fingerprints on main. The other three are existing ChatHomeScreen
rules with updated signatures: extracting the reporting actions reduced the merged screen from
main's 636 lines to 611 under Detekt's metric and cyclomatic complexity from 102 to 100. No
Play-only file or new rule was added to the baseline. After incorporating main at
`e0dfb52f045739bc98be64f3b56e8882e556e76a`, the five added fingerprints matched
findings independently reproduced on that main revision. At main
`a6be1b520dc0dbe3c51044385fb6cec691931d4d`, the same comparison added only two exact main
findings. The baseline does not mean its existing
findings were fixed. The pre-existing root `detekt` task is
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

The Play flavor requires both locally built, locked OpenCode archives. The experimental CI
builds both from pinned source on Ubuntu 24.04 x86_64, matches the checked-in CI SHA-256 list,
and passes their directory as `AND_CODE_PLAY_OPENCODE_SOURCE_DIR`. That path provides
bytes only; archive and extracted executable SHA-256 values remain fixed in the checked-in
Play manifest and native artifact lock. Use the same CI build path when reproducing it
(`$GITHUB_WORKSPACE/build/play-opencode-repro/output` in CI); Bun identifiers are path-sensitive.
See [the pinned build workflow](../../runtime_tools/play-opencode/README.md).
GitHub and F-Droid builds do not use these TLS artifacts.

The bundled OpenCode release reports version `1.19.6`. Its upstream `v1.19.6` tag was resolved
on 2026-11-27 to commit `f4e363c8295fa90a03dddc451882fffe8fbce357`. The unmodified upstream source
snapshot can be obtained and checked as follows:

```sh
curl -fL https://codeload.github.com/anomalyco/opencode/tar.gz/f4e363c8295fa90a03dddc451882fffe8fbce357 -o opencode-1.19.6-source.tar.gz
printf '%s  %s\n' 4fe1e51fba53e229bb50cab0065aa1def7306134f0ffa8bd4876b3db51bee0d0 opencode-1.19.6-source.tar.gz | shasum -a 256 -c -
```

The snapshot includes upstream's MIT license and source lockfile. The Play build independently
rebuilds the patched executable and compares both artifact SHA-256 values; it does not reproduce
the unrelated official upstream release binary. Third-party source and notices remain separate.

The OpenCode release binary identifies Bun 1.4.4. The matching upstream Bun tag resolves to commit
`38afee6c84fcf48c0edb2466aa4b27d287a59c30`; an upstream source snapshot downloaded from
`https://codeload.github.com/oven-sh/bun/tar.gz/38afee6c84fcf48c0edb2466aa4b27d287a59c30`
had SHA-256 `64c0d268a6fa9f5e6e5ac40761dacb6b0825b2092f02cd07d772a9018f39e520`.
Bun's source declares default WebKit revision `d6375c72affe0f70222cdcb45012b10f0bf3a9d5`; the
exact revision and relinking materials for the delivered OpenCode executable still need verification.


### Local OpenCode source evidence bundle

```sh
python3 scripts/prepare_play_opencode_sources.py --output build/play-opencode-source-evidence
(cd build/play-opencode-source-evidence && sha256sum -c SHA256SUMS)
```

This collects the locked OpenCode, models.dev and Bun source archives, streams the exact
pinned oven-sh/WebKit Git tree into a local archive, and includes the Play TLS patch, build
recipe and hash evidence. It verifies the WebKit revision and Git tree before export; that
pin refers to Bun source's WebKit default, not an attestation of the upstream binary build.
Use `--source-dir` with predownloaded `opencode.tar.gz`, `models.tar.gz`, and `bun.tar.gz`, and
`--webkit-repo` with a repository containing the pinned commit, to use the local copies.
Allow several GiB of workspace for the large WebKit Git tree and its archive. It does not
download Android source, generate relink objects, verify modified Bun/JSC on Android, or
publish anything. Do not treat it as a complete compliance package or a public source offer.


### Estimated install size

Play CI uses the pinned bundletool to build device-targeted APK splits in temporary storage and
estimates the maximum compressed base and initial download across ABIs. It preserves the two CSV
reports, not the generated APK set. [Google Play's published size limits](https://support.google.com/googleplay/android-developer/answer/9859372)
currently allow a 500 MB base and 4 GB initial total, with a mobile-data notice above 200 MB.
The 200 MB estimate is a warning, not a failing gate. Final download sizes and module limits must
be confirmed in Play Console before distribution; this estimate is not an upload or submission.
