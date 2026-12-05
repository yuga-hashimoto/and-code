# Play APK native artifact source map (experimental)

This map links the native files in the experimental Play APK to the pinned inputs that produce
them and to the notice text bundled in the APK. It is a reproducibility and traceability aid, not
a finding that license, corresponding-source or relinking obligations are satisfied. Several rows
below are explicitly incomplete; see `REMAINING_TASKS.md`.

`runtime_tools/play-native-artifacts.lock.json` pins the SHA-256 of every native library and
OpenCode executable expected in the Play APK, together with the trusted generated input used to
produce it. The checker compares the APK bytes against that checked-in lock and against the
generated input. A missing or explicitly unverified entry is a failure, never a pass: files that
cannot be matched exactly (for example after an unreviewed build-time strip) must be investigated
and the lock updated only after review.

The Play variants are assembled by `:app:assemblePlayDebug` / `:app:assemblePlayRelease` /
`:app:bundlePlayRelease`. The Play build uses pinned Termux packages and Alpine archives; the
GitHub/F-Droid source-build path is `scripts/build_android_runtime_native_debs.sh` with
`TermuxPackages@2a342d4bd78454dd20760e1fded33939f1712b2d`.

| APK path (per ABI unless noted) | Source identity | Build / packaging input | Bundled notice |
|---|---|---|---|
| `lib/<abi>/libopencode_android_proot.so`, `libopencode_android_proot_loader.so` | Termux `proot` 5.1.107.104 | `runtime_tools/termux_assets.lock.json`; `scripts/prepare_android_runtime_assets.py`; `scripts/prepare_android_runtime_native_libs.py`; recipe `runtime_tools/termux-packaging-recipes/proot.build.sh`; source build `scripts/build_android_runtime_native_debs.sh` | `oss_licenses.md` → `proot` (GPL-2.0); source archive hash is listed there |
| `lib/<abi>/libtalloc.so` | Termux `libtalloc` 2.5.0 | Same lock/materializer; recipe `runtime_tools/termux-packaging-recipes/libtalloc.build.sh` | `oss_licenses.md` → `libtalloc` (LGPL-3.0-or-later per the library source; package metadata says GPL-3.0) |
| `lib/<abi>/libandroid-shmem.so` | Termux `libandroid-shmem` 0.7 | Same lock/materializer; recipe `runtime_tools/termux-packaging-recipes/libandroid-shmem.build.sh` | `oss_licenses.md` → `libandroid-shmem` (BSD-3-Clause) |
| `lib/<abi>/libopencode_android_proot_loader32.so` | Source-built 32-bit PRoot loader, Termux PRoot 5.1.107.104 | `scripts/prepare_play_proot_loader32.py` pins the source hash; NDK 28.2.13676358 builds and strips the aligned binaries; `runtime_tools/play-native-artifacts.lock.json` pins their output hashes | `oss_licenses.md` → `proot` (GPL-2.0) |
| `lib/x86_64/libandqemu.so` and `lib/x86_64/libandq00.so` … `libandq22.so` | Termux `qemu-user-x86-64` 1:11.1.3 and its locked closure (22 packages) | `runtime_tools/play-qemu-experiment.lock.json`; `scripts/prepare_play_qemu_experiment.py`; `scripts/prepare_play_qemu_native_libs.py`; renamed ELF names | `oss_licenses.md` → Play x86_64 runtime (QEMU GPL-2.0; dependency notice review incomplete); per-file package/original-ELF mapping is in `QEMU_SOURCE_INVENTORY.md` |
| `lib/<abi>/libvosk.so` | `com.alphacephei:vosk-android:0.3.75` (Vosk/Kaldi) | Gradle dependency; listed in `THIRD_PARTY_LICENSES/release-dependencies-releaseRuntimeClasspath.txt` | `oss_licenses.md` → Vosk (Apache-2.0) |
| `lib/<abi>/libjnidispatch.so` | `net.java.dev.jna:jna:5.18.1` | Gradle dependency (transitive via Vosk); generated dependency list | `oss_licenses.md` → JNA; dual LGPL-2.1-or-later / Apache-2.0, license election and LGPL obligations not resolved |
| `lib/<abi>/libandroidx.graphics.path.so` | `androidx.graphics:graphics-path:1.0.1` | Gradle dependency; generated dependency list | `oss_licenses.md` → AndroidX graphics-path (Apache-2.0) |
| `assets/play-runtime/<abi>/alpine.tgz` | Alpine minirootfs 3.24.1 (`alpine-minirootfs-…tar.gz`) | `app/src/play/assets/local-runtime-manifest.json` URL and SHA-256; `scripts/prepare_play_runtime_assets.py` | `oss_licenses.md` → base rootfs and `ALPINE_PACKAGE_INVENTORY.md`; per-package recipe/source references, not a hosted source offer |
| `assets/play-runtime/<abi>/apk-cache.tgz` | 142 mandatory Alpine packages | `runtime_tools/play-apk-cache.lock.json` (fixed SHA-256 for every package body and signed index); `scripts/prepare_play_apk_cache.py` | `oss_licenses.md` → Alpine mandatory runtime packages and `ALPINE_PACKAGE_INVENTORY.md` |
| `assets/play-runtime/<abi>/opencode.tgz` | OpenCode 1.19.6 built from pinned source with Play loopback TLS | `app/src/play/assets/local-runtime-manifest.json` and `runtime_tools/play-native-artifacts.lock.json` archive and executable SHA-256; see `runtime_tools/play-opencode/README.md` for the pinned sources and rebuild verification | `oss_licenses.md` → OpenCode (MIT), Bun 1.4.4 and JavaScriptCore/LGPL sections |

The APK also contains `assets/legal/oss_licenses.md`, the full license texts under
`assets/legal/licenses/`, and `assets/legal/notice_aggregate.md`. Those are the notices
referenced above. The play notice is generated by
`python3 scripts/generate_play_apk_inventory.py`; the checked-in asset must match it.

## Reproduce the check

After building `:app:assemblePlayDebug`:

```sh
python3 scripts/check_play_native_sources.py \
  --apk app/build/outputs/apk/play/debug/app-play-debug.apk
```

The check verifies the QEMU shipped-name table against the lock, the hash-verified QEMU debs, the
generated QEMU payload and the APK; checks every native library and the OpenCode executable against
`play-native-artifacts.lock.json` and its generated input; verifies the Alpine and OpenCode archive
hashes against the checked-in runtime manifest; compares every bundled `apk-cache.tgz` package and
index member directly against its fixed SHA-256 in the Alpine lock; and checks the cache/rootfs
package metadata and notice. APK-embedded manifest or hash files are checked for consistency but
are never used as the expected value. The QEMU deb cache is required: a missing, empty, partial or
hash-mismatched cache fails closed. `--skip-payload-check` is an APK-only mode that reports the
QEMU payload mapping as SKIP/UNVERIFIED rather than PASS; it does not remove the deb ownership
check. The check does not download sources or prove that a package build is reproducible.

## Not established here

- The exact Termux build commit, compiler, patch set and build environment for the prebuilt
  Play `.deb`/APK inputs are not proven; the recipe snapshots are candidates.
- The Alpine source bundle produced by `prepare_play_alpine_sources.py` is local and unhosted;
  it is not a complete corresponding-source offer.
- The OpenCode release executable is not proven reproducible from the tagged source snapshot,
  and its Bun/JavaScriptCore relinking and notice obligations remain under review.
- JNA's LGPL-2.1 option, QEMU dependency licenses, and all other third-party obligations still
  require review before distribution.
