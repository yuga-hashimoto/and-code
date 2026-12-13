package com.yugahashimoto.andcode.agentdisplay;

/**
 * One line received on the control socket.
 *
 * <p>Only the exact words below are commands. Anything else, including a known word followed by
 * arguments it does not take, is {@link Kind#UNKNOWN}, so a typo is never half-obeyed. A later
 * change that adds {@code screenshot <path>} extends {@link #parse} and keeps the same shape:
 * {@link #name} and {@link #argument} are already split.
 */
final class Command {
    enum Kind {
        PING,
        STOP,
        UNKNOWN
    }

    static final String REPLY_OK = "ok";
    static final String REPLY_UNKNOWN = "error unknown command";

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

    private static Kind kindOf(String name, String argument) {
        if (!argument.isEmpty()) {
            return Kind.UNKNOWN;
        }
        switch (name) {
            case "ping":
                return Kind.PING;
            case "stop":
                return Kind.STOP;
            default:
                return Kind.UNKNOWN;
        }
    }
}
