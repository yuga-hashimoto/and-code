#!/usr/bin/env bash
# Research only, on a disposable 4 KB x86_64 emulator. Installs a debug APK.
set -euo pipefail
serial="$(adb get-serialno)"
case "$serial" in emulator-*) ;; *) echo 'A disposable Android emulator is required' >&2; exit 1 ;; esac
[ "$(adb shell 'awk "/KernelPageSize/ {print \$2; exit}" /proc/self/smaps' | tr -d '\r')" = 4 ] || { echo 'A 4 KB emulator is required' >&2; exit 1; }
adb shell getprop ro.product.cpu.abilist32 | tr -d '\r' | grep -Eq '(^|,)x86(,|$)' || { echo 'x86 32-bit ABI is required' >&2; exit 1; }
package=com.yugahashimoto.andcode.play
candidate="${PLAY_LOADER32_CANDIDATE:-build/play-loader32-research/x86_64/libopencode_android_proot_loader32.so}"
guest="${PLAY_LOADER32_GUEST:-build/play-loader32-research/guest32}"
adb install -r app/build/outputs/apk/play/debug/app-play-debug.apk
appdir="$(adb shell run-as "$package" pwd | tr -d '\r')"
case "$appdir" in /data/user/0/com.yugahashimoto.andcode.play|/data/data/com.yugahashimoto.andcode.play) ;; *) echo 'Unexpected app directory' >&2; exit 1 ;; esac
relative="$(adb shell run-as "$package" mktemp -d cache/loader32-proof.XXXXXX | tr -d '\r')"
[[ "$relative" =~ ^cache/loader32-proof\.[A-Za-z0-9]{6}$ ]] || { echo 'Unexpected temporary directory' >&2; exit 1; }
base="$appdir/$relative"
cleanup() {
  adb logcat -d > "${RUNNER_TEMP:-build}/loader32-research-logcat.txt" 2>&1 || true
  adb shell run-as "$package" rm -r "$base" >/dev/null 2>&1 || true
}
trap cleanup EXIT
adb shell run-as "$package" mkdir -p "$base/root" "$base/tmp"
adb shell "run-as '$package' sh -c 'cat > \"$base/loader32\"'" < "$candidate"
adb shell "run-as '$package' sh -c 'cat > \"$base/root/probe32\"'" < "$guest"
printf '%s\n' 'exec "$@"' | adb shell "run-as '$package' sh -c 'cat > \"$base/exec.sh\"'"
adb shell run-as "$package" chmod 700 "$base/loader32" "$base/root/probe32"
apk_path="$(adb shell pm path "$package" | tr -d '\r')"
case "$apk_path" in package:*/base.apk) ;; *) echo 'Unexpected installed APK path' >&2; exit 1 ;; esac
native_dir="${apk_path#package:}"
native_dir="${native_dir%/base.apk}/lib/x86_64"
for loader in "$native_dir/libopencode_android_proot_loader32.so" "$base/loader32"; do
  output="$(adb shell run-as "$package" env \
    "LD_LIBRARY_PATH=$native_dir" \
    "PROOT_LOADER=$native_dir/libopencode_android_proot_loader.so" \
    "PROOT_LOADER_32=$loader" "PROOT_TMP_DIR=$base/tmp" \
    /system/bin/sh "$base/exec.sh" "$native_dir/libopencode_android_proot.so" --kill-on-exit --link2symlink -0 \
    -r "$base/root" -b /dev -b /proc -w / /probe32 | tr -d '\r')"
  printf '%s\n' "$output"
  printf '%s\n' "$output" | grep -Fx 'andcode-loader32-ok'
done
