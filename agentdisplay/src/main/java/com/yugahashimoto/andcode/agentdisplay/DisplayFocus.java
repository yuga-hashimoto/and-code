package com.yugahashimoto.andcode.agentdisplay;

import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;

/**
 * A focus handoff can detach the phone's input method before FocusGuard can restore it.
 * Ask for an independent focus only where the platform can also keep top focus on the phone.
 * Android requires a trusted display for this. Never keep a partially granted request.
 */
final class DisplayFocus {
    private DisplayFocus() {}

    // DisplayManager's creation flags and Display.getFlags() use different bit assignments.
    // Look up both sets on the device: a vendor build may not expose all of these hidden flags.
    private static int mask(Class<?> type, String prefix) throws ReflectiveOperationException {
        return type.getField(prefix + "TRUSTED").getInt(null)
                | type.getField(prefix + "OWN_FOCUS").getInt(null)
                | type.getField(prefix + "STEAL_TOP_FOCUS_DISABLED").getInt(null);
    }

    /** Returns null to use the existing creation path. Only a verified display escapes. */
    static <T> T tryCreate(
            int sdk,
            Class<?> manager,
            Class<?> display,
            IntFunction<T> create,
            ToIntFunction<T> readFlags,
            Consumer<T> release) {
        if (sdk < 34) {
            return null;
        }
        T candidate = null;
        try {
            int request = mask(manager, "VIRTUAL_DISPLAY_FLAG_");
            int required = mask(display, "FLAG_");
            if (Integer.bitCount(request) != 3 || Integer.bitCount(required) != 3) {
                return null;
            }
            candidate = create.apply(RemovalPolicy.flags(true) | request);
            if (candidate != null && (readFlags.applyAsInt(candidate) & required) == required) {
                return candidate;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Missing fields, rejected permissions and failed readback all use the same fallback.
            System.out.println("independent display focus unavailable: " + e);
        }
        if (candidate != null) {
            // No task has been launched and the ID has not been published. Release before reusing
            // the surface. A release failure must propagate rather than create a second display.
            release.accept(candidate);
        }
        return null;
    }
}
