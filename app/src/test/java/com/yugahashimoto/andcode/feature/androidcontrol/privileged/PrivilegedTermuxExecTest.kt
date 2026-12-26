package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import com.yugahashimoto.andcode.data.settings.AgentSettingsCatalog
import com.yugahashimoto.andcode.data.settings.AppPreferences
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlBridge
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlExecutor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class PrivilegedTermuxExecTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class RecordingAuditLogger : PrivilegedAuditLogger {
        val entries = mutableListOf<PrivilegedAuditEntry>()

        override fun record(entry: PrivilegedAuditEntry) {
            entries += entry
        }
    }

    @Test
    fun `termuxExecMode defaults to disabled and is protected in AgentSettingsCatalog`() {
        val prefs = AppPreferences()
        assertEquals("disabled", prefs.termuxExecMode)
        val descriptor = AgentSettingsCatalog.find("termuxExecMode")
        assertFalse(descriptor.writable)
        assertNotNull(descriptor.protectedReason)
        assertEquals(listOf("disabled", "ask", "session", "always"), descriptor.options)
        assertEquals("disabled", descriptor.read(prefs))
    }

    @Test
    fun `su-in-Termux token heuristic detects root invocations without false positives`() {
        val rootCommands =
            listOf(
                "su",
                "su -c id",
                "/system/bin/su -c id",
                "/sbin/su -c whoami",
                "echo hi && su -c id",
                "ls; sudo id",
                "echo a | tsu",
                "$(su -c id)",
                "`tsu -c id`",
                "sh -c \"su -c id\"",
                "bash -c 'sudo whoami'",
                "env su -c id",
                "exec su -c id",
                "tsu",
                "sudo -i",
            )
        rootCommands.forEach { cmd ->
            assertTrue("Expected root detected: $cmd", TermuxPolicy.invokesRootInTermux(cmd))
        }

        val nonRootCommands =
            listOf(
                "echo result",
                "cat issue.txt",
                "git status",
                "echo tsunami",
                "sum file.txt",
                "subshell_var=1",
                "my_su_script.sh",
                "ls /storage/emulated/0/summary",
                "termux-battery-status",
                "pwd && which bash",
            )
        nonRootCommands.forEach { cmd ->
            assertFalse("Expected non-root: $cmd", TermuxPolicy.invokesRootInTermux(cmd))
        }
    }

    @Test
    fun `workingDirectory validation allows only Termux home and shared storage without traversal`() {
        assertEquals(TermuxConstantsContract.DEFAULT_TERMUX_HOME, TermuxPolicy.validateWorkingDirectory(null))
        assertEquals(TermuxConstantsContract.DEFAULT_TERMUX_HOME, TermuxPolicy.validateWorkingDirectory("  "))
        assertEquals(
            "/data/data/com.termux/files/home",
            TermuxPolicy.validateWorkingDirectory("/data/data/com.termux/files/home/"),
        )
        assertEquals(
            "/data/data/com.termux/files/home/projects",
            TermuxPolicy.validateWorkingDirectory("/data/data/com.termux/files/home/projects"),
        )
        assertEquals("/storage/emulated/0", TermuxPolicy.validateWorkingDirectory("/storage/emulated/0/"))
        assertEquals(
            "/storage/emulated/0/Download/repo",
            TermuxPolicy.validateWorkingDirectory("/storage/emulated/0/Download/repo"),
        )

        val rejected =
            listOf(
                "/workspace",
                "/workspace/project",
                "/",
                "/etc",
                "/data/data/com.yugahashimoto.andcode/files",
                "/data/data/com.termux/files/home2",
                "/storage/emulated/00",
                "/data/data/com.termux/files/home/../usr",
                "/storage/emulated/0/../../etc",
                "/storage/emulated/0/./Download",
                "relative/dir",
                "/storage/emulated/0/bad\npath",
            )
        rejected.forEach { path ->
            assertNull("Expected rejected workdir: $path", TermuxPolicy.validateWorkingDirectory(path))
        }
    }

    @Test
    fun `disabled termuxExecMode rejects without confirmation or runner invocation`() {
        val confirmCalls = AtomicInteger(0)
        val runnerCalls = AtomicInteger(0)
        val audit = RecordingAuditLogger()
        val controller =
            createController(
                termuxMode = PrivilegedExecMode.DISABLED,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = {
                    confirmCalls.incrementAndGet()
                    true
                },
                termuxRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("must not run")
                },
                auditLogger = audit,
            )

        val outcome = controller.executeTermux("echo hi")
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.TERMUX_DISABLED, (outcome as PrivilegedExecOutcome.Failure).error.errorCode)
        assertEquals(0, confirmCalls.get())
        assertEquals(0, runnerCalls.get())
        assertEquals(PrivilegedAuditDecision.REJECTED_DISABLED, audit.entries.single().decision)
    }

    @Test
    fun `su inside Termux is rejected before confirmer and runner when rootExecMode is disabled`() {
        val confirmCalls = AtomicInteger(0)
        val runnerCalls = AtomicInteger(0)
        val audit = RecordingAuditLogger()
        val controller =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = {
                    confirmCalls.incrementAndGet()
                    true
                },
                termuxRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("must not call Termux")
                },
                auditLogger = audit,
            )

        val outcome = controller.executeTermux("su -c id")
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.ROOT_DISABLED, (outcome as PrivilegedExecOutcome.Failure).error.errorCode)
        assertEquals(0, confirmCalls.get())
        assertEquals(0, runnerCalls.get())
        assertEquals(PrivilegedAuditDecision.REJECTED_DISABLED, audit.entries.single().decision)
    }

    @Test
    fun `su inside Termux prompts with root warning and maps ReSukiSU denial to ROOT_DENIED`() {
        var capturedPrompt: PrivilegedExecPrompt? = null
        val controller =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.ASK,
                confirmer = { prompt ->
                    capturedPrompt = prompt
                    true
                },
                termuxRunner = { _, _, _, _ ->
                    TermuxRunOutcome.Completed(
                        PrivilegedExecResult(
                            source = PrivilegedExecSource.TERMUX,
                            exitCode = 1,
                            stdout = "",
                            stderr = "su: Permission denied",
                            timedOut = false,
                            truncated = false,
                            durationMs = 80L,
                        ),
                    )
                },
            )

        val outcome = controller.executeTermux("su -c id")
        assertTrue(capturedPrompt?.invokesRootInTermux == true)
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.ROOT_DENIED, (outcome as PrivilegedExecOutcome.Failure).error.errorCode)
    }

    @Test
    fun `invalid workingDirectory and catastrophic patterns reject before confirmation`() {
        val confirmCalls = AtomicInteger(0)
        val controller =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.ASK,
                confirmer = {
                    confirmCalls.incrementAndGet()
                    true
                },
                termuxRunner = { _, _, _, _ -> error("must not run") },
            )

        val badDir = controller.executeTermux("pwd", workingDirectory = "/workspace")
        assertTrue(badDir is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.POLICY_DENIED, (badDir as PrivilegedExecOutcome.Failure).error.errorCode)

        val badCmd = controller.executeTermux("rm -rf /")
        assertTrue(badCmd is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.POLICY_DENIED, (badCmd as PrivilegedExecOutcome.Failure).error.errorCode)
        assertEquals(0, confirmCalls.get())
    }

    @Test
    fun `user denial in AndCode confirmation returns TERMUX_DENIED without calling Termux`() {
        val runnerCalls = AtomicInteger(0)
        val controller =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = { false },
                termuxRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("must not run")
                },
            )

        val outcome = controller.executeTermux("echo hello")
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.TERMUX_DENIED, (outcome as PrivilegedExecOutcome.Failure).error.errorCode)
        assertEquals(0, runnerCalls.get())
    }

    @Test
    fun `TermuxPolicy parseResult handles success, truncation, allow-external-apps, and errors`() {
        val okOutcome =
            TermuxPolicy.parseResult(
                raw =
                    TermuxRawResult(
                        stdout = "hello\n",
                        stdoutOriginalLength = 6,
                        stderr = "",
                        stderrOriginalLength = 0,
                        exitCode = 0,
                        errCode = TermuxConstantsContract.ERRNO_SUCCESS,
                        errMsg = "",
                    ),
                durationMs = 42L,
            )
        assertTrue(okOutcome is TermuxRunOutcome.Completed)
        val okRes = (okOutcome as TermuxRunOutcome.Completed).result
        assertEquals(PrivilegedExecSource.TERMUX, okRes.source)
        assertEquals(0, okRes.exitCode)
        assertEquals("hello\n", okRes.stdout)
        assertFalse(okRes.truncated)

        val truncOutcome =
            TermuxPolicy.parseResult(
                raw =
                    TermuxRawResult(
                        stdout = "abc",
                        stdoutOriginalLength = 500_000,
                        stderr = "",
                        stderrOriginalLength = 0,
                        exitCode = 0,
                        errCode = TermuxConstantsContract.ERRNO_SUCCESS,
                        errMsg = "",
                    ),
                durationMs = 50L,
            )
        assertTrue((truncOutcome as TermuxRunOutcome.Completed).result.truncated)

        val extDisabled =
            TermuxPolicy.parseResult(
                raw =
                    TermuxRawResult(
                        stdout = null,
                        stdoutOriginalLength = null,
                        stderr = null,
                        stderrOriginalLength = null,
                        exitCode = null,
                        errCode = 2,
                        errMsg =
                            "RunCommandService requires `allow-external-apps` property to be set to `true` " +
                                "in `~/.termux/termux.properties` file.",
                    ),
                durationMs = 10L,
            )
        assertTrue(extDisabled is TermuxRunOutcome.Error)
        assertEquals(PrivilegedErrorCodes.TERMUX_EXTERNAL_DISABLED, (extDisabled as TermuxRunOutcome.Error).errorCode)

        val genericErr =
            TermuxPolicy.parseResult(
                raw =
                    TermuxRawResult(
                        stdout = null,
                        stdoutOriginalLength = null,
                        stderr = null,
                        stderrOriginalLength = null,
                        exitCode = null,
                        errCode = 2,
                        errMsg = "executable not found",
                    ),
                durationMs = 10L,
            )
        assertEquals(PrivilegedErrorCodes.TERMUX_ERROR, (genericErr as TermuxRunOutcome.Error).errorCode)
    }

    @Test
    fun `Termux timeout reports TIMEOUT with still-running note and Termux not installed reports cleanly`() {
        val timedOutController =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = { true },
                termuxRunner = { _, _, _, _ -> TermuxRunOutcome.TimedOut(durationMs = 60_000L) },
            )
        val timeoutOutcome = timedOutController.executeTermux("sleep 999")
        assertTrue(timeoutOutcome is PrivilegedExecOutcome.Failure)
        val timeoutErr = (timeoutOutcome as PrivilegedExecOutcome.Failure).error
        assertEquals(PrivilegedErrorCodes.TIMEOUT, timeoutErr.errorCode)
        assertTrue(timeoutErr.message.contains("may still be running"))
        assertTrue(timeoutErr.partialResult!!.timedOut)
        assertEquals(PrivilegedExecSource.TERMUX, timeoutErr.partialResult!!.source)

        val missingController =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = { true },
                termuxRunner = { _, _, _, _ ->
                    TermuxRunOutcome.Error(PrivilegedErrorCodes.TERMUX_NOT_INSTALLED, "Termux not installed")
                },
            )
        val missingOutcome = missingController.executeTermux("echo hi")
        assertEquals(PrivilegedErrorCodes.TERMUX_NOT_INSTALLED, (missingOutcome as PrivilegedExecOutcome.Failure).error.errorCode)
    }

    @Test
    fun `bridge serves termuxStatus and termuxExec and records source=termux in audit log`() {
        val auditFile = File(folder.root, "audit/privileged-exec.jsonl")
        val controller =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = { true },
                termuxRunner = { cmd, cwd, _, _ ->
                    TermuxRunOutcome.Completed(
                        PrivilegedExecResult(
                            source = PrivilegedExecSource.TERMUX,
                            exitCode = 0,
                            stdout = "$cwd:$cmd\n",
                            stderr = "",
                            timedOut = false,
                            truncated = false,
                            durationMs = 22L,
                        ),
                    )
                },
                auditLogger = FilePrivilegedAuditLogger(auditFile),
            )
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { false },
                privilegedExec = controller,
                executor = UnusedExecutor,
                clock = { 2_000L },
            )

        val statusResp = callBridge(bridge, "termuxStatus")
        assertTrue(statusResp.getBoolean("ok"))
        val statusData = statusResp.getJSONObject("data")
        assertTrue(statusData.getBoolean("installed"))
        assertEquals("0.118.3", statusData.getString("versionName"))
        assertEquals("ask", statusData.getString("termuxExecMode"))

        val execResp =
            callBridge(
                bridge,
                "termuxExec",
                JSONObject()
                    .put("command", "pwd")
                    .put("workingDirectory", "/storage/emulated/0/Download"),
            )
        assertTrue(execResp.getBoolean("ok"))
        val data = execResp.getJSONObject("data")
        assertEquals("termux", data.getString("source"))
        assertEquals(0, data.getInt("exitCode"))
        assertEquals("/storage/emulated/0/Download:pwd\n", data.getString("stdout"))

        val auditEntry = JSONObject(auditFile.readLines().single())
        assertEquals("termux", auditEntry.getString("source"))
        assertEquals("approved", auditEntry.getString("decision"))
        assertEquals(0, auditEntry.getInt("exitCode"))
    }

    @Test
    fun `termux always and session modes skip prompt for normal commands but always prompt for destructive root`() {
        val prompts = mutableListOf<PrivilegedExecPrompt>()
        val audit = RecordingAuditLogger()
        val alwaysController =
            createController(
                termuxMode = PrivilegedExecMode.ALWAYS,
                rootMode = PrivilegedExecMode.ALWAYS,
                confirmer = { prompt ->
                    prompts += prompt
                    true
                },
                termuxRunner = { _, _, _, _ ->
                    TermuxRunOutcome.Completed(
                        PrivilegedExecResult(PrivilegedExecSource.TERMUX, 0, "ok\n", "", false, false, 15L),
                    )
                },
                auditLogger = audit,
            )

        // Normal non-root Termux command and read-only root-in-Termux command auto-approve in ALWAYS.
        assertTrue(alwaysController.executeTermux("echo hi") is PrivilegedExecOutcome.Success)
        assertTrue(alwaysController.executeTermux("su -c id") is PrivilegedExecOutcome.Success)
        assertEquals(0, prompts.size)
        assertEquals(PrivilegedAuditDecision.APPROVED_ALWAYS, audit.entries.last().decision)

        // Destructive root-in-Termux command MUST still prompt even when both modes are ALWAYS.
        assertTrue(alwaysController.executeTermux("su -c 'rm -rf /tmp/foo'") is PrivilegedExecOutcome.Success)
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().invokesRootInTermux)
        assertEquals(DestructiveRootCategory.FILE_DELETION, prompts.single().destructiveCategory)

        // Mixed ASK + SESSION for root-in-Termux must NOT advertise grantsSessionOnApprove.
        val mixedPrompts = mutableListOf<PrivilegedExecPrompt>()
        val mixedController =
            createController(
                termuxMode = PrivilegedExecMode.ASK,
                rootMode = PrivilegedExecMode.SESSION,
                confirmer = { prompt ->
                    mixedPrompts += prompt
                    true
                },
                termuxRunner = { _, _, _, _ ->
                    TermuxRunOutcome.Completed(
                        PrivilegedExecResult(PrivilegedExecSource.TERMUX, 0, "ok\n", "", false, false, 10L),
                    )
                },
            )
        assertTrue(mixedController.executeTermux("su -c id") is PrivilegedExecOutcome.Success)
        assertEquals(1, mixedPrompts.size)
        assertFalse(mixedPrompts.single().grantsSessionOnApprove)

        // Session mode prompts once, then skips prompt for subsequent non-root calls.
        val sessionPrompts = mutableListOf<PrivilegedExecPrompt>()
        val sessionController =
            createController(
                termuxMode = PrivilegedExecMode.SESSION,
                rootMode = PrivilegedExecMode.DISABLED,
                confirmer = { prompt ->
                    sessionPrompts += prompt
                    true
                },
                termuxRunner = { _, _, _, _ ->
                    TermuxRunOutcome.Completed(
                        PrivilegedExecResult(PrivilegedExecSource.TERMUX, 0, "ok\n", "", false, false, 10L),
                    )
                },
            )
        assertTrue(sessionController.executeTermux("echo one") is PrivilegedExecOutcome.Success)
        assertEquals(1, sessionPrompts.size)
        assertTrue(sessionPrompts.single().grantsSessionOnApprove)
        assertTrue(sessionController.executeTermux("echo two") is PrivilegedExecOutcome.Success)
        assertEquals(1, sessionPrompts.size)
    }

    private fun createController(
        termuxMode: PrivilegedExecMode,
        rootMode: PrivilegedExecMode,
        confirmer: PrivilegedExecConfirmer,
        termuxRunner: TermuxCommandRunner,
        auditLogger: PrivilegedAuditLogger = NoOpPrivilegedAuditLogger,
    ): PrivilegedExecController =
        PrivilegedExecController(
            workspaceDir = folder.root,
            rootExecMode = { rootMode },
            suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
            rootCommandRunner = { _, _, _, _ -> error("su runner unused") },
            confirmer = confirmer,
            auditLogger = auditLogger,
            clock = { 1_700_000_000_000L },
            termux =
                TermuxRuntimeConfig(
                    mode = { termuxMode },
                    statusProvider = {
                        TermuxAppStatus(
                            installed = true,
                            versionName = "0.118.3",
                            versionCode = 1002L,
                            runCommandServiceResolved = true,
                            runCommandPermissionGranted = true,
                        )
                    },
                    commandRunner = termuxRunner,
                ),
        )

    private fun callBridge(
        bridge: AndroidControlBridge,
        op: String,
        args: JSONObject = JSONObject(),
    ): JSONObject {
        val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        val reqFile = File(pending, "req-1.json")
        reqFile.writeText(
            JSONObject()
                .put("op", op)
                .put("args", args)
                .put("createdAtMs", 1_500L)
                .toString(),
        )
        bridge.pollOnce()
        val responseFile = File(bridge.bridgeDir, "responses/req-1.json")
        val response = JSONObject(responseFile.readText())
        responseFile.delete()
        return response
    }

    private object UnusedExecutor : AndroidControlExecutor {
        override fun capabilitiesStatus() = error("unused")

        override fun deviceInfo() = error("unused")

        override fun clipboardGet() = error("unused")

        override fun clipboardSet(
            text: String,
            label: String,
        ) = error("unused")

        override fun listApps(
            query: String?,
            limit: Int,
        ) = error("unused")

        override fun launchApp(packageName: String) = error("unused")

        override fun openUrl(url: String) = error("unused")

        override fun shareText(
            text: String,
            subject: String?,
        ) = error("unused")

        override fun postNotification(
            title: String,
            body: String,
        ) = error("unused")

        override fun uiSnapshot(maxNodes: Int) = error("unused")

        override fun uiTap(
            x: Float?,
            y: Float?,
            text: String?,
            contentDescription: String?,
            resourceId: String?,
        ) = error("unused")

        override fun uiSwipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long,
        ) = error("unused")

        override fun uiInputText(
            text: String,
            resourceId: String?,
            targetText: String?,
        ) = error("unused")

        override fun uiGlobalAction(action: String) = error("unused")

        override fun listNotifications(limit: Int) = error("unused")

        override fun replyNotification(
            key: String,
            text: String,
        ) = error("unused")

        override fun dismissNotification(key: String) = error("unused")

        override fun adbLogcat(
            lines: Int,
            filter: String?,
        ) = error("unused")

        override fun adbScreenshot(outputGuestPath: String) = error("unused")

        override fun adbInstallApk(apkGuestPath: String) = error("unused")
    }
}
