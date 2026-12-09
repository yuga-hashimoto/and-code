package com.yugahashimoto.andcode.agentdisplay;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * The long-running side: creates the display, answers line commands on the abstract socket, and
 * shuts everything down on {@code stop}, on silence (see {@link Watchdog}) or on a signal.
 *
 * <p>The socket is bound first. If another helper already owns the name this one exits at once,
 * without creating a second display.
 *
 * <p>Stopping is deliberately not left to the accept loop: on Android 12 a watchdog stop that only
 * closed the socket left {@code main} blocked in {@code accept()} and the display alive for ever.
 * See {@link #requestStop} and {@link StopCoordinator}.
 *
 * <p>Only uid 2000 (shell) and uid 0 may talk to it: abstract
 * sockets have no file permissions, so any app on the phone could otherwise connect and stop it.
 */
final class ControlServer {
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final int READ_TIMEOUT_MILLIS = 2_000;
    private static final long WATCHDOG_CHECK_MILLIS = 1_000L;
    private static final long BACKSTOP_CHECK_MILLIS = 100L;

    private final LocalServerSocket server;
    private final DisplayHost display;
    private final StateFile state;
    private final Watchdog watchdog;
    private final StopCoordinator stop = new StopCoordinator(StopCoordinator.DEFAULT_GRACE_MILLIS);

    private ControlServer(LocalServerSocket server, DisplayHost display, StateFile state, Watchdog watchdog) {
        this.server = server;
        this.display = display;
        this.state = state;
        this.watchdog = watchdog;
    }

    /** Runs until stopped and returns the process exit code. */
    static int run(LaunchArgs launch, File stateDirectory) {
        StateFile state = new StateFile(stateDirectory);
        final LocalServerSocket server;
        try {
            server = new LocalServerSocket(Main.SOCKET_NAME);
        } catch (IOException e) {
            log("cannot bind socket " + Main.SOCKET_NAME + " (is a helper already running?): " + e.getMessage());
            return 1;
        }
        final DisplayHost display;
        try {
            display = DisplayHost.create(launch.width, launch.height, launch.densityDpi);
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("cannot create the virtual display: " + e);
            closeQuietly(server);
            return 1;
        }
        ControlServer instance = new ControlServer(server, display, state, new Watchdog(Watchdog.DEFAULT_TIMEOUT_MILLIS, now()));
        return instance.serve(launch);
    }

    private int serve(LaunchArgs launch) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // SIGTERM (kill) and System.exit both land here; log the reason once, then release.
            if (stop.request("signal or exit", now())) {
                log("stopping: signal or exit");
            }
            cleanUp();
        }));
        try {
            state.write(StateFile.toJson(display.displayId(), Process.myPid(), Main.VERSION));
        } catch (IOException e) {
            log("cannot write state file: " + e.getMessage());
            cleanUp();
            return 1;
        }
        log("ready: display " + display.displayId() + " " + launch.width + "x" + launch.height + " @" + launch.densityDpi + "dpi");
        Thread watcher = new Thread(this::watch, "agent-display-watchdog");
        watcher.setDaemon(true);
        watcher.start();
        acceptLoop();
        cleanUp();
        return 0;
    }

    private void acceptLoop() {
        while (!stop.isStopping()) {
            try (LocalSocket client = server.accept()) {
                handle(client);
            } catch (IOException e) {
                if (!stop.isStopping()) {
                    log("accept failed: " + e.getMessage());
                }
            }
        }
    }

    private void handle(LocalSocket client) throws IOException {
        int uid = client.getPeerCredentials().getUid();
        if (uid != SHELL_UID && uid != ROOT_UID) {
            log("refused a connection from uid " + uid);
            return;
        }
        client.setSoTimeout(READ_TIMEOUT_MILLIS);
        BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
        Writer out = new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8);
        Command command = Command.parse(in.readLine());
        switch (command.kind) {
            case PING:
                watchdog.ping(now());
                reply(out, Command.REPLY_OK);
                break;
            case STOP:
                reply(out, Command.REPLY_OK);
                requestStop("stop command");
                break;
            case FOCUSED:
                reply(out, focusedReply());
                break;
            case REFOCUS:
                reply(out, refocusReply(command.taskId()));
                break;
            default:
                reply(out, Command.REPLY_UNKNOWN);
                break;
        }
    }

    /** {@code ok <rootTaskId> <displayId>}, or {@code ok <rootTaskId>} when the display is unknown. */
    private static String focusedReply() {
        try {
            TaskFocus.Focused focused = TaskFocus.focused();
            return Command.REPLY_OK + " " + focused.taskId + (focused.displayId >= 0 ? " " + focused.displayId : "");
        } catch (NoSuchMethodException | ClassNotFoundException | NoSuchFieldException e) {
            return Command.REPLY_UNSUPPORTED;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("focused failed: " + e);
            return Command.REPLY_FAILED;
        }
    }

    private static String refocusReply(int taskId) {
        try {
            TaskFocus.setFocused(taskId);
            return Command.REPLY_OK;
        } catch (NoSuchMethodException | ClassNotFoundException e) {
            return Command.REPLY_UNSUPPORTED;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("refocus failed: " + e);
            return Command.REPLY_FAILED;
        }
    }

    private void watch() {
        while (!stop.isStopping()) {
            if (watchdog.isExpired(now())) {
                requestStop("no ping for " + Watchdog.DEFAULT_TIMEOUT_MILLIS / 1000 + " seconds");
                return;
            }
            try {
                Thread.sleep(Math.min(WATCHDOG_CHECK_MILLIS, Math.max(1L, watchdog.remainingMillis(now()))));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Starts the stop, once. It logs the reason first, so every path leaves the same line, then
     * wakes the accept loop itself and arms the backstop: on Android 12 closing the server socket
     * alone leaves {@code accept()} blocked forever (see {@link StopCoordinator}).
     */
    private void requestStop(String reason) {
        if (!stop.request(reason, now())) {
            return;
        }
        log("stopping: " + reason);
        wakeAccept();
        Thread backstop = new Thread(this::forceExitWhenDue, "agent-display-backstop");
        backstop.setDaemon(true);
        backstop.start();
    }

    /** Several ways, because each has failed somewhere: shut the socket down, connect to it, then close it. */
    private void wakeAccept() {
        try {
            Os.shutdown(server.getFileDescriptor(), OsConstants.SHUT_RDWR);
        } catch (ErrnoException | RuntimeException e) {
            log("could not shut the server socket down: " + e);
        }
        try (LocalSocket wake = new LocalSocket()) {
            wake.connect(new LocalSocketAddress(Main.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
        } catch (IOException e) {
            // Nothing is listening any more, which is what was wanted.
        }
        closeQuietly(server);
    }

    /** If the process is still here after the grace time, release the display and halt without waiting for anyone. */
    private void forceExitWhenDue() {
        while (!stop.forceExitDue(now())) {
            try {
                Thread.sleep(BACKSTOP_CHECK_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log("stopping: still running " + stop.graceMillis() + " ms after the request, forcing exit");
        cleanUp();
        Runtime.getRuntime().halt(0);
    }

    /** Safe to call from several threads and twice: releasing and deleting are idempotent. */
    private synchronized void cleanUp() {
        closeQuietly(server);
        try {
            display.release();
        } catch (RuntimeException e) {
            log("releasing the display failed: " + e);
        }
        state.delete();
    }

    private static void reply(Writer out, String line) throws IOException {
        out.write(line + "\n");
        out.flush();
    }

    private static void closeQuietly(LocalServerSocket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // Already closed.
        }
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    private static void log(String message) {
        System.out.println(message);
        System.out.flush();
    }
}
