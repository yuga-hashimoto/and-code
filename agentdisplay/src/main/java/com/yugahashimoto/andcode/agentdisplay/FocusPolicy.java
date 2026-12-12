package com.yugahashimoto.andcode.agentdisplay;

/**
 * Decides when focus must be handed back to the user's app, from what {@link FocusGuard} sees.
 *
 * <p>Measured on Android 12: a touch, swipe or key on the agent display makes it the top focused
 * display, so the app on the user's screen loses window focus and its keyboard closes while the
 * user types ({@code VIRTUAL_DISPLAY_FLAG_OWN_FOCUS} only exists from API 34). The user cannot touch
 * the invisible display, so focus on it always comes from the agent. The rule: remember the last
 * focused root task that is not on the agent display, and when the agent display takes focus, give
 * it back to that task.
 *
 * <p>Not thread safe; one polling thread owns it.
 */
final class FocusPolicy {
    static final int NONE = -1;

    private final int agentDisplayId;
    private int remembered = NONE;

    FocusPolicy(int agentDisplayId) {
        this.agentDisplayId = agentDisplayId;
    }

    /**
     * Feeds one observation of the focused root task. Returns the root task to refocus, or
     * {@link #NONE}. An unknown display ({@code < 0}) changes nothing. A task is handed back once
     * per theft: if it is gone, the next theft finds nothing to restore until another task of the
     * user's is seen in focus.
     */
    int onFocused(int focusedTaskId, int focusedDisplayId) {
        if (focusedDisplayId < 0) {
            return NONE;
        }
        if (focusedDisplayId != agentDisplayId) {
            remembered = focusedTaskId;
            return NONE;
        }
        int restore = remembered;
        remembered = NONE;
        return restore;
    }
}
