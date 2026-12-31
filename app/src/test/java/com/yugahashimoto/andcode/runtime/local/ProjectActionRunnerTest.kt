package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CancellationException

/**
 * The guest command is checked as built; what happens while it runs is checked with a real host
 * `sh` standing in for PRoot, so streaming, the cap, the timeout and Stop are exercised for real.
 */
class ProjectActionRunnerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val launches = Collections.synchronizedList(mutableListOf<List<String>>())
    private val environments = Collections.synchronizedList(mutableListOf<Map<String, String>>())
    private val started = Collections.synchronizedList(mutableListOf<Process>())
    private val treeKilled = Collections.synchronizedList(mutableListOf<Process>())

    private fun runner(
        hostScript: String = "true",
        runtime: LocalRuntimeInstaller.InstalledRuntime? = installedRuntime(),
        timeoutMillis: Long = 10_000,
        maxOutputCharacters: Int = 1_000,
    ): ProjectActionRunner =
        ProjectActionRunner(
            runtimeDirectory = temporaryFolder.root,
            installedRuntimeProvider = { runtime },
            githubToken = { "gh-token" },
            timeoutMillis = timeoutMillis,
            maxOutputCharacters = maxOutputCharacters,
            killTree = { treeKilled += it },
            processStarter = { command, environment ->
                launches += command
                environments += environment
                ProcessBuilder("sh", "-c", hostScript).redirectErrorStream(true).start().also { started += it }
            },
        )

    @Test
    fun `runs in the project folder with the workspace bound`() =
        runBlocking {
            val result = runner().run("npm test", "/workspace/Projects/my app")

            assertEquals(ProjectActionOutcome.Exited(0), result.outcome)
            val command = launches.single()
            assertEquals("/suite-proot", command.first())
            assertTrue(command.contains("${File(temporaryFolder.root, "workspace").absolutePath}:/workspace"))
            assertEquals(listOf("/bin/sh", "-lc"), command.subList(command.size - 3, command.size - 1))
            assertEquals("cd -- '/workspace/Projects/my app' || exit 1\nnpm test", command.last())
            assertEquals("gh-token", environments.single()["GH_TOKEN"])
            assertEquals("/root", environments.single()["HOME"])
        }

    @Test
    fun `a folder that cannot be entered fails the run instead of running elsewhere`() {
        // The guest script, run by a real shell: `cd` fails, so the command after it never runs.
        val script = runner().guestCommand(installedRuntime(), "echo ran", "/no/such/dir").last()
        val process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()

        assertEquals(1, process.waitFor())
        assertFalse(output, output.contains("ran"))
    }

    @Test
    fun `reports the exit code and streams the output as it arrives`() =
        runBlocking {
            val seen = Collections.synchronizedList(mutableListOf<String>())

            val result =
                runner("printf 'one\\n'; sleep 0.3; printf 'two\\n'; exit 3")
                    .run("ignored", "/workspace") { seen += it }

            assertEquals(ProjectActionOutcome.Exited(3), result.outcome)
            assertEquals("one\ntwo\n", result.output)
            assertFalse(result.truncated)
            assertTrue("output arrived before the end: $seen", seen.contains("one\n"))
            assertEquals("one\ntwo\n", seen.last())
        }

    @Test
    fun `keeps only the end of long output`() =
        runBlocking {
            val result =
                runner("i=0; while [ \$i -lt 300 ]; do printf 'line %03d\\n' \$i; i=\$((i+1)); done", maxOutputCharacters = 90)
                    .run("ignored", "/workspace")

            assertEquals(90, result.output.length)
            assertTrue(result.truncated)
            assertTrue(result.output, result.output.endsWith("line 299\n"))
        }

    @Test
    fun `kills a command that runs past the timeout`() =
        runBlocking {
            val result =
                withTimeout(5_000) {
                    runner("echo started; exec sleep 30", timeoutMillis = 300).run("ignored", "/workspace")
                }

            assertEquals(ProjectActionOutcome.TimedOut, result.outcome)
            assertEquals("started\n", result.output)
            assertFalse(started.single().isAlive)
            assertEquals("the guest processes under PRoot must be killed too", started.toList(), treeKilled.toList())
        }

    @Test
    fun `stopping kills the command`() =
        runBlocking {
            val runner = runner("echo started; exec sleep 30")
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val run = async(Dispatchers.Default) { runner.run("ignored", "/workspace") { seen += it } }
            withTimeout(5_000) { while (seen.isEmpty()) kotlinx.coroutines.delay(20) }

            run.cancel()
            val stopped = runCatching { withTimeout(5_000) { run.await() } }.exceptionOrNull()

            assertTrue("$stopped", stopped is CancellationException)
            assertFalse(started.single().isAlive)
            assertEquals("the guest processes under PRoot must be killed too", started.toList(), treeKilled.toList())
        }

    @Test
    fun `reports a missing runtime without starting anything`() =
        runBlocking {
            val result = runner(runtime = null).run("npm test", "/workspace")

            assertEquals(ProjectActionOutcome.NotInstalled, result.outcome)
            assertTrue(launches.isEmpty())
        }

    @Test
    fun `reports a process that cannot be started`() =
        runBlocking {
            val runner =
                ProjectActionRunner(
                    runtimeDirectory = temporaryFolder.root,
                    installedRuntimeProvider = { installedRuntime() },
                    processStarter = { _, _ -> throw java.io.IOException("no proot") },
                )

            val result = runner.run("npm test", "/workspace")

            assertEquals(ProjectActionOutcome.StartFailed("no proot"), result.outcome)
        }

    @Test
    fun `the guest is prepared before each command, and a failure there does not stop it`() =
        runBlocking {
            val order = mutableListOf<String>()
            val runner =
                ProjectActionRunner(
                    runtimeDirectory = temporaryFolder.root,
                    installedRuntimeProvider = { installedRuntime() },
                    beforeStart = {
                        order += "prepare"
                        error("could not write .gitconfig")
                    },
                    processStarter = { _, _ ->
                        order += "start"
                        ProcessBuilder("sh", "-c", "true").start()
                    },
                )

            val result = runner.run("git push", "/workspace")

            assertEquals(listOf("prepare", "start"), order)
            assertEquals(ProjectActionOutcome.Exited(0), result.outcome)
        }

    @Test
    fun `the output cap keeps the newest characters`() {
        val output = CappedOutput(5)

        output.append("abc".toCharArray(), 3)
        assertFalse(output.truncated)
        output.append("defgh".toCharArray(), 4)

        assertEquals("cdefg", output.text())
        assertTrue(output.truncated)
    }

    private fun installedRuntime(): LocalRuntimeInstaller.InstalledRuntime =
        LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "1.17.20", installedAt = 123),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = File("/suite-home"),
                    tmp = File("/suite-tmp"),
                    nativeLibraryDirectory = File("/suite-native"),
                    proot = File("/suite-proot"),
                    loader = File("/suite-loader"),
                    loader32 = File("/suite-loader32"),
                ),
            rootfs = File("/runtime-rootfs"),
            openCode = null,
        )
}
