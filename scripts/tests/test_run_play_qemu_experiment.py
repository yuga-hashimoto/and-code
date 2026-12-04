import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/run_play_qemu_experiment.sh'
BASE = '/data/local/tmp/andcode-qemu-ci.ABC123'

FAKE_ADB = r'''#!/bin/sh
original="$*"
printf '%s\n' "$original" >> "$FAKE_ADB_CALLS"

if [ "$1" = "get-serialno" ]; then
  printf '%s\n' "$FAKE_ADB_SERIAL"
  exit 0
fi

pinned=0
if [ "$1" = "-s" ]; then
  if [ "$2" != "$FAKE_ADB_SERIAL" ]; then
    printf 'fake adb: unexpected serial target: %s\n' "$2" >&2
    exit 97
  fi
  pinned=1
  shift 2
fi

if [ "$pinned" -ne 1 ]; then
  # Without -s, adb would pick whatever other device is connected. Record the
  # action so a missing pin fails the regression test instead of passing.
  printf '%s\n' "$*" >> "$FAKE_ADB_OTHER_DEVICE_ACTIONS"
  exit 0
fi

if [ "$1" = "push" ]; then
  push_count=0
  if [ -f "$FAKE_ADB_PUSH_COUNT" ]; then
    push_count="$(cat "$FAKE_ADB_PUSH_COUNT")"
  fi
  push_count=$((push_count + 1))
  printf '%s\n' "$push_count" > "$FAKE_ADB_PUSH_COUNT"
  if [ -n "${FAKE_ADB_DISCONNECT_AFTER_PUSH:-}" ] &&
      [ "$push_count" -gt "$FAKE_ADB_DISCONNECT_AFTER_PUSH" ]; then
    : > "$FAKE_ADB_DISCONNECTED"
  fi
fi

if [ -f "$FAKE_ADB_DISCONNECTED" ]; then
  printf '%s\n' "$original" >> "$FAKE_ADB_AFTER_DISCONNECT"
  printf "error: device '%s' not found\n" "$FAKE_ADB_SERIAL" >&2
  exit 1
fi

if [ "$1" = "shell" ]; then
  case "$*" in
    *"getprop ro.kernel.qemu"*)
      if [ -n "${FAKE_ADB_QEMU_FAIL:-}" ]; then
        printf 'fake adb: getprop failed\n' >&2
        exit 1
      fi
      printf '%s\n' "${FAKE_ADB_QEMU-1}" ;;
    *"mktemp -d /data/local/tmp/andcode-qemu-ci."*)
      if [ -n "${FAKE_ADB_MKTEMP_FAIL:-}" ]; then
        printf 'fake adb: mktemp failed\n' >&2
        exit 1
      fi
      printf '%s\n' "${FAKE_ADB_MKTEMP_BASE-/data/local/tmp/andcode-qemu-ci.ABC123}" ;;
    *exec*serve*)
      # Keep the backgrounded server process alive until the script kills it.
      exec /bin/sleep 300 ;;
    *"GET /global/health"*)
      printf 'HTTP/1.0 200 OK\n\n' ;;
    *"nc -z -w 1"*)
      exit 1 ;;
    *"--version"*)
      printf '1.19.6\n' ;;
    *install.sh*)
      printf 'OK: synthetic install complete\n' ;;
    *"cat "*server.pid*)
      # A regression that trusts this file would receive a hostile PID.
      printf '%s\n' "${FAKE_SERVER_PID:-12345}" ;;
    *) : ;;
  esac
  exit 0
fi

if [ "$1" = "logcat" ]; then
  printf 'synthetic logcat\n'
  exit 0
fi

exit 0
'''

FAKE_SLEEP = '#!/bin/sh\nexit 0\n'


class QemuExperimentDeviceIsolationTest(unittest.TestCase):
    def run_script(self, serial='emulator-5554', disconnect_after_push=None,
                   qemu='1',
                   mktemp_base=BASE,
                   qemu_fails=False, mktemp_fails=False,
                   server_pid='12345'):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            sleep = temporary / 'sleep'
            sleep.write_text(FAKE_SLEEP)
            sleep.chmod(0o755)

            result_dir = temporary / 'results'
            calls_path = temporary / 'adb-calls'
            other_device_path = temporary / 'other-device-actions'
            after_disconnect_path = temporary / 'after-disconnect-calls'
            push_count_path = temporary / 'push-count'
            disconnected_path = temporary / 'disconnected'

            environment = os.environ.copy()
            environment.update({
                'PATH': str(temporary) + os.pathsep + environment['PATH'],
                'RUNNER_TEMP': str(result_dir),
                'PLAY_QEMU_EXPERIMENT_PAYLOAD': str(temporary / 'payload'),
                'FAKE_ADB_SERIAL': serial,
                'FAKE_ADB_QEMU': qemu,
                'FAKE_ADB_MKTEMP_BASE': mktemp_base,
                'FAKE_SERVER_PID': server_pid,
                'FAKE_ADB_CALLS': str(calls_path),
                'FAKE_ADB_OTHER_DEVICE_ACTIONS': str(other_device_path),
                'FAKE_ADB_AFTER_DISCONNECT': str(after_disconnect_path),
                'FAKE_ADB_PUSH_COUNT': str(push_count_path),
                'FAKE_ADB_DISCONNECTED': str(disconnected_path),
            })
            if qemu_fails:
                environment['FAKE_ADB_QEMU_FAIL'] = '1'
            if mktemp_fails:
                environment['FAKE_ADB_MKTEMP_FAIL'] = '1'
            if disconnect_after_push is not None:
                environment['FAKE_ADB_DISCONNECT_AFTER_PUSH'] = str(
                    disconnect_after_push)

            result = subprocess.run(
                ['bash', str(SCRIPT)], cwd=ROOT, env=environment,
                capture_output=True, text=True, timeout=30)
            return {
                'result': result,
                'calls': calls_path.read_text().splitlines()
                if calls_path.exists() else [],
                'other_device_actions': other_device_path.read_text()
                if other_device_path.exists() else '',
                'after_disconnect': after_disconnect_path.read_text().splitlines()
                if after_disconnect_path.exists() else [],
                'result_dir_created': result_dir.exists(),
                'logcat_created': (
                    result_dir / 'qemu-experiment-logcat.txt').exists(),
            }

    def assert_all_calls_are_pinned(self, calls, serial='emulator-5554'):
        self.assertTrue(calls)
        self.assertEqual('get-serialno', calls[0])
        for call in calls[1:]:
            self.assertTrue(call.startswith(f'-s {serial} '), call)

    def pkill_patterns(self, calls):
        patterns = {}
        for call in calls:
            match = re.search(r"pkill -9 -f '([^']+)'", call)
            if match is None:
                continue
            pattern = match.group(1)
            if 'qemu-x86_64' in pattern:
                patterns['qemu-x86_64'] = pattern
            elif 'proot-server' in pattern:
                patterns['proot-server.sh'] = pattern
        return patterns

    def ere_matches(self, pattern, command_line):
        # pkill -f takes a POSIX extended regex. Check it locally with grep -E
        # instead of signalling any host or device process.
        result = subprocess.run(
            ['grep', '-Eq', '-e', pattern],
            input=command_line + '\n', text=True, capture_output=True)
        self.assertIn(
            result.returncode, (0, 1),
            f'grep rejected pkill pattern {pattern!r}: {result.stderr}')
        return result.returncode == 0

    def assert_stops_only_base_path_processes(self, calls, base=BASE):
        for call in calls:
            # A bare kill would target whatever process owns that PID now.
            self.assertNotRegex(call, r'\bshell\s+kill\b')
            self.assertNotRegex(call, r'\bkill\s+[0-9]+\b')
            self.assertFalse(
                'cat ' in call and 'server.pid' in call,
                f'unexpected server.pid read: {call}')
        stop_calls = [call for call in calls if 'pkill' in call]
        self.assertTrue(stop_calls)
        escaped_base = base.replace('.', '[.]')
        for call in stop_calls:
            self.assertNotIn(base, call)
            self.assertIn(escaped_base, call)
            self.assertIn('[/]', call)
            self.assertIn('(^|[[:space:]])', call)
            self.assertIn('([[:space:]]|$)', call)
        self.assertTrue(any('qemu-x86_64' in call for call in stop_calls))
        self.assertTrue(any('proot-server[.]sh' in call for call in stop_calls))

    def test_pkill_patterns_match_only_the_exact_base_and_argument_boundary(self):
        patterns = self.pkill_patterns(self.run_script()['calls'])
        self.assertEqual(
            {'qemu-x86_64', 'proot-server.sh'}, set(patterns))
        qemu = patterns['qemu-x86_64']
        proot = patterns['proot-server.sh']

        self.assertTrue(self.ere_matches(
            qemu, f'{BASE}/qemu-x86_64 -U LD_LIBRARY_PATH'))
        self.assertTrue(self.ere_matches(qemu, f'{BASE}/qemu-x86_64'))
        self.assertTrue(self.ere_matches(
            qemu,
            f'LD_LIBRARY_PATH=/x {BASE}/qemu-x86_64 -U LD_LIBRARY_PATH'))
        # The dot in the base is literal, not a wildcard.
        self.assertFalse(self.ere_matches(
            qemu,
            '/data/local/tmp/andcode-qemu-ciXABC123/qemu-x86_64 '
            '-U LD_LIBRARY_PATH'))
        # The base path must begin at an argument boundary; a longer path that
        # merely ends with this run's base is a different directory.
        self.assertFalse(self.ere_matches(
            qemu,
            '/data/local/tmp/other/data/local/tmp/andcode-qemu-ci.ABC123/'
            'qemu-x86_64 --arg'))
        # The executable name ends at an argument boundary.
        self.assertFalse(self.ere_matches(
            qemu, f'{BASE}/qemu-x86_64-other -U LD_LIBRARY_PATH'))
        self.assertFalse(self.ere_matches(
            qemu, f'{BASE}/qemu-x86_64.suffix'))
        self.assertFalse(self.ere_matches(
            qemu, '/data/local/tmp/andcode-qemu-ci.ABC1234/qemu-x86_64'))
        # `[/]` in the pattern keeps pkill from matching its own command line.
        self.assertFalse(self.ere_matches(qemu, f"pkill -9 -f '{qemu}'"))

        self.assertTrue(self.ere_matches(
            proot, f'sh {BASE}/proot-server.sh {BASE}'))
        self.assertTrue(self.ere_matches(proot, f'{BASE}/proot-server.sh'))
        self.assertFalse(self.ere_matches(
            proot,
            '/data/local/tmp/andcode-qemu-ciXABC123/proot-server.sh '
            f'{BASE}'))
        self.assertFalse(self.ere_matches(
            proot,
            f'/data/local/tmp/other{BASE}/proot-server.sh {BASE}'))
        self.assertFalse(self.ere_matches(
            proot, f'{BASE}/proot-server.sh.orig {BASE}'))
        self.assertFalse(self.ere_matches(
            proot, f'{BASE}/proot-serverXsh {BASE}'))
        self.assertFalse(self.ere_matches(
            proot, f"pkill -9 -f '{proot}'"))

    def assert_failed_before_device_mutation(self, outcome, stderr_fragment):
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn(stderr_fragment, result.stderr)
        self.assertEqual('', outcome['other_device_actions'])
        self.assertFalse(outcome['result_dir_created'])
        self.assertFalse(outcome['logcat_created'])
        self.assertEqual([], outcome['after_disconnect'])
        for call in outcome['calls']:
            for forbidden in ('push', 'shell mkdir', 'shell chmod',
                              'shell tar', 'shell pkill', 'shell kill',
                              'shell rm -rf', 'logcat', 'shell echo'):
                self.assertNotIn(forbidden, call)

    def test_every_adb_call_is_pinned_to_the_verified_emulator(self):
        outcome = self.run_script()
        result = outcome['result']
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_all_calls_are_pinned(outcome['calls'])
        self.assertEqual('', outcome['other_device_actions'])
        self.assertIn('-s emulator-5554 shell getprop ro.kernel.qemu',
                      outcome['calls'])
        self.assertTrue(any('pkill' in call for call in outcome['calls']))
        self.assertTrue(any('rm -rf' in call for call in outcome['calls']))
        self.assert_stops_only_base_path_processes(outcome['calls'])

    def test_never_kills_a_pid_from_server_pid_file(self):
        # 0/1 are the remote shell's special PIDs; 4242 models a PID that was
        # valid for an earlier run but has since been reused by another process.
        for server_pid in ('0', '1', '4242'):
            with self.subTest(server_pid=server_pid):
                outcome = self.run_script(server_pid=server_pid)
                result = outcome['result']
                self.assertEqual(0, result.returncode, result.stderr)
                self.assert_all_calls_are_pinned(outcome['calls'])
                self.assert_stops_only_base_path_processes(outcome['calls'])

    def test_disconnect_never_moves_push_shell_pkill_or_delete_to_another_device(self):
        outcome = self.run_script(disconnect_after_push=2)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assert_all_calls_are_pinned(outcome['calls'])
        self.assertEqual('', outcome['other_device_actions'])

        after = outcome['after_disconnect']
        self.assertTrue(
            any(f'-s emulator-5554 push ' in call for call in after), after)
        self.assertTrue(any('shell pkill' in call for call in after), after)
        self.assertTrue(any('shell rm -rf' in call for call in after), after)
        for call in after:
            self.assertTrue(call.startswith('-s emulator-5554 '), call)

    def test_refuses_non_emulator_serial_before_any_device_mutation(self):
        outcome = self.run_script(serial='physical-device')
        self.assert_failed_before_device_mutation(
            outcome, 'disposable Android emulator is required')
        self.assertEqual(['get-serialno'], outcome['calls'])

    def test_refuses_serial_with_an_unexpected_suffix(self):
        outcome = self.run_script(serial='emulator-5554;physical-device')
        self.assert_failed_before_device_mutation(
            outcome, 'disposable Android emulator is required')
        self.assertEqual(['get-serialno'], outcome['calls'])

    def test_refuses_serial_with_a_non_four_digit_emulator_number(self):
        for serial in ('emulator-555', 'emulator-55545', 'emulator-5554x',
                       'EMULATOR-5554', 'emulator-5554 '):
            with self.subTest(serial=serial):
                outcome = self.run_script(serial=serial)
                self.assert_failed_before_device_mutation(
                    outcome, 'disposable Android emulator is required')
                self.assertEqual(['get-serialno'], outcome['calls'])

    def test_requires_ro_kernel_qemu_one_before_any_device_mutation(self):
        for qemu in ('0', '', 'yes', '1 '):
            with self.subTest(qemu=qemu):
                outcome = self.run_script(qemu=qemu)
                self.assert_failed_before_device_mutation(
                    outcome, 'ro.kernel.qemu=')
                self.assertEqual([
                    'get-serialno',
                    '-s emulator-5554 shell getprop ro.kernel.qemu',
                ], outcome['calls'])

    def test_refuses_when_ro_kernel_qemu_cannot_be_read(self):
        outcome = self.run_script(qemu_fails=True)
        self.assert_failed_before_device_mutation(
            outcome, 'Unable to read ro.kernel.qemu')
        self.assertEqual([
            'get-serialno',
            '-s emulator-5554 shell getprop ro.kernel.qemu',
        ], outcome['calls'])

    def test_refuses_unexpected_mktemp_result_without_cleanup(self):
        prefix = '/data/local/tmp/andcode-qemu-ci.'
        for base in (
                '',
                prefix + 'ABC12',
                prefix + 'ABC1234',
                prefix + 'ABC-12',
                prefix + 'ABC_12',
                prefix + 'ABC12/',
                prefix + "ABC12'",
                prefix + 'ABC123;physical-device',
                '/tmp/andcode-qemu-ci.ABC123',
                prefix + 'ABC123\n' + prefix + 'DEF456'):
            with self.subTest(base=base):
                outcome = self.run_script(mktemp_base=base)
                self.assert_failed_before_device_mutation(
                    outcome, 'Unable to create experiment directory')
                self.assertEqual([
                    'get-serialno',
                    '-s emulator-5554 shell getprop ro.kernel.qemu',
                    '-s emulator-5554 shell mktemp -d '
                    '/data/local/tmp/andcode-qemu-ci.XXXXXX',
                ], outcome['calls'])

    def test_refuses_when_mktemp_command_fails_without_cleanup(self):
        outcome = self.run_script(mktemp_fails=True)
        self.assert_failed_before_device_mutation(
            outcome, 'Unable to create experiment directory')
        self.assertEqual([
            'get-serialno',
            '-s emulator-5554 shell getprop ro.kernel.qemu',
            '-s emulator-5554 shell mktemp -d '
            '/data/local/tmp/andcode-qemu-ci.XXXXXX',
        ], outcome['calls'])


if __name__ == '__main__':
    unittest.main()

