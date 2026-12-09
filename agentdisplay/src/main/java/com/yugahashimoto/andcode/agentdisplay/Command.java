package com.yugahashimoto.andcode.agentdisplay;

/**
 * One line received on the control socket.
 *
 * <p>Only the exact words below are commands. Anything else, including a known word followed by
 * arguments it does not take, is {@link Kind#UNKNOWN}, so a typo is never half-obeyed. A later
 * change that adds {@code screenshot <path>} extends {@link #parse} and keeps the same shape:
 * {@link #name} and {@link #argument} are already split.
 *
 * <p>{@code focused} takes no argument and {@code refocus <id>} takes exactly one decimal task ID;
 * a non-integer is {@link Kind#UNKNOWN}, so nothing but digits ever reaches the reflection call.
 */
final class Command {
    enum Kind {
        PING,
        STOP,
        FOCUSED,
        REFOCUS,
        UNKNOWN
    }

    static final String REPLY_OK = "ok";
    static final String REPLY_UNKNOWN = "error unknown command";
    /** The hidden call behind {@code focused} or {@code refocus} does not exist on this Android version. */
    static final String REPLY_UNSUPPORTED = "error unsupported";
    static final String REPLY_FAILED = "error failed";

    private static final int MAX_TASK_ID_DIGITS = 9;

    final Kind kind;
    final String name;
    /** Everything after the first space, trimmed; empty when there is none. */
    final String argument;

    private Command(Kind kind, String name, String argument) {
        this.kind = kind;
        this.name = name;
        this.argument = argument;
    }

    static Command parse(String line) {
        String trimmed = line == null ? "" : line.trim();
        int space = trimmed.indexOf(' ');
        String name = space < 0 ? trimmed : trimmed.substring(0, space);
        String argument = space < 0 ? "" : trimmed.substring(space + 1).trim();
        return new Command(kindOf(name, argument), name, argument);
    }

    /** The task ID of a {@link Kind#REFOCUS} command. */
    int taskId() {
        return Integer.parseInt(argument);
    }

    /** True for {@code ok} and for {@code ok <values>}: what {@code focused} answers. */
    static boolean isOk(String reply) {
        return REPLY_OK.equals(reply) || (reply != null && reply.startsWith(REPLY_OK + " "));
    }

    private static Kind kindOf(String name, String argument) {
        switch (name) {
            case "ping":
                return argument.isEmpty() ? Kind.PING : Kind.UNKNOWN;
            case "stop":
                return argument.isEmpty() ? Kind.STOP : Kind.UNKNOWN;
            case "focused":
                return argument.isEmpty() ? Kind.FOCUSED : Kind.UNKNOWN;
            case "refocus":
                return isTaskId(argument) ? Kind.REFOCUS : Kind.UNKNOWN;
            default:
                return Kind.UNKNOWN;
        }
    }

    private static boolean isTaskId(String text) {
        if (text.isEmpty() || text.length() > MAX_TASK_ID_DIGITS) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
