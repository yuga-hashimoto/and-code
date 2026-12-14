package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.util.function.IntFunction;
import java.util.function.ToIntFunction;

public class DisplayFocusTest {
    public static final class Manager {
        public static final int VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 << 10;
        public static final int VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1 << 14;
        public static final int VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 16;
    }

    public static final class Display {
        public static final int FLAG_TRUSTED = 1 << 7;
        public static final int FLAG_OWN_FOCUS = 1 << 11;
        public static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 12;
    }

    public static final class AliasedDisplay {
        public static final int FLAG_TRUSTED = Display.FLAG_TRUSTED;
        public static final int FLAG_OWN_FOCUS = Display.FLAG_OWN_FOCUS;
        public static final int FLAG_STEAL_TOP_FOCUS_DISABLED = FLAG_OWN_FOCUS;
    }

    private static final int GRANTED = Display.FLAG_TRUSTED | Display.FLAG_OWN_FOCUS | Display.FLAG_STEAL_TOP_FOCUS_DISABLED;
    private final Object candidate = new Object();
    private int attempts;
    private int releases;

    private Object create(int flags) {
        attempts++;
        assertEquals(RemovalPolicy.flags(true) | (1 << 10) | (1 << 14) | (1 << 16), flags);
        return candidate;
    }

    private Object attempt(IntFunction<Object> factory, ToIntFunction<Object> read) {
        return DisplayFocus.tryCreate(36, Manager.class, Display.class, factory, read, item -> {
            assertSame(candidate, item);
            releases++;
        });
    }

    @Test
    public void skipsOldSystemsAndMissingFieldsBeforeCreation() {
        assertNull(DisplayFocus.tryCreate(33, Manager.class, Display.class, this::create, d -> GRANTED, d -> {}));
        assertNull(DisplayFocus.tryCreate(34, Object.class, Display.class, this::create, d -> GRANTED, d -> {}));
        assertNull(DisplayFocus.tryCreate(35, Manager.class, Object.class, this::create, d -> GRANTED, d -> {}));
        assertEquals(0, attempts);
    }

    @Test
    public void rejectsOverlappingFlagsBeforeRequestingTrust() {
        assertNull(DisplayFocus.tryCreate(36, Manager.class, AliasedDisplay.class, this::create, d -> GRANTED, d -> {}));
        assertEquals(0, attempts);
    }

    @Test
    public void acceptsCompleteGrantWithUnrelatedFlags() {
        assertSame(candidate, attempt(this::create, d -> GRANTED | 1));
        assertEquals(1, attempts);
        assertEquals(0, releases);
    }

    @Test
    public void noDisplayToReleaseWhenCreationFails() {
        assertNull(attempt(flags -> null, d -> GRANTED));
        assertNull(attempt(flags -> { throw new SecurityException(); }, d -> GRANTED));
        assertEquals(0, releases);
    }

    @Test
    public void releasesEachIncompleteOrUnreadableDisplayOnce() {
        for (int flag : new int[] {Display.FLAG_TRUSTED, Display.FLAG_OWN_FOCUS, Display.FLAG_STEAL_TOP_FOCUS_DISABLED}) {
            assertNull(attempt(this::create, d -> GRANTED & ~flag));
        }
        assertNull(attempt(this::create, d -> { throw new IllegalStateException(); }));
        assertEquals(4, attempts);
        assertEquals(4, releases);
    }

    @Test
    public void doesNotRetryOnAnOccupiedSurface() {
        assertThrows(IllegalStateException.class, () -> DisplayFocus.tryCreate(
                36, Manager.class, Display.class, this::create, d -> 0, d -> { throw new IllegalStateException(); }));
        assertEquals(1, attempts);
    }
}
