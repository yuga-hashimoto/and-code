#!/usr/bin/env bash
# Research only, on a disposable x86_64 16 KB Android emulator that can
# actually execute 32-bit x86 ELF binaries. The candidate is never installed
# into the Play artifact. Every device-changing command is pinned to the
# validated emulator serial.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/.." && pwd)"
package=com.yugahashimoto.andcode.play
sentinel=andcode-loader32-ok
result_dir="${RUNNER_TEMP:-$repo_root/build}"
candidate="${PLAY_LOADER32_16K_CANDIDATE:-$repo_root/build/play-loader32-research/x86_64/libopencode_android_proot_loader32.so}"
guest="${PLAY_LOADER32_16K_GUEST:-$repo_root/build/play-loader32-research/guest32-16k}"
apk="${PLAY_LOADER32_16K_APK:-$repo_root/app/build/outputs/apk/play/debug/app-play-debug.apk}"
serial=''
appdir=''
base=''
emulator_validated=0
cleanup_timed_out=0
adb_timeout="${PLAY_LOADER32_16K_ADB_TIMEOUT_SECONDS:-60}"
exec_timeout="${PLAY_LOADER32_16K_EXEC_TIMEOUT_SECONDS:-300}"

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
validate_timeout PLAY_LOADER32_16K_ADB_TIMEOUT_SECONDS "$adb_timeout"
validate_timeout PLAY_LOADER32_16K_EXEC_TIMEOUT_SECONDS "$exec_timeout"

# Bound every adb and on-device execution. The helper starts the command in its
# own session and kills the whole process group on timeout, so an unsupported or
# wedged emulator cannot leave adb (or a shell holding a pipe) hanging forever.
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

[ -f "$candidate" ] || die "The x86 32-bit loader candidate is missing: $candidate"
[ -f "$guest" ] || die "The 16 KB-aligned x86 guest fixture is missing: $guest"
[ -f "$apk" ] || die "The Play debug APK is missing: $apk"
python3 "$script_dir/check_play_loader32_x86.py" --candidate "$candidate" --guest "$guest" ||
  die 'The x86 32-bit loader candidate or guest fixture is invalid'

mkdir -p "$result_dir"
cleanup() {
  # Refusals before a disposable emulator is fully validated must not touch adb.
  [ "$emulator_validated" -eq 1 ] || return 0
  [ -n "$serial" ] || return 0
  local status=0
  adb_bounded -s "$serial" logcat -d > "$result_dir/loader32-16k-research-logcat.txt" 2>&1 ||
    status=$?
  if [ "$status" -ne 0 ]; then
    if [ "$status" -eq 124 ]; then cleanup_timed_out=1; fi
    printf 'Warning: unable to capture logcat from %s (status %s)\n' "$serial" "$status" >&2
  fi
  if [ -n "$base" ] && [ -n "$appdir" ]; then
    case "$base" in
      "$appdir"/cache/loader32-16k-proof.*)
        status=0
        adb_bounded -s "$serial" shell run-as "$package" rm -r "$base" >/dev/null 2>&1 ||
          status=$?
        if [ "$status" -ne 0 ]; then
          if [ "$status" -eq 124 ]; then cleanup_timed_out=1; fi
          printf 'Warning: unable to remove %s from %s (status %s)\n' \
            "$base" "$serial" "$status" >&2
        fi
        ;;
    esac
  fi
  if [ "$cleanup_timed_out" -eq 1 ]; then
    printf 'Cleanup timed out on %s; failing the run\n' "$serial" >&2
    exit 1
  fi
}

# Discover the serial exactly once, then pin every later adb call to it. A
# physical device is never a valid target, even for discovery-only refusal.
if ! serial="$(adb_bounded get-serialno 2>/dev/null | tr -d '\r')"; then
  die 'Unable to discover an Android emulator serial'
fi
if [[ ! "$serial" =~ ^emulator-[0-9]{4}$ ]]; then
  die "A disposable Android emulator is required (serial must match emulator-NNNN, got: ${serial:-<empty>})"
fi

read_prop() {
  local name="$1" value
  if ! value="$(adb_bounded -s "$serial" shell getprop "$name" | tr -d '\r')"; then
    die "Unable to read $name from $serial"
  fi
  printf '%s' "$value"
}

# A serial-shaped adb target is not enough: only an Android emulator may be
# mutated. The property is read through the same pinned serial.
qemu="$(read_prop ro.kernel.qemu)"
[ "$qemu" = 1 ] ||
  die "The target $serial is not an Android emulator (ro.kernel.qemu=${qemu:-<empty>})"
abi="$(read_prop ro.product.cpu.abi)"
[ "$abi" = x86_64 ] || die "An x86_64 primary ABI is required (got: ${abi:-unknown})"
uname_m="$(adb_bounded -s "$serial" shell uname -m | tr -d '\r')" ||
  die "Unable to read the kernel architecture from $serial"
[ "$uname_m" = x86_64 ] || die "An x86_64 kernel is required (got: ${uname_m:-unknown})"
abilist="$(read_prop ro.product.cpu.abilist)"
printf '%s' "$abilist" | grep -Eq '(^|,)x86_64(,|$)' ||
  die "The x86_64 ABI is not advertised: ${abilist:-<empty>}"
abilist32="$(read_prop ro.product.cpu.abilist32)"
printf '%s' "$abilist32" | grep -Eq '(^|,)x86(,|$)' ||
  die "32-bit x86 (IA32) support is unavailable on this emulator: ${abilist32:-<empty>}"
if ! smaps_page_size="$(adb_bounded -s "$serial" shell \
    'awk "/KernelPageSize/ {print \$2, \$3; exit}" /proc/self/smaps' |
    tr -d '\r')"; then
  die "Unable to read the kernel page size from $serial"
fi
# /proc/self/smaps reports KernelPageSize in kB, for example "16 kB". Accept
# only a canonical positive decimal integer with the exact kB unit, then
# normalize it to bytes before comparing with the required 16 KB page size.
if [[ ! "$smaps_page_size" =~ ^([1-9][0-9]{0,6})[[:space:]]+kB$ ]]; then
  die "Unexpected kernel page size from $serial: ${smaps_page_size:-<empty>}"
fi
page_size_kb="${BASH_REMATCH[1]}"
page_size=$((page_size_kb * 1024))
[ "$page_size" -eq 16384 ] ||
  die "A 16 KB Android emulator is required (got: ${page_size_kb} kB)"

# Refuse to replace a package that is already present. In particular, a debug
# install must not clobber an app/data pair left on a reused emulator.
if ! installed="$(adb_bounded -s "$serial" shell pm path "$package" | tr -d '\r')"; then
  die "Unable to query whether $package is already installed on $serial"
fi
if [ -n "$installed" ]; then
  die "Refusing to install: $package is already installed on $serial; existing app data is preserved"
fi

# Only a fully validated emulator may reach install, logcat or cleanup calls.
emulator_validated=1
trap cleanup EXIT

# Fresh install only. -r is deliberately absent, and this runner never uninstalls.
adb_bounded -s "$serial" install "$apk" >/dev/null || die 'Unable to install the Play debug APK'

appdir="$(adb_bounded -s "$serial" shell run-as "$package" pwd | tr -d '\r')" ||
  die 'Unable to resolve the app data directory'
case "$appdir" in
  "/data/user/0/$package"|"/data/data/$package") ;;
  *) die "Unexpected app directory: ${appdir:-<empty>}" ;;
esac
relative="$(adb_bounded -s "$serial" shell run-as "$package" mktemp -d cache/loader32-16k-proof.XXXXXX |
  tr -d '\r')" || die 'Unable to create a research temporary directory'
[[ "$relative" =~ ^cache/loader32-16k-proof\.[A-Za-z0-9]{6}$ ]] ||
  die "Unexpected temporary directory: ${relative:-<empty>}"
base="$appdir/$relative"
case "$base" in
  "$appdir"/cache/loader32-16k-proof.*) ;;
  *) die "Unexpected temporary directory: ${base:-<empty>}" ;;
esac

if ! apk_path="$(adb_bounded -s "$serial" shell pm path "$package" | tr -d '\r' |
    awk -F: '$1 == "package" && $2 ~ /\/base\.apk$/ { print $2; exit }')"; then
  die 'Unable to query the installed APK path'
fi
apk_path_pattern='^/data/app/([A-Za-z0-9_~=][A-Za-z0-9._~=-]*/)+base\.apk$'
if [[ ! "$apk_path" =~ $apk_path_pattern ]]; then
  die "Unexpected installed APK path: ${apk_path:-<empty>}"
fi
native_dir="${apk_path%/base.apk}/lib/x86_64"
for name in libopencode_android_proot.so libopencode_android_proot_loader.so \
    libopencode_android_proot_loader32.so; do
  adb_bounded -s "$serial" shell run-as "$package" test -f "$native_dir/$name" >/dev/null 2>&1 ||
    die "The installed APK is missing $native_dir/$name"
done

shipped="$result_dir/loader32-16k-shipped.so"
if ! adb_bounded -s "$serial" exec-out run-as "$package" \
    cat "$native_dir/libopencode_android_proot_loader32.so" > "$shipped"; then
  die 'Unable to read the shipped x86 32-bit loader from the installed APK'
fi
python3 "$script_dir/check_play_loader32_x86.py" --shipped "$shipped" ||
  die 'The shipped x86 32-bit loader is invalid'

adb_bounded -s "$serial" shell run-as "$package" mkdir -p "$base/root" "$base/tmp" ||
  die 'Unable to prepare the research temporary directory'
adb_bounded -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/loader32\"'" < "$candidate" ||
  die 'Unable to upload the loader candidate'
adb_bounded -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/guest32\"'" < "$guest" ||
  die 'Unable to upload the x86 guest fixture'
printf '%s\n' 'exec "$@"' |
  adb_bounded -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/exec.sh\"'" ||
  die 'Unable to create the research exec wrapper'

# PRoot resolves /probe32 under its -r root, so the direct-execution guest must
# also exist at $base/root/probe32. Copy the verified upload inside the app UID
# only after the generated root and source have been checked.
guest_prereq="$base/root/probe32"
case "$guest_prereq" in
  "$base"/root/probe32) ;;
  *) die "Unexpected PRoot guest destination: ${guest_prereq:-<empty>}" ;;
esac
adb_bounded -s "$serial" shell run-as "$package" test -f "$base/guest32" >/dev/null 2>&1 ||
  die 'The uploaded x86 guest fixture is missing'
adb_bounded -s "$serial" shell run-as "$package" cp "$base/guest32" "$guest_prereq" ||
  die 'Unable to stage the x86 guest fixture for PRoot'
adb_bounded -s "$serial" shell run-as "$package" test -f "$guest_prereq" >/dev/null 2>&1 ||
  die 'The x86 guest fixture was not staged for PRoot'
adb_bounded -s "$serial" shell run-as "$package" chmod 700 \
  "$base/loader32" "$base/guest32" "$base/exec.sh" "$guest_prereq" ||
  die 'Unable to make the research inputs executable'

run_prereq() {
  local output status
  if output="$(adb_exec_bounded -s "$serial" shell run-as "$package" "$base/guest32" 2>&1)"; then
    status=0
  else
    status=$?
  fi
  output="$(printf '%s' "$output" | tr -d '\r')"
  printf '%s\n' "$output" | tee "$result_dir/loader32-16k-prereq.txt"
  if [ "$status" -ne 0 ]; then
    printf 'The 32-bit x86 execution prerequisite failed with status %s\n' "$status" >&2
    return 1
  fi
  if ! printf '%s\n' "$output" | grep -Fxq "$sentinel"; then
    printf 'The 32-bit x86 execution prerequisite did not print the exact sentinel\n' >&2
    return 1
  fi
}

# Prove the app UID can execute a static 32-bit x86 ELF on this exact 16 KB
# host before asking PRoot to run either loader. A non-empty abilist32 is not
# sufficient evidence by itself.
if ! run_prereq; then
  die 'The 32-bit x86 execution prerequisite failed; no loader comparison was attempted'
fi

{
  printf 'serial=%s\n' "$serial"
  printf 'abi=%s\n' "$abi"
  printf 'uname=%s\n' "$uname_m"
  printf 'abilist=%s\n' "$abilist"
  printf 'abilist32=%s\n' "$abilist32"
  printf 'kernel_page_size=%s\n' "$page_size"
  printf 'apk=%s\n' "$apk_path"
  printf 'native_dir=%s\n' "$native_dir"
  printf 'candidate=%s\n' "$candidate"
  printf 'guest=%s\n' "$guest"
} > "$result_dir/loader32-16k-research.txt"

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
  printf '%s\n' "$output" | tee "$result_dir/loader32-16k-$label.txt"
  if [ "$status" -ne 0 ]; then
    printf 'The %s x86 32-bit loader/guest run failed with status %s\n' "$label" "$status" >&2
    return 1
  fi
  if ! printf '%s\n' "$output" | grep -Fxq "$sentinel"; then
    printf 'The %s x86 32-bit loader/guest did not print the exact sentinel\n' "$label" >&2
    return 1
  fi
}

status=0
run_loader shipped "$native_dir/libopencode_android_proot_loader32.so" || status=1
run_loader candidate "$base/loader32" || status=1
if [ "$status" -ne 0 ]; then
  die 'x86_64 16 KB 32-bit PRoot loader comparison failed'
fi
printf '%s\n' 'x86_64 16 KB 32-bit PRoot loader comparison passed'
