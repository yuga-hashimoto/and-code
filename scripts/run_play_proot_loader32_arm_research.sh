#!/usr/bin/env bash
# Research only, on a disposable 4 KB arm64 Android emulator running under
# software TCG. Apple Silicon does not execute AArch32, and GitHub's arm64
# macOS runners do not expose Hypervisor.Framework, so hardware acceleration
# cannot satisfy this test. Compare the loader from the installed APK with a
# separately built reference; neither loader is overwritten in the APK.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/play_require_fresh_package.sh
source "$script_dir/play_require_fresh_package.sh"
repo_root="$(cd "$script_dir/.." && pwd)"
package=com.yugahashimoto.andcode.play
sentinel=andcode-loader32-arm-ok
result_dir="${RUNNER_TEMP:-$repo_root/build}"
candidate="${PLAY_LOADER32_ARM_CANDIDATE:-$repo_root/build/play-loader32-research/arm64-v8a/libopencode_android_proot_loader32.so}"
guest="${PLAY_LOADER32_ARM_GUEST:-$repo_root/build/play-loader32-research/guest32-arm}"
apk="${PLAY_LOADER32_ARM_APK:-$repo_root/app/build/outputs/apk/play/debug/app-play-debug.apk}"
serial=''
appdir=''
base=''
emulator_validated=0
adb_timeout="${PLAY_LOADER32_ARM_ADB_TIMEOUT_SECONDS:-60}"
exec_timeout="${PLAY_LOADER32_ARM_EXEC_TIMEOUT_SECONDS:-300}"

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

validate_timeout() {
  local name="$1" value="$2"
  if [[ ! "$value" =~ ^[1-9][0-9]{0,3}$ ]] || [ "$value" -gt 3600 ]; then
    die "$name must be an integer from 1 to 3600 seconds (got: ${value:-<empty>})"
  fi
}
validate_timeout PLAY_LOADER32_ARM_ADB_TIMEOUT_SECONDS "$adb_timeout"
validate_timeout PLAY_LOADER32_ARM_EXEC_TIMEOUT_SECONDS "$exec_timeout"

# Bound every adb and on-device execution. A 32-bit execution that wedges the
# emulator must fail the run instead of hanging until the job timeout.
bounded() {
  local limit="$1" status=0
  shift
  python3 "$script_dir/run_with_timeout.py" "$limit" "$@" || status=$?
  if [ "$status" -eq 124 ]; then
    printf 'Timed out after %s second(s): %s\n' "$limit" "$*" >&2
  fi
  return "$status"
}

adb_bounded() {
  bounded "$adb_timeout" adb "$@"
}

adb_exec_bounded() {
  bounded "$exec_timeout" adb "$@"
}

[ -f "$candidate" ] || die "The ARM32 loader candidate is missing: $candidate"
[ -f "$guest" ] || die "The ARM32 guest fixture is missing: $guest"
[ -f "$apk" ] || die "The Play debug APK is missing: $apk"
python3 "$script_dir/check_play_arm32_probe.py" --candidate "$candidate" --guest "$guest" ||
  die 'The ARM32 loader candidate or guest fixture is invalid'

mkdir -p "$result_dir"
cleanup() {
  local probe_status=$? removal_status=0 log_status=0
  # Refusals before a disposable emulator is fully validated must not touch adb.
  [ "$emulator_validated" -eq 1 ] || return 0
  [ -n "$serial" ] || return 0
  # Remove the validated probe directory before reading optional diagnostics.
  # A slow logcat transport does not invalidate completed execution proofs.
  if [ -n "$base" ] && [ -n "$appdir" ]; then
    case "$base" in
      "$appdir"/cache/loader32-arm-proof.*)
        adb_bounded -s "$serial" shell run-as "$package" rm -r "$base" >/dev/null 2>&1 ||
          removal_status=$?
        if [ "$removal_status" -ne 0 ]; then
          printf 'Unable to remove %s from %s (status %s)\n' \
            "$base" "$serial" "$removal_status" >&2
        fi
        ;;
    esac
  fi
  adb_bounded -s "$serial" logcat -d > "$result_dir/loader32-arm-research-logcat.txt" 2>&1 ||
    log_status=$?
  if [ "$log_status" -ne 0 ]; then
    printf 'Warning: unable to capture complete logcat from %s (status %s)\n' "$serial" "$log_status" >&2
  fi
  if [ "$probe_status" -eq 0 ] && [ "$removal_status" -ne 0 ]; then
    exit 1
  fi
}

# Discover the serial exactly once, then pin every later call to it. If the
# emulator disconnects, adb must fail rather than silently target whatever
# device (for example a physical phone) happens to be connected next.
if ! serial="$(adb_bounded get-serialno 2>/dev/null | tr -d '\r')"; then
  die 'Unable to discover an Android emulator serial'
fi
[[ "$serial" =~ ^emulator-[0-9]{4}$ ]] ||
  die "A disposable Android emulator is required (serial must match emulator-NNNN, got: ${serial:-<empty>})"

read_prop() {
  local name="$1" value
  if ! value="$(adb_bounded -s "$serial" shell getprop "$name" | tr -d '\r')"; then
    die "Unable to read $name from $serial"
  fi
  printf '%s' "$value"
}

# A serial-shaped adb target is not enough: only an Android emulator may be
# mutated, and every post-discovery call below is pinned to the same serial.
qemu="$(read_prop ro.kernel.qemu)"
[ "$qemu" = 1 ] ||
  die "The target $serial is not an Android emulator (ro.kernel.qemu=${qemu:-<empty>})"
expected_api="${PLAY_LOADER32_ARM_EXPECTED_API:-}"
api=unknown
if [ -n "$expected_api" ]; then
  [[ "$expected_api" =~ ^[1-9][0-9]{0,2}$ ]] || die 'Expected Android API must be a positive integer'
  api="$(read_prop ro.build.version.sdk)"
  [ "$api" = "$expected_api" ] ||
    die "An Android API $expected_api emulator is required (got: ${api:-unknown})"
fi
abi="$(read_prop ro.product.cpu.abi)"
[ "$abi" = arm64-v8a ] || die "An arm64-v8a emulator is required (got: ${abi:-unknown})"
uname_m="$(adb_bounded -s "$serial" shell uname -m | tr -d '\r')" ||
  die "Unable to read the kernel architecture from $serial"
[ "$uname_m" = aarch64 ] || die "An aarch64 kernel is required (got: ${uname_m:-unknown})"
abilist32="$(read_prop ro.product.cpu.abilist32)"
# The ARM64 Android 28 images advertise an empty abilist32 even though their
# kernel is built with CONFIG_COMPAT=y. The advertised list is recorded but is
# not accepted as proof; a direct app-UID AArch32 execution is required below.
if [ -z "$abilist32" ]; then
  printf 'AArch32 is not advertised (abilist32 is empty); requiring a direct execution proof.\n' >&2
elif ! printf '%s' "$abilist32" | grep -Eq '(^|,)armeabi-v7a(,|$)'; then
  printf 'Warning: abilist32 does not name armeabi-v7a (%s); requiring a direct execution proof.\n' \
    "$abilist32" >&2
fi

if ! smaps_page_size="$(adb_bounded -s "$serial" shell \
    'awk "/KernelPageSize/ {print \$2, \$3; exit}" /proc/self/smaps' |
    tr -d '\r')"; then
  die "Unable to read the kernel page size from $serial"
fi
# /proc/self/smaps reports KernelPageSize in kB, for example "4 kB". Accept
# only a canonical positive decimal integer with the exact kB unit.
if [[ ! "$smaps_page_size" =~ ^([1-9][0-9]{0,6})[[:space:]]+kB$ ]]; then
  die "Unexpected kernel page size from $serial: ${smaps_page_size:-<empty>}"
fi
page_size_kb="${BASH_REMATCH[1]}"
[ "$page_size_kb" -eq 4 ] ||
  die "A 4 KB Android emulator is required (got: ${page_size_kb} kB)"

# Refuse to replace a package that is already present. In particular, a debug
# install must not clobber an app/data pair left on a reused emulator. A failed
# or ambiguous query must also fail closed so -r is never reached.
play_require_fresh_package "$package" "$serial" adb_bounded -s "$serial"

# Only a fully validated disposable emulator may reach logcat or mutating adb calls.
emulator_validated=1
trap cleanup EXIT

# Avoid holding the emulator's PackageInstaller pipe open during APK transfer:
# push first and install locally on the guest. Never replace an existing package.
install_log="$result_dir/loader32-arm-install.txt"
install_status=0
adb_exec_bounded -s "$serial" install --no-streaming "$apk" > "$install_log" 2>&1 ||
  install_status=$?
cat "$install_log"
if [ "$install_status" -ne 0 ] || ! tr -d '\r' < "$install_log" | grep -Fx 'Success' >/dev/null; then
  die "Unable to install the Play debug APK (adb status $install_status; see $install_log)"
fi

appdir="$(adb_bounded -s "$serial" shell run-as "$package" pwd | tr -d '\r')" ||
  die 'Unable to resolve the app data directory'
case "$appdir" in
  "/data/user/0/$package"|"/data/data/$package") ;;
  *) die "Unexpected app directory: ${appdir:-<empty>}" ;;
esac
relative="$(adb_bounded -s "$serial" shell run-as "$package" mktemp -d cache/loader32-arm-proof.XXXXXX |
  tr -d '\r')" || die 'Unable to create a research temporary directory'
[[ "$relative" =~ ^cache/loader32-arm-proof\.[A-Za-z0-9]{6}$ ]] ||
  die "Unexpected temporary directory: ${relative:-<empty>}"
base="$appdir/$relative"

if ! apk_path="$(adb_bounded -s "$serial" shell pm path "$package" | tr -d '\r' |
    awk -F: '$1 == "package" && $2 ~ /\/base\.apk$/ { print $2; exit }')"; then
  die 'Unable to query the installed APK path'
fi
apk_path_pattern='^/data/app/([A-Za-z0-9_~=][A-Za-z0-9._~=-]*/)+base\.apk$'
if [[ ! "$apk_path" =~ $apk_path_pattern ]]; then
  die "Unexpected installed APK path: ${apk_path:-<empty>}"
fi
lib_root="${apk_path%/base.apk}/lib"
if ! lib_entries="$(adb_exec_bounded -s "$serial" shell run-as "$package" ls -1 "$lib_root" | tr -d '\r')"; then
  die "Unable to list the native library directory: $lib_root"
fi

native_dir=''
while IFS= read -r entry; do
  [ -n "$entry" ] || continue
  [[ "$entry" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]] ||
    die "Unexpected native library directory name: $entry"
  directory="$lib_root/$entry"
  # Use one app-UID directory read under TCG instead of three separate ADB
  # commands per candidate. A timeout or permission failure must not be
  # misreported as an absent library.
  if ! native_files="$(adb_exec_bounded -s "$serial" shell run-as "$package" ls -1 "$directory" | tr -d '\r')"; then
    die "Unable to inspect extracted libraries in $directory"
  fi
  printf 'Extracted library entries in %s:\n%s\n' "$directory" "$native_files"
  if grep -Fxq 'libopencode_android_proot.so' <<< "$native_files" &&
      grep -Fxq 'libopencode_android_proot_loader.so' <<< "$native_files" &&
      grep -Fxq 'libopencode_android_proot_loader32.so' <<< "$native_files" &&
      grep -Fxq 'libandroid-shmem.so' <<< "$native_files" &&
      grep -Fxq 'libtalloc.so' <<< "$native_files"; then
    [ -z "$native_dir" ] ||
      die "Multiple native library directories contain the PRoot binaries: $native_dir and $directory"
    native_dir="$directory"
  fi
done <<< "$lib_entries"

[ -n "$native_dir" ] || die "Unable to derive the app native library directory under $lib_root"
case "${native_dir##*/}" in
  arm64|arm64-v8a) ;;
  *) die "Unexpected native library directory: $native_dir" ;;
esac

shipped="$result_dir/loader32-arm-shipped.so"
if ! adb_exec_bounded -s "$serial" exec-out run-as "$package" \
    cat "$native_dir/libopencode_android_proot_loader32.so" > "$shipped"; then
  die 'Unable to read the shipped ARM32 loader from the installed APK'
fi
python3 "$script_dir/check_play_arm32_probe.py" --shipped "$shipped" --apk "$apk" ||
  die 'The shipped ARM32 loader is invalid'

{
  printf 'serial=%s\n' "$serial"
  printf 'api=%s\n' "$api"
  printf 'abi=%s\n' "$abi"
  printf 'uname=%s\n' "$uname_m"
  printf 'abilist32=%s\n' "$abilist32"
  printf 'kernel_page_size=%s\n' "$((page_size_kb * 1024))"
  printf 'apk=%s\n' "$apk_path"
  printf 'native_dir=%s\n' "$native_dir"
  printf 'candidate=%s\n' "$candidate"
  printf 'guest=%s\n' "$guest"
  printf 'accel=%s\n' "${PLAY_LOADER32_ARM_ACCEL:-unknown}"
} > "$result_dir/loader32-arm-research.txt"

adb_bounded -s "$serial" shell run-as "$package" mkdir -p "$base/root" "$base/tmp" ||
  die 'Unable to prepare the research temporary directory'
adb_bounded -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/loader32\"'" < "$candidate" ||
  die 'Unable to upload the loader candidate'
adb_bounded -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/root/probe32\"'" < "$guest" ||
  die 'Unable to upload the ARM32 guest fixture'
printf '%s\n' 'exec "$@"' |
  adb_bounded -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/exec.sh\"'" ||
  die 'Unable to create the research exec wrapper'
adb_bounded -s "$serial" shell run-as "$package" chmod 700 \
  "$base/loader32" "$base/root/probe32" "$base/exec.sh" ||
  die 'Unable to make the research inputs executable'

run_prereq() {
  local output status
  if output="$(adb_exec_bounded -s "$serial" shell run-as "$package" "$base/root/probe32" 2>&1)"; then
    status=0
  else
    status=$?
  fi
  output="$(printf '%s' "$output" | tr -d '\r')"
  printf '%s\n' "$output" | tee "$result_dir/loader32-arm-prereq.txt"
  if [ "$status" -ne 0 ]; then
    printf 'The AArch32 execution prerequisite failed with status %s\n' "$status" >&2
    return 1
  fi
  if ! printf '%s\n' "$output" | grep -Fxq "$sentinel"; then
    printf 'The AArch32 execution prerequisite did not print the exact sentinel\n' >&2
    return 1
  fi
}

# Prove the app UID can execute a static 32-bit ARM ELF on this exact 4 KB
# guest kernel before asking PRoot to run either loader. The abilist32 property is not
# sufficient evidence, and an empty value is not by itself a failure.
if ! run_prereq; then
  die 'The AArch32 execution prerequisite failed; no loader comparison was attempted'
fi

run_loader() {
  local label="$1"
  local loader="$2"
  local output status
  if output="$(adb_exec_bounded -s "$serial" shell run-as "$package" env \
      "LD_LIBRARY_PATH=$native_dir" \
      "PROOT_LOADER=$native_dir/libopencode_android_proot_loader.so" \
      "PROOT_LOADER_32=$loader" "PROOT_TMP_DIR=$base/tmp" \
      /system/bin/sh "$base/exec.sh" "$native_dir/libopencode_android_proot.so" \
      --kill-on-exit --link2symlink -0 -r "$base/root" -b /dev -b /proc -w / /probe32 2>&1)"; then
    status=0
  else
    status=$?
  fi
  output="$(printf '%s' "$output" | tr -d '\r')"
  printf '%s\n' "$output" | tee "$result_dir/loader32-arm-$label.txt"
  if [ "$status" -ne 0 ]; then
    printf 'The %s ARM32 loader/guest run failed with status %s\n' "$label" "$status" >&2
    return 1
  fi
  if ! printf '%s\n' "$output" | grep -Fxq "$sentinel"; then
    printf 'The %s ARM32 loader/guest did not print the exact sentinel\n' "$label" >&2
    return 1
  fi
}

status=0
run_loader original "$native_dir/libopencode_android_proot_loader32.so" || status=1
run_loader candidate "$base/loader32" || status=1
if [ "$status" -ne 0 ]; then
  die 'ARM32 PRoot loader comparison failed'
fi
printf '%s\n' 'ARM32 PRoot loader comparison passed'
