import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / 'scripts/run_play_arm32_emulator.sh'
WORKFLOW = ROOT / '.github/workflows/play-validation.yml'
OUTER_TIMEOUT_SECONDS = 30

FAKE_ADB = r'''#!/bin/sh
printf '%s\n' "$*" >> "$FAKE_ADB_CALLS"
if [ "$1" = devices ]; then
  printf 'List of devices attached\n'
  if [ -n "${FAKE_ADB_DEVICES:-}" ]; then
    printf '%s\tdevice\n' "$FAKE_ADB_DEVICES"
  fi
  exit 0
fi
case "$*" in
  *"logcat -d -t 3000"*)
    printf 'partial diagnostic\n'
    exit "${FAKE_BOOT_LOGCAT_STATUS:-0}" ;;
  *"shell am get-started-user-state 0"*) printf '%s\n' "${FAKE_USER_STATE:-RUNNING_UNLOCKED}" ;;
  *"shell pidof system_server"*) printf '%s\n' "${FAKE_FRAMEWORK_PID-123}" ;;
  *"shell pm path android"*)
    if [ "${FAKE_PACKAGE_READY:-1}" -eq 1 ]; then
      printf 'package:/system/framework/framework-res.apk\n'
    else
      printf 'package service is still starting\n' >&2
      exit 1
    fi ;;
  *"getprop sys.boot_completed"*)
    case "${FAKE_BOOT_MODE:-value}" in
      empty) printf '\n' ;;
      counter)
        count=0
        if [ -f "$FAKE_BOOT_COUNTER" ]; then count="$(cat "$FAKE_BOOT_COUNTER")"; fi
        count=$((count + 1))
        printf '%s\n' "$count" > "$FAKE_BOOT_COUNTER"
        if [ "$count" -ge "${FAKE_BOOT_AFTER:-2}" ]; then
          printf '1\n'
        else
          printf '\n'
        fi
        ;;
      file)
        if [ -f "$FAKE_BOOT_COMPLETE_FILE" ]; then
          printf '1\n'
        else
          printf '\n'
        fi
        ;;
      *)
        # Do not report boot success before the fake emulator has recorded its
        # argv; otherwise the launcher can win the race and clean up first.
        if [ -n "${FAKE_EMULATOR_ARGS:-}" ] && [ ! -f "$FAKE_EMULATOR_ARGS" ]; then
          printf '\n'
        else
          # Flip the owner reported by the fake lsof only once boot succeeds,
          # so the launcher's pre-research re-check is what observes the
          # takeover rather than the first ownership gate.
          if [ -n "${FAKE_ADB_OWNER_SWITCH_FILE:-}" ] &&
             [ "${FAKE_BOOT_COMPLETED-1}" = 1 ]; then
            : > "$FAKE_ADB_OWNER_SWITCH_FILE"
          fi
          printf '%s\n' "${FAKE_BOOT_COMPLETED-1}"
        fi
        ;;
    esac
    ;;
esac
'''

FAKE_EMULATOR_TEMPLATE = '''#!/bin/sh
printf '%s\\n' "$$" > "$FAKE_EMULATOR_PID"
printf '%s\\n' "$@" > "$FAKE_EMULATOR_ARGS"
port=''
previous=''
for argument in "$@"; do
  if [ "$previous" = -port ]; then port="$argument"; fi
  previous="$argument"
done
if [ "${FAKE_SKIP_PORT_LISTENER:-0}" != 1 ]; then
  python3 -c '
import os
import socket
import sys
import time
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
sock.bind(("127.0.0.1", int(sys.argv[1])))
sock.listen(8)
with open(sys.argv[2], "w", encoding="ascii") as handle:
    handle.write(str(os.getpid()))
while not os.path.exists(sys.argv[3]):
    time.sleep(0.05)
' "$port" "$FAKE_EMULATOR_LISTENER_PID" "$FAKE_LISTENER_STOP_FILE" &
  listener_pid=$!
  trap 'kill "$listener_pid" 2>/dev/null || true' EXIT
fi
__BODY__
'''


def process_is_running(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


class Arm32EmulatorWatchdogTest(unittest.TestCase):
    def bind_conflicting_port(self, offset=0):
        """Bind one half of a free emulator port pair and keep it open."""
        for port in range(5600, 9998, 2):
            probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                probe.bind(('127.0.0.1', port + 1 - offset))
            except OSError:
                probe.close()
                continue
            probe.close()
            sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                sock.bind(('127.0.0.1', port + offset))
            except OSError:
                sock.close()
                continue
            sock.listen(1)
            return sock, port
        self.fail('unable to find a free emulator port pair for the test')

    def run_launcher(self, body, boot_mode='value', boot_completed='1',
                     command='printf "%s" "$ANDROID_SERIAL" > "$FAKE_MARKER"; exit 0',
                     overrides=None, timeout=OUTER_TIMEOUT_SECONDS,
                     fake_setsid_delay=None, fake_setsid_mode='before',
                     signal_after_startup=False, port_takeover=False,
                     owner_takeover_after_boot=False,
                     fake_lsof_exit=None, fake_lsof_pid=None):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            emulator = temporary / 'emulator'
            emulator.write_text(FAKE_EMULATOR_TEMPLATE.replace('__BODY__', body))
            emulator.chmod(0o755)
            adb = temporary / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            if (fake_lsof_exit is not None or fake_lsof_pid is not None
                    or port_takeover or owner_takeover_after_boot):
                fake_lsof = temporary / 'lsof'
                if port_takeover:
                    # Before the test's foreign listener exists, report the
                    # same thing real lsof reports for a free port: exit 1 and
                    # no output. Once the takeover is ready, always report the
                    # test process, which is outside the launcher's process
                    # group. This removes the race between the fake emulator's
                    # listener exiting and lsof sampling its PID.
                    fake_lsof.write_text(
                        '#!/bin/sh\n'
                        'if [ ! -f "$FAKE_LSOF_OWNER_MARKER" ]; then\n'
                        '  exit 1\n'
                        'fi\n'
                        'printf "%s\\n" "$FAKE_LSOF_OWNER_PID"\n')
                elif owner_takeover_after_boot:
                    # Report the emulator's own listener first so the initial
                    # ownership gate passes. The fake adb creates the switch
                    # file when it reports boot=1; from then on report this
                    # test process, which is outside the launcher's group. The
                    # pre-research re-check must fail closed on that owner.
                    fake_lsof.write_text(
                        '#!/bin/sh\n'
                        'if [ -f "$FAKE_ADB_OWNER_SWITCH_FILE" ]; then\n'
                        '  printf "%s\\n" "$FAKE_LSOF_OWNER_PID"\n'
                        '  exit 0\n'
                        'fi\n'
                        'if [ -s "$FAKE_EMULATOR_LISTENER_PID" ]; then\n'
                        '  cat "$FAKE_EMULATOR_LISTENER_PID"\n'
                        '  exit 0\n'
                        'fi\n'
                        'exit 1\n')
                elif fake_lsof_pid is not None:
                    # Simulate lsof sampling an owner PID that exits before the
                    # launcher can call getpgid(2) on it.
                    fake_lsof.write_text(
                        '#!/bin/sh\n'
                        f'printf "%s\\n" {int(fake_lsof_pid)}\n')
                else:
                    fake_lsof.write_text(
                        f'#!/bin/sh\nexit {int(fake_lsof_exit)}\n')
                fake_lsof.chmod(0o755)
            if fake_setsid_delay is not None:
                fake_python = temporary / 'python3'
                # The shell invokes `python3 -c CODE READY EMULATOR ...`, and this
                # PATH shim is a script, so Python sees:
                #   [shim, '-c', CODE, READY, EMULATOR, ...]
                fake_python.write_text(
                    f'#!{sys.executable}\n'
                    'import os\n'
                    'import sys\n'
                    'import time\n'
                    'if any("os.setsid" in argument for argument in sys.argv[1:]):\n'
                    '    with open(os.environ["FAKE_PYTHON_PID"], "w", encoding="ascii") as handle:\n'
                    '        handle.write(str(os.getpid()))\n'
                    '    mode = os.environ.get("FAKE_SETSID_MODE", "before")\n'
                    '    if mode == "after":\n'
                    '        os.setsid()\n'
                    '        if os.getpgrp() != os.getpid():\n'
                    '            raise SystemExit("fake wrapper did not become a group leader")\n'
                    '        child = os.fork()\n'
                    '        if child == 0:\n'
                    '            time.sleep(300)\n'
                    '            os._exit(0)\n'
                    '        with open(os.environ["FAKE_SETSID_CHILD_PID"], "w", encoding="ascii") as handle:\n'
                    '            handle.write(str(child))\n'
                    '        with open(os.environ["FAKE_SETSID_MARKER"], "w", encoding="ascii") as handle:\n'
                    '            handle.write(str(os.getpid()))\n'
                    '        time.sleep(float(os.environ["FAKE_SETSID_DELAY_SECONDS"]))\n'
                    '        with open(sys.argv[3], "w", encoding="ascii") as ready:\n'
                    '            ready.write(str(os.getpid()))\n'
                    '            ready.flush()\n'
                    '            os.fsync(ready.fileno())\n'
                    '        os.execv(sys.argv[4], sys.argv[4:])\n'
                    '    else:\n'
                    '        time.sleep(float(os.environ["FAKE_SETSID_DELAY_SECONDS"]))\n'
                    '        os.execv(sys.executable, [sys.executable] + sys.argv[1:])\n'
                    'else:\n'
                    '    os.execv(sys.executable, [sys.executable] + sys.argv[1:])\n')
                fake_python.chmod(0o755)
            log = temporary / 'emulator.log'
            experiment = temporary / 'experiment.txt'
            calls = temporary / 'adb-calls'
            args = temporary / 'emulator-args'
            emulator_pid = temporary / 'emulator.pid'
            child_pid = temporary / 'child.pid'
            python_pid = temporary / 'python.pid'
            listener_pid = temporary / 'listener.pid'
            setsid_marker = temporary / 'setsid.marker'
            setsid_child_pid = temporary / 'setsid-child.pid'
            stop_listener = temporary / 'stop-listener'
            boot_complete = temporary / 'boot-complete'
            lsof_owner_marker = temporary / 'lsof-owner-ready'
            owner_switch = temporary / 'owner-switch'
            marker = temporary / 'marker'
            counter = temporary / 'boot-counter'
            environment = os.environ.copy()
            environment.update({
                'PATH': str(temporary) + os.pathsep + environment['PATH'],
                'PLAY_ARM32_EMULATOR': str(emulator),
                'PLAY_ARM32_AVD': 'test',
                'PLAY_ARM32_SERIAL': 'emulator-5554',
                'PLAY_ARM32_EMULATOR_LOG': str(log),
                'PLAY_ARM32_EXPERIMENT_FILE': str(experiment),
                'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '5',
                'PLAY_ARM32_POLL_SECONDS': '1',
                'PLAY_ARM32_ADB_TIMEOUT_SECONDS': '2',
                'PLAY_ARM32_READY_TIMEOUT_SECONDS': '5',
                'PLAY_LOADER32_ARM_ACCEL': 'tcg',
                'ANDROID_I_WANT_MY_TCG': 'yes',
                'FAKE_ADB_CALLS': str(calls),
                'FAKE_EMULATOR_ARGS': str(args),
                'FAKE_EMULATOR_PID': str(emulator_pid),
                'FAKE_EMULATOR_CHILD_PID': str(child_pid),
                'FAKE_EMULATOR_LISTENER_PID': str(listener_pid),
                'FAKE_PYTHON_PID': str(python_pid),
                'FAKE_SETSID_MARKER': str(setsid_marker),
                'FAKE_SETSID_CHILD_PID': str(setsid_child_pid),
                'FAKE_SETSID_MODE': fake_setsid_mode,
                'FAKE_SETSID_DELAY_SECONDS': str(fake_setsid_delay or 0),
                'FAKE_BOOT_MODE': boot_mode,
                'FAKE_BOOT_COMPLETED': boot_completed,
                'FAKE_BOOT_COUNTER': str(counter),
                'FAKE_BOOT_COMPLETE_FILE': str(boot_complete),
                'FAKE_LISTENER_STOP_FILE': str(stop_listener),
                'FAKE_LSOF_OWNER_MARKER': str(lsof_owner_marker),
                'FAKE_LSOF_OWNER_PID': str(os.getpid()),
                'FAKE_MARKER': str(marker),
            })
            if owner_takeover_after_boot:
                environment['FAKE_ADB_OWNER_SWITCH_FILE'] = str(owner_switch)
            if overrides:
                environment.update(overrides)
            if port_takeover:
                # The fake emulator starts without a console listener. Once it
                # is running, the test process binds the port and becomes the
                # foreign owner. A fake lsof reports that PID only after the
                # bind, so the launcher always observes either "no listener"
                # or a stable foreign owner, never a transient PID from a
                # listener that exited between lsof and getpgid.
                environment['FAKE_SKIP_PORT_LISTENER'] = '1'
            argv = ['bash', str(RUNNER), '--', 'bash', '-c', command]

            # After the fake emulator has started, bind its console port from
            # the test process. The test process is outside the launcher's
            # generated process group, so the launcher must refuse to run
            # research.
            takeover = {'socket': None, 'error': None}
            finished = threading.Event()
            takeover_thread = None
            if port_takeover:
                serial = environment['PLAY_ARM32_SERIAL']
                port = int(serial.rsplit('-', 1)[1])

                def take_over_port():
                    deadline = time.monotonic() + 5
                    while not args.exists():
                        if finished.is_set():
                            return
                        if time.monotonic() >= deadline:
                            takeover['error'] = RuntimeError(
                                'fake emulator never started')
                            return
                        time.sleep(0.02)
                    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                    while time.monotonic() < deadline:
                        try:
                            sock.bind(('127.0.0.1', port))
                        except OSError:
                            if finished.is_set():
                                sock.close()
                                return
                            time.sleep(0.02)
                        else:
                            sock.listen(1)
                            takeover['socket'] = sock
                            lsof_owner_marker.write_text('ready')
                            return
                    sock.close()
                    takeover['error'] = RuntimeError(
                        'foreign listener could not take over the console port')

                takeover_thread = threading.Thread(
                    target=take_over_port, daemon=True)
                takeover_thread.start()

            started = time.monotonic()
            if signal_after_startup:
                wait_file = (setsid_marker if fake_setsid_mode == 'after'
                             else python_pid)
                process = subprocess.Popen(
                    argv, cwd=ROOT, env=environment, stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE, text=True)
                launch_deadline = time.monotonic() + 5
                while time.monotonic() < launch_deadline:
                    if wait_file.exists() or process.poll() is not None:
                        break
                    time.sleep(0.05)
                process.terminate()
                try:
                    stdout, stderr = process.communicate(timeout=timeout)
                except subprocess.TimeoutExpired:
                    for path in (python_pid, setsid_child_pid, child_pid,
                                 emulator_pid):
                        if not path.exists():
                            continue
                        try:
                            os.kill(int(path.read_text().strip()), signal.SIGKILL)
                        except (ProcessLookupError, ValueError):
                            pass
                    process.kill()
                    process.communicate()
                    self.fail('SIGTERM cleanup did not finish within the outer timeout')
                result = subprocess.CompletedProcess(
                    process.args, process.returncode, stdout, stderr)
            else:
                result = subprocess.run(
                    argv, cwd=ROOT, env=environment, capture_output=True,
                    text=True, timeout=timeout)
            finished.set()
            if takeover_thread is not None:
                takeover_thread.join(timeout=5)
                if takeover['socket'] is not None:
                    takeover['socket'].close()
                self.assertIsNone(takeover['error'])
            elapsed = time.monotonic() - started
            pids = []
            for path in (emulator_pid, child_pid, python_pid, listener_pid,
                         setsid_child_pid):
                if path.exists():
                    try:
                        pids.append(int(path.read_text().strip()))
                    except ValueError:
                        pass
            return {
                'result': result,
                'elapsed': elapsed,
                'args': args.read_text().splitlines() if args.exists() else [],
                'calls': calls.read_text() if calls.exists() else '',
                'log': log.read_text(errors='replace') if log.exists() else '',
                'experiment': experiment.read_text(errors='replace') if experiment.exists() else '',
                'marker': marker.read_text() if marker.exists() else None,
                'setsid_marker': setsid_marker.exists(),
                'setsid_child_pid': (
                    int(setsid_child_pid.read_text().strip())
                    if setsid_child_pid.exists() else None),
                'pids': pids,
            }

    def assert_process_gone(self, pid):
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            if not process_is_running(pid):
                return
            time.sleep(0.05)
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            return
        self.fail(f'process {pid} survived the watchdog cleanup')

    def test_boots_with_explicit_tcg_and_records_unverified_graphics_experiment(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n")
        result = outcome['result']
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(
            ['-port', '5554', '-avd', 'test', '-cores', '2', '-no-window',
             '-gpu', 'swiftshader', '-no-audio', '-no-boot-anim',
             '-memory', '4096', '-no-snapshot', '-accel', 'off',
             '-feature', '-HVF', '-no-metrics', '-show-kernel', '-verbose'],
            outcome['args'])
        self.assertEqual('emulator-5554', outcome['marker'])
        self.assertIn('startup_process_group=confirmed', outcome['experiment'])
        self.assertIn('console_owner_check=listen-owner-in-launched-process-group',
                      outcome['experiment'])
        self.assertIn('isolation_assumption=dedicated-ci-runner',
                      outcome['experiment'])
        self.assertIn('residual_toctou=owner-check-not-atomic-with-adb-or-research',
                      outcome['experiment'])
        self.assertIn('console_owner_rechecked=yes', outcome['experiment'])
        self.assertIn('console_owner_verified_at=immediately before the research command',
                      outcome['experiment'])
        self.assertIn('unverified=true', outcome['experiment'])
        self.assertIn('candidate=-gpu swiftshader; kernel console enabled',
                      outcome['experiment'])
        self.assertIn('hvf_suppression=not-proven', outcome['experiment'])
        self.assertIn('aarch32_prerequisite=required', outcome['experiment'])
        self.assertIn('loader_comparison=required', outcome['experiment'])
        self.assertIn('sentinel_verification=external', outcome['experiment'])
        self.assertIn('verification_by_launcher=not-performed', outcome['experiment'])
        self.assertIn('package_manager_ready_polls=3', outcome['experiment'])
        self.assertEqual(3, outcome['calls'].count('shell pm path android'))
        self.assertIn('status=command-exit-ok', outcome['experiment'])
        self.assertNotIn('status=passed', outcome['experiment'])
        self.assertIn('hvf_request_seen=no', outcome['experiment'])
        self.assertIn('command_exit=0', outcome['experiment'])
        self.assertIn('getprop sys.boot_completed', outcome['calls'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_startup_readiness_handshake_allows_a_slow_setsid(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            fake_setsid_delay=1)
        result = outcome['result']
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertGreaterEqual(outcome['elapsed'], 1.0)
        self.assertIn('startup_process_group=confirmed', outcome['experiment'])
        self.assertEqual('emulator-5554', outcome['marker'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_startup_race_before_setsid_fails_bounded_and_cleans_up(self):
        outcome = self.run_launcher(
            "printf 'should not start\\n'\nsleep 30\n",
            overrides={'PLAY_ARM32_READY_TIMEOUT_SECONDS': '1'},
            fake_setsid_delay=30)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        self.assertIn('did not confirm its own process group', result.stderr)
        self.assertEqual([], outcome['args'])
        self.assertIsNone(outcome['marker'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertIn(
            'failure=emulator did not confirm its own process group',
            outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_sigterm_during_startup_race_is_bounded_and_cleans_up(self):
        outcome = self.run_launcher(
            "printf 'should not start\\n'\nsleep 30\n",
            overrides={'PLAY_ARM32_READY_TIMEOUT_SECONDS': '30'},
            fake_setsid_delay=30, signal_after_startup=True)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        self.assertTrue(outcome['pids'], 'SIGTERM was not delivered during startup')
        self.assertEqual([], outcome['args'])
        self.assertIsNone(outcome['marker'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_sigterm_after_setsid_before_readiness_reaps_group_descendants(self):
        outcome = self.run_launcher(
            "printf 'should not start\\n'\nsleep 30\n",
            overrides={'PLAY_ARM32_READY_TIMEOUT_SECONDS': '30'},
            fake_setsid_delay=30, fake_setsid_mode='after',
            signal_after_startup=True)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        # The child is forked only after os.setsid(), while the fake wrapper is
        # still sleeping before it writes the readiness record.
        self.assertTrue(outcome['setsid_marker'], 'setsid was not reached')
        self.assertIsNotNone(
            outcome['setsid_child_pid'],
            'post-setsid descendant was not created')
        self.assertIn(outcome['setsid_child_pid'], outcome['pids'])
        self.assertEqual([], outcome['args'])
        self.assertIsNone(outcome['marker'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_console_port_takeover_after_startup_skips_research(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            port_takeover=True)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        self.assertIn('console port', result.stderr)
        # The test process owns the port in a different process group. The fake
        # lsof reports that stable PID only after the bind, so this must be a
        # foreign-owner refusal rather than a transient acquisition failure.
        self.assertIn(
            f"owned by PID {os.getpid()} in process group", result.stderr)
        self.assertIn("not this runner's process group", result.stderr)
        self.assertIn('before reading adb device state', result.stderr)
        self.assertNotIn('Unable to acquire the LISTEN owner', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertNotIn('getprop sys.boot_completed', outcome['calls'])
        self.assertIn('startup_process_group=confirmed', outcome['experiment'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertNotIn('status=command-exit-ok', outcome['experiment'])
        self.assertNotIn('command_exit=0', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_console_port_takeover_after_boot_fails_closed_before_research(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            owner_takeover_after_boot=True)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        self.assertIn('console port', result.stderr)
        # The first gate accepts the emulator's own listener. Only after the
        # fake adb reports boot=1 does the fake lsof switch to this test
        # process, so the refusal must come from the re-check immediately
        # before the research command, not from the pre-adb gate.
        self.assertIn(
            f"owned by PID {os.getpid()} in process group", result.stderr)
        self.assertIn("not this runner's process group", result.stderr)
        self.assertIn('immediately before the research command', result.stderr)
        self.assertNotIn('before reading adb device state', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertIn('getprop sys.boot_completed', outcome['calls'])
        self.assertIn('startup_process_group=confirmed', outcome['experiment'])
        self.assertIn(
            'console_owner_check=listen-owner-in-launched-process-group',
            outcome['experiment'])
        self.assertIn('console_owner_pid=', outcome['experiment'])
        self.assertIn('boot_completed=yes', outcome['experiment'])
        self.assertNotIn('console_owner_rechecked=yes', outcome['experiment'])
        self.assertNotIn('console_owner_verified_pid=', outcome['experiment'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertNotIn('status=command-exit-ok', outcome['experiment'])
        self.assertNotIn('command_exit=0', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_console_owner_acquisition_failure_is_fail_closed(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            overrides={'PLAY_ARM32_READY_TIMEOUT_SECONDS': '2'},
            fake_lsof_exit=3)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to acquire the LISTEN owner', result.stderr)
        self.assertIn('before reading adb device state', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertNotIn('getprop sys.boot_completed', outcome['calls'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertNotIn('status=command-exit-ok', outcome['experiment'])
        self.assertNotIn('command_exit=0', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_console_owner_that_vanishes_after_lsof_is_fail_closed(self):
        # Reproduces the CI race: lsof reports a listener PID, but the process
        # is gone by the time getpgid(2) runs. That is an unknown owner, so the
        # launcher must refuse to trust adb rather than treating the port as
        # owned or free.
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            overrides={'PLAY_ARM32_READY_TIMEOUT_SECONDS': '2'},
            fake_lsof_pid=2 ** 31 - 1)
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to acquire the LISTEN owner', result.stderr)
        self.assertIn('before reading adb device state', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertNotIn('getprop sys.boot_completed', outcome['calls'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertNotIn('status=command-exit-ok', outcome['experiment'])
        self.assertNotIn('command_exit=0', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_cleanup_is_bounded_when_emulator_ignores_sigterm(self):
        outcome = self.run_launcher(
            "trap '' TERM\nprintf 'booting under TCG\\n'\nsleep 300\n",
            boot_mode='empty',
            overrides={'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '1'})
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 15, result.stderr)
        self.assertIn('did not finish booting within 1 second(s)', result.stderr)
        self.assertIsNone(outcome['marker'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_refuses_when_the_serial_is_already_in_use(self):
        outcome = self.run_launcher(
            "printf 'should not start\\n'\nsleep 30\n",
            overrides={'FAKE_ADB_DEVICES': 'emulator-5554'})
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn('already in use', result.stderr)
        self.assertIn('never targets an existing emulator', result.stderr)
        self.assertEqual([], outcome['args'])
        self.assertIsNone(outcome['marker'])
        self.assertIn('devices', outcome['calls'])
        self.assertNotIn('getprop sys.boot_completed', outcome['calls'])

    def test_refuses_when_the_console_port_is_already_in_use(self):
        sock, port = self.bind_conflicting_port()
        try:
            outcome = self.run_launcher(
                "printf 'should not start\\n'\nsleep 30\n",
                overrides={'PLAY_ARM32_SERIAL': f'emulator-{port}'})
        finally:
            sock.close()
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn(f'console port {port} is already in use', result.stderr)
        self.assertEqual([], outcome['args'])
        self.assertIsNone(outcome['marker'])

    def test_refuses_when_the_adb_port_is_already_in_use(self):
        sock, port = self.bind_conflicting_port(offset=1)
        try:
            outcome = self.run_launcher(
                "printf 'should not start\\n'\nsleep 30\n",
                overrides={'PLAY_ARM32_SERIAL': f'emulator-{port}'})
        finally:
            sock.close()
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn(f'adb port {port + 1} is already in use', result.stderr)
        self.assertEqual([], outcome['args'])
        self.assertIsNone(outcome['marker'])

    def test_fails_fast_when_emulator_exits_with_hvf_error(self):
        outcome = self.run_launcher(
            "printf 'HVF error: HV_UNSUPPORTED\\n' >&2\n"
            "printf 'qemu-system-aarch64-headless: failed to initialize HVF: Invalid argument\\n' >&2\n"
            "exit 1\n",
            boot_mode='empty')
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        self.assertIn('unusable accelerator', result.stderr)
        self.assertIn('HV_UNSUPPORTED', result.stderr)
        self.assertIn('Emulator log', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertIn('failure=emulator selected an unusable accelerator', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_fails_fast_when_emulator_exits_without_a_fatal_pattern(self):
        outcome = self.run_launcher(
            "printf 'generic startup failure\\n' >&2\nexit 3\n",
            boot_mode='empty')
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 10, result.stderr)
        self.assertIn('exited before boot', result.stderr)
        self.assertIn('generic startup failure', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertIn('failure=emulator process exited before boot', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_fails_when_tcg_requested_but_enable_hvf_is_logged(self):
        outcome = self.run_launcher(
            "printf 'QEMU options list:\\n'\nprintf -- '-enable-hvf\\n'\nsleep 30\n")
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertIn('enabled HVF', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertIn('status=failed', outcome['experiment'])
        self.assertIn('hvf_request_seen=yes', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_boot_property_alone_does_not_allow_research_without_package_manager(self):
        outcome = self.run_launcher(
            "printf 'booting under TCG\n'\nsleep 30\n",
            overrides={'FAKE_PACKAGE_READY': '0', 'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '4'},
        )
        self.assertNotEqual(0, outcome['result'].returncode)
        self.assertIn('PackageManager did not become responsive', outcome['result'].stderr)
        self.assertIn('shell pm path android', outcome['calls'])
        self.assertNotIn('status=command-exit-ok', outcome['experiment'])

    def test_unlocked_guest_with_stable_framework_can_run(self):
        outcome = self.run_launcher(
            "printf 'booting under TCG\\n'\nsleep 30\n",
            overrides={'PLAY_ARM32_FRAMEWORK_STABLE_SECONDS': '1'},
        )
        self.assertEqual(0, outcome['result'].returncode, outcome['result'].stderr)
        self.assertIn('user_0_state=RUNNING_UNLOCKED', outcome['experiment'])
        self.assertIn('framework_pid=123', outcome['experiment'])
        self.assertGreaterEqual(outcome['calls'].count('shell pidof system_server'), 3)

    def test_stability_gate_refuses_before_research_when_boot_state_is_uncertain(self):
        for overrides in ({'FAKE_USER_STATE': 'RUNNING_UNLOCKING'}, {'FAKE_FRAMEWORK_PID': '123 456'}):
            with self.subTest(overrides=overrides):
                outcome = self.run_launcher(
                    "printf 'booting under TCG\\n'\nsleep 30\n",
                    overrides={**overrides, 'PLAY_ARM32_FRAMEWORK_STABLE_SECONDS': '1',
                               'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '4'},
                )
                self.assertNotEqual(0, outcome['result'].returncode)
                self.assertIn('did not stay ready', outcome['result'].stderr)
                self.assertNotIn('status=command-exit-ok', outcome['experiment'])

    def test_boot_timeout_fails_with_log_and_kills_the_emulator(self):
        outcome = self.run_launcher(
            "printf 'booting under TCG\\n'\nsleep 30\n",
            boot_mode='empty',
            overrides={'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '2'})
        result = outcome['result']
        self.assertNotEqual(0, result.returncode)
        self.assertLess(outcome['elapsed'], 15, result.stderr)
        self.assertIn('did not finish booting within 2 second(s)', result.stderr)
        self.assertIn('booting under TCG', result.stderr)
        self.assertIsNone(outcome['marker'])
        self.assertIn('failure=emulator did not finish booting', outcome['experiment'])
        self.assertIn('boot_prop_seen=0', outcome['experiment'])
        self.assertIn('boot_logcat_exit=0', outcome['experiment'])
        self.assertIn('-s emulator-5554 logcat -d -t 3000', outcome['calls'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_boot_logcat_timeout_keeps_boot_failure(self):
        outcome = self.run_launcher(
            "printf 'booting under TCG\n'\nsleep 30\n",
            overrides={
                'FAKE_BOOT_LOGCAT_STATUS': '124',
                'FAKE_PACKAGE_READY': '0',
                'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '4',
            },
        )
        self.assertNotEqual(0, outcome['result'].returncode)
        self.assertIn('PackageManager did not become responsive', outcome['result'].stderr)
        self.assertIn('boot_prop_seen=1', outcome['experiment'])
        self.assertIn('boot_logcat_exit=124', outcome['experiment'])
        self.assertIsNone(outcome['marker'])

    def test_boot_timeout_does_not_read_logcat_after_console_owner_switches(self):
        outcome = self.run_launcher(
            "printf 'booting under TCG\n'\nsleep 30\n",
            overrides={'FAKE_PACKAGE_READY': '0', 'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '4'},
            owner_takeover_after_boot=True,
        )
        self.assertNotEqual(0, outcome['result'].returncode)
        self.assertNotIn('logcat', outcome['calls'])
        self.assertIn('boot_logcat=skipped-unverified-owner', outcome['experiment'])
        self.assertIsNone(outcome['marker'])

    def test_forked_emulator_is_not_mistaken_for_an_immediate_exit(self):
        # The fake launcher exits after forking qemu. The forked child, not the
        # shell, holds the console port, exactly like the real emulator wrapper.
        outcome = self.run_launcher(
            "python3 -c 'import socket, sys, time\n"
            "sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\n"
            "sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)\n"
            "sock.bind((\"127.0.0.1\", int(sys.argv[1])))\n"
            "sock.listen(8)\n"
            "time.sleep(30)\n"
            "' \"$port\" &\n"
            "printf '%s\\n' \"$!\" > \"$FAKE_EMULATOR_CHILD_PID\"\n"
            "printf 'emulator launcher forked qemu\\n'\nexit 0\n",
            boot_mode='counter',
            overrides={'FAKE_BOOT_AFTER': '2', 'FAKE_SKIP_PORT_LISTENER': '1'})
        result = outcome['result']
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('emulator-5554', outcome['marker'])
        self.assertIn('status=command-exit-ok', outcome['experiment'])
        self.assertIn('hvf_request_seen=no', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_research_failure_is_not_reported_as_success(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            command='exit 7')
        result = outcome['result']
        self.assertEqual(7, result.returncode)
        self.assertIn('research command failed with status 7', result.stderr)
        self.assertIn('status=failed', outcome['experiment'])
        self.assertIn('failure=research-command-exit-7', outcome['experiment'])
        self.assertIn('research_exit=7', outcome['experiment'])
        self.assertNotIn('status=passed', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_arbitrary_command_success_is_not_reported_as_sentinel_success(self):
        outcome = self.run_launcher(
            "printf 'emulator: starting\\n'\nsleep 30\n",
            command='exit 0')
        result = outcome['result']
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('ARM32 research command exited 0', result.stdout)
        self.assertIn('Sentinel verification is external', result.stdout)
        self.assertIn('sentinel_verification=external', outcome['experiment'])
        self.assertIn('verification_by_launcher=not-performed', outcome['experiment'])
        self.assertIn('status=command-exit-ok', outcome['experiment'])
        self.assertNotIn('status=passed', outcome['experiment'])
        self.assertNotIn('sentinel gates', outcome['experiment'])
        for pid in outcome['pids']:
            self.assert_process_gone(pid)

    def test_refuses_invalid_configuration_before_starting_the_emulator(self):
        cases = (
            ('invalid serial', {'PLAY_ARM32_SERIAL': 'emulator-55x4'},
             'must match emulator-NNNN'),
            ('invalid boot timeout', {'PLAY_ARM32_BOOT_TIMEOUT_SECONDS': '0'},
             'must be an integer from 1 to 3600'),
            ('invalid poll interval', {'PLAY_ARM32_POLL_SECONDS': '0'},
             'must be an integer from 1 to 60'),
            ('invalid readiness timeout', {'PLAY_ARM32_READY_TIMEOUT_SECONDS': '0'},
             'must be an integer from 1 to 60'),
            ('hardware acceleration', {'PLAY_LOADER32_ARM_ACCEL': 'hvf'},
             'must be tcg'),
            ('missing TCG opt-in', {'ANDROID_I_WANT_MY_TCG': ''},
             'ANDROID_I_WANT_MY_TCG=yes is required'),
        )
        for name, overrides, message in cases:
            with self.subTest(name):
                outcome = self.run_launcher(
                    "printf 'should not start\\n'\nsleep 30\n",
                    overrides=overrides)
                result = outcome['result']
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stderr)
                self.assertEqual([], outcome['args'])

    def test_refuses_missing_emulator_and_missing_command(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            emulator = temporary / 'emulator'
            emulator.write_text('#!/bin/sh\nexit 0\n')
            emulator.chmod(0o755)
            environment = os.environ.copy()
            environment.update({
                'PATH': str(temporary) + os.pathsep + environment['PATH'],
                'PLAY_ARM32_EMULATOR': str(temporary / 'missing-emulator'),
                'ANDROID_I_WANT_MY_TCG': 'yes',
                'PLAY_LOADER32_ARM_ACCEL': 'tcg',
            })
            result = subprocess.run(
                ['bash', str(RUNNER), '--', 'true'], cwd=ROOT, env=environment,
                capture_output=True, text=True, timeout=OUTER_TIMEOUT_SECONDS)
            self.assertNotEqual(0, result.returncode)
            self.assertIn('unavailable or not executable', result.stderr)

            environment['PLAY_ARM32_EMULATOR'] = str(emulator)
            result = subprocess.run(
                ['bash', str(RUNNER)], cwd=ROOT, env=environment,
                capture_output=True, text=True, timeout=OUTER_TIMEOUT_SECONDS)
            self.assertNotEqual(0, result.returncode)
            self.assertIn('usage:', result.stderr)


class PlayValidationWorkflowTest(unittest.TestCase):
    def test_workflow_runs_the_experimental_runner_and_saves_failure_logs(self):
        workflow = WORKFLOW.read_text()
        self.assertIn('scripts/run_play_arm32_emulator.sh --', workflow)
        self.assertIn('test_run_play_arm32_emulator.py', workflow)
        self.assertIn('loader32-arm-emulator.log', workflow)
        self.assertIn('loader32-arm-emulator-experiment.txt', workflow)
        self.assertIn('timeout-minutes:', workflow)


if __name__ == '__main__':
    unittest.main()
