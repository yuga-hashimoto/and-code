#!/usr/bin/env bash
# Research only, on a disposable 4 KB x86_64 emulator. Installs a debug APK.
set -euo pipefail

package=com.yugahashimoto.andcode.play
candidate="${PLAY_LOADER32_CANDIDATE:-build/play-loader32-research/x86_64/libopencode_android_proot_loader32.so}"
guest="${PLAY_LOADER32_GUEST:-build/play-loader32-research/guest32}"
result_dir="${RUNNER_TEMP:-build}"
serial=''
base=''
emulator_validated=0

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

mkdir -p "$result_dir"
cleanup() {
  # Refusals before a disposable emulator is fully validated must not touch adb.
  [ "$emulator_validated" -eq 1 ] || return 0
  adb -s "$serial" logcat -d > "$result_dir/loader32-research-logcat.txt" 2>&1 || true
  if [ -n "$base" ]; then
    adb -s "$serial" shell run-as "$package" rm -r "$base" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

# Discover the serial exactly once, then pin every later call to it. If the
# emulator disconnects, adb must fail rather than silently target whatever
# device (for example a physical phone) happens to be connected next.
if ! serial="$(adb get-serialno 2>/dev/null | tr -d '\r')"; then
  die 'Unable to discover an Android emulator serial'
fi
[[ "$serial" =~ ^emulator-[0-9]{4}$ ]] ||
  die "A disposable Android emulator is required (serial must match emulator-NNNN, got: ${serial:-<empty>})"

read_prop() {
  local name="$1" value
  if ! value="$(adb -s "$serial" shell getprop "$name" | tr -d '\r')"; then
    die "Unable to read $name from $serial"
  fi
  printf '%s' "$value"
}

# A serial-shaped adb target is not enough: only an Android emulator may be
# mutated. The property is read through the same pinned serial.
qemu="$(read_prop ro.kernel.qemu)"
[ "$qemu" = 1 ] ||
  die "The target $serial is not an Android emulator (ro.kernel.qemu=${qemu:-<empty>})"

if ! page_size="$(adb -s "$serial" shell 'awk "/KernelPageSize/ {print \$2; exit}" /proc/self/smaps' |
    tr -d '\r')"; then
  die "Unable to read the kernel page size from $serial"
fi
[ "$page_size" = 4 ] || die "A 4 KB emulator is required (got: ${page_size:-unknown})"
abilist32="$(read_prop ro.product.cpu.abilist32)"
printf '%s' "$abilist32" | grep -Eq '(^|,)x86(,|$)' ||
  die "x86 32-bit ABI is required (got: ${abilist32:-<empty>})"

# Refuse to replace a package that is already present. In particular, a debug
# install must not clobber an app/data pair left on a reused emulator. A failed
# or ambiguous query must also fail closed so install is never reached.
if ! installed="$(adb -s "$serial" shell pm path "$package" | tr -d '\r')"; then
  die "Unable to query whether $package is already installed on $serial"
fi
if [ -n "$installed" ]; then
  die "Refusing to install: $package is already installed on $serial; existing app data is preserved"
fi

# Only a fully validated disposable emulator may reach logcat or mutating adb calls.
emulator_validated=1

# Fresh install only. -r is deliberately absent, and this runner never uninstalls.
adb -s "$serial" install app/build/outputs/apk/play/debug/app-play-debug.apk
appdir="$(adb -s "$serial" shell run-as "$package" pwd | tr -d '\r')"
case "$appdir" in
  /data/user/0/com.yugahashimoto.andcode.play|/data/data/com.yugahashimoto.andcode.play) ;;
  *) die 'Unexpected app directory' ;;
esac
relative="$(adb -s "$serial" shell run-as "$package" mktemp -d cache/loader32-proof.XXXXXX | tr -d '\r')"
[[ "$relative" =~ ^cache/loader32-proof\.[A-Za-z0-9]{6}$ ]] || die 'Unexpected temporary directory'
base="$appdir/$relative"

adb -s "$serial" shell run-as "$package" mkdir -p "$base/root" "$base/tmp"
adb -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/loader32\"'" < "$candidate"
adb -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/root/probe32\"'" < "$guest"
printf '%s\n' 'exec "$@"' |
  adb -s "$serial" shell "run-as '$package' sh -c 'cat > \"$base/exec.sh\"'"
adb -s "$serial" shell run-as "$package" chmod 700 "$base/loader32" "$base/root/probe32"
if ! apk_path="$(adb -s "$serial" shell pm path "$package" | tr -d '\r' |
    awk -F: '$1 == "package" && $2 ~ /\/base\.apk$/ { print $2; exit }')"; then
  die 'Unable to query the installed APK path'
fi
apk_path_pattern='^/data/app/([A-Za-z0-9_~=][A-Za-z0-9._~=-]*/)+base\.apk$'
if [[ ! "$apk_path" =~ $apk_path_pattern ]]; then
  die "Unexpected installed APK path: ${apk_path:-<empty>}"
fi
native_dir="${apk_path%/base.apk}/lib/x86_64"
for loader in "$native_dir/libopencode_android_proot_loader32.so" "$base/loader32"; do
  output="$(adb -s "$serial" shell run-as "$package" env \
    "LD_LIBRARY_PATH=$native_dir" \
    "PROOT_LOADER=$native_dir/libopencode_android_proot_loader.so" \
    "PROOT_LOADER_32=$loader" "PROOT_TMP_DIR=$base/tmp" \
    /system/bin/sh "$base/exec.sh" "$native_dir/libopencode_android_proot.so" --kill-on-exit --link2symlink -0 \
    -r "$base/root" -b /dev -b /proc -w / /probe32 | tr -d '\r')"
  printf '%s\n' "$output"
  printf '%s\n' "$output" | grep -Fx 'andcode-loader32-ok'
done
