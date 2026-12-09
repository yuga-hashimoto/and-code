package com.yugahashimoto.andcode.agentdisplay;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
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
 * without creating a second display. Only uid 2000 (shell) and uid 0 may talk to it: abstract
 * sockets have no file permissions, so any app on the phone could otherwise connect and stop it.
 */
final class ControlServer {
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final int READ_TIMEOUT_MILLIS = 2_000;
    private static final long WATCHDOG_CHECK_MILLIS = 1_000L;

    private final LocalServerSocket server;
    private final DisplayHost display;
    private final StateFile state;
    private final Watchdog watchdog;
    private volatile boolean stopping;
    private volatile String stopReason = "";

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
        Runtime.getRuntime().addShutdownHook(new Thread(this::cleanUp));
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
        log("stopping: " + stopReason);
        cleanUp();
        return 0;
    }

    private void acceptLoop() {
        while (!stopping) {
            try (LocalSocket client = server.accept()) {
                handle(client);
            } catch (IOException e) {
                if (!stopping) {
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
            default:
                reply(out, Command.REPLY_UNKNOWN);
                break;
        }
    }

    private void watch() {
        while (!stopping) {
            if (watchdog.isExpired(now())) {
                requestStop("no ping for " + Watchdog.DEFAULT_TIMEOUT_MILLIS / 1000 + " seconds");
                return;
            }
            try {
                Thread.sleep(Math.min(WATCHDOG_CHECK_MILLIS, Math.max(1L, watchdog.remainingMillis(now()))));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private synchronized void requestStop(String reason) {
        if (stopping) {
            return;
        }
        stopReason = reason;
        stopping = true;
        // Closing the server socket is what wakes the accept loop.
        closeQuietly(server);
    }

    /** Safe to call twice (shutdown hook and normal exit): releasing and deleting are both idempotent. */
    private synchronized void cleanUp() {
        stopping = true;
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
