package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * The adb commands of the phone tools.
 *
 * [runShell] starts a guest shell for each. It uses the same [commandRunner] as the connection manager, so all adb
 * shells share one lock (an overlapping shell could kill the adb server another is using), with the agents' workspace
 * mounted because the tools take /workspace paths. The commands all name their device, so they can use the app's
 * long-lived adb server while it is up.
 *
 * [runOnDevice] and [askOnDevice] talk to that server directly. They start no server and no guest shell, so they do not
 * need that lock; [GuestAdbServer.whileRunning] keeps the server up until they are done.
 */
internal class GuestAdbShell(
    private val commandRunner: LocalRuntimeCommandRunner,
    private val workspaceDirectory: File,
    private val client: AdbServerClient,
    private val server: () -> GuestAdbServer?,
) : AdbShellRunner {
    override fun runShell(
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult =
        commandRunner.runShell(command, timeoutSeconds, workspaceDirectory, prepareCommand = { server()?.useServer(it) ?: it })

    override fun runOnDevice(
        target: String,
        deviceCommand: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult? = server()?.whileRunning { client.shell(target, deviceCommand, timeoutSeconds) }

    override fun askOnDevice(
        target: String,
        socketName: String,
        line: String,
        timeoutSeconds: Long,
    ): String? = server()?.whileRunning { client.ask(target, socketName, line, timeoutSeconds) }
}

/** The [GuestAdbShell] for the runtime in [runtimeDirectory], whose own adb server is [server] while there is one. */
internal fun createGuestAdbShell(
    commandRunner: LocalRuntimeCommandRunner,
    runtimeDirectory: File,
    messages: LocalRuntimeMessages,
    server: () -> GuestAdbServer?,
): GuestAdbShell {
    val client =
        AdbServerClient(
            connect = { connectToAdbServer(guestAdbSocket(runtimeDirectory)) },
            timedOutMessage = { messages.commandTimedOut },
        )
    return GuestAdbShell(commandRunner, File(runtimeDirectory, "workspace"), client, server)
}
