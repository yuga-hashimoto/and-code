package com.yugahashimoto.andcode.agentdisplay;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * Entry point, started as {@code app_process / com.yugahashimoto.andcode.agentdisplay.Main ...} by
 * AndCode through Wireless Debugging (so it runs as the {@code shell} user).
 *
 * <ul>
 *   <li>{@code server <width> <height> <densityDpi>} keeps a virtual display alive (see
 *       {@link ControlServer}). It logs to stdout and stderr; the caller redirects both to a file.
 *   <li>{@code client <command>} sends one line to the running server, prints the reply and exits
 *       with 0 for {@code ok} (or {@code ok <values>}) and 1 otherwise, so AndCode needs no other binary to talk to it.
 * </ul>
 */
public final class Main {
    static final int VERSION = 1;
    static final String SOCKET_NAME = "andcode-agent-display";
    static final String STATE_DIRECTORY = "/data/local/tmp/andcode-agent-display";
    private static final int CLIENT_TIMEOUT_MILLIS = 5_000;

    private Main() {}

    public static void main(String[] args) {
        final LaunchArgs launch;
        try {
            launch = LaunchArgs.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error " + e.getMessage());
            System.exit(2);
            return;
        }
        if (launch.mode == LaunchArgs.Mode.SERVER) {
            System.exit(ControlServer.run(launch, new File(STATE_DIRECTORY)));
        } else {
            System.exit(runClient(launch.clientCommand));
        }
    }

    private static int runClient(String command) {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(CLIENT_TIMEOUT_MILLIS);
            Writer out = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
            out.write(command + "\n");
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String reply = in.readLine();
            if (reply == null) {
                System.out.println("error no reply");
                return 1;
            }
            System.out.println(reply);
            return Command.isOk(reply) ? 0 : 1;
        } catch (IOException e) {
            System.out.println("error " + e.getMessage());
            return 1;
        }
    }
}
