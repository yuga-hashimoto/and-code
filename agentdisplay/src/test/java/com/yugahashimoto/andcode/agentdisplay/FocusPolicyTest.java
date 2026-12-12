package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FocusPolicyTest {
    private static final int AGENT = 12;

    @Test
    public void nothingToRestoreBeforeAUserTaskWasSeen() {
        FocusPolicy policy = new FocusPolicy(AGENT);
        assertEquals(FocusPolicy.NONE, policy.onFocused(900, AGENT));
    }

    @Test
    public void focusTakenByTheAgentDisplayGoesBackToTheLastUserTask() {
        FocusPolicy policy = new FocusPolicy(AGENT);
        assertEquals(FocusPolicy.NONE, policy.onFocused(638, 0));
        assertEquals(FocusPolicy.NONE, policy.onFocused(640, 0));
        assertEquals(640, policy.onFocused(900, AGENT));
    }

    @Test
    public void aUserTaskOnAnotherDisplayCountsToo() {
        FocusPolicy policy = new FocusPolicy(AGENT);
        policy.onFocused(77, 3);
        assertEquals(77, policy.onFocused(900, AGENT));
    }

    @Test
    public void aTaskIsHandedBackOncePerTheft() {
        FocusPolicy policy = new FocusPolicy(AGENT);
        policy.onFocused(638, 0);
        assertEquals(638, policy.onFocused(900, AGENT));
        assertEquals(FocusPolicy.NONE, policy.onFocused(900, AGENT));
        policy.onFocused(638, 0);
        assertEquals(638, policy.onFocused(900, AGENT));
    }

    @Test
    public void anUnknownDisplayChangesNothing() {
        FocusPolicy policy = new FocusPolicy(AGENT);
        policy.onFocused(638, 0);
        assertEquals(FocusPolicy.NONE, policy.onFocused(5, -1));
        assertEquals(638, policy.onFocused(900, AGENT));
    }

    @Test
    public void theAgentDisplayTaskIsNeverRemembered() {
        FocusPolicy policy = new FocusPolicy(AGENT);
        policy.onFocused(900, AGENT);
        assertEquals(FocusPolicy.NONE, policy.onFocused(901, AGENT));
    }
}
