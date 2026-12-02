#!/usr/bin/env python3
"""Run one command with a hard wall-clock timeout.

The command is started in its own session. The complete process group is
reaped before returning, even when the leader exits early, so an adb client
cannot leave a helper process holding a pipe open and wedge the caller. On
timeout the group is terminated. Exit status 124 means the timeout fired;
otherwise the leader's exit status is preserved.
"""
import os
import signal
import subprocess
import sys
import time


USAGE_STATUS = 125
TIMEOUT_STATUS = 124
MAX_SECONDS = 3600

TERM_GRACE_SECONDS = 1
KILL_GRACE_SECONDS = 1
GROUP_POLL_SECONDS = 0.02


def parse_seconds(value):
    try:
        seconds = int(value, 10)
    except (TypeError, ValueError):
        raise ValueError(f'invalid timeout: {value!r}')
    if seconds < 1 or seconds > MAX_SECONDS:
        raise ValueError(f'timeout must be from 1 to {MAX_SECONDS} seconds: {value!r}')
    return seconds


def signal_group(process, number):
    try:
        os.killpg(process.pid, number)
    except ProcessLookupError:
        return
    except PermissionError:
        try:
            process.send_signal(number)
        except ProcessLookupError:
            pass


def process_group_exists(process):
    try:
        os.killpg(process.pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def wait_for_group_exit(process, deadline):
    """Wait for every member of the process group, not just its leader.

    The leader is reaped with poll() while the group is still checked, so a
    leader that exits on SIGTERM cannot hide descendants that keep inherited
    stdout/stderr pipes open. Returns True when the group is empty, or False
    when the monotonic deadline expired first.
    """
    while True:
        process.poll()
        if not process_group_exists(process):
            return True
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        time.sleep(min(GROUP_POLL_SECONDS, remaining))


def terminate(process, deadline):
    """Terminate a group, giving up the graceful signal at the hard deadline.

    A leader that exits early may leave descendants behind. Sending SIGTERM
    first lets cooperative helpers clean up, but the wait is capped by both
    TERM_GRACE_SECONDS and the overall deadline. SIGTERM-ignoring members are
    then removed with SIGKILL so their inherited stdout/stderr pipes close
    before the helper returns.
    """
    signal_group(process, signal.SIGTERM)
    term_deadline = min(deadline, time.monotonic() + TERM_GRACE_SECONDS)
    if wait_for_group_exit(process, term_deadline):
        return
    signal_group(process, signal.SIGKILL)
    kill_deadline = time.monotonic() + KILL_GRACE_SECONDS
    wait_for_group_exit(process, kill_deadline)
    try:
        process.wait(timeout=KILL_GRACE_SECONDS)
    except subprocess.TimeoutExpired:
        # The process group already received SIGKILL. Do not wait forever for
        # a pathological kernel state; the caller must still regain control.
        pass


def main(argv):
    if len(argv) < 3:
        print(f'usage: {argv[0]} SECONDS COMMAND [ARG ...]', file=sys.stderr)
        return USAGE_STATUS
    try:
        seconds = parse_seconds(argv[1])
    except ValueError as error:
        print(str(error), file=sys.stderr)
        return USAGE_STATUS

    command = argv[2:]
    deadline = time.monotonic() + seconds
    try:
        process = subprocess.Popen(command, start_new_session=True)
    except FileNotFoundError:
        print(f'command not found: {command[0]}', file=sys.stderr)
        return 127
    except PermissionError:
        print(f'command is not executable: {command[0]}', file=sys.stderr)
        return 126

    try:
        status = process.wait(
            timeout=max(0.0, deadline - time.monotonic()))
    except subprocess.TimeoutExpired:
        terminate(process, deadline)
        print(f'timed out after {seconds} second(s): {command[0]}', file=sys.stderr)
        return TIMEOUT_STATUS

    # The leader may have exited successfully while descendants still hold
    # the caller's captured stdout/stderr pipes open. Reap the whole group
    # before returning, but keep the leader's exit status for the caller.
    if process_group_exists(process):
        terminate(process, deadline)
    if status < 0:
        return 128 - status
    return status


if __name__ == '__main__':
    sys.exit(main(sys.argv))
