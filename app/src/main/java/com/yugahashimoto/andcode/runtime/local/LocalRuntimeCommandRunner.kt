package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class LocalRuntimeCommandRunner(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    private val timeoutSeconds: Long = 15L,
    private val maxOutputCharacters: Int = 4_000,
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
) {
    init {
        require(timeoutSeconds > 0)
        require(maxOutputCharacters > 0)
    }

    fun run(definition: LocalRuntimeToolDefinition): LocalRuntimeCommandResult = runShell(definition.command)

    /**
     * Runs [commandText] in a fresh guest shell. Pass [workspaceDirectory] (the host directory the
     * agents see at `/workspace`) when the command reads or writes agent-visible paths there.
     *
     * Calls are serialized on this instance, which matters for adb: each shell owns the adb server
     * it starts, so two overlapping shells could have one kill the server the other is using.
     * [prepareCommand] can still change the command once it is this call's turn.
     */
    @Synchronized
    fun runShell(
        commandText: String,
        timeoutSeconds: Long = this.timeoutSeconds,
        workspaceDirectory: File? = null,
        outputLimit: Int = maxOutputCharacters,
        prepareCommand: (String) -> String = { it },
    ): LocalRuntimeCommandResult =
        accessCoordinator.read {
            require(timeoutSeconds > 0L)
            require(outputLimit > 0)
            val runtime =
                installedRuntimeProvider()
                    ?: return@read LocalRuntimeCommandResult(127, messages.notInstalled)
            val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
            val outputFile = File.createTempFile("diagnostic-", ".log", File(runtimeDirectory, "logs").apply { mkdirs() })
            try {
                val command = shellCommand(runtime, prepareCommand(commandText), workspaceDirectory)
                val process =
                    ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.to(outputFile))
                        .apply {
                            environment().clear()
                            environment().putAll(localRuntimeEnvironment(runtime.commandSuite.environment(), prootTmp))
                        }
                        .start()
                val completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                if (!completed) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                    LocalRuntimeCommandResult(124, messages.commandTimedOut)
                } else {
                    LocalRuntimeCommandResult(
                        exitCode = process.exitValue(),
                        output = outputFile.readText().takeLast(outputLimit),
                    )
                }
            } finally {
                outputFile.delete()
            }
        }

    /**
     * Starts [commandText] in a guest shell of its own and returns the running process instead of
     * waiting for it. Its stdout and stderr are merged into the process's output stream, which the
     * caller must keep reading.
     *
     * It takes the same lock as [runShell], so it cannot start while a [runShell] is running its own
     * adb server, but it holds the runtime's read side only while launching. The caller owns the
     * process and must destroy it; it does not keep the runtime from being updated.
     */
    @Synchronized
    @Throws(IOException::class)
    fun startBackground(commandText: String): Process =
        accessCoordinator.read {
            val runtime = installedRuntimeProvider() ?: throw IOException(messages.notInstalled)
            val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
            ProcessBuilder(shellCommand(runtime, commandText))
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment().putAll(localRuntimeEnvironment(runtime.commandSuite.environment(), prootTmp))
                }
                .start()
        }

    internal fun shellCommand(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        commandText: String,
        workspaceDirectory: File? = null,
    ): List<String> =
        prootCommandPrefix(runtime.commandSuite, runtime.rootfs, workspaceDirectory) +
            listOf(
                "-w",
                "/root",
                "/bin/sh",
                "-lc",
                commandText,
            )
}
