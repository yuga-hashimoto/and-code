#!/usr/bin/env python3
"""Run one command with a hard wall-clock timeout.

The command is started in its own session. On timeout the complete process
group is terminated, so an adb client cannot leave a helper process holding a
pipe open and wedge the caller. Exit status 124 means the timeout fired;
otherwise the child's exit status is preserved.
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


def wait_for_group_exit(process, seconds):
    """Wait for every member of the process group, not just its leader.

    The leader is reaped with poll() while the group is still checked, so a
    leader that exits on SIGTERM cannot hide descendants that keep inherited
    stdout/stderr pipes open.
    """
    deadline = time.monotonic() + seconds
    while True:
        process.poll()
        if not process_group_exists(process):
            return True
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        time.sleep(min(GROUP_POLL_SECONDS, remaining))


def terminate(process):
    signal_group(process, signal.SIGTERM)
    if wait_for_group_exit(process, TERM_GRACE_SECONDS):
        return
    signal_group(process, signal.SIGKILL)
    wait_for_group_exit(process, KILL_GRACE_SECONDS)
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
    try:
        process = subprocess.Popen(command, start_new_session=True)
    except FileNotFoundError:
        print(f'command not found: {command[0]}', file=sys.stderr)
        return 127
    except PermissionError:
        print(f'command is not executable: {command[0]}', file=sys.stderr)
        return 126

    try:
        status = process.wait(timeout=seconds)
    except subprocess.TimeoutExpired:
        terminate(process)
        print(f'timed out after {seconds} second(s): {command[0]}', file=sys.stderr)
        return TIMEOUT_STATUS
    if status < 0:
        return 128 - status
    return status


if __name__ == '__main__':
    sys.exit(main(sys.argv))
