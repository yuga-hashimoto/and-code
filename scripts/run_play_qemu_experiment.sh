#!/usr/bin/env bash
# CI diagnostic only: shell-UID QEMU is not an app implementation or a passing offline test.
set -euo pipefail
# Discover the serial exactly once, then pin every later adb call to it. If the
# emulator disconnects, adb must fail instead of silently targeting another
# connected device (for example a physical phone).
if ! serial="$(adb get-serialno 2>/dev/null | tr -d '\r')"; then
  echo 'Unable to discover a disposable Android emulator serial' >&2
  exit 1
fi
if [[ ! "$serial" =~ ^emulator-[0-9]{4}$ ]]; then
  printf 'A disposable Android emulator is required (serial must match emulator-NNNN, got: %s)\n' \
    "${serial:-<empty>}" >&2
  exit 1
fi
export ANDROID_SERIAL="$serial"
# A serial-shaped target is not enough: confirm emulator identity through the
# same pinned serial. This is a read-only check before any device mutation.
if ! qemu="$(adb -s "$serial" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r')"; then
  printf 'Unable to read ro.kernel.qemu from %s\n' "$serial" >&2
  exit 1
fi
if [ "$qemu" != 1 ]; then
  printf 'The target %s is not an Android emulator (ro.kernel.qemu=%s)\n' \
    "$serial" "${qemu:-<empty>}" >&2
  exit 1
fi
payload="${PLAY_QEMU_EXPERIMENT_PAYLOAD:-build/play-qemu-experiment-x86}"
result_dir="${RUNNER_TEMP:-build}"
# Only a path mktemp itself could have produced is allowed into a remote shell.
# Validate before installing cleanup: an unexpected value must not trigger
# rm -rf, pkill, or any other mutation against an unverified path.
if ! base="$(adb -s "$serial" shell mktemp -d /data/local/tmp/andcode-qemu-ci.XXXXXX 2>/dev/null | tr -d '\r')"; then
  echo 'Unable to create experiment directory' >&2
  exit 1
fi
if [[ ! "$base" =~ ^/data/local/tmp/andcode-qemu-ci\.[A-Za-z0-9]{6}$ ]]; then
  echo 'Unable to create experiment directory' >&2
  exit 1
fi
port=41997
mkdir -p "$result_dir"
# Local `adb shell` transport jobs captured with $!. These are never device
# PIDs and are the only processes this script may kill directly.
server_adb_pid=''
# Stop only processes whose command line is anchored to this run's unique,
# validated base path. A PID read from the device is not an identity: it can be
# 0/1 for the remote shell, or a recycled PID now owned by an unrelated process.
# If the base path is not verifiable, refuse to signal anything rather than
# falling back to a PID.
stop_diagnostic_processes() {
  if [[ ! "$base" =~ ^/data/local/tmp/andcode-qemu-ci\.[A-Za-z0-9]{6}$ ]]; then
    printf 'Refusing to stop diagnostic processes for unverified base path: %s\n' \
      "${base:-<empty>}" >&2
    return 1
  fi
  # adb disconnects do not reliably kill PRoot's child. Match only paths under
  # this run's unique directory. The validated base contains exactly one regex
  # metacharacter (the dot before the random suffix), so make that dot literal;
  # otherwise a path such as andcode-qemu-ciXABC123 would match too. Require an
  # argument boundary before the base path so a longer path that merely contains
  # this run's directory as a suffix cannot match, and after the executable name
  # so qemu-x86_64-other does not match either. `[/]` keeps pkill from matching
  # its own command line. There is deliberately no numeric-PID fallback: a failed
  # or empty match leaves unrelated processes untouched.
  local pattern_base="${base//./[.]}"
  local path_boundary='(^|[[:space:]])'
  local name_boundary='([[:space:]]|$)'
  adb -s "$serial" shell "pkill -9 -f '${path_boundary}${pattern_base}[/]qemu-x86_64${name_boundary}' || true" 2>/dev/null || true
  adb -s "$serial" shell "pkill -9 -f '${path_boundary}${pattern_base}[/]proot-server[.]sh${name_boundary}' || true" 2>/dev/null || true
}
cleanup() {
  adb -s "$serial" logcat -d > "$result_dir/qemu-experiment-logcat.txt" 2>&1 || true
  stop_diagnostic_processes || true
  if [ -n "$server_adb_pid" ]; then kill "$server_adb_pid" 2>/dev/null || true; wait "$server_adb_pid" 2>/dev/null || true; fi
  adb -s "$serial" shell rm -rf "$base" 2>/dev/null || true
}
trap cleanup EXIT
adb -s "$serial" shell mkdir -p "$base/rootfs" "$base/home"
adb -s "$serial" push "$payload/." "$base/" > /dev/null
adb -s "$serial" push build/generated/play-runtime-assets/play-runtime/x86_64/alpine.tgz "$base/alpine.tgz" > /dev/null
adb -s "$serial" push build/generated/play-runtime-assets/play-runtime/x86_64/opencode.tgz "$base/opencode.tgz" > /dev/null
adb -s "$serial" push build/generated/play-apk-cache-assets/play-runtime/x86_64/apk-cache.tgz "$base/apk-cache.tgz" > /dev/null
adb -s "$serial" shell "chmod 755 '$base/qemu-x86_64'; tar -xzf '$base/alpine.tgz' -C '$base/rootfs'; tar -xzf '$base/opencode.tgz' -C '$base/rootfs'; chmod 755 '$base/rootfs/opencode'; mkdir -p '$base/rootfs/var/cache/apk' '$base/tmp'; tar -xzf '$base/apk-cache.tgz' -C '$base/rootfs/var/cache/apk'"
for probe_port in 41996 41997; do
  if adb -s "$serial" shell "nc -z -w 1 127.0.0.1 '$probe_port'" >/dev/null 2>&1; then
    echo "Diagnostic port $probe_port is already occupied" >&2
    exit 1
  fi
done
cat > "$result_dir/qemu-experiment-install.sh" <<'DEVICE_SCRIPT'
#!/system/bin/sh
set -eu
base=$1
apk_path=$(pm path com.yugahashimoto.andcode.play)
apk_path=${apk_path#package:}
native_dir=${apk_path%/base.apk}/lib/$(getprop ro.product.cpu.abi | sed 's/arm64-v8a/arm64/')
export PROOT_FORCE_FOREIGN_BINARY=1 LD_LIBRARY_PATH="$native_dir:$base/lib" PROOT_LOADER="$native_dir/libopencode_android_proot_loader.so" PROOT_LOADER_32="$native_dir/libopencode_android_proot_loader32.so" PROOT_TMP_DIR="$base/tmp"
"$native_dir/libopencode_android_proot.so" --kill-on-exit --link2symlink -0 -q "$base/qemu-x86_64" -r "$base/rootfs" -b /dev -b /proc -b /sys -w /root /bin/sh -lc '/sbin/apk --no-network --cache-dir /var/cache/apk add bash git curl wget jq openssh-client ripgrep ca-certificates libstdc++ android-tools python3 py3-pillow'
DEVICE_SCRIPT
cat > "$result_dir/qemu-experiment-native-probe.sh" <<'DEVICE_SCRIPT'
#!/system/bin/sh
set -eu
base=$1
apk_path=$(pm path com.yugahashimoto.andcode.play)
apk_path=${apk_path#package:}
native_dir=${apk_path%/base.apk}/lib/$(getprop ro.product.cpu.abi | sed 's/arm64-v8a/arm64/')
export LD_LIBRARY_PATH="$native_dir" PROOT_LOADER="$native_dir/libopencode_android_proot_loader.so" PROOT_LOADER_32="$native_dir/libopencode_android_proot_loader32.so" PROOT_TMP_DIR="$base/tmp"
"$native_dir/libopencode_android_proot.so" -v 9 --kill-on-exit --link2symlink -0 -r "$base/rootfs" -b /dev -b /proc -b /sys -w /root /bin/busybox echo native-proot-ok
DEVICE_SCRIPT
adb -s "$serial" push "$result_dir/qemu-experiment-native-probe.sh" "$base/native-probe.sh" > /dev/null
adb -s "$serial" shell sh "$base/native-probe.sh" "$base" > "$result_dir/qemu-experiment-native-probe.txt" 2>&1 || true
adb -s "$serial" shell "export LD_LIBRARY_PATH='$base/lib'; '$base/qemu-x86_64' -U LD_LIBRARY_PATH -E HOME='$base/home' -E BUN_JSC_useJIT=false -L '$base/rootfs' '$base/rootfs/opencode' --version" > "$result_dir/qemu-experiment-version.txt" 2>&1 || true
adb -s "$serial" push "$result_dir/qemu-experiment-install.sh" "$base/install.sh" > /dev/null
adb -s "$serial" shell sh "$base/install.sh" "$base" > "$result_dir/qemu-experiment-install.txt" 2>&1
grep -q '^OK:' "$result_dir/qemu-experiment-install.txt"
adb -s "$serial" shell "export LD_LIBRARY_PATH='$base/lib'; '$base/qemu-x86_64' -U LD_LIBRARY_PATH -E HOME='$base/home' -E BUN_JSC_useJIT=false -L '$base/rootfs' '$base/rootfs/opencode' --version" > "$result_dir/qemu-experiment-version.txt" 2>&1
grep -Fx '1.19.6' "$result_dir/qemu-experiment-version.txt"
adb -s "$serial" shell "export LD_LIBRARY_PATH='$base/lib'; exec '$base/qemu-x86_64' -U LD_LIBRARY_PATH -E HOME='$base/home' -E BUN_JSC_useJIT=false -E MIMALLOC_PURGE_HOLES=0 -E MIMALLOC_PURGE_DELAY=-1 -E BUN_JSC_useConcurrentGC=false -E BUN_JSC_useConcurrentJIT=false -E OPENCODE_SERVER_PASSWORD=synthetic-test-only -L '$base/rootfs' '$base/rootfs/opencode' serve --hostname 127.0.0.1 --port '$port'" > "$result_dir/qemu-experiment-server.txt" 2>&1 &
server_adb_pid=$!
response=''
for attempt in $(seq 1 60); do
  response="$(adb -s "$serial" shell "printf 'GET /global/health HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\nAuthorization: Basic b3BlbmNvZGU6c3ludGhldGljLXRlc3Qtb25seQ==\\r\\n\\r\\n' | timeout 2 nc 127.0.0.1 '$port'" 2>/dev/null || true)"
  if printf '%s' "$response" | grep -q '200 OK'; then break; fi
  if ! kill -0 "$server_adb_pid" 2>/dev/null; then break; fi
  sleep 1
done
printf '%s\n' "$response" > "$result_dir/qemu-experiment-health.txt"
if ! printf '%s' "$response" | grep -q '200 OK'; then echo 'QEMU server health probe failed' >&2; exit 1; fi
for attempt in $(seq 1 12); do
  sleep 5
  probe="$(adb -s "$serial" shell "printf 'GET /global/health HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\nAuthorization: Basic b3BlbmNvZGU6c3ludGhldGljLXRlc3Qtb25seQ==\\r\\n\\r\\n' | timeout 2 nc 127.0.0.1 '$port'" 2>/dev/null || true)"
  if ! printf '%s' "$probe" | grep -q '200 OK'; then echo "QEMU health probe $attempt failed" >&2; exit 1; fi
  if ! kill -0 "$server_adb_pid" 2>/dev/null; then echo "QEMU server exited on probe $attempt" >&2; exit 1; fi
done
printf '%s\n' 'QEMU research server answered repeated health probes over 60 seconds.'
# Also test the app's PRoot + QEMU composition. The direct-QEMU result above does not
# establish that the ptrace layer can sustain requests on a same-architecture guest.
stop_diagnostic_processes || true
kill "$server_adb_pid" 2>/dev/null || true
wait "$server_adb_pid" 2>/dev/null || true
server_adb_pid=''
cat > "$result_dir/qemu-proot-server.sh" <<'DEVICE_SCRIPT'
#!/system/bin/sh
set -eu
base=$1
apk_path=$(pm path com.yugahashimoto.andcode.play)
apk_path=${apk_path#package:}
native_dir=${apk_path%/base.apk}/lib/$(getprop ro.product.cpu.abi | sed 's/arm64-v8a/arm64/')
mkdir -p "$base/workspace" "$base/rootfs/root/.config/opencode"
touch "$base/rootfs/root/.config/opencode/and-code-context.md" "$base/rootfs/root/.config/opencode/and-code-system-prompt.md"
export LD_LIBRARY_PATH="$native_dir:$base/lib" PROOT_LOADER="$native_dir/libopencode_android_proot_loader.so" PROOT_LOADER_32="$native_dir/libopencode_android_proot_loader32.so" PROOT_TMP_DIR="$base/tmp" PROOT_FORCE_FOREIGN_BINARY=1
export HOME=/root USER=root LOGNAME=root SHELL=/bin/bash PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin TMPDIR=/tmp
export XDG_CONFIG_HOME=/root/.config XDG_CACHE_HOME=/root/.cache XDG_DATA_HOME=/root/.local/share XDG_STATE_HOME=/root/.local/state OPENCODE_CONFIG_DIR=/root/.config/opencode
export OPENCODE_CONFIG_CONTENT='{"instructions":["/root/.config/opencode/and-code-context.md","/root/.config/opencode/and-code-system-prompt.md"]}'
export BUN_JSC_useJIT=false BUN_JSC_useConcurrentGC=false BUN_JSC_useConcurrentJIT=false MIMALLOC_PURGE_HOLES=0 MIMALLOC_PURGE_DELAY=-1 OPENCODE_SERVER_PASSWORD=synthetic-test-only
exec "$native_dir/libopencode_android_proot.so" --kill-on-exit --link2symlink -0 -q "$base/qemu-x86_64" -b /apex -r "$base/rootfs" -b /dev -b /proc -b /sys -b /system -b "$base/workspace:/workspace" -w /workspace /opencode serve --hostname 127.0.0.1 --port 41996
DEVICE_SCRIPT
adb -s "$serial" push "$result_dir/qemu-proot-server.sh" "$base/proot-server.sh" > /dev/null
adb -s "$serial" shell "exec sh '$base/proot-server.sh' '$base'" > "$result_dir/qemu-proot-server.txt" 2>&1 &
server_adb_pid=$!
response=''
for attempt in $(seq 1 90); do
  # LocalRuntimeProcessLauncher opens and immediately closes a TCP connection before
  # making the first HTTP request. Exercise that sequence in the shell probe too.
  adb -s "$serial" shell 'nc -z -w 1 127.0.0.1 41996' >/dev/null 2>&1 || true
  response="$(adb -s "$serial" shell "printf 'GET /global/health HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\nAuthorization: Basic b3BlbmNvZGU6c3ludGhldGljLXRlc3Qtb25seQ==\\r\\n\\r\\n' | timeout 3 nc 127.0.0.1 41996" 2>/dev/null || true)"
  if printf '%s' "$response" | grep -q '200 OK'; then break; fi
  if ! kill -0 "$server_adb_pid" 2>/dev/null; then break; fi
  sleep 1
done
printf '%s\n' "$response" > "$result_dir/qemu-proot-health.txt"
if ! printf '%s' "$response" | grep -q '200 OK'; then echo 'PRoot + QEMU server health probe failed' >&2; exit 1; fi
for attempt in $(seq 1 6); do
  sleep 5
  probe="$(adb -s "$serial" shell "printf 'GET /global/health HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\nAuthorization: Basic b3BlbmNvZGU6c3ludGhldGljLXRlc3Qtb25seQ==\\r\\n\\r\\n' | timeout 3 nc 127.0.0.1 41996" 2>/dev/null || true)"
  if ! printf '%s' "$probe" | grep -q '200 OK'; then echo "PRoot + QEMU health probe $attempt failed" >&2; exit 1; fi
  if ! kill -0 "$server_adb_pid" 2>/dev/null; then echo "PRoot + QEMU server exited on probe $attempt" >&2; exit 1; fi
done
printf '%s\n' 'PRoot + QEMU server answered repeated health probes over 30 seconds.'
