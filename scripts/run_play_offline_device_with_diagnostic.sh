#!/usr/bin/env bash
# Run the offline device test and, only when it fails after reaching the first
# device mutation, the QEMU diagnostic on the same explicitly selected
# disposable emulator.
#
# The workflow selects the serial once; this wrapper never calls
# `adb get-serialno` or `adb devices`. Both children receive the original
# serial through ANDROID_SERIAL, so a disconnected emulator cannot make the
# diagnostic or cleanup drift to another attached device.
set -uo pipefail

usage() {
  printf 'Usage: %s --serial <emulator-serial>\n' "$0" >&2
}

die() {
  printf '%s\n' "$*" >&2
  exit 2
}

serial=''
while [ "$#" -gt 0 ]; do
  case "$1" in
    --serial)
      if [ "$#" -lt 2 ]; then
        printf 'Missing value for --serial\n' >&2
        usage
        exit 2
      fi
      serial="$2"
      shift 2
      ;;
    --serial=*)
      serial="${1#*=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf 'Unknown argument: %s\n' "$1" >&2
      usage
      exit 2
      ;;
  esac
done

if [ -z "$serial" ]; then
  printf 'A disposable Android emulator serial must be selected\n' >&2
  usage
  exit 2
fi
case "$serial" in
  emulator-[0-9][0-9][0-9][0-9]) ;;
  *)
    printf 'A disposable Android emulator is required (serial must match emulator-NNNN, got: %s)\n' "$serial" >&2
    exit 2
    ;;
esac

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
offline_runner="$script_dir/run_play_offline_device_tests.sh"
diagnostic_runner="$script_dir/run_play_qemu_experiment.sh"
payload="${PLAY_QEMU_EXPERIMENT_PAYLOAD:-build/play-qemu-experiment-x86}"

# Reserve a private directory and pass an absent marker path inside it. The
# marker must stay absent until the offline runner publishes it after all of
# its preflight checks, but a plain mktemp file has to be removed from a shared
# directory to achieve that. That gap lets another user replace the path with
# a symlink before the offline runner truncates it. mktemp -d creates a unique
# 0700 directory atomically; keeping it private for the wrapper's lifetime
# prevents other users from creating anything at the marker path.
if ! marker_dir="$(mktemp -d "${TMPDIR:-/tmp}/andcode-play-offline-started.XXXXXX")"; then
  die 'Unable to create a private marker directory for the offline runner'
fi
if ! chmod 0700 "$marker_dir"; then
  rmdir "$marker_dir" 2>/dev/null || true
  die 'Unable to secure the private marker directory for the offline runner'
fi
marker="$marker_dir/marker"

cleanup() {
  # Refuse to follow a marker directory replaced by a symlink. rm only unlinks
  # the marker itself, and rmdir refuses to remove a non-empty directory, so a
  # failed or interrupted run cannot truncate or recursively delete anything
  # outside the directory created above.
  if [ -n "${marker_dir:-}" ] && [ -d "$marker_dir" ] && [ ! -L "$marker_dir" ]; then
    rm -f -- "$marker" 2>/dev/null || true
    rmdir "$marker_dir" 2>/dev/null || true
  fi
}
trap cleanup EXIT

# Both child scripts start their adb commands with -s or rely on
# ANDROID_SERIAL. Pin that selection to the serial chosen by the workflow so
# every command addresses that emulator only.
export ANDROID_SERIAL="$serial"
export PLAY_OFFLINE_STARTED_FILE="$marker"
printf 'Using disposable emulator %s for offline tests and diagnostics.\n' "$serial"

offline_status=0
bash "$offline_runner" || offline_status=$?

if [ "$offline_status" -eq 0 ]; then
  exit 0
fi

# The marker is the offline runner's handshake: it is created only after every
# preflight check has passed, immediately before the first device mutation. A
# failure without the marker is a preflight rejection, a disconnect before any
# mutation, or an installation abort, so there is nothing diagnostic to add.
if [ ! -f "$marker" ]; then
  printf 'Offline device tests failed before the first device mutation; not running the QEMU diagnostic. Preserving the offline failure.\n' >&2
  exit "$offline_status"
fi

# The marker proves that offline reached a mutation, not that the emulator is
# still reachable. Revalidate the exact serial before issuing any further adb
# command, and never rediscover it.
if ! state="$(adb -s "$serial" get-state 2>/dev/null | tr -d '\r')"; then
  printf 'Unable to revalidate %s after the offline failure; not running the QEMU diagnostic. Preserving the offline failure.\n' "$serial" >&2
  exit "$offline_status"
fi
if [ "$state" != device ]; then
  printf 'Emulator %s is no longer available (get-state=%s); not running the QEMU diagnostic. Preserving the offline failure.\n' \
    "$serial" "${state:-<empty>}" >&2
  exit "$offline_status"
fi
if ! qemu="$(adb -s "$serial" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r')"; then
  printf 'Unable to read ro.kernel.qemu from %s after the offline failure; not running the QEMU diagnostic. Preserving the offline failure.\n' "$serial" >&2
  exit "$offline_status"
fi
if [ "$qemu" != 1 ]; then
  printf 'The target %s is no longer an Android emulator (ro.kernel.qemu=%s); not running the QEMU diagnostic. Preserving the offline failure.\n' \
    "$serial" "${qemu:-<empty>}" >&2
  exit "$offline_status"
fi

# Diagnostics are evidence only. Their success must never replace the
# authoritative offline failure with a passing job.
if [ ! -f "$payload/qemu-x86_64" ]; then
  printf 'Offline device tests failed; QEMU diagnostic payload is unavailable. Preserving the offline failure.\n' >&2
  exit "$offline_status"
fi

if bash "$diagnostic_runner"; then
  printf 'Offline device tests failed; QEMU diagnostic succeeded. Preserving the offline failure.\n' >&2
else
  printf 'Offline device tests failed; QEMU diagnostic also failed. Preserving the offline failure.\n' >&2
fi
exit "$offline_status"
