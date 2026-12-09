package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentDisplayCommandsTest {
    private val target = "127.0.0.1:37123"

    @Test
    fun `sha256 asks the device for the hash of the pushed helper`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell sha256sum /data/local/tmp/andcode-agent-display.apk",
            AgentDisplayCommands.sha256(target),
        )
    }

    @Test
    fun `push copies the staged helper from the workspace to the device`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' push '/workspace/.and-code/agent-display/helper.apk' /data/local/tmp/andcode-agent-display.apk",
            AgentDisplayCommands.push(target),
        )
    }

    @Test
    fun `start creates the directory, clears a stale state file and starts the helper detached`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell \"mkdir -p /data/local/tmp/andcode-agent-display; " +
                "rm -f /data/local/tmp/andcode-agent-display/state.json; " +
                "CLASSPATH=/data/local/tmp/andcode-agent-display.apk setsid nohup app_process / " +
                "com.yugahashimoto.andcode.agentdisplay.Main server 1080 2400 210 " +
                "> /data/local/tmp/andcode-agent-display/helper.log 2>&1 < /dev/null &\"",
            AgentDisplayCommands.start(target, 1080, 2400, 210),
        )
    }

    @Test
    fun `state and log are read from the helper directory`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell cat /data/local/tmp/andcode-agent-display/state.json",
            AgentDisplayCommands.readState(target),
        )
        assertEquals(
            "adb -s '127.0.0.1:37123' shell tail -n 3 /data/local/tmp/andcode-agent-display/helper.log",
            AgentDisplayCommands.readLogTail(target),
        )
    }

    @Test
    fun `ping and stop use the helper's client mode`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell \"CLASSPATH=/data/local/tmp/andcode-agent-display.apk app_process / " +
                "com.yugahashimoto.andcode.agentdisplay.Main client ping\"",
            AgentDisplayCommands.ping(target),
        )
        assertEquals(
            "adb -s '127.0.0.1:37123' shell \"CLASSPATH=/data/local/tmp/andcode-agent-display.apk app_process / " +
                "com.yugahashimoto.andcode.agentdisplay.Main client stop\"",
            AgentDisplayCommands.stop(target),
        )
    }
}
