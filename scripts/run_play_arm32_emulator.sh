#!/usr/bin/env bash
# Research only. Boot the disposable arm64 emulator under explicit,
# unverified software TCG with the unverified `-feature -HVF` suppression
# candidate, fail closed as soon as the emulator exits or reports an unusable
# accelerator, and run the ARM32 guest/loader research command only after
# sys.boot_completed=1 and the package manager answers repeatedly.
#
# This is the replacement for the emulator action's boot phase. The action
# started the emulator in the background, did not watch its exit status or log,
# and waited for adb until the 2400-second boot timeout. A failed HVF probe
# therefore cost about 40 minutes and produced no emulator log.
#
# The launcher only starts a new emulator. It refuses to run when its serial or
# console/adb port pair is already in use, so it can never attach to or mutate
# an existing emulator. Cleanup targets only the PID/process group this script
# created; it never kills by process name.
#
# TOCTOU model: the free-port probe and adb-serial probe happen before launch,
# so a second emulator can still claim the console port in between. Before the
# first post-launch adb device read and again immediately before the research
# command, this script reads the LISTEN owner PID of the requested console port
# and requires it to belong to the process group this script created. Missing
# owner information, a foreign group, or more than one owner fails closed.
# These checks are not atomic with the following adb/research operation, and
# they can only prove that *some* listener is in our group. CI is assumed to
# provide an isolated runner; that isolation, not this launcher, is the reason
# an unrelated emulator is not expected to exist at all. A process that takes
# the port during the residual check-to-operation window is not detected.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/.." && pwd)"
result_dir="${RUNNER_TEMP:-$repo_root/build}"
emulator="${PLAY_ARM32_EMULATOR:-${ANDROID_HOME:-}/emulator/emulator}"
avd="${PLAY_ARM32_AVD:-test}"
serial="${PLAY_ARM32_SERIAL:-emulator-5554}"
log="${PLAY_ARM32_EMULATOR_LOG:-$result_dir/loader32-arm-emulator.log}"
experiment="${PLAY_ARM32_EXPERIMENT_FILE:-$result_dir/loader32-arm-emulator-experiment.txt}"
boot_timeout="${PLAY_ARM32_BOOT_TIMEOUT_SECONDS:-2400}"
poll_seconds="${PLAY_ARM32_POLL_SECONDS:-2}"
adb_timeout="${PLAY_ARM32_ADB_TIMEOUT_SECONDS:-15}"
ready_timeout="${PLAY_ARM32_READY_TIMEOUT_SECONDS:-15}"
stable_seconds="${PLAY_ARM32_FRAMEWORK_STABLE_SECONDS:-0}"
accel="${PLAY_LOADER32_ARM_ACCEL:-tcg}"

# Bounded cleanup constants. The launcher never waits on a process that could
# still be ignoring signals: it polls with a deadline, then escalates to KILL,
# and finally reaps only after confirming the generated process is gone.
cleanup_poll_seconds=0.2
cleanup_term_attempts=10
cleanup_kill_attempts=10

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

validate_timeout() {
  local name="$1" value="$2" max="$3"
  if [[ ! "$value" =~ ^[1-9][0-9]{0,3}$ ]] || [ "$value" -gt "$max" ]; then
    die "$name must be an integer from 1 to $max seconds (got: ${value:-<empty>})"
  fi
}

validate_timeout PLAY_ARM32_BOOT_TIMEOUT_SECONDS "$boot_timeout" 3600
validate_timeout PLAY_ARM32_POLL_SECONDS "$poll_seconds" 60
validate_timeout PLAY_ARM32_ADB_TIMEOUT_SECONDS "$adb_timeout" 60
validate_timeout PLAY_ARM32_READY_TIMEOUT_SECONDS "$ready_timeout" 60
if [ "$stable_seconds" != 0 ]; then
  validate_timeout PLAY_ARM32_FRAMEWORK_STABLE_SECONDS "$stable_seconds" 300
  [ "$stable_seconds" -lt "$boot_timeout" ] ||
    die 'Framework stability window must be shorter than the boot timeout'
fi

[[ "$serial" =~ ^emulator-([0-9]{4})$ ]] ||
  die "PLAY_ARM32_SERIAL must match emulator-NNNN (got: ${serial:-<empty>})"
port="${BASH_REMATCH[1]}"
# Normalize a leading zero so arithmetic and the socket probe do not treat the
# port as octal.
port=$((10#$port))
[ "$port" -ge 1024 ] && [ "$port" -le 65534 ] ||
  die "PLAY_ARM32_SERIAL must select a usable console port (got: ${serial:-<empty>})"
[[ "$avd" =~ ^[A-Za-z0-9_.-]+$ ]] ||
  die "PLAY_ARM32_AVD contains unexpected characters: ${avd:-<empty>}"
[ "$accel" = tcg ] ||
  die "PLAY_LOADER32_ARM_ACCEL must be tcg for this software-emulation experiment (got: ${accel:-<empty>})"
[ "${ANDROID_I_WANT_MY_TCG:-}" = yes ] ||
  die 'ANDROID_I_WANT_MY_TCG=yes is required for explicit software emulation.'
[ -x "$emulator" ] ||
  die "Android Emulator is unavailable or not executable: ${emulator:-<empty>}"
command -v adb >/dev/null 2>&1 ||
  die 'adb is not in PATH; add $ANDROID_HOME/platform-tools before this script.'
command -v python3 >/dev/null 2>&1 ||
  die 'python3 is required to start the emulator and bound adb polling.'
if ! command -v lsof >/dev/null 2>&1 && ! command -v ss >/dev/null 2>&1; then
  die 'lsof (macOS/Linux) or ss (Linux) is required to verify the emulator console-port LISTEN owner.'
fi

if [ "${1:-}" = -- ]; then
  shift
fi
[ "$#" -gt 0 ] || die 'usage: run_play_arm32_emulator.sh [--] COMMAND [ARG ...]'
command=("$@")

mkdir -p "$result_dir" "$(dirname "$log")" "$(dirname "$experiment")"
: > "$log"
: > "$experiment"

# Return success only when a local TCP port is currently bindable. The
# emulator uses the console port and the next port for adb, so both must be
# free before this script starts anything.
port_is_available() {
  python3 - "$1" <<'PY'
import socket
import sys

port = int(sys.argv[1])
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
try:
    sock.bind(('127.0.0.1', port))
except OSError:
    raise SystemExit(1)
finally:
    sock.close()
raise SystemExit(0)
PY
}

# Print the unique PIDs that own a LISTEN socket on the given local TCP port,
# one per line. macOS has lsof; Linux may have lsof or ss. An empty result means
# that no LISTEN socket was observed. A nonzero exit means the socket/owner
# state could not be acquired reliably (missing tool, unparsable output, or a
# listener with no visible owner), which callers must treat as fail closed.
console_listen_owner_pids() {
  local port="$1" output status=0
  if command -v lsof >/dev/null 2>&1; then
    # lsof exits 1 when the filter matches no socket. Any other failure is an
    # acquisition failure, not "no listener".
    output="$(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null)" || status=$?
    [ "$status" -eq 0 ] || [ "$status" -eq 1 ] || return 1
    printf '%s\n' "$output" | awk 'NF { print $1 }' | sort -u
    return 0
  fi
  if command -v ss >/dev/null 2>&1; then
    # -p exposes the owner only when the kernel grants access; if a listener is
    # present but no PID is visible, the parser exits nonzero so the caller
    # fails closed instead of assuming the port is free.
    output="$(ss -H -ltnp "sport = :$port" 2>/dev/null)" || return 1
    printf '%s\n' "$output" | python3 -c '
import re
import sys

pids = set()
saw_listener = False
for line in sys.stdin:
    if not line.strip():
        continue
    saw_listener = True
    pids.update(re.findall(r"pid=([0-9]+)", line))
if saw_listener and not pids:
    raise SystemExit(2)
for pid in sorted(pids, key=int):
    sys.stdout.write(pid + "\n")
'
    return $?
  fi
  return 1
}

# Read a PID's process-group ID with getpgid(2) via Python. This works on both
# macOS and Linux and does not depend on the host's `ps` implementation.
process_group_id() {
  local pid="$1"
  python3 - "$pid" <<'PY'
import os
import re
import sys

raw = sys.argv[1]
if not re.fullmatch(r"[0-9]+", raw):
    raise SystemExit(1)
try:
    pgid = os.getpgid(int(raw))
except OSError:
    raise SystemExit(1)
if pgid <= 0:
    raise SystemExit(1)
print(pgid)
PY
}

# Print one of:
#   none
#   owned:<pid>:<pgid>
#   foreign:<pid>:<pgid>
#   multiple:<pid,pid,...>
# and fail (nonzero) when the LISTEN owner cannot be acquired reliably.
console_listener_state() {
  local owners count pid pgid
  if ! owners="$(console_listen_owner_pids "$port")"; then
    return 1
  fi
  count="$(printf '%s\n' "$owners" | awk 'NF { n++ } END { print n + 0 }')"
  if [ "$count" -eq 0 ]; then
    printf 'none\n'
    return 0
  fi
  if [ "$count" -gt 1 ]; then
    printf 'multiple:%s\n' "$(printf '%s\n' "$owners" | paste -sd, -)"
    return 0
  fi
  pid="$owners"
  if ! pgid="$(process_group_id "$pid")"; then
    return 1
  fi
  if [ "$pgid" = "$emulator_pid" ]; then
    printf 'owned:%s:%s\n' "$pid" "$pgid"
  else
    printf 'foreign:%s:%s\n' "$pid" "$pgid"
  fi
}

# Fail closed before trusting adb or running research when the console port is
# not owned by exactly one process in the group this script created.
assert_console_owner() {
  local phase="$1" state pid pgid
  if ! state="$(console_listener_state)"; then
    fail "Unable to acquire the LISTEN owner of emulator console port $port ${phase}; refusing to trust adb device state."
  fi
  case "$state" in
    owned:*)
      IFS=: read -r _ pid pgid <<< "$state"
      record "console_owner_verified_at=$phase"
      record "console_owner_verified_pid=$pid"
      record "console_owner_verified_pgid=$pgid"
      printf 'Console port %s LISTEN owner: PID %s, process group %s (this runner).\n' \
        "$port" "$pid" "$pgid"
      ;;
    none)
      fail "No process owns the LISTEN socket for emulator console port $port ${phase}; refusing to trust adb device state."
      ;;
    multiple:*)
      fail "Multiple processes own the LISTEN socket for emulator console port $port (${state#multiple:}) ${phase}; refusing to trust adb device state."
      ;;
    foreign:*)
      IFS=: read -r _ pid pgid <<< "$state"
      fail "Emulator console port $port is owned by PID $pid in process group $pgid, not this runner's process group $emulator_pid ${phase}; refusing to trust adb device state."
      ;;
    *)
      fail "Unexpected LISTEN owner state for emulator console port $port (${state:-<empty>}) ${phase}; refusing to trust adb device state."
      ;;
  esac
}

adb_devices="$(
  python3 "$script_dir/run_with_timeout.py" "$adb_timeout" adb devices 2>/dev/null
)" || die 'Unable to enumerate adb devices; refusing to start a new emulator.'
if printf '%s\n' "$adb_devices" | tr -d '\r' |
    awk -v wanted="$serial" '$1 == wanted { found = 1 } END { exit !found }'; then
  die "Refusing to start: adb serial $serial is already in use; this runner never targets an existing emulator."
fi
port_is_available "$port" ||
  die "Refusing to start: emulator console port $port is already in use."
port_is_available "$((port + 1))" ||
  die "Refusing to start: emulator adb port $((port + 1)) is already in use."

emulator_args=(
  -port "$port"
  -avd "$avd"
  -cores 2
  -no-window
  # Use the supported SwiftShader mode instead of the deprecated indirect path.
  -gpu swiftshader
  -no-audio
  -no-boot-anim
  -memory 4096
  -no-snapshot
  -accel off
  -feature -HVF
  -no-metrics
  -show-kernel
  -verbose
)
emulator_argv="$(printf '%q ' "$emulator" "${emulator_args[@]}")"

# Record the candidate as an experiment, not as a verified fix. The sentinel
# checks in run_play_proot_loader32_arm_research.sh remain the only proof that
# an AArch32 guest actually executed and that both loaders ran.
{
  printf 'experiment=direct-swiftshader-under-software-tcg\n'
  printf 'status=started\n'
  printf 'unverified=true\n'
  printf 'candidate=%s\n' '-gpu swiftshader; kernel console enabled'
  printf 'hvf_suppression=not-proven\n'
  printf 'tcg_opt_in=%s\n' "${ANDROID_I_WANT_MY_TCG:-<unset>}"
  printf 'requested_accel=%s\n' "$accel"
  printf 'emulator=%s\n' "$emulator"
  printf 'avd=%s\n' "$avd"
  printf 'serial=%s\n' "$serial"
  printf 'boot_timeout_seconds=%s\n' "$boot_timeout"
  printf 'poll_seconds=%s\n' "$poll_seconds"
  printf 'ready_timeout_seconds=%s\n' "$ready_timeout"
  printf 'emulator_argv=%s\n' "$emulator_argv"
  printf 'watchdog=%s\n' 'startup-readiness,fatal-pattern,process-group-liveness,hvf-request,boot-timeout'
  printf 'aarch32_prerequisite=required\n'
  printf 'loader_comparison=required\n'
  printf 'sentinel_verification=external\n'
  printf 'console_owner_gate=%s\n' 'listen-owner-in-launched-process-group-before-adb-and-research'
  printf 'isolation_assumption=%s\n' 'dedicated-ci-runner'
  printf 'residual_toctou=%s\n' 'owner-check-not-atomic-with-adb-or-research'
  printf 'hypothesis=%s\n' \
    'Compare framework readiness using supported SwiftShader under the same TCG and guest profile; the prior boot timeout does not identify the graphics backend as the cause.'
} > "$experiment"

printf 'Starting unverified ARM32 boot experiment: %s\n' "$emulator_argv"
printf 'Experiment record: %s\n' "$experiment"

record() {
  printf '%s\n' "$*" >> "$experiment"
}

hvf_request_seen() {
  if grep -Fq -- '-enable-hvf' "$log" 2>/dev/null; then
    printf 'yes'
  else
    printf 'no'
  fi
}

fail() {
  local reason="$1"
  record "status=failed"
  record "failure=$reason"
  record "hvf_request_seen=$(hvf_request_seen)"
  record "elapsed_seconds=$(( $(date +%s) - start_epoch ))"
  printf '::error::%s\n' "$reason" >&2
  printf 'Emulator log (%s):\n' "$log" >&2
  tail -n 120 "$log" >&2 || true
  exit 1
}

# Return success when the generated PID has already created its own process
# group. setsid() is called before the readiness file is written, so a signal
# can arrive after setsid() but before this script observes readiness. The
# ledger flag is sticky: once the PID is proven to be a group leader, later
# cleanup keeps targeting that group even after the direct child exits.
generated_process_group_owned() {
  local pid="$emulator_pid" pgid
  [ -n "$pid" ] || return 1
  if [ "$group_ready" -eq 1 ]; then
    return 0
  fi
  pgid="$(process_group_id "$pid" 2>/dev/null)" || return 1
  [ "$pgid" = "$pid" ] || return 1
  group_ready=1
  return 0
}

generated_process_alive() {
  [ -n "$emulator_pid" ] || return 1
  if generated_process_group_owned; then
    kill -0 -- "-$emulator_pid" 2>/dev/null
  else
    kill -0 "$emulator_pid" 2>/dev/null
  fi
}

group_alive() {
  [ -n "$emulator_pid" ] || return 1
  kill -0 -- "-$emulator_pid" 2>/dev/null
}

say_generated_process() {
  local signal_name="$1" pid="$emulator_pid"
  [ -n "$pid" ] || return 0
  # Once the generated PID is its own group leader, signal only that group so
  # descendants are cleaned up too. Before setsid() only the direct PID is known
  # to belong to this invocation, so a bare-PID signal is the only safe option.
  # Never fall back from a failed group signal to a bare PID in the group case:
  # a recycled PID could belong to an unrelated process.
  if generated_process_group_owned; then
    kill "-$signal_name" -- "-$pid" 2>/dev/null || true
  else
    kill "-$signal_name" "$pid" 2>/dev/null || true
  fi
}

# Only this script's generated process group or its direct PID is ever
# signalled. Group mode is discovered from the kernel (getpgid) rather than
# inferred from readiness, which closes the setsid-but-ready-not-yet-seen
# window without ever signalling an unrelated group.
terminate_generated_process() {
  local pid="$emulator_pid" attempt
  [ -n "$pid" ] || return 0
  say_generated_process TERM
  attempt=0
  while [ "$attempt" -lt "$cleanup_term_attempts" ]; do
    if ! generated_process_alive; then
      break
    fi
    sleep "$cleanup_poll_seconds"
    attempt=$((attempt + 1))
  done
  say_generated_process KILL
  attempt=0
  while [ "$attempt" -lt "$cleanup_kill_attempts" ]; do
    if ! generated_process_alive; then
      break
    fi
    sleep "$cleanup_poll_seconds"
    attempt=$((attempt + 1))
  done
  if generated_process_alive; then
    # The direct child or a group member is still visible (possibly a zombie).
    # Do not block in wait(): the shell exits below and the orphan is reaped by
    # its new parent.
    printf 'Warning: generated emulator PID/group %s is still present after SIGKILL; not waiting without bound.\n' \
      "$pid" >&2
    return 0
  fi
  wait "$pid" 2>/dev/null || true
}

start_epoch="$(date +%s)"
emulator_pid=''
group_ready=0
ready_file="$result_dir/.loader32-arm-emulator-ready.$$"
rm -f "$ready_file"

cleanup() {
  local status=$?
  trap - EXIT INT TERM
  terminate_generated_process
  rm -f "$ready_file"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# The Python wrapper calls os.setsid() and writes a readiness record before it
# execs the emulator. Without that handshake the parent could inspect/kill the
# process group in the window where the wrapper is still in our group: the
# group lookup would fail, and an unbounded wait() could then hang forever.
python3 -c '
import os
import sys

ready_path = sys.argv[1]
emulator = sys.argv[2]
os.setsid()
if os.getpgrp() != os.getpid():
    raise SystemExit("setsid did not create a dedicated process group")
with open(ready_path, "w", encoding="ascii") as ready:
    ready.write(str(os.getpid()))
    ready.flush()
    os.fsync(ready.fileno())
os.execv(emulator, sys.argv[2:])
' "$ready_file" "$emulator" "${emulator_args[@]}" >"$log" 2>&1 &
emulator_pid=$!

ready_deadline=$(( $(date +%s) + ready_timeout ))
while [ "$group_ready" -eq 0 ]; do
  if [ -s "$ready_file" ]; then
    ready_pid="$(cat "$ready_file" 2>/dev/null || true)"
    if [ "$ready_pid" = "$emulator_pid" ]; then
      group_ready=1
      break
    fi
  fi
  if ! kill -0 "$emulator_pid" 2>/dev/null; then
    wait "$emulator_pid" 2>/dev/null || true
    # The direct child is already reaped; do not let cleanup signal a PID that
    # the kernel could recycle before this script exits.
    emulator_pid=''
    fail 'emulator launcher exited before confirming its own process group'
  fi
  if [ "$(date +%s)" -ge "$ready_deadline" ]; then
    fail "emulator did not confirm its own process group within ${ready_timeout} second(s)"
  fi
  sleep 0.05
done
# The main loop checks the log before treating a dead group as a generic
# exit, so a launcher that exits immediately after reporting readiness is
# still classified by its fatal HVF/TCG output.
record 'startup_process_group=confirmed'

fatal_pattern='failed to initialize HVF|HV_UNSUPPORTED|Software CPU emulation|HVF error'
booted=0
boot_prop_seen=0
package_ready_polls=0
ready_pid=''
steady_since=0

# API 30 circulated boot-completed/PackageManager responses before user 0 had
# finished unlocking, then restarted system_server. Only a stable, unlocked
# framework should reach the trial install on this disposable emulator.
read_ready_framework_pid() {
  local expected_state pid
  if [ "$stable_seconds" -eq 0 ]; then
    printf '%s' unchecked
    return 0
  fi
  expected_state="$(python3 "$script_dir/run_with_timeout.py" "$adb_timeout" \
    adb -s "$serial" shell am get-started-user-state 0 2>/dev/null | tr -d '\r')" || return 1
  [ "$expected_state" = RUNNING_UNLOCKED ] || return 1
  pid="$(python3 "$script_dir/run_with_timeout.py" "$adb_timeout" \
    adb -s "$serial" shell pidof system_server 2>/dev/null | tr -d '\r')" || return 1
  [[ "$pid" =~ ^[1-9][0-9]{0,7}$ ]] || return 1
  printf '%s' "$pid"
}
# At the boot deadline, snapshot recent guest logs before terminating our own
# emulator. Never let a stuck transport delay the job without bound or use adb
# when the serial's console cannot still be tied to our fresh process group.
capture_boot_timeout() {
  local owner status=0
  if [ "$console_owner_confirmed" -ne 1 ] ||
      ! owner="$(console_listener_state)" || [[ "$owner" != owned:* ]]; then
    record 'boot_logcat=skipped-unverified-owner'
    return 0
  fi
  python3 "$script_dir/run_with_timeout.py" "$adb_timeout" \
    adb -s "$serial" logcat -d -t 3000 -b main -b system -b crash \
    > "$result_dir/loader32-arm-emulator-boot-logcat.txt" 2>&1 || status=$?
  record "boot_logcat_exit=$status"
}

console_owner_confirmed=0
console_owner_pid=''
console_owner_pgid=''
console_owner_deadline=$(( $(date +%s) + ready_timeout ))
while :; do
  if grep -Eq "$fatal_pattern" "$log" 2>/dev/null; then
    fail 'emulator selected an unusable accelerator (HVF/TCG fatal pattern in log)'
  fi
  if [ "$accel" = tcg ] && [ "$(hvf_request_seen)" = yes ]; then
    fail 'TCG was requested but the emulator enabled HVF (-enable-hvf in log)'
  fi
  if ! group_alive; then
    # Reap the launcher, then distinguish a forked qemu child from a real exit.
    wait "$emulator_pid" 2>/dev/null || true
    if ! group_alive; then
      emulator_pid=''
      fail 'emulator process exited before boot (no fatal pattern observed)'
    fi
  fi
  # Do not read adb device state until the requested console port is proven to
  # be owned by this runner's process group. A listener may take a moment to
  # appear after readiness, so wait only within the bounded readiness deadline;
  # adb polling and boot-timeout accounting start after this gate.
  if [ "$console_owner_confirmed" -eq 0 ]; then
    if ! owner_state="$(console_listener_state)"; then
      fail "Unable to acquire the LISTEN owner of emulator console port $port before reading adb device state; refusing to trust adb."
    fi
    case "$owner_state" in
      none)
        if [ "$(date +%s)" -ge "$console_owner_deadline" ]; then
          fail "No process owns the LISTEN socket for emulator console port $port within ${ready_timeout} second(s); refusing to read adb device state."
        fi
        ;;
      owned:*)
        IFS=: read -r _ console_owner_pid console_owner_pgid <<< "$owner_state"
        console_owner_confirmed=1
        record "console_owner_pid=$console_owner_pid"
        record "console_owner_pgid=$console_owner_pgid"
        record 'console_owner_check=listen-owner-in-launched-process-group'
        record 'isolation_assumption=dedicated-ci-runner'
        printf 'Console port %s LISTEN owner: PID %s, process group %s (this runner).\n' \
          "$port" "$console_owner_pid" "$console_owner_pgid"
        ;;
      multiple:*)
        fail "Multiple processes own the LISTEN socket for emulator console port $port (${owner_state#multiple:}) before reading adb device state; refusing to trust adb."
        ;;
      foreign:*)
        IFS=: read -r _ owner_pid owner_pgid <<< "$owner_state"
        fail "Emulator console port $port is owned by PID $owner_pid in process group $owner_pgid, not this runner's process group $emulator_pid, before reading adb device state; refusing to trust adb."
        ;;
      *)
        fail "Unexpected LISTEN owner state for emulator console port $port (${owner_state:-<empty>}); refusing to read adb device state."
        ;;
    esac
  fi
  if [ "$console_owner_confirmed" -eq 1 ]; then
    if boot_prop="$(python3 "$script_dir/run_with_timeout.py" "$adb_timeout" \
        adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null)"; then
      boot_prop="$(printf '%s' "$boot_prop" | tr -d '\r')"
      if [ "$boot_prop" = 1 ]; then
        boot_prop_seen=1
        # Boot broadcasts may fire while PackageManager/SystemUI are still busy under TCG.
        # Require repeated successful binder queries before mutating the fresh emulator.
        if framework_path="$(python3 "$script_dir/run_with_timeout.py" "$adb_timeout" \
            adb -s "$serial" shell pm path android 2>/dev/null | tr -d '\r')" &&
            [ "$framework_path" = 'package:/system/framework/framework-res.apk' ] &&
            observed_pid="$(read_ready_framework_pid)"; then
          if [ "$package_ready_polls" -eq 0 ] || [ "$observed_pid" != "$ready_pid" ]; then
            ready_pid="$observed_pid"
            steady_since="$SECONDS"
            package_ready_polls=0
          fi
          package_ready_polls=$((package_ready_polls + 1))
          if [ "$package_ready_polls" -ge 3 ] && [ "$((SECONDS - steady_since))" -ge "$stable_seconds" ]; then
            booted=1
            break
          fi
        else
          package_ready_polls=0
        fi
      else
        package_ready_polls=0
      fi
    else
      package_ready_polls=0
    fi
  fi
  elapsed=$(( $(date +%s) - start_epoch ))
  if [ "$elapsed" -ge "$boot_timeout" ]; then
    record "boot_prop_seen=$boot_prop_seen"
    record "last_package_ready_polls=$package_ready_polls"
    capture_boot_timeout
    if [ "$boot_prop_seen" -eq 1 ]; then
      if [ "$stable_seconds" -gt 0 ]; then
        fail "emulator booted but user 0 and the framework did not stay ready for ${stable_seconds} second(s)"
      fi
      fail "emulator booted but PackageManager did not become responsive within ${boot_timeout} second(s)"
    fi
    fail "emulator did not finish booting within ${boot_timeout} second(s)"
  fi
  sleep "$poll_seconds"
done

[ "$booted" -eq 1 ] || fail 'emulator did not report sys.boot_completed=1'
# Re-check after boot: -verbose may print the QEMU argument list only after the
# boot property becomes available.
if [ "$accel" = tcg ] && [ "$(hvf_request_seen)" = yes ]; then
  fail 'TCG was requested but the emulator enabled HVF (-enable-hvf in log)'
fi
if ! group_alive; then
  wait "$emulator_pid" 2>/dev/null || true
  emulator_pid=''
  fail 'emulator exited after reporting boot completion'
fi
record 'boot_completed=yes'
record "package_manager_ready_polls=$package_ready_polls"
if [ "$stable_seconds" -gt 0 ]; then
  record 'user_0_state=RUNNING_UNLOCKED'
  record "framework_stable_seconds=$((SECONDS - steady_since))"
  record "framework_pid=$ready_pid"
fi
record "boot_elapsed_seconds=$(( $(date +%s) - start_epoch ))"
record "hvf_request_seen=$(hvf_request_seen)"
printf 'Emulator booted; -enable-hvf observed: %s\n' "$(hvf_request_seen)"
printf '%s\n' 'Running the real ARM32 guest/loader research command under unverified TCG.'
printf '%s\n' 'This launcher does not verify the AArch32 sentinel or the two loader executions.'

# Re-check immediately before the research command. This is the last ownership
# gate; the owner read and the command below are still not atomic, so a port
# takeover in that final window is not detected.
assert_console_owner 'immediately before the research command'
record 'console_owner_rechecked=yes'

research_status=0
ANDROID_SERIAL="$serial" "${command[@]}" || research_status=$?
if [ "$research_status" -ne 0 ]; then
  record "status=failed"
  record "failure=research-command-exit-$research_status"
  record "research_exit=$research_status"
  record "elapsed_seconds=$(( $(date +%s) - start_epoch ))"
  printf '::error::ARM32 research command failed with status %s\n' "$research_status" >&2
  printf 'Emulator log tail (%s):\n' "$log" >&2
  tail -n 80 "$log" >&2 || true
  exit "$research_status"
fi

# A successful arbitrary command is not sentinel evidence. Only the research
# command can prove the guest ran, so record the exit status and keep the
# verification explicitly external instead of claiming a passed test.
record 'command_exit=0'
record 'sentinel_verification=external'
record 'verification_by_launcher=not-performed'
record 'status=command-exit-ok'
record "elapsed_seconds=$(( $(date +%s) - start_epoch ))"
printf '%s\n' 'ARM32 research command exited 0.'
printf '%s\n' 'Sentinel verification is external: the command must prove the AArch32 guest and both loaders itself.'
