package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class RemovalPolicyTest {
    @Test
    public void flagsAlwaysMakeAPublicOwnContentDisplay() {
        assertEquals(1 | 8, RemovalPolicy.flags(false));
        assertEquals(1 | 8 | 256, RemovalPolicy.flags(true));
    }

    @Test
    public void destroyContentIsTheHiddenBitEight() {
        assertEquals(256, RemovalPolicy.FLAG_DESTROY_CONTENT_ON_REMOVAL);
    }

    @Test
    public void tasksAreRemovedByHandOnlyWhenTheFlagWasNotUsed() {
        assertEquals(false, RemovalPolicy.needsTaskCleanup(true));
        assertEquals(true, RemovalPolicy.needsTaskCleanup(false));
    }
}
