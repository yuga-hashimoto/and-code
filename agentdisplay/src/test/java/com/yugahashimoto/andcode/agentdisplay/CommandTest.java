package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class CommandTest {
    @Test
    public void recognisesPingAndStop() {
        assertEquals(Command.Kind.PING, Command.parse("ping").kind);
        assertEquals(Command.Kind.STOP, Command.parse("stop").kind);
    }

    @Test
    public void ignoresSurroundingWhitespaceAndLineEndings() {
        assertEquals(Command.Kind.PING, Command.parse("  ping \r\n").kind);
        assertEquals(Command.Kind.STOP, Command.parse("stop\n").kind);
    }

    @Test
    public void everythingElseIsUnknown() {
        assertEquals(Command.Kind.UNKNOWN, Command.parse("").kind);
        assertEquals(Command.Kind.UNKNOWN, Command.parse(null).kind);
        assertEquals(Command.Kind.UNKNOWN, Command.parse("PING").kind);
        assertEquals(Command.Kind.UNKNOWN, Command.parse("pong").kind);
        assertEquals(Command.Kind.UNKNOWN, Command.parse("screenshot /tmp/a.png").kind);
    }

    @Test
    public void aKnownWordWithArgumentsItDoesNotTakeIsUnknown() {
        assertEquals(Command.Kind.UNKNOWN, Command.parse("ping now").kind);
        assertEquals(Command.Kind.UNKNOWN, Command.parse("stop all").kind);
    }

    @Test
    public void splitsNameAndArgumentForLaterCommands() {
        Command command = Command.parse("screenshot   /data/local/tmp/a.png ");
        assertEquals("screenshot", command.name);
        assertEquals("/data/local/tmp/a.png", command.argument);
    }

    @Test
    public void repliesAreFixedStrings() {
        assertEquals("ok", Command.REPLY_OK);
        assertEquals("error unknown command", Command.REPLY_UNKNOWN);
    }
}
