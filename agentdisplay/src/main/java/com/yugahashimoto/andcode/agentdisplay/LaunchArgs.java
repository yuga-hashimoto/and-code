package com.yugahashimoto.andcode.agentdisplay;

import java.util.Arrays;

/**
 * The command line of {@link Main}: {@code server <width> <height> <densityDpi>} or
 * {@code client <command...>}.
 *
 * <p>Parsing and range checks live here, away from every Android class, so a JVM unit test can
 * cover them. The helper runs as {@code shell} and AndCode builds its arguments, but it still
 * refuses anything out of range: a display of a few thousand pixels squared would cost real memory.
 */
final class LaunchArgs {
    static final int MIN_SIZE = 200;
    static final int MAX_SIZE = 4096;
    static final int MIN_DPI = 72;
    static final int MAX_DPI = 640;

    enum Mode {
        SERVER,
        CLIENT
    }

    final Mode mode;
    final int width;
    final int height;
    final int densityDpi;
    /** The line a client sends, empty in server mode. */
    final String clientCommand;

    private LaunchArgs(Mode mode, int width, int height, int densityDpi, String clientCommand) {
        this.mode = mode;
        this.width = width;
        this.height = height;
        this.densityDpi = densityDpi;
        this.clientCommand = clientCommand;
    }

    /** @throws IllegalArgumentException with a message fit to print, when the arguments are not valid. */
    static LaunchArgs parse(String[] args) {
        if (args == null || args.length == 0) {
            throw new IllegalArgumentException(usage());
        }
        switch (args[0]) {
            case "server":
                return parseServer(args);
            case "client":
                return parseClient(args);
            default:
                throw new IllegalArgumentException("unknown mode '" + args[0] + "'. " + usage());
        }
    }

    private static LaunchArgs parseServer(String[] args) {
        if (args.length != 4) {
            throw new IllegalArgumentException("server needs <width> <height> <densityDpi>. " + usage());
        }
        int width = parseInRange("width", args[1], MIN_SIZE, MAX_SIZE);
        int height = parseInRange("height", args[2], MIN_SIZE, MAX_SIZE);
        int dpi = parseInRange("densityDpi", args[3], MIN_DPI, MAX_DPI);
        return new LaunchArgs(Mode.SERVER, width, height, dpi, "");
    }

    private static LaunchArgs parseClient(String[] args) {
        if (args.length < 2) {
            throw new IllegalArgumentException("client needs a command. " + usage());
        }
        String command = String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
        if (command.isEmpty()) {
            throw new IllegalArgumentException("client needs a command. " + usage());
        }
        return new LaunchArgs(Mode.CLIENT, 0, 0, 0, command);
    }

    private static int parseInRange(String name, String text, int min, int max) {
        final int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number, got '" + text + "'");
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ", got " + value);
        }
        return value;
    }

    static String usage() {
        return "usage: Main server <width> <height> <densityDpi> | Main client <command>";
    }
}
