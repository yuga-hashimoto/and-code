import os
from pathlib import Path
import shlex
import signal
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
HELPER = ROOT / 'scripts/run_with_timeout.py'
OUTER_TIMEOUT_SECONDS = 6
# A broken implementation can leave the descendant behind. Bound its lifetime
# so a killed test runner cannot orphan it forever; the test explicitly kills
# it during cleanup as well.
DESCENDANT_LIFETIME_SECONDS = 30

LEADER_TEMPLATE = r'''
import os
import signal
import sys
import time

leader_pidfile = sys.argv[1]
descendant_pidfile = sys.argv[2]
deadline = time.monotonic() + {lifetime}

# Publish our pid (which is also the process-group id) before forking so the
# test can always kill the whole group even if it fails before the descendant
# pid is published.
with open(leader_pidfile, 'w', encoding='ascii') as stream:
    stream.write(str(os.getpid()) + '\n')

pid = os.fork()
if pid == 0:
    # Hold the inherited stdout/stderr descriptors open while refusing the
    # graceful signal used by run_with_timeout.py.
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    while time.monotonic() < deadline:
        time.sleep(0.1)
    os._exit(0)

with open(descendant_pidfile, 'w', encoding='ascii') as stream:
    stream.write(str(pid) + '\n')

# The leader dies on SIGTERM with the default disposition. Its descendant
# above ignores SIGTERM, which is what used to leave the captured pipes open.
while time.monotonic() < deadline:
    time.sleep(0.1)
'''

EARLY_EXIT_LEADER_TEMPLATE = r'''
import os
import signal
import sys
import time

leader_pidfile = sys.argv[1]
descendant_pidfile = sys.argv[2]

with open(leader_pidfile, 'w', encoding='ascii') as stream:
    stream.write(str(os.getpid()) + '\n')

pid = os.fork()
if pid == 0:
    # Keep the inherited stdout/stderr descriptors open while refusing the
    # graceful signal used by run_with_timeout.py.
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    time.sleep({lifetime})
    os._exit(0)

with open(descendant_pidfile, 'w', encoding='ascii') as stream:
    stream.write(str(pid) + '\n')

# Exit before the timeout fires, leaving the descendant behind in our process
# group. The helper used to return here and let the caller block on the pipes.
'''


def process_is_running(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


class RunWithTimeoutTest(unittest.TestCase):
    @staticmethod
    def read_pid(pidfile):
        try:
            text = pidfile.read_text(encoding='ascii').strip()
            return int(text.splitlines()[0]) if text else None
        except (OSError, ValueError, IndexError):
            return None

    def wait_for_pid(self, pidfile, helper, timeout=3, stop_on_helper_exit=True):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            pid = self.read_pid(pidfile)
            if pid is not None:
                return pid
            if stop_on_helper_exit and helper.poll() is not None:
                break
            time.sleep(0.02)
        self.fail(f'helper did not publish {pidfile.name}')

    def wait_until_gone(self, pid, timeout=2):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if not process_is_running(pid):
                return True
            time.sleep(0.02)
        return not process_is_running(pid)

    @staticmethod
    def kill_pid(pid):
        try:
            os.kill(pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass

    def cleanup(self, helper, leader_pid, descendant_pid):
        if leader_pid is not None:
            try:
                # The helper starts the command in a new session, so the
                # leader's pid is the id of the whole test-created group.
                os.killpg(leader_pid, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                pass
        if descendant_pid is not None:
            self.kill_pid(descendant_pid)
        if helper.poll() is None:
            helper.kill()
        try:
            helper.communicate(timeout=2)
        except subprocess.TimeoutExpired:
            for stream in (helper.stdout, helper.stderr):
                if stream is not None:
                    stream.close()
            try:
                helper.wait(timeout=2)
            except subprocess.TimeoutExpired:
                pass

    def test_timeout_kills_term_ignoring_descendant_holding_stdout(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            leader = temporary / 'leader.py'
            leader.write_text(
                textwrap.dedent(LEADER_TEMPLATE).format(
                    lifetime=DESCENDANT_LIFETIME_SECONDS),
                encoding='ascii')
            pidfile = temporary / 'descendant.pid'
            leader_pidfile = temporary / 'leader.pid'
            started = time.monotonic()
            helper = subprocess.Popen(
                [sys.executable, str(HELPER), '1',
                 sys.executable, str(leader), str(leader_pidfile), str(pidfile)],
                cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True)
            leader_pid = None
            descendant_pid = None
            try:
                leader_pid = self.wait_for_pid(leader_pidfile, helper)
                descendant_pid = self.wait_for_pid(pidfile, helper)
                try:
                    stdout, stderr = helper.communicate(
                        timeout=OUTER_TIMEOUT_SECONDS)
                except subprocess.TimeoutExpired:
                    self.fail(
                        'run_with_timeout left a SIGTERM-ignoring descendant '
                        'holding stdout/stderr open; the captured pipes never '
                        'reached EOF')
                elapsed = time.monotonic() - started
                self.assertEqual(124, helper.returncode, stderr)
                self.assertIn('timed out after 1 second(s)', stderr)
                self.assertLess(
                    elapsed, OUTER_TIMEOUT_SECONDS,
                    'run_with_timeout did not return promptly after the timeout')
                self.assertEqual('', stdout)
                self.assertTrue(
                    self.wait_until_gone(descendant_pid),
                    f'descendant {descendant_pid} survived process-group cleanup')
            finally:
                self.cleanup(helper, leader_pid, descendant_pid)

    def test_early_exit_reaps_descendant_holding_captured_pipes(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            shell_pidfile = temporary / 'shell.pid'
            child_pidfile = temporary / 'child.pid'
            script = (
                f'echo $$ > {shlex.quote(str(shell_pidfile))}; '
                f'sleep 4 & '
                f'echo $! > {shlex.quote(str(child_pidfile))}; '
                'exit 0')
            started = time.monotonic()
            helper = subprocess.Popen(
                [sys.executable, str(HELPER), '1', 'sh', '-c', script],
                cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True)
            leader_pid = None
            descendant_pid = None
            try:
                leader_pid = self.wait_for_pid(
                    shell_pidfile, helper, stop_on_helper_exit=False)
                descendant_pid = self.wait_for_pid(
                    child_pidfile, helper, stop_on_helper_exit=False)
                try:
                    stdout, stderr = helper.communicate(
                        timeout=OUTER_TIMEOUT_SECONDS)
                except subprocess.TimeoutExpired:
                    self.fail(
                        'run_with_timeout returned only after the background '
                        'child closed the captured stdout/stderr pipes')
                elapsed = time.monotonic() - started
                self.assertEqual(0, helper.returncode, stderr)
                self.assertEqual('', stdout)
                self.assertLess(
                    elapsed, 3.0,
                    'run_with_timeout did not reap the descendant within the '
                    'time limit')
                self.assertTrue(
                    self.wait_until_gone(descendant_pid),
                    f'descendant {descendant_pid} survived process-group cleanup')
            finally:
                leader_pid = leader_pid or self.read_pid(shell_pidfile)
                descendant_pid = descendant_pid or self.read_pid(child_pidfile)
                self.cleanup(helper, leader_pid, descendant_pid)

    def test_early_exit_kills_term_ignoring_descendant(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            leader = temporary / 'early_leader.py'
            leader.write_text(
                textwrap.dedent(EARLY_EXIT_LEADER_TEMPLATE).format(
                    lifetime=DESCENDANT_LIFETIME_SECONDS),
                encoding='ascii')
            pidfile = temporary / 'descendant.pid'
            leader_pidfile = temporary / 'leader.pid'
            started = time.monotonic()
            helper = subprocess.Popen(
                [sys.executable, str(HELPER), '1',
                 sys.executable, str(leader), str(leader_pidfile), str(pidfile)],
                cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True)
            leader_pid = None
            descendant_pid = None
            try:
                leader_pid = self.wait_for_pid(
                    leader_pidfile, helper, stop_on_helper_exit=False)
                descendant_pid = self.wait_for_pid(
                    pidfile, helper, stop_on_helper_exit=False)
                try:
                    stdout, stderr = helper.communicate(
                        timeout=OUTER_TIMEOUT_SECONDS)
                except subprocess.TimeoutExpired:
                    self.fail(
                        'run_with_timeout left a SIGTERM-ignoring descendant '
                        'holding stdout/stderr open after the leader exited')
                elapsed = time.monotonic() - started
                self.assertEqual(0, helper.returncode, stderr)
                self.assertEqual('', stdout)
                self.assertLess(
                    elapsed, 3.0,
                    'run_with_timeout did not escalate to SIGKILL within the '
                    'time limit')
                self.assertTrue(
                    self.wait_until_gone(descendant_pid),
                    f'descendant {descendant_pid} survived process-group cleanup')
            finally:
                leader_pid = leader_pid or self.read_pid(leader_pidfile)
                descendant_pid = descendant_pid or self.read_pid(pidfile)
                self.cleanup(helper, leader_pid, descendant_pid)

    def test_normal_exit_status_is_preserved(self):
        helper = subprocess.Popen(
            [sys.executable, str(HELPER), '1', sys.executable, '-c',
             'import sys; sys.exit(7)'],
            cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True)
        try:
            stdout, stderr = helper.communicate(timeout=OUTER_TIMEOUT_SECONDS)
            self.assertEqual(7, helper.returncode, stderr)
            self.assertEqual('', stdout)
        finally:
            self.cleanup(helper, None, None)


if __name__ == '__main__':
    unittest.main()
