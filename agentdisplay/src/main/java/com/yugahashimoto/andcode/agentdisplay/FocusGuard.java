package com.yugahashimoto.andcode.agentdisplay;

import java.util.function.BooleanSupplier;

/**
 * Polls which root task has focus and keeps it off the agent display, as decided by
 * {@link FocusPolicy}. It runs inside the helper because a round trip through {@code adb shell} per
 * action took 12 to 17 seconds on the phone (a guest shell, {@code adb connect} and an
 * {@code app_process} start each time), against 1 second without it.
 *
 * <p>Best effort. If the hidden calls do not exist here it logs once and stops; other failures are
 * logged and, after {@link #MAX_FAILURES} in a row, stop it too.
 */
final class FocusGuard implements Runnable {
    static final long POLL_MILLIS = 250L;
    static final int MAX_FAILURES = 20;

    private final FocusPolicy policy;
    private final BooleanSupplier stopping;

    private FocusGuard(int agentDisplayId, BooleanSupplier stopping) {
        this.policy = new FocusPolicy(agentDisplayId);
        this.stopping = stopping;
    }

    static void start(int agentDisplayId, BooleanSupplier stopping) {
        Thread thread = new Thread(new FocusGuard(agentDisplayId, stopping), "agent-display-focus");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void run() {
        int failures = 0;
        while (!stopping.getAsBoolean()) {
            try {
                TaskFocus.Focused focused = TaskFocus.focused();
                if (focused.displayId < 0) {
                    log("focus guard off: the focused task does not report its display");
                    return;
                }
                int restore = policy.onFocused(focused.taskId, focused.displayId);
                if (restore != FocusPolicy.NONE) {
                    TaskFocus.setFocused(restore);
                }
                failures = 0;
            } catch (NoSuchMethodException | ClassNotFoundException | NoSuchFieldException e) {
                log("focus guard off: not supported on this Android version (" + e + ")");
                return;
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (++failures >= MAX_FAILURES) {
                    log("focus guard off after " + failures + " failures in a row, last: " + e);
                    return;
                }
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void log(String message) {
        System.out.println(message);
        System.out.flush();
    }
}
