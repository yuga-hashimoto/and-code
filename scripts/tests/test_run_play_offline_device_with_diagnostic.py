import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
WRAPPER = ROOT / 'scripts/run_play_offline_device_with_diagnostic.sh'
SERIAL = 'emulator-5554'
OTHER_SERIAL = 'emulator-5556'
APP_PACKAGE = 'com.yugahashimoto.andcode.play'
SENTINEL_CONTENT = 'sentinel text that must survive the marker race\n'

# Fake adb models the offline and diagnostic contracts, including the offline
# runner's handshake and the pre-publication symlink race. Calls are logged
# with their ANDROID_SERIAL value so the test can prove the wrapper never
# rediscovers a device. The fake never writes a valid marker; the real offline
# script creates it.
FAKE_ADB = r'''#!/bin/sh
set -u
log="$FAKE_ADB_LOG"
printf 'CALL\t%s\t%s\n' "${ANDROID_SERIAL-}" "$*" >> "$log"

if [ ! -f "$FAKE_ADB_STATE/first-call" ]; then
  printf '%s\n' "${PLAY_OFFLINE_STARTED_FILE-}" > "$FAKE_ADB_STATE/started-path"
  # Model another local user racing the wrapper before the offline runner
  # publishes its marker. This fake runs as the wrapper's owner, so only treat
  # the marker parent as attacker-writable when its other-user bits allow both
  # traversal and entry. A private 0700 marker directory makes the attack
  # unreachable; a shared 0777 temp directory leaves the old race open.
  marker_path="${PLAY_OFFLINE_STARTED_FILE-}"
  if [ -n "$marker_path" ] && [ ! -e "$marker_path" ] && [ ! -L "$marker_path" ]; then
    marker_parent=${marker_path%/*}
    [ -n "$marker_parent" ] || marker_parent=/
    if mode_uid="$(stat -c '%a %u' "$marker_parent" 2>/dev/null)"; then
      :
    elif mode_uid="$(stat -f '%Lp %u' "$marker_parent" 2>/dev/null)"; then
      :
    else
      mode_uid=''
    fi
    mode=${mode_uid%% *}
    case "${mode:-}" in
      *3|*7)
        if ln -s "${FAKE_SENTINEL:-/nonexistent}" "$marker_path" 2>/dev/null; then
          printf 'ATTACK_SYMLINK\t%s\t%s\n' "$marker_path" "$mode" >> "$log"
        else
          printf 'ATTACK_SYMLINK_FAILED\t%s\t%s\n' "$marker_path" "$mode" >> "$log"
        fi
        ;;
      *)
        printf 'ATTACK_BLOCKED_BY_PRIVATE_DIR\t%s\t%s\n' "$marker_parent" "${mode:-unknown}" >> "$log"
        ;;
    esac
  fi
  if [ -e "${PLAY_OFFLINE_STARTED_FILE:-/nonexistent}" ]; then
    printf 'PREEXISTING\t%s\n' "$PLAY_OFFLINE_STARTED_FILE" >> "$log"
  fi
  : > "$FAKE_ADB_STATE/first-call"
fi

# Keep the fallback device visible so a regression that rediscovers after a
# disconnect would mutate emulator-5556 and be caught by the assertions.
case "$*" in
  'devices')
    printf 'List of devices attached\n'
    if [ -f "$FAKE_ADB_STATE/disconnected" ]; then
      printf '%s\tdevice\n' "$FAKE_OTHER_SERIAL"
    else
      printf '%s\tdevice\n' "$FAKE_EXPECTED_SERIAL"
    fi
    exit 0
    ;;
esac

if [ "${ANDROID_SERIAL-}" != "$FAKE_EXPECTED_SERIAL" ]; then
  printf 'UNPINNED\t%s\n' "$*" >> "$log"
  exit 1
fi
case "$*" in
  'get-serialno')
    if [ -f "$FAKE_ADB_STATE/disconnected" ]; then
      printf '%s\n' "$FAKE_OTHER_SERIAL"
    else
      printf '%s\n' "$ANDROID_SERIAL"
    fi
    exit 0
    ;;
  "-s $FAKE_EXPECTED_SERIAL "*|"-s $FAKE_EXPECTED_SERIAL") ;;
  '-s '*)
    printf 'WRONG_TARGET\t%s\n' "$*" >> "$log"
    exit 1
    ;;
  *)
    printf 'UNPINNED\t%s\n' "$*" >> "$log"
    exit 1
    ;;
esac

if [ -f "${PLAY_OFFLINE_STARTED_FILE:-/nonexistent}" ]; then
  printf 'MARKER\t%s\n' "$*" >> "$log"
  : > "$FAKE_ADB_STATE/marker-seen"
fi

# A matching command succeeds first; every later call sees the disconnected
# emulator and must fail rather than move to another attached device.
if [ -f "$FAKE_ADB_STATE/disconnected" ]; then
  printf "error: device '%s' not found\n" "$FAKE_EXPECTED_SERIAL" >&2
  exit 1
fi

case "$*" in
  *'get-state') printf '%s\n' "${FAKE_GET_STATE:-device}" ;;
  *'getprop ro.kernel.qemu'*)
    if [ -f "${PLAY_OFFLINE_STARTED_FILE:-/nonexistent}" ] &&
        [ -n "${FAKE_REVALIDATION_QEMU:-}" ]; then
      printf '%s\n' "$FAKE_REVALIDATION_QEMU"
    else
      printf '%s\n' "${FAKE_QEMU:-1}"
    fi
    ;;
  *'pm list packages'*)
    if [ -n "${FAKE_PREINSTALLED_PACKAGE:-}" ]; then
      case "$*" in
        *" $FAKE_PREINSTALLED_PACKAGE")
          printf 'package:%s\n' "$FAKE_PREINSTALLED_PACKAGE"
          ;;
      esac
    fi ;;
  *'pm path'*) exit 1 ;;
  *'getconf PAGE_SIZE'*) printf '16384\n' ;;
  *'shell cmd -l') printf 'Currently running services:\n  connectivity\n  phone\n' ;;
  *'dumpsys connectivity'*) printf 'Active default network: none\n' ;;
  *'am instrument'*) printf '%s\n' "$FAKE_REPORT" ;;
  *'logcat -d'*) printf 'synthetic logcat\n' ;;
  *'exec-out run-as'*) : ;;
  *'shell mktemp -d /data/local/tmp/andcode-qemu-ci.'*)
    printf '/data/local/tmp/andcode-qemu-ci.Ab12Cd\n'
    ;;
  *'cat '*server.pid*) printf '12345\n' ;;
  *'shell nc -z'*) exit 1 ;;
  *'printf'*'nc 127.0.0.1'*) printf 'HTTP/1.0 200 OK\r\n\r\n' ;;
  *'rootfs/opencode'*serve*) exec /bin/sleep 2 ;;
  *'proot-server.sh'*) exec /bin/sleep 2 ;;
  *'install.sh'*) printf 'OK: installed\n' ;;
  *'--version'*) printf '1.19.6\n' ;;
  *'install --no-streaming app/build/outputs/apk/play/debug/app-play-debug.apk'*)
    if [ -f "${PLAY_OFFLINE_STARTED_FILE:-/nonexistent}" ]; then
      printf 'MARKER_BEFORE_FIRST_MUTATION\n' >> "$log"
    else
      printf 'NO_MARKER_BEFORE_FIRST_MUTATION\n' >> "$log"
    fi
    ;;
  *'install '*) : ;;
  *'push '*) : ;;
  *) : ;;
esac

if [ -n "${FAKE_DISCONNECT_AFTER:-}" ]; then
  case "$*" in
    *"$FAKE_DISCONNECT_AFTER"*) : > "$FAKE_ADB_STATE/disconnected" ;;
  esac
fi
exit 0
'''


class RunResult:
    def __init__(self, completed, log, files, state, marker_tmp, sentinel):
        self.returncode = completed.returncode
        self.stdout = completed.stdout
        self.stderr = completed.stderr
        self.log = log
        self.files = files
        self.calls = []
        for line in log.splitlines():
            fields = line.split('\t')
            if fields[0] == 'CALL' and len(fields) == 3:
                self.calls.append((fields[1], fields[2]))
        self.marker_events = [
            line.split('\t', 1)[1]
            for line in log.splitlines()
            if line.startswith('MARKER\t')
        ]
        self.marker_seen = (state / 'marker-seen').exists()
        self.disconnected = (state / 'disconnected').exists()
        started_path = state / 'started-path'
        self.started_path = started_path.read_text().strip() if started_path.exists() else ''
        self.marker_tmp = marker_tmp
        self.marker_path = Path(self.started_path) if self.started_path else None
        self.marker_dir = self.marker_path.parent if self.marker_path else None
        self.marker_exists_after = bool(
            self.marker_path and
            (self.marker_path.exists() or self.marker_path.is_symlink()))
        self.marker_dir_exists_after = bool(
            self.marker_dir and
            (self.marker_dir.exists() or self.marker_dir.is_symlink()))
        self.attack_events = [
            line.split('\t')
            for line in log.splitlines()
            if line.startswith(('ATTACK_SYMLINK\t',
                                'ATTACK_SYMLINK_FAILED\t',
                                'ATTACK_BLOCKED_BY_PRIVATE_DIR\t'))
        ]
        self.attack_symlink = any(
            fields[0] == 'ATTACK_SYMLINK' for fields in self.attack_events)
        self.attack_blocked = any(
            fields[0] == 'ATTACK_BLOCKED_BY_PRIVATE_DIR'
            for fields in self.attack_events)
        self.sentinel = sentinel
        self.sentinel_content = sentinel.read_text()

    def arguments(self):
        return '\n'.join(arguments for _, arguments in self.calls)


class OfflineDeviceDiagnosticWrapperTest(unittest.TestCase):
    def run_wrapper(self, *, report='FAILURES!!!', serial=SERIAL, with_serial=True,
                    create_payload=True, preinstalled=None,
                    disconnect_after=None, get_state='device', qemu='1',
                    revalidation_qemu=None, extra_args=None):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        tmp = Path(temporary.name)
        bin_dir = tmp / 'bin'
        bin_dir.mkdir()
        adb = bin_dir / 'adb'
        adb.write_text(FAKE_ADB)
        adb.chmod(0o755)
        sleep = bin_dir / 'sleep'
        sleep.write_text('#!/bin/sh\nexit 0\n')
        sleep.chmod(0o755)

        state = tmp / 'state'
        state.mkdir()
        marker_tmp = tmp / 'marker-tmp'
        marker_tmp.mkdir()
        # The old design placed the marker directly in TMPDIR. Make this test
        # temp directory look like a shared world-writable temp directory so
        # that a regression back to a bare mktemp file re-opens the race and
        # is caught instead of being hidden by a private system TMPDIR.
        marker_tmp.chmod(0o777)
        sentinel = tmp / 'sentinel'
        sentinel.write_text(SENTINEL_CONTENT)
        runner_temp = tmp / 'runner'
        runner_temp.mkdir()
        work = tmp / 'work'
        work.mkdir()
        if create_payload:
            payload = work / 'build/play-qemu-experiment-x86'
            payload.mkdir(parents=True)
            (payload / 'qemu-x86_64').write_text('fake payload\n')

        log = tmp / 'adb.log'
        env = os.environ.copy()
        for name in ('ANDROID_SERIAL', 'ADB_SERIAL', 'PLAY_QEMU_EXPERIMENT_PAYLOAD',
                     'PLAY_OFFLINE_STARTED_FILE'):
            env.pop(name, None)
        env.update(
            PATH=str(bin_dir) + os.pathsep + env['PATH'],
            RUNNER_TEMP=str(runner_temp),
            TMPDIR=str(marker_tmp),
            FAKE_ADB_LOG=str(log),
            FAKE_ADB_STATE=str(state),
            FAKE_EXPECTED_SERIAL=SERIAL,
            FAKE_OTHER_SERIAL=OTHER_SERIAL,
            FAKE_REPORT=report,
            FAKE_QEMU=qemu,
            FAKE_GET_STATE=get_state,
            FAKE_SENTINEL=str(sentinel),
        )
        if preinstalled:
            env['FAKE_PREINSTALLED_PACKAGE'] = preinstalled
        if disconnect_after:
            env['FAKE_DISCONNECT_AFTER'] = disconnect_after
        if revalidation_qemu is not None:
            env['FAKE_REVALIDATION_QEMU'] = revalidation_qemu

        command = ['bash', str(WRAPPER)]
        if with_serial:
            command.extend(['--serial', serial])
        if extra_args:
            command.extend(extra_args)
        completed = subprocess.run(command, cwd=work, env=env, text=True,
                                   capture_output=True, timeout=60)
        log_text = log.read_text() if log.exists() else ''
        files = {
            path.name: path.read_text()
            for path in runner_temp.iterdir()
            if path.is_file()
        }
        return RunResult(completed, log_text, files, state, marker_tmp, sentinel)

    def assert_all_adb_calls_pinned(self, result):
        self.assertNotIn('UNPINNED\t', result.log)
        self.assertNotIn('WRONG_TARGET\t', result.log)
        self.assertTrue(result.calls)
        self.assertEqual({SERIAL}, {serial for serial, _ in result.calls})
        self.assertNotIn(OTHER_SERIAL, result.log)
        return result.calls

    def assert_symlink_attack_was_blocked(self, result):
        self.assertTrue(result.attack_events, result.log)
        self.assertTrue(result.attack_blocked, result.log)
        self.assertFalse(result.attack_symlink, result.log)
        blocked = [
            fields for fields in result.attack_events
            if fields[0] == 'ATTACK_BLOCKED_BY_PRIVATE_DIR'
        ]
        self.assertTrue(blocked, result.log)
        self.assertEqual(3, len(blocked[0]), blocked[0])
        self.assertEqual(result.marker_dir, Path(blocked[0][1]))
        self.assertEqual('700', blocked[0][2])
        self.assertEqual(SENTINEL_CONTENT, result.sentinel_content)

    def assert_marker_path_is_safe(self, result):
        self.assertTrue(result.started_path, result.log)
        self.assertTrue(os.path.isabs(result.started_path))
        marker_path = Path(result.started_path)
        marker_dir = marker_path.parent
        self.assertEqual(result.marker_tmp, marker_dir.parent)
        self.assertNotEqual(result.marker_tmp, marker_dir)
        self.assertEqual('marker', marker_path.name)
        self.assertRegex(
            marker_dir.name,
            r'^andcode-play-offline-started\.[A-Za-z0-9]{6}$')
        self.assert_symlink_attack_was_blocked(result)
        self.assertNotIn('PREEXISTING\t', result.log)
        self.assertTrue(result.marker_seen)
        self.assertTrue(result.marker_events)
        self.assertTrue(
            result.marker_events[0].startswith(f'-s {SERIAL} install '),
            result.marker_events[0])
        self.assertIn('MARKER_BEFORE_FIRST_MUTATION', result.log)
        self.assertFalse(result.marker_exists_after)
        self.assertFalse(result.marker_dir_exists_after)

    def test_offline_failure_runs_diagnostic_only_after_revalidation_and_keeps_failure(self):
        result = self.run_wrapper(report='FAILURES!!!')

        self.assertNotEqual(0, result.returncode)
        self.assertIn('QEMU diagnostic succeeded. Preserving the offline failure.',
                      result.stderr)
        self.assert_marker_path_is_safe(result)
        self.assert_all_adb_calls_pinned(result)

        arguments = result.arguments()
        self.assertIn('am instrument', arguments)
        self.assertIn('install ', arguments)
        self.assertIn('get-state', arguments)
        self.assertIn('getprop ro.kernel.qemu', arguments)
        # Offline and fallback cleanup must also stay on the selected serial.
        self.assertIn('pkill -9 -f', arguments)
        self.assertIn('rm -rf', arguments)
        self.assertIn('push ', arguments)
        self.assertIn('serve', arguments)

        self.assertIn('qemu-experiment-install.txt', result.files)
        self.assertIn('OK:', result.files['qemu-experiment-install.txt'])
        self.assertIn('qemu-proot-health.txt', result.files)
        self.assertIn('200 OK', result.files['qemu-proot-health.txt'])

    def test_success_skips_diagnostic_and_cleans_marker(self):
        result = self.run_wrapper(report='OK (12 tests)')

        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_marker_path_is_safe(result)
        self.assert_all_adb_calls_pinned(result)

        arguments = result.arguments()
        self.assertNotIn('get-state', arguments)
        self.assertNotIn('get-serialno', arguments)
        self.assertNotIn('mktemp', arguments)
        self.assertNotIn('push ', arguments)
        self.assertNotIn('qemu-experiment-install.txt', result.files)
        self.assertNotIn('qemu-proot-health.txt', result.files)

    def test_preflight_rejection_skips_diagnostic_without_marker(self):
        result = self.run_wrapper(report='FAILURES!!!', preinstalled=APP_PACKAGE)

        self.assertNotEqual(0, result.returncode)
        self.assertIn('already installed', result.stderr)
        self.assertIn('failed before the first device mutation', result.stderr)
        self.assert_symlink_attack_was_blocked(result)
        self.assertFalse(result.marker_seen)
        self.assertFalse(result.marker_events)
        self.assertFalse(result.marker_exists_after)
        self.assertFalse(result.marker_dir_exists_after)
        self.assertNotIn('MARKER_BEFORE_FIRST_MUTATION', result.log)
        self.assert_all_adb_calls_pinned(result)

        arguments = result.arguments()
        self.assertNotIn('install ', arguments)
        self.assertNotIn('get-state', arguments)
        self.assertNotIn('get-serialno', arguments)
        self.assertNotIn('mktemp', arguments)
        self.assertNotIn('push ', arguments)
        self.assertEqual(1, arguments.count('getprop ro.kernel.qemu'))

    def test_marker_symlink_race_is_blocked_and_sentinel_is_preserved(self):
        result = self.run_wrapper(report='FAILURES!!!', preinstalled=APP_PACKAGE)

        self.assertNotEqual(0, result.returncode)
        self.assertIn('failed before the first device mutation', result.stderr)
        self.assert_symlink_attack_was_blocked(result)
        self.assertFalse(result.marker_seen)
        self.assertFalse(result.marker_events)
        self.assertFalse(result.marker_exists_after)
        self.assertFalse(result.marker_dir_exists_after)
        self.assertNotIn('get-state', result.arguments())
        self.assertNotIn('qemu-experiment-install.txt', result.files)

    def test_disconnect_before_first_mutation_skips_diagnostic(self):
        result = self.run_wrapper(disconnect_after='getconf PAGE_SIZE')

        self.assertNotEqual(0, result.returncode)
        self.assertIn('failed before the first device mutation', result.stderr)
        self.assertTrue(result.disconnected)
        self.assert_symlink_attack_was_blocked(result)
        self.assertFalse(result.marker_seen)
        self.assertFalse(result.marker_exists_after)
        self.assertFalse(result.marker_dir_exists_after)
        self.assert_all_adb_calls_pinned(result)
        self.assertNotIn('install ', result.arguments())
        self.assertNotIn('get-state', result.arguments())
        self.assertNotIn('get-serialno', result.arguments())
        self.assertNotIn('mktemp', result.arguments())
        self.assertNotIn('devices', [arguments for _, arguments in result.calls])

    def test_disconnect_after_first_mutation_skips_diagnostic_and_never_uses_5556(self):
        result = self.run_wrapper(
            disconnect_after='install --no-streaming app/build/outputs/apk/play/debug/app-play-debug.apk')

        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to revalidate emulator-5554', result.stderr)
        self.assertTrue(result.disconnected)
        self.assertTrue(result.marker_seen)
        self.assertFalse(result.marker_exists_after)
        self.assert_all_adb_calls_pinned(result)

        arguments = result.arguments()
        self.assertIn('get-state', arguments)
        self.assertNotIn('get-serialno', arguments)
        self.assertNotIn('mktemp', arguments)
        self.assertNotIn('push ', arguments)
        self.assertNotIn('serve', arguments)
        self.assertNotIn('qemu-experiment-install.txt', result.files)
        self.assertNotIn('devices', [arguments for _, arguments in result.calls])
        self.assertNotIn(f'-s {OTHER_SERIAL}', arguments)

    def test_revalidation_rejects_non_qemu_before_diagnostic(self):
        result = self.run_wrapper(revalidation_qemu='0')

        self.assertNotEqual(0, result.returncode)
        self.assertIn('no longer an Android emulator', result.stderr)
        self.assertTrue(result.marker_seen)
        self.assertFalse(result.marker_exists_after)
        self.assert_all_adb_calls_pinned(result)
        self.assertIn('get-state', result.arguments())
        self.assertNotIn('mktemp', result.arguments())
        self.assertNotIn('qemu-experiment-install.txt', result.files)

    def test_revalidation_rejects_non_device_get_state_before_diagnostic(self):
        result = self.run_wrapper(get_state='offline')

        self.assertNotEqual(0, result.returncode)
        self.assertIn('no longer available (get-state=offline)', result.stderr)
        self.assertTrue(result.marker_seen)
        self.assertFalse(result.marker_exists_after)
        self.assert_all_adb_calls_pinned(result)
        self.assertNotIn('mktemp', result.arguments())
        self.assertNotIn('qemu-experiment-install.txt', result.files)

    def test_missing_diagnostic_payload_keeps_offline_failure(self):
        result = self.run_wrapper(create_payload=False)

        self.assertNotEqual(0, result.returncode)
        self.assertIn('QEMU diagnostic payload is unavailable. Preserving the offline failure.',
                      result.stderr)
        self.assertTrue(result.marker_seen)
        self.assertFalse(result.marker_exists_after)
        self.assert_all_adb_calls_pinned(result)
        self.assertNotIn('mktemp', result.arguments())
        self.assertNotIn('qemu-experiment-install.txt', result.files)

    def test_rejects_non_emulator_serial_before_any_adb_call(self):
        result = self.run_wrapper(serial='physical-device')

        self.assertEqual(2, result.returncode)
        self.assertIn('A disposable Android emulator is required', result.stderr)
        self.assertEqual([], result.calls)
        self.assertFalse(result.marker_seen)
        self.assertEqual('', result.started_path)

    def test_requires_explicit_serial(self):
        result = self.run_wrapper(with_serial=False)

        self.assertEqual(2, result.returncode)
        self.assertIn('A disposable Android emulator serial must be selected', result.stderr)
        self.assertEqual([], result.calls)
        self.assertFalse(result.marker_seen)
        self.assertEqual('', result.started_path)


if __name__ == '__main__':
    unittest.main()
