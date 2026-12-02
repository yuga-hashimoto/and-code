# x86_64 16 KB 32-bit PRoot loader research

Date: 2026-12-02. Scope: the shipped and source-pinned 16 KB-aligned 32-bit x86 PRoot
loaders. This is research only. No production loader, APK/AAB, manifest, signing input or
strict ELF gate was changed, and nothing was deployed or submitted.

## Result

An execution comparison of both loaders on the project's 16 KB x86_64 Android emulator
images is **not possible as a passing test**. Those images do not advertise a 32-bit x86
(IA32) ABI, so a 32-bit loader test must fail before installing the APK rather than skip or
claim success.

The two CI images used by the existing `offline-runtime-x86-16k` job, API 35 and API 36
`google_apis_ps16k` x86_64, both report a real 16,384-byte kernel page size and an **empty**
`ro.product.cpu.abilist32`:

- `build/play-research/abi32-x86-api35.log` (ignored): `16384`, then
  `32-bit ABI list: ` (empty) immediately before the 11-test offline run.
- `build/play-research/abi32-x86-api36.log` (ignored): `16384`, then
  `32-bit ABI list: ` (empty) immediately before the 11-test offline run.
- `build/play-research/x86-device-spec.json` (ignored): `supportedAbis` is only
  `["x86_64"]` for the API 35 16 KB image.
- The same 16 KB jobs' device logs show `init` setting
  `ro.product.cpu.abilist32` to the empty string.

This is not an AArch32 gap being worked around: the tested x86_64 image has no advertised
32-bit x86 ABI either. The Android 9 (API 28) x86_64 image used by the passing 4 KB loader
test did advertise `ro.product.cpu.abilist32=x86` (`build/play-research/x86-api28-abis.txt`,
ignored). No 16 KB image with the equivalent IA32 contract has been identified in this
project's SDK/CI evidence.

The new runner also requires an actual app-UID execution of a static 32-bit x86 ELF before
either loader is compared. A property value alone is not accepted as proof. On these
images the run stops at the advertised-ABI prerequisite; no APK is installed and no loader
is executed. Whether an individual kernel would secretly accept an IA32 `execve` while
Android does not advertise the ABI is not established and must not be assumed.

Local execution was also unavailable on this Apple Silicon host. The installed SDK's
`sdkmanager --list` exposed no x86_64 system image (only arm64), and the emulator package
contained only `qemu-system-aarch64`/`qemu-system-armel`, not an x86_64 system emulator.
The only attached adb target was a physical device; the runner refuses it by design and no
device-changing command was sent to it.

## Implemented fail-closed runner

`scripts/run_play_proot_loader32_16k_research.sh` is a separate research runner; the
passing 4 KB runner and its CI job are unchanged. It:

- validates the candidate and guest fixtures before touching adb:
  `scripts/check_play_loader32_x86.py` requires the candidate to be the pinned x86_64
  ELF32 loader with 16 KB-aligned, congruent static LOAD segments and the expected entry,
  and the guest to be a static, 16 KB-aligned x86 ELF32 fixture containing exactly one
  `andcode-loader32-ok` sentinel;
- discovers the serial once, requires a strict `emulator-NNNN` serial, and pins every
  subsequent adb call to that exact serial; a disconnect therefore cannot fall back to a
  physical device. It also reads the pinned `ro.kernel.qemu` property and requires exactly
  `1`, so a serial-shaped but non-emulator target is refused;
- requires the primary ABI `x86_64`, kernel `x86_64`, `ro.product.cpu.abilist` containing
  `x86_64`, `ro.product.cpu.abilist32` containing `x86`, and a `/proc/self/smaps`
  `KernelPageSize` of exactly `16 kB`. The kernel reports this field in kB, so the runner
  rejects malformed or unexpected units/values, normalizes it to bytes, and compares
  against 16384;
- refuses before install if `pm path` already finds the Play package. A fresh install is
  then performed without `-r`, and the runner never uninstalls. Existing app data on a
  reused emulator is therefore preserved instead of being replaced or cleared;
- validates the installed APK path, derives exactly `lib/x86_64`, verifies the three
  required PRoot files, extracts and validates the shipped 32-bit loader, and uses only a
  freshly-created `cache/loader32-16k-proof.XXXXXX` directory;
- proves actual 32-bit x86 execution by running the guest directly as the app UID and
  requiring the exact sentinel before any PRoot loader comparison; the verified guest is
  also staged at `$base/root/probe32` for PRoot's `/probe32` by copying it inside the app
  UID, checking both paths, and chmod 700 before either loader runs;
- bounds every adb call and both on-device executions with a hard timeout. The
  `scripts/run_with_timeout.py` helper starts each command in its own session and kills the
  process group, so a wedged adb or unsupported execution cannot block the runner. The
  default adb timeout is 60 seconds and the execution timeout is 300 seconds; the
  `PLAY_LOADER32_16K_ADB_TIMEOUT_SECONDS` and
  `PLAY_LOADER32_16K_EXEC_TIMEOUT_SECONDS` overrides are validated to 1-3600 seconds.
  A timed-out execution is reported with status 124 and fails the run;
- runs both the shipped loader and the candidate through PRoot, requires the exact sentinel
  from each, reports both results, and captures logcat and removes only the generated
  directory on exit. Both cleanup adb calls use the same bounded, serial-pinned helper, so
  cleanup cannot hang or switch targets. Non-timeout cleanup failures are best effort and
  warn, while a cleanup timeout fails the run after both bounded calls have been attempted;
- fails clearly for an unsupported image, a malformed serial, a non-emulator identity, an
  already-installed package, a disconnect, an invalid APK path, a timeout, a sentinel
  mismatch, a non-16 KB page size, or any other prerequisite failure.

## Why no CI job was added

The existing 16 KB CI jobs already use images that fail the mandatory IA32 prerequisite.
Adding the runner to that matrix would create a permanently failing job rather than a
sound gate, and making it non-blocking would violate the requirement not to skip or pass an
unsupported target. The existing `research-loader32-x86-4k` and `offline-runtime-x86-16k`
jobs remain unchanged. The new runner should be wired into CI only after a disposable image
advertises x86 and passes the app-UID 32-bit execution prerequisite.

## Host verification

```bash
bash -n scripts/run_play_proot_loader32_16k_research.sh
python3 -m unittest -v scripts.tests.test_run_play_proot_loader32_16k_research
```

The timeout helper, strict serial/emulator-identity checks, preexisting-package refusal,
fresh install, direct-execution timeout, PRoot timeout, and bounded cleanup are covered by
fake-adb regression tests. The real pinned candidate and a freshly built 16 KB guest also
pass the checker:

```bash
ANDROID_HOME=/Users/yu-ga/Library/Android/sdk
NDK="$ANDROID_HOME/ndk/28.2.13676358"
python3 scripts/prepare_play_proot_loader32.py \
  --ndk "$NDK" --source-archive build/play-research/proot.zip \
  --output build/play-research/loader32-16k-host/loaders
"$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/i686-linux-android26-clang" \
  -static -nostdlib -Wl,--build-id=none,-e,_start \
  -Wl,-z,max-page-size=16384,-z,common-page-size=16384 \
  scripts/tests/fixtures/proot_loader32_x86.S \
  -o build/play-research/loader32-16k-host/guest32-16k
python3 scripts/check_play_loader32_x86.py \
  --candidate build/play-research/loader32-16k-host/loaders/x86_64/libopencode_android_proot_loader32.so \
  --guest build/play-research/loader32-16k-host/guest32-16k
```

Observed candidate SHA-256:
`5c3bef34bb31d1e5bc2b170fb63acaf5c5e9ada75ca57ea5412aed779530aa4a`, matching the
previously recorded source-pinned rebuild. Observed guest SHA-256:
`6ddf316beacb8f794d5461851eda0983583f317f322a5a0a941c63c73b803c75`.

## Remaining limits

- No loader was executed on a 16 KB Android target. The evidence establishes an absent
  Android-supported IA32 contract on the available images, not kernel-level IA32 absence
  on every possible image.
- The new runner is host-tested with a fake adb; it is not proof that a future device
  permits app-UID 32-bit `execve`, PRoot loader loading, or a particular shipped loader.
  The timeout is a host-side bound: killing the adb client does not by itself prove that a
  remote process has already exited.
- The shipped 32-bit loaders still fail the strict 16 KB ELF gate. The aligned candidate is
  not packaged, and no replacement claim is made.
- ARM32/AArch32 was not tested or inferred from the x86_64 evidence.
