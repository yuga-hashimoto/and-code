# x86_64 16 KB 32-bit PRoot loader research

Date: 2026-12-02. Scope: the shipped and source-pinned 16 KB-aligned 32-bit x86 PRoot
loaders. This is research only. No production loader, APK/AAB, manifest, signing input or
strict ELF gate was changed, and nothing was deployed or submitted.

## Result

An execution comparison of both loaders on the project's 16 KB x86_64 Android emulator
images is **not possible as a passing test**. Those images do not advertise a 32-bit x86
(IA32) ABI, so a 32-bit loader test must fail before installing the APK rather than skip or
claim success.

A separate host-side check found that the 16 KB-aligned loader is necessary but not
sufficient: PRoot's guest mapping still uses the host page size, so a 4 KB guest can be
placed at the wrong address on a 16 KB host. See "Guest mapping is a second, independent
blocker" below for the x86/ARM reproduction.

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
`5c3bef34bb31d1e5bc2b170fb63acaf5c5e9ada75ca57ea5412aed779530aa4a`, reproduced by
rebuilding from the 5.1.107.104 source archive; the x86_64 candidate is byte-identical to the
earlier source-pinned build. Observed guest SHA-256:
`6ddf316beacb8f794d5461851eda0983583f317f322a5a0a941c63c73b803c75`.

## Guest mapping is a second, independent blocker

The 16 KB-aligned candidate fixes the loader's own `PT_LOAD` mapping. It does not fix
PRoot's mapping of the guest program. In the pinned source
(`build/play-research/proot-5.1.107.104`, extracted from `proot.zip`), the host page
size is used in `src/execve/enter.c:add_mapping()`:

```c
page_size = sysconf(_SC_PAGE_SIZE);           /* host page size */
page_mask = ~(page_size - 1);
...
start_address = P(vaddr) & page_mask;
end_address   = (P(vaddr) + P(filesz) + page_size) & page_mask;
...
load_info->mappings[index].offset = P(offset) & page_mask;
load_info->mappings[index].addr   = start_address;
```

The 32-bit loader maps that window with `offset >> 12`
(`src/loader/loader.c:147`; `MMAP_OFFSET_SHIFT` is 12 in both
`assembly-x86.h` and `assembly-arm.h`). The shift is an ABI detail: AArch32's
compat wrapper treats `mmap2` offsets as 4 KB units and rejects non-16 KB offsets,
while the i386 syscall table maps `mmap2` directly to `sys_mmap_pgoff`, whose units
follow the host page size. The 4 KB API 28 x86 image is therefore consistent; the
available 16 KB x86_64 images do not advertise IA32, so the x86 16 KB `mmap2` path
remains unestablished. The guest address is preserved only when:

```text
skew = (mapped_addr - mapped_offset) - (p_vaddr - p_offset)
     = (p_offset mod host_page_size) - (p_vaddr mod host_page_size)
skew == 0  <=>  (p_offset - p_vaddr) mod host_page_size == 0
```

A 4 KB guest is not guaranteed to be congruent modulo 16 KB. When it is not, PRoot's
rounding moves the file content to the wrong guest address. The loader's own 16 KB
alignment has no effect on this calculation.

### Reproduced on the host (x86 and ARM)

Controlled static fixtures were built with NDK 28.2.13676358. Both the static model
and the host `mmap` probe agree. `PASS` in this table means only that the modeled offset
arithmetic is congruent and that the sampled bytes match at the expected address; it is
not an execution result.

| fixture | second LOAD `p_align` | `(p_offset-p_vaddr) mod 16K` | model | mmap probe |
| --- | --- | --- | --- | --- |
| `guest32-x86-4k` (`417b8f26...`) | `0x1000` | `0x3000` | FAIL, skew `-0x1000` | FAIL |
| `guest32-x86-16k` (`6ddf316b...`) | `0x4000` | `0` | PASS | PASS |
| `guest32-arm-4k` (`a3f54ac7...`) | `0x1000` | `0x3000` | FAIL, skew `-0x1000` | FAIL |
| `guest32-arm-16k` (`79fc9f33...`) | `0x4000` | `0` | PASS | PASS |

The 4 KB x86 fixture's second `PT_LOAD` is file offset `0xc8` / vaddr `0x4010c8`.
PRoot maps it at `0x400000` from file offset `0`, so guest address `0x4010c8` reads
file offset `0x10c8` (the probe observes zero bytes instead of the segment bytes).
The ARM fixture shows the same `-0x1000` skew. The 16 KB fixtures map file offset
`0xc8`/`0xcc` to the correct guest address. The probe extends its temporary copy
with zeros so it can report the mismatch instead of terminating with `SIGBUS`; on
a device the same window can fault where the mapped offset is past EOF. The `0xc8`/`0xcc`
result is limited to this offset arithmetic. It does not establish that a guest runs or
that its final placement is correct: the 32-bit loader's `MAP_FIXED` mappings (including
overlaps with existing mappings), its permission changes, and its zero-clearing of BSS or
partial pages are neither exercised nor verified by these host checks.

Real binaries show the same condition:

- `patchelf`'s `no-rpath-i386` (ELF32 x86, `p_align 0x1000`): `PT_LOAD[3]` is
  `p_offset 0x538` / `p_vaddr 0x8049538`, skew `-0x1000`; both model and mmap probe fail.
- `patchelf`'s `no-rpath-armel` and `no-rpath-armhf` (ELF32 ARM, `p_align 0x8000`)
  are 16 KB congruent and pass. This is evidence about congruence, not a claim that
  every ARM32 binary is safe.
- The bundled x86_64 Alpine `busybox` final RW `PT_LOAD` (`p_offset 0xc0830` /
  `p_vaddr 0xc1830`) and `ld-musl-x86_64.so.1` final RW `PT_LOAD`
  (`p_offset 0xa2aa0` / `p_vaddr 0xa3aa0`) each have skew `-0x1000`. This is
  consistent with the observed 16 KB x86_64 `SIGBUS`, but it does not isolate the
  exact faulting instruction.

The candidate and shipped loaders also differ in their own LOAD layout. This file is
loaded by the kernel, not by PRoot's `add_mapping()`, so the table applies the same
16 KB rounding only as a consistency check; the strict gate remains
`verify_loader`:

| loader | text `p_offset` / `p_vaddr` | 16 KB congruence | strict gate |
| --- | --- | --- | --- |
| shipped x86 | `0x1000` / `0xa0000000` | `+0x1000` | FAIL |
| candidate x86 | `0x4000` / `0xa0000000` | `0` | PASS |
| shipped ARM | `0x1000` / `0x20000000` | `+0x1000` | FAIL |
| candidate ARM | `0x4000` / `0x20000000` | `0` | PASS |

Thus the candidate is necessary: the shipped loader's LOAD segments are not 16 KB
congruent and fail the strict gate, while the candidate's are. It is not sufficient:
after the candidate starts, a 4 KB guest is still mapped with the skew above.

### What this means for the fix

There are two consistent choices:

1. Require every 32-bit guest (and, for dynamic guests, its interpreter and
   libraries) to be 16 KB congruent. That removes the skew above from the offset
   arithmetic, but congruence alone does not make the guest runnable or prove that it
   is finally placed correctly: the loader's `MAP_FIXED` mappings (including overlaps),
   permission changes, and zero-clearing are not verified here.
   For AArch32 on a 16 KB kernel, `aarch32_mmap2` also rejects offsets that are not
   multiples of 16 KB ([arch/arm64/kernel/sys32.c](https://github.com/torvalds/linux/blob/master/arch/arm64/kernel/sys32.c)),
   so preserving the original 4 KB file offset is not an option; an incongruent guest
   would need the copy path in choice 2.
   This is a packaging/audit requirement, not a loader rebuild.
2. Change the 64-bit PRoot mapping so that a non-congruent segment is copied into
   anonymous memory at the exact guest address (or add an equivalent load-script
   action). Changing only the 32-bit loader cannot express the missing 4 KB offset
   through `mmap2` on a 16 KB host. This is not implemented here.

### Reproduce

The fixtures use `scripts/tests/fixtures/proot_loader32_x86.S` and
`scripts/tests/fixtures/proot_loader32_arm.S`. The 4 KB variants use the NDK 28.2
defaults; the 16 KB variants add
`-Wl,-z,max-page-size=16384,-z,common-page-size=16384`. The 4 KB and 16 KB fixture
pairs above were built with the same source and compiler, changing only those flags.

```bash
python3 scripts/check_play_proot_guest_mapping.py \
  build/play-research/loader32-mapping/guest32-x86-4k \
  build/play-research/loader32-mapping/guest32-x86-16k \
  build/play-research/loader32-mapping/guest32-arm-4k \
  build/play-research/loader32-mapping/guest32-arm-16k
python3 scripts/probe_play_proot_guest_mapping.py \
  build/play-research/loader32-mapping/guest32-x86-4k \
  build/play-research/loader32-mapping/guest32-arm-4k
python3 -m unittest -v \
  scripts.tests.test_check_play_proot_guest_mapping \
  scripts.tests.test_probe_play_proot_guest_mapping
```

These checks are host-only. They do not execute the loader on Android, do not use a
device or VM, and do not replace or promote a binary.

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
- The guest-mapping reproduction is host-side only. It shows that a 4 KB guest is skewed by the
  current 64-bit PRoot mapping; it does not identify a particular faulting instruction or prove
  device behavior. No PRoot-side copy fix is implemented.
- The new `check_play_proot_guest_mapping.py` and `probe_play_proot_guest_mapping.py` checks are
  not wired into CI; they require no device and are intended to run before any loader replacement.
- ARM32/AArch32 was not tested or inferred from the x86_64 evidence.
