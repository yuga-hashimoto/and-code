package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentDisplayCommandsTest {
    private val target = "127.0.0.1:37123"
    private val hash = "0123456789abcdef".repeat(4)

    @Test
    fun `sha256 asks the device for the hash of the pushed helper`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell sha256sum /data/local/tmp/andcode-agent-display.apk",
            AgentDisplayCommands.sha256(target),
        )
    }

    @Test
    fun `push copies the staged helper and then restricts it to shell`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' push '/workspace/.and-code/agent-display/helper.apk' /data/local/tmp/andcode-agent-display.apk && " +
                "adb -s '127.0.0.1:37123' shell chmod 600 /data/local/tmp/andcode-agent-display.apk",
            AgentDisplayCommands.push(target),
        )
    }

    @Test
    fun `start makes everything private, checks the hash and only then starts the helper detached`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell \"umask 077; mkdir -p /data/local/tmp/andcode-agent-display; " +
                "chmod 700 /data/local/tmp/andcode-agent-display; " +
                "rm -f /data/local/tmp/andcode-agent-display/state.json /data/local/tmp/andcode-agent-display/helper.log; " +
                "chmod 600 /data/local/tmp/andcode-agent-display.apk; " +
                "sha256sum /data/local/tmp/andcode-agent-display.apk | grep -q '^$hash ' || " +
                "{ echo 'agent display helper does not match the expected hash, not running it'; exit 3; }; " +
                "CLASSPATH=/data/local/tmp/andcode-agent-display.apk setsid nohup app_process / " +
                "com.yugahashimoto.andcode.agentdisplay.Main server 1080 2400 210 " +
                "> /data/local/tmp/andcode-agent-display/helper.log 2>&1 < /dev/null &\"",
            AgentDisplayCommands.start(target, 1080, 2400, 210, hash),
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
    fun `ping and stop check the hash before running the helper's client mode`() {
        val verify =
            "sha256sum /data/local/tmp/andcode-agent-display.apk | grep -q '^$hash ' || " +
                "{ echo 'agent display helper does not match the expected hash, not running it'; exit 3; }; "
        assertEquals(
            "adb -s '127.0.0.1:37123' shell \"$verify" +
                "CLASSPATH=/data/local/tmp/andcode-agent-display.apk app_process / " +
                "com.yugahashimoto.andcode.agentdisplay.Main client ping\"",
            AgentDisplayCommands.ping(target, hash),
        )
        assertEquals(
            "adb -s '127.0.0.1:37123' shell \"$verify" +
                "CLASSPATH=/data/local/tmp/andcode-agent-display.apk app_process / " +
                "com.yugahashimoto.andcode.agentdisplay.Main client stop\"",
            AgentDisplayCommands.stop(target, hash),
        )
    }

    @Test
    fun `a hash that is not 64 lowercase hex digits is refused, so it cannot inject shell text`() {
        listOf("", "abc", "x".repeat(64), "A".repeat(64), "${"a".repeat(63)}'; reboot; '").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { AgentDisplayCommands.ping(target, bad) }
            assertThrows(IllegalArgumentException::class.java) { AgentDisplayCommands.start(target, 1, 1, 1, bad) }
        }
    }
}
