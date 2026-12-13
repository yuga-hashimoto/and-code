package com.yugahashimoto.andcode.agentdisplay;

/**
 * What happens to the apps on the display when it goes away, as pure decisions.
 *
 * <p>Measured on Android 12: when the virtual display is released, Android moves its tasks to the
 * default display, so the agent's apps land on top of the user's screen (and so does any task of
 * the user's that the agent pulled onto the display). The hidden flag
 * {@code VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL} makes it destroy them instead. If the
 * display cannot be created with that flag, it is created without it and the helper removes the
 * tasks itself just before releasing (see {@link TaskFocus}).
 */
final class RemovalPolicy {
    // Not read from DisplayManager: the first two are public constants, the last one is hidden.
    static final int FLAG_PUBLIC = 1;
    static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;

    private RemovalPolicy() {}

    static int flags(boolean destroyContentOnRemoval) {
        int flags = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY;
        return destroyContentOnRemoval ? flags | FLAG_DESTROY_CONTENT_ON_REMOVAL : flags;
    }

    /** The flag does the work when it was used; otherwise the helper has to remove the tasks. */
    static boolean needsTaskCleanup(boolean destroyContentFlagUsed) {
        return !destroyContentFlagUsed;
    }
}
