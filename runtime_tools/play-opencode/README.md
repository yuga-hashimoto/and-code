# Experimental OpenCode loopback TLS build

This recipe does not change the runtime selected by AndCode and is not a release or source
offer. On a Linux x86_64 host with Bash, Git, curl, Info-ZIP unzip, GNU tar and coreutils:

```sh
scripts/build_play_opencode_candidate.sh build/play-opencode-candidate
(cd build/play-opencode-candidate && sha256sum -c SHA256SUMS)
```

Use a new output directory on a disk with at least 8 GB free. The recipe checks out exact
OpenCode v1.19.6 and models.dev commits, verifies their Bun locks, and builds the bundled
catalog from source instead of fetching live API contents. Catalog object keys are sorted
without changing values or array order, and the resulting JSON hash is locked. The pinned Bun v1.4.4 host
compiler and both prebuilt musl inputs are checked against the official release SHA-256
digests. The OpenCode patch uses these explicit inputs, retains the embedded web UI and
adds HTTPS support on IPv4 loopback only when both certificate paths are supplied.
The build writes the two runtime tarballs and their checksums; it does not upload them.

Bun embeds path-sensitive chunk IDs. The Play CI research job invokes
`scripts/verify_play_opencode_rebuild.sh` to compare a pair of clean builds in a single
fixed checkout directory on Ubuntu 24.04. It verifies and logs the archive and executable
digests without uploading binaries. This checks reproducibility at a fixed path on that
runner, not across every OS, checkout path, or toolchain. The Play asset and native
audit locks are not generated from APK contents and are not changed by the research job.

The Play app has a private identity store and a transport that accepts only the per-install
certificate and the exact HTTPS loopback endpoint. JVM tests cover mismatched keys,
missing keys, wrong TLS peers, required IP SAN, no credential in the startup probe,
and rejection of cleartext or redirected requests. The offline Android suite also exercises
identity creation and reload in the app's no-backup directory. None of this changes the
currently packaged OpenCode or enables TLS for production calls: launcher, client and
reconnection still need to be migrated and re-tested with the new binaries. Don't replace
the checked-in Play asset locks or ship these archives until that works on Android.

This is also not a complete corresponding-source package for the compiled binaries.
Bun v1.4.4 [statically links JavaScriptCore](https://github.com/oven-sh/bun/blob/bun-v1.4.4/LICENSE.md).
Its [build recipe](https://github.com/oven-sh/bun/blob/bun-v1.4.4/scripts/build/deps/webkit.ts)
pins oven-sh/WebKit commit `d6375c72affe0f70222cdcb45012b10f0bf3a9d5`.
A verified relink and replacement process, the exact corresponding sources, and all
applicable notices still need to be provided separately before distribution.

### CI rebuild digest lock

`ci-sha256.txt` records the model snapshot and both archive and extracted
executable digests independently observed in [CI run 47522486138](https://github.com/yuga-hashimoto/and-code/actions/runs/47522486138/job/145681705893).
The Ubuntu 24.04 x86_64 workflow builds twice at
`$GITHUB_WORKSPACE/build/play-opencode-repro/output` and checks the pinned
values in addition to comparing the two builds. Bun chunk identifiers include
the build path, so a build in a different checkout location can match itself
but need not match the CI lock. The lock does not yet select these artifacts
for packaging.

Add `--retain-verified-output` after `--check-ci-lock` to keep the verified
output under the new rebuild directory's `verified/` subdirectory for a
local packaging step. A failed or unchecked build does not leave a verified
directory. Neither option uploads the archives.
