#!/usr/bin/env bash
# Run only on a disposable CI emulator. Installs test APKs and changes network settings.
#
# Device selection is fail closed:
# - ANDROID_SERIAL, exported by the parent wrapper after it selected and
#   validated the disposable emulator, is authoritative. It is never replaced
#   by a device rediscovered from `adb devices`, so a stale/disconnected serial
#   fails instead of drifting to another attached emulator or a physical device.
# - Without ANDROID_SERIAL, exactly one attached emulator-NNNN is selected from
#   a single `adb devices` snapshot.
# Every post-selection adb call, including every mutation, is pinned with `-s`.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/play_require_fresh_package.sh
source "$script_dir/play_require_fresh_package.sh"

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

app_package=com.yugahashimoto.andcode.play
test_package="$app_package.test"
result_dir="${RUNNER_TEMP:-build}"
started_file="${PLAY_OFFLINE_STARTED_FILE:-}"

serial="${ANDROID_SERIAL:-}"
if [ -n "$serial" ]; then
  # The wrapper already chose the only acceptable target. Do not consult
  # `adb devices` here: after a disconnect it could return a different emulator.
  [[ "$serial" =~ ^emulator-[0-9]{4}$ ]] ||
    die "A disposable Android emulator is required (serial must match emulator-NNNN, got: ${serial:-<empty>})"
else
  # Discover the emulator exactly once, then pin every later adb call to it.
  # Other attached devices are ignored, so a disconnect fails the command
  # instead of falling back to a physical device.
  if ! devices="$(adb devices 2>/dev/null | tr -d '\r')"; then
    die 'Unable to list Android devices'
  fi
  serial=''
  emulator_count=0
  while IFS=$' \t' read -r candidate state _; do
    [ "${state:-}" = device ] || continue
    case "$candidate" in
      emulator-*) ;;
      *) continue ;;
    esac
    if [[ ! "$candidate" =~ ^emulator-[0-9]{4}$ ]]; then
      die "A disposable Android emulator is required (serial must match emulator-NNNN, got: ${candidate:-<empty>})"
    fi
    emulator_count=$((emulator_count + 1))
    serial="$candidate"
  done <<< "$devices"
  case "$emulator_count" in
    0) die 'A disposable Android emulator is required' ;;
    1) ;;
    *) die "Exactly one disposable Android emulator is required (found $emulator_count)" ;;
  esac
fi

adb_pinned() {
  adb -s "$serial" "$@"
}

# A serial-shaped target is not enough: confirm emulator identity through the
# same pinned serial before any device-changing command.
if ! qemu="$(adb_pinned shell getprop ro.kernel.qemu | tr -d '\r')"; then
  die "Unable to read ro.kernel.qemu from $serial"
fi
[ "$qemu" = 1 ] ||
  die "The target $serial is not an Android emulator (ro.kernel.qemu=${qemu:-<empty>})"

mkdir -p "$result_dir"

# Refuse to replace a package that is already present. A reused emulator must
# not lose an existing app/data pair, and the fresh installs below omit -r; this
# runner never uninstalls or clears app data.
for package in "$app_package" "$test_package"; do
  play_require_fresh_package "$package" "$serial" adb_pinned
done

collect_logcat() {
  adb_pinned logcat -d > "$result_dir/play-offline-logcat.txt" 2>&1 || true
  adb_pinned exec-out run-as "$app_package" cat cache/play-offline-opencode-failure.log > "$result_dir/play-offline-opencode.log" 2>/dev/null || true
}
trap collect_logcat EXIT

adb_pinned shell getconf PAGE_SIZE | tr -d '\r' | grep -Fx 16384
# Record whether this image can exercise the separately packaged 32-bit PRoot loader.
adb_pinned shell 'printf "32-bit ABI list: %s\n" "$(getprop ro.product.cpu.abilist32)"' | tr -d '\r'

# Every preflight check above has passed. The next command is the first device
# mutation, so publish the wrapper handshake immediately before it. Preflight
# rejection must leave the marker absent; a marker failure must abort before
# the device is touched.
if [ -n "$started_file" ]; then
  : > "$started_file" ||
    die "Unable to create the offline-start marker: $started_file"
fi
adb_pinned install --no-streaming app/build/outputs/apk/play/debug/app-play-debug.apk
adb_pinned install --no-streaming app/build/outputs/apk/androidTest/play/debug/app-play-debug-androidTest.apk
adb_pinned logcat -c
adb_pinned shell cmd connectivity airplane-mode enable
# Some emulator images do not publish telephony at all. Only skip the cellular
# switch if the service list positively shows connectivity but no phone service.
if ! services="$(adb_pinned shell cmd -l | tr -d '\r')" ||
  ! grep -Eq '^[[:space:]]*connectivity[[:space:]]*$' <<< "$services"; then
  die 'Unable to enumerate Android connectivity services.'
fi
has_phone=0
if grep -Eq '^[[:space:]]*phone[[:space:]]*$' <<< "$services"; then
  has_phone=1
else
  printf '%s\n' 'No phone service on this image; verifying connectivity directly.'
fi
disable_network_radios() {
  adb_pinned shell svc wifi disable
  if [ "$has_phone" -eq 1 ]; then
    adb_pinned shell svc data disable
  fi
}
disable_network_radios
stable=0
for attempt in $(seq 1 60); do
  if ! connectivity="$(adb_pinned shell dumpsys connectivity | tr -d '\r')"; then
    die 'Unable to verify Android connectivity state.'
  fi
  if grep -Eq '^[[:space:]]*Active default network: none[[:space:]]*$' <<< "$connectivity"; then
    stable=$((stable + 1))
  else
    stable=0
    disable_network_radios
  fi
  if [ "$stable" -ge 10 ]; then break; fi
  sleep 1
done
if [ "$stable" -lt 10 ]; then echo 'No stable offline state' >&2; exit 1; fi
adb_pinned shell am instrument -w -e class com.yugahashimoto.andcode.runtime.local.PlayOfflineInstallInstrumentedTest,com.yugahashimoto.andcode.runtime.local.PlayBundledAssetsInstrumentedTest,com.yugahashimoto.andcode.runtime.local.SafWorkspaceImporterInstrumentedTest,com.yugahashimoto.andcode.feature.report.AiContentReportDialogInstrumentedTest com.yugahashimoto.andcode.play.test/androidx.test.runner.AndroidJUnitRunner | tee "$result_dir/play-offline-instrumentation.txt"
# Includes Play-only storage and TLS identity tests. Do not accept a partially run suite.
if ! tr -d '\r' < "$result_dir/play-offline-instrumentation.txt" | grep -Fx 'OK (13 tests)' >/dev/null; then
  die 'Expected all 13 Play offline instrumentation tests to pass.'
fi
