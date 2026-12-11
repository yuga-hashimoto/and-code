package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LaunchArgsTest {
    @Test
    public void parsesServerArguments() {
        LaunchArgs args = LaunchArgs.parse(new String[] {"server", "1080", "2400", "240"});
        assertEquals(LaunchArgs.Mode.SERVER, args.mode);
        assertEquals(1080, args.width);
        assertEquals(2400, args.height);
        assertEquals(240, args.densityDpi);
    }

    @Test
    public void acceptsTheBoundaries() {
        LaunchArgs low = LaunchArgs.parse(new String[] {"server", "200", "200", "72"});
        assertEquals(200, low.width);
        assertEquals(200, low.height);
        assertEquals(72, low.densityDpi);
        LaunchArgs high = LaunchArgs.parse(new String[] {"server", "4096", "4096", "640"});
        assertEquals(4096, high.width);
        assertEquals(4096, high.height);
        assertEquals(640, high.densityDpi);
    }

    @Test
    public void rejectsValuesOutsideTheRanges() {
        assertRejected("width", "server", "199", "800", "160");
        assertRejected("width", "server", "4097", "800", "160");
        assertRejected("height", "server", "800", "199", "160");
        assertRejected("height", "server", "800", "4097", "160");
        assertRejected("densityDpi", "server", "800", "800", "71");
        assertRejected("densityDpi", "server", "800", "800", "641");
    }

    @Test
    public void rejectsNonNumbersAndWrongCounts() {
        assertRejected("whole number", "server", "wide", "800", "160");
        assertRejected("whole number", "server", "800", "800", "1.5");
        assertRejected("needs", "server", "800", "800");
        assertRejected("needs", "server", "800", "800", "160", "extra");
    }

    @Test
    public void rejectsMissingAndUnknownModes() {
        assertRejected("usage", new String[0]);
        assertRejected("unknown mode", "serve", "800", "800", "160");
    }

    @Test
    public void joinsTheClientCommandIntoOneLine() {
        LaunchArgs args = LaunchArgs.parse(new String[] {"client", "ping"});
        assertEquals(LaunchArgs.Mode.CLIENT, args.mode);
        assertEquals("ping", args.clientCommand);
        assertEquals("screenshot /x/y", LaunchArgs.parse(new String[] {"client", "screenshot", "/x/y"}).clientCommand);
    }

    @Test
    public void rejectsAnEmptyClientCommand() {
        assertRejected("needs a command", "client");
        assertRejected("needs a command", "client", "  ");
    }

    private static void assertRejected(String messagePart, String... args) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> LaunchArgs.parse(args));
        assertTrue(error.getMessage(), error.getMessage().contains(messagePart));
    }
}
