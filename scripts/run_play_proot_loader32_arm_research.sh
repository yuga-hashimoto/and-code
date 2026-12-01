#!/usr/bin/env bash
# Research only, on a disposable 4 KB arm64 emulator that supports AArch32.
# The source-pinned 16 KB candidate is never installed into the Play artifact.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/.." && pwd)"
package=com.yugahashimoto.andcode.play
sentinel=andcode-loader32-arm-ok
result_dir="${RUNNER_TEMP:-$repo_root/build}"
candidate="${PLAY_LOADER32_ARM_CANDIDATE:-$repo_root/build/play-loader32-research/arm64-v8a/libopencode_android_proot_loader32.so}"
guest="${PLAY_LOADER32_ARM_GUEST:-$repo_root/build/play-loader32-research/guest32-arm}"
apk="${PLAY_LOADER32_ARM_APK:-$repo_root/app/build/outputs/apk/play/debug/app-play-debug.apk}"
base=''
emulator_validated=0

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

mkdir -p "$result_dir"
cleanup() {
  # Refusals before a disposable emulator is validated must not touch adb again.
  [ "$emulator_validated" -eq 1 ] || return 0
  adb -s "$serial" logcat -d > "$result_dir/loader32-arm-research-logcat.txt" 2>&1 || true
  if [ -n "$base" ]; then
    adb -s "$serial" shell run-as "$package" rm -r "$base" >/dev/null 2>&1 || true
  fi
}

[ -f "$candidate" ] || die "The ARM32 loader candidate is missing: $candidate"
[ -f "$guest" ] || die "The ARM32 guest fixture is missing: $guest"
[ -f "$apk" ] || die "The Play debug APK is missing: $apk"
python3 "$script_dir/check_play_arm32_probe.py" --candidate "$candidate" --guest "$guest"

# Discover the serial exactly once, then pin every later call to it. If the
# emulator disconnects, adb must fail rather than silently target whatever
# device (for example a physical phone) happens to be connected next.
serial="$(adb get-serialno | tr -d '\r')"
case "$serial" in
  emulator-*) ;;
  *) die 'A disposable Android emulator is required' ;;
esac

abi="$(adb -s "$serial" shell getprop ro.product.cpu.abi | tr -d '\r')"
[ "$abi" = arm64-v8a ] || die "An arm64-v8a emulator is required (got: ${abi:-unknown})"
uname_m="$(adb -s "$serial" shell uname -m | tr -d '\r')"
[ "$uname_m" = aarch64 ] || die "An aarch64 kernel is required (got: ${uname_m:-unknown})"
abilist32="$(adb -s "$serial" shell getprop ro.product.cpu.abilist32 | tr -d '\r')"
printf '%s' "$abilist32" | grep -Eq '(^|,)armeabi-v7a(,|$)' ||
  die "AArch32 (armeabi-v7a) is unavailable: ${abilist32:-<empty>}"
page_size="$(adb -s "$serial" shell 'awk "/KernelPageSize/ {print \$2; exit}" /proc/self/smaps' | tr -d '\r')"
[ "$page_size" = 4 ] || die "A 4 KB emulator is required (got: ${page_size:-unknown})"

# Only a fully validated disposable emulator may reach logcat or mutating adb calls.
emulator_validated=1
trap cleanup EXIT

adb -s "$serial" install -r "$apk" >/dev/null

appdir="$(adb -s "$serial" shell run-as "$package" pwd | tr -d '\r')"
case "$appdir" in
  "/data/user/0/$package"|"/data/data/$package") ;;
  *) die "Unexpected app directory: ${appdir:-<empty>}" ;;
esac
relative="$(adb -s "$serial" shell run-as "$package" mktemp -d cache/loader32-arm-proof.XXXXXX | tr -d '\r')"
[[ "$relative" =~ ^cache/loader32-arm-proof\.[A-Za-z0-9]{6}$ ]] ||
  die "Unexpected temporary directory: ${relative:-<empty>}"
base="$appdir/$relative"

if ! apk_path="$(adb -s "$serial" shell pm path "$package" | tr -d '\r' |
    awk -F: '$1 == "package" && $2 ~ /\/base\.apk$/ { print $2; exit }')"; then
  die 'Unable to query the installed APK path'
fi
apk_path_pattern='^/data/app/([A-Za-z0-9_~=][A-Za-z0-9._~=-]*/)+base\.apk$'
if [[ ! "$apk_path" =~ $apk_path_pattern ]]; then
  die "Unexpected installed APK path: ${apk_path:-<empty>}"
fi
lib_root="${apk_path%/base.apk}/lib"
if ! lib_entries="$(adb -s "$serial" shell run-as "$package" ls "$lib_root" 2>/dev/null | tr -d '\r')"; then
  die "Unable to list the native library directory: $lib_root"
fi

native_dir=''
while IFS= read -r entry; do
  [ -n "$entry" ] || continue
  [[ "$entry" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]] ||
    die "Unexpected native library directory name: $entry"
  directory="$lib_root/$entry"
  if adb -s "$serial" shell run-as "$package" test -f "$directory/libopencode_android_proot.so" >/dev/null 2>&1 &&
     adb -s "$serial" shell run-as "$package" test -f "$directory/libopencode_android_proot_loader.so" >/dev/null 2>&1 &&
     adb -s "$serial" shell run-as "$package" test -f "$directory/libopencode_android_proot_loader32.so" >/dev/null 2>&1; then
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
if ! adb -s "$serial" exec-out run-as "$package" cat "$native_dir/libopencode_android_proot_loader32.so" > "$shipped"; then
  die 'Unable to read the shipped ARM32 loader from the installed APK'
fi
python3 "$script_dir/check_play_arm32_probe.py" --shipped "$shipped"

{
  printf 'serial=%s\n' "$serial"
  printf 'abi=%s\n' "$abi"
  printf 'uname=%s\n' "$uname_m"
  printf 'abilist32=%s\n' "$abilist32"
  printf 'kernel_page_size=%s\n' "$page_size"
  printf 'apk=%s\n' "$apk_path"
  printf 'native_dir=%s\n' "$native_dir"
  printf 'candidate=%s\n' "$candidate"
  printf 'guest=%s\n' "$guest"
} > "$result_dir/loader32-arm-research.txt"

adb -s "$serial" shell run-as "$package" mkdir -p "$base/root" "$base/tmp"
adb -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/loader32\"'" < "$candidate"
adb -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/root/probe32\"'" < "$guest"
printf '%s\n' 'exec "$@"' |
  adb -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/exec.sh\"'"
adb -s "$serial" shell run-as "$package" chmod 700 "$base/loader32" "$base/root/probe32" "$base/exec.sh"

run_loader() {
  local label="$1"
  local loader="$2"
  local output
  if ! output="$(adb -s "$serial" shell run-as "$package" env \
      "LD_LIBRARY_PATH=$native_dir" \
      "PROOT_LOADER=$native_dir/libopencode_android_proot_loader.so" \
      "PROOT_LOADER_32=$loader" "PROOT_TMP_DIR=$base/tmp" \
      /system/bin/sh "$base/exec.sh" "$native_dir/libopencode_android_proot.so" \
      --kill-on-exit --link2symlink -0 -r "$base/root" -b /dev -b /proc -w / /probe32 2>&1)"; then
    printf '%s\n' "$output" | tr -d '\r' | tee "$result_dir/loader32-arm-$label.txt" >&2
    printf 'The %s ARM32 loader/guest run failed\n' "$label" >&2
    return 1
  fi
  output="$(printf '%s' "$output" | tr -d '\r')"
  printf '%s\n' "$output" | tee "$result_dir/loader32-arm-$label.txt"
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
