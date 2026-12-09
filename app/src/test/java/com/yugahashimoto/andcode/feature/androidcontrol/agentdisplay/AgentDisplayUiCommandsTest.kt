package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class AgentDisplayUiCommandsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val target = "127.0.0.1:37123"

    @Test
    fun `startApp launches the component on the display through the device shell`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell 'am start --display 7 -n '\\''com.example.hello/com.example.hello.MainActivity'\\'''",
            AgentDisplayCommands.startApp(target, 7, "com.example.hello/com.example.hello.MainActivity"),
        )
    }

    @Test
    fun `startUrl opens the url on the display, quoting quotes, spaces and ampersands`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell 'am start --display 3 -a android.intent.action.VIEW -d '\\''https://x.test/a b?q=1&r=" +
                "'\\''\\'\\'''\\''x'\\''\\'\\'''\\'''\\'''",
            AgentDisplayCommands.startUrl(target, 3, "https://x.test/a b?q=1&r='x'"),
        )
    }

    @Test
    fun `keyEvent sends back to the display`() {
        assertEquals(
            "adb -s '127.0.0.1:37123' shell input -d 7 keyevent 4",
            AgentDisplayCommands.keyEvent(target, 7, AgentDisplayCommands.KEYCODE_BACK),
        )
    }

    @Test
    fun `focused and refocus run the hash-checked helper client`() {
        val hash = "0123456789abcdef".repeat(4)
        val check =
            "sha256sum /data/local/tmp/andcode-agent-display.apk | grep -q '^$hash ' || " +
                "{ echo 'agent display helper does not match the expected hash, not running it'; exit 3; }; " +
                "CLASSPATH=/data/local/tmp/andcode-agent-display.apk app_process / com.yugahashimoto.andcode.agentdisplay.Main client "
        assertEquals("adb -s '127.0.0.1:37123' shell \"$check" + "focused\"", AgentDisplayCommands.focused(target, hash))
        assertEquals("adb -s '127.0.0.1:37123' shell \"$check" + "refocus 638\"", AgentDisplayCommands.refocus(target, hash, 638))
    }

    @Test
    fun `shellQuote wraps a value and escapes embedded quotes`() {
        assertEquals("'plain'", shellQuote("plain"))
        assertEquals("'it'\\''s'", shellQuote("it's"))
        assertEquals("''", shellQuote(""))
    }

    /**
     * The command is parsed twice (the guest shell, then the device shell that `adb shell` starts),
     * so check it with two real shells: fake `adb` and `am` programs print what actually arrives.
     */
    @Test
    fun `a url with quotes, spaces, ampersands and a dollar sign reaches am as one intact argument`() {
        val sh = File("/bin/sh")
        assumeTrue(sh.canExecute())
        val bin = folder.newFolder("bin")
        File(bin, "adb").apply {
            writeText("#!/bin/sh\nshift 3\nexec /bin/sh -c \"\$*\"\n")
            setExecutable(true)
        }
        File(bin, "am").apply {
            writeText("#!/bin/sh\nfor a in \"\$@\"; do printf '[%s]\\n' \"\$a\"; done\n")
            setExecutable(true)
        }
        val url = "https://x.test/a b?q=1&r='x' \$HOME `id`;echo pwned"
        val output = run(sh, bin, AgentDisplayCommands.startUrl(target, 3, url))
        assertEquals(
            listOf("[start]", "[--display]", "[3]", "[-a]", "[android.intent.action.VIEW]", "[-d]", "[$url]"),
            output.lines().filter { it.isNotEmpty() },
        )
    }

    private fun run(
        sh: File,
        bin: File,
        command: String,
    ): String {
        val process =
            ProcessBuilder(sh.path, "-c", command)
                .redirectErrorStream(true)
                .apply { environment()["PATH"] = bin.path + ":" + System.getenv("PATH") }
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(10, TimeUnit.SECONDS))
        return output
    }
}
