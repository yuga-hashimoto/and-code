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

    @Test
    public void recognisesFocusedWithoutArguments() {
        assertEquals(Command.Kind.FOCUSED, Command.parse("focused").kind);
        assertEquals(Command.Kind.UNKNOWN, Command.parse("focused 3").kind);
    }

    @Test
    public void refocusTakesOneDecimalTaskId() {
        Command command = Command.parse("refocus 638\n");
        assertEquals(Command.Kind.REFOCUS, command.kind);
        assertEquals(638, command.taskId());
        assertEquals(0, Command.parse("refocus 0").taskId());
    }

    @Test
    public void refocusRejectsAnythingButDigits() {
        String[] bad = {"refocus", "refocus abc", "refocus -1", "refocus +5", "refocus 1.5", "refocus 12 13", "refocus 0x10",
            "refocus 1234567890", "refocus 12;id", "refocus \u0663"};
        for (String line : bad) {
            assertEquals(line, Command.Kind.UNKNOWN, Command.parse(line).kind);
        }
    }

    @Test
    public void okRepliesMayCarryValues() {
        assertEquals(true, Command.isOk("ok"));
        assertEquals(true, Command.isOk("ok 638 12"));
        assertEquals(false, Command.isOk("okay"));
        assertEquals(false, Command.isOk("error unsupported"));
        assertEquals(false, Command.isOk(null));
        assertEquals("error unsupported", Command.REPLY_UNSUPPORTED);
    }
}
