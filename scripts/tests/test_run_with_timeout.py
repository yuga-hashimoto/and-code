import os
from pathlib import Path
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


def process_is_running(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


class RunWithTimeoutTest(unittest.TestCase):
    def wait_for_pid(self, pidfile, helper, timeout=3):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if pidfile.exists():
                text = pidfile.read_text(encoding='ascii').strip()
                if text:
                    return int(text.splitlines()[0])
            if helper.poll() is not None:
                break
            time.sleep(0.02)
        self.fail(f'leader did not publish {pidfile.name}')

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


if __name__ == '__main__':
    unittest.main()
