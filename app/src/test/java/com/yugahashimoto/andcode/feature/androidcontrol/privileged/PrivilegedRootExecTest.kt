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
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PrivilegedRootExecTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class RecordingAuditLogger : PrivilegedAuditLogger {
        val entries = mutableListOf<PrivilegedAuditEntry>()

        override fun record(entry: PrivilegedAuditEntry) {
            entries += entry
        }
    }

    @Test
    fun `rootExecMode defaults to disabled and is protected in AgentSettingsCatalog`() {
        val prefs = AppPreferences()
        assertEquals("disabled", prefs.rootExecMode)
        val descriptor = AgentSettingsCatalog.find("rootExecMode")
        assertFalse(descriptor.writable)
        assertNotNull(descriptor.protectedReason)
        assertEquals(listOf("disabled", "ask", "session", "always"), descriptor.options)
        assertEquals("disabled", descriptor.read(prefs))
    }

    @Test
    fun `disabled mode rejects suExec immediately without confirmation or runner invocation`() {
        val confirmCalls = AtomicInteger(0)
        val runnerCalls = AtomicInteger(0)
        val audit = RecordingAuditLogger()
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.DISABLED },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("runner must not be called")
                },
                confirmer = {
                    confirmCalls.incrementAndGet()
                    true
                },
                auditLogger = audit,
                clock = { 10_000L },
            )

        val outcome = controller.executeSu("id")
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        val failure = outcome as PrivilegedExecOutcome.Failure
        assertEquals(PrivilegedErrorCodes.ROOT_DISABLED, failure.error.errorCode)
        assertEquals(0, confirmCalls.get())
        assertEquals(0, runnerCalls.get())
        assertEquals(1, audit.entries.size)
        assertEquals(PrivilegedAuditDecision.REJECTED_DISABLED, audit.entries.single().decision)
        assertEquals(PrivilegedErrorCodes.ROOT_DISABLED, audit.entries.single().errorCode)
    }

    @Test
    fun `catastrophic patterns are blocked before confirmation and safe commands pass`() {
        val blocked =
            listOf(
                "rm -rf /",
                "rm -fr /*",
                "rm -r -f /",
                "rm --recursive --force /",
                "/system/bin/rm -rf /",
                "mkfs.ext4 /dev/block/sda1",
                "mke2fs /dev/block/bootdevice/by-name/userdata",
                "dd if=/dev/zero of=/dev/block/by-name/boot bs=4096",
                "dd if=/tmp/x of=/dev/mmcblk0p1",
                "echo foo > /dev/block/sda1",
                "reboot",
                "reboot bootloader",
                "/system/bin/reboot -p",
                "poweroff",
                "shutdown -h now",
                "svc power reboot",
                "setprop sys.powerctl reboot",
                "setenforce 0",
                "setenforce permissive",
                "echo 0 > /sys/fs/selinux/enforce",
            )
        blocked.forEach { cmd ->
            assertNotNull("Expected blocked: $cmd", PrivilegedCommandPolicy.findCatastrophicPattern(cmd))
        }

        val allowed =
            listOf(
                "id",
                "grep ^Uid /proc/self/status",
                "ls -la /data/adb",
                "rm -rf /tmp/andcode-test",
                "rm -rf /data/local/tmp/cache",
                "dd if=/dev/zero of=/tmp/test.img bs=1024 count=1",
                "getenforce",
                "echo hello",
            )
        allowed.forEach { cmd ->
            assertNull("Expected allowed: $cmd", PrivilegedCommandPolicy.findCatastrophicPattern(cmd))
        }
    }

    @Test
    fun `destructive root commands always require confirmation even in session or always mode`() {
        val destructive =
            listOf(
                "rm -rf /tmp/foo",
                "mv /tmp/a /tmp/b",
                "cp /tmp/a /data/adb/b",
                "chmod 777 /data/local/tmp/x",
                "chown root:root /tmp/x",
                "echo 1 > /tmp/file",
                "echo 1 2>/tmp/err",
                "tee /tmp/file",
                "sed -i 's/a/b/' /tmp/f",
                "mount -o remount,rw /system",
                "pm uninstall com.example.app",
                "setprop persist.foo bar",
                "settings put global foo 1",
                "kill -9 1234",
                "iptables -F",
                "dd if=/dev/zero of=/tmp/test.img bs=1024 count=1",
                "echo aWQ= | base64 -d | sh",
            )
        destructive.forEach { cmd ->
            assertNotNull("Expected destructive: $cmd", PrivilegedCommandPolicy.findDestructiveRootCategory(cmd))
        }

        val readOnly =
            listOf(
                "id",
                "whoami",
                "grep ^Uid /proc/self/status",
                "ls -la /data/adb",
                "tail -n 20 /data/data/com.yugahashimoto.andcode/files/audit/privileged-exec.jsonl",
                "getenforce",
                "getprop ro.build.version.release",
                "ps -A",
                "dumpsys battery",
                "echo ok 2>/dev/null",
                "echo ok 2>&1",
            )
        readOnly.forEach { cmd ->
            assertNull("Expected non-destructive: $cmd", PrivilegedCommandPolicy.findDestructiveRootCategory(cmd))
        }

        val prompts = mutableListOf<PrivilegedExecPrompt>()
        val audit = RecordingAuditLogger()
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ALWAYS },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    PrivilegedExecResult(PrivilegedExecSource.SU, 0, "ok\n", "", false, false, 10L)
                },
                confirmer = { prompt ->
                    prompts += prompt
                    true
                },
                auditLogger = audit,
            )

        assertTrue(controller.executeSu("id") is PrivilegedExecOutcome.Success)
        assertEquals(0, prompts.size)
        assertEquals(PrivilegedAuditDecision.APPROVED_ALWAYS, audit.entries.last().decision)

        assertTrue(controller.executeSu("rm -rf /tmp/foo") is PrivilegedExecOutcome.Success)
        assertEquals(1, prompts.size)
        assertEquals(DestructiveRootCategory.FILE_DELETION, prompts.single().destructiveCategory)
        assertFalse(prompts.single().grantsSessionOnApprove)
        assertEquals(PrivilegedAuditDecision.APPROVED, audit.entries.last().decision)
    }

    @Test
    fun `root session mode prompts once for non-destructive commands and resets on mode change`() {
        var mode = PrivilegedExecMode.SESSION
        val prompts = mutableListOf<PrivilegedExecPrompt>()
        val audit = RecordingAuditLogger()
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { mode },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    PrivilegedExecResult(PrivilegedExecSource.SU, 0, "ok\n", "", false, false, 10L)
                },
                confirmer = { prompt ->
                    prompts += prompt
                    true
                },
                auditLogger = audit,
            )

        // Destructive call before session grant must NOT grant the session.
        assertTrue(controller.executeSu("chmod 600 /tmp/x") is PrivilegedExecOutcome.Success)
        assertEquals(1, prompts.size)
        assertFalse(prompts.last().grantsSessionOnApprove)

        // First non-destructive call prompts and grants the session.
        assertTrue(controller.executeSu("id") is PrivilegedExecOutcome.Success)
        assertEquals(2, prompts.size)
        assertTrue(prompts.last().grantsSessionOnApprove)

        // Second non-destructive call skips confirmation.
        assertTrue(controller.executeSu("ls /data/adb") is PrivilegedExecOutcome.Success)
        assertEquals(2, prompts.size)
        assertEquals(PrivilegedAuditDecision.APPROVED_SESSION, audit.entries.last().decision)

        // Destructive call still prompts even after session grant.
        assertTrue(controller.executeSu("rm -rf /tmp/bar") is PrivilegedExecOutcome.Success)
        assertEquals(3, prompts.size)
        assertEquals(DestructiveRootCategory.FILE_DELETION, prompts.last().destructiveCategory)

        // Explicit reset (as triggered on settings change) revokes session grant immediately.
        controller.resetRootSession()
        assertTrue(controller.executeSu("id") is PrivilegedExecOutcome.Success)
        assertEquals(4, prompts.size)
        assertTrue(prompts.last().grantsSessionOnApprove)

        // Switching mode away and back resets the session grant.
        mode = PrivilegedExecMode.ASK
        assertTrue(controller.executeSu("id") is PrivilegedExecOutcome.Success)
        assertEquals(5, prompts.size)
        mode = PrivilegedExecMode.SESSION
        assertTrue(controller.executeSu("id") is PrivilegedExecOutcome.Success)
        assertEquals(6, prompts.size)
        assertTrue(prompts.last().grantsSessionOnApprove)
    }

    @Test
    fun `decodeUtf8TrimmingIncompleteTail drops cut-off multi-byte tail without replacement char`() {
        // "ok" + 3-byte UTF-8 char "漢" (E6 BC A2), cut off after 2 bytes of "漢".
        val full = "ok漢".toByteArray(StandardCharsets.UTF_8)
        val cut = full.copyOf(full.size - 1)
        val decoded = PrivilegedCommandPolicy.decodeUtf8TrimmingIncompleteTail(cut)
        assertEquals("ok", decoded)
        assertFalse(decoded.contains('\uFFFD'))
    }

    @Test
    fun `policy denied blocks before confirmer and runner`() {
        val confirmCalls = AtomicInteger(0)
        val runnerCalls = AtomicInteger(0)
        val audit = RecordingAuditLogger()
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("runner must not be called")
                },
                confirmer = {
                    confirmCalls.incrementAndGet()
                    true
                },
                auditLogger = audit,
            )

        val outcome = controller.executeSu("setenforce 0")
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.POLICY_DENIED, (outcome as PrivilegedExecOutcome.Failure).error.errorCode)
        assertEquals(0, confirmCalls.get())
        assertEquals(0, runnerCalls.get())
        assertEquals(PrivilegedAuditDecision.REJECTED_POLICY, audit.entries.single().decision)
    }

    @Test
    fun `user denial in AndCode confirmation returns ROOT_DENIED without executing su`() {
        val runnerCalls = AtomicInteger(0)
        var capturedPrompt: PrivilegedExecPrompt? = null
        val audit = RecordingAuditLogger()
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("runner must not be called")
                },
                confirmer = { prompt ->
                    capturedPrompt = prompt
                    false
                },
                auditLogger = audit,
            )

        val fullCommand = "ls -la /data/adb && id"
        val outcome = controller.executeSu(fullCommand, timeoutSeconds = 45)
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.ROOT_DENIED, (outcome as PrivilegedExecOutcome.Failure).error.errorCode)
        assertEquals(0, runnerCalls.get())
        assertEquals(fullCommand, capturedPrompt?.command)
        assertEquals(45, capturedPrompt?.timeoutSeconds)
        assertEquals(PrivilegedAuditDecision.DENIED, audit.entries.single().decision)
    }

    @Test
    fun `root manager denial maps to ROOT_DENIED while regular non-zero exit succeeds`() {
        val deniedController =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    PrivilegedExecResult(
                        source = PrivilegedExecSource.SU,
                        exitCode = 1,
                        stdout = "",
                        stderr = "su: Permission denied",
                        timedOut = false,
                        truncated = false,
                        durationMs = 120L,
                    )
                },
                confirmer = { true },
            )
        val denied = deniedController.executeSu("id")
        assertTrue(denied is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.ROOT_DENIED, (denied as PrivilegedExecOutcome.Failure).error.errorCode)

        val normalNonZeroController =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    PrivilegedExecResult(
                        source = PrivilegedExecSource.SU,
                        exitCode = 2,
                        stdout = "",
                        stderr = "ls: /does-not-exist: No such file or directory",
                        timedOut = false,
                        truncated = false,
                        durationMs = 45L,
                    )
                },
                confirmer = { true },
            )
        val nonZero = normalNonZeroController.executeSu("ls /does-not-exist")
        assertTrue(nonZero is PrivilegedExecOutcome.Success)
        assertEquals(2, (nonZero as PrivilegedExecOutcome.Success).result.exitCode)

        val ksuHiddenController =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = false, executable = false) },
                rootCommandRunner = { _, _, _, _ ->
                    throw java.io.IOException("Cannot run program \"/system/bin/su\": error=2, No such file or directory")
                },
                confirmer = { true },
            )
        val ksuHidden = ksuHiddenController.executeSu("id")
        assertTrue(ksuHidden is PrivilegedExecOutcome.Failure)
        assertEquals(PrivilegedErrorCodes.ROOT_DENIED, (ksuHidden as PrivilegedExecOutcome.Failure).error.errorCode)
    }

    @Test
    fun `output truncation enforces 64 KiB combined limit and UTF-8 safety`() {
        val bigStdout = "a".repeat(50_000)
        val bigStderr = "é".repeat(20_000) // 40_000 UTF-8 bytes
        val (out, err, truncated) =
            PrivilegedCommandPolicy.truncateCombinedOutput(
                bigStdout,
                bigStderr,
                PrivilegedCommandPolicy.DEFAULT_MAX_OUTPUT_BYTES,
            )
        assertTrue(truncated)
        val totalBytes = out.toByteArray(StandardCharsets.UTF_8).size + err.toByteArray(StandardCharsets.UTF_8).size
        assertTrue("totalBytes=$totalBytes", totalBytes <= PrivilegedCommandPolicy.DEFAULT_MAX_OUTPUT_BYTES)
        assertFalse(err.contains('\uFFFD'))
    }

    @Test
    fun `timeout returns TIMEOUT error with partial result and clamps max timeout to 120s`() {
        var observedTimeoutMs = -1L
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, timeoutMs, _ ->
                    observedTimeoutMs = timeoutMs
                    PrivilegedExecResult(
                        source = PrivilegedExecSource.SU,
                        exitCode = -1,
                        stdout = "partial",
                        stderr = "",
                        timedOut = true,
                        truncated = false,
                        durationMs = timeoutMs,
                    )
                },
                confirmer = { true },
            )

        val outcome = controller.executeSu("sleep 999", timeoutSeconds = 500)
        assertEquals(120_000L, observedTimeoutMs)
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        val failure = outcome as PrivilegedExecOutcome.Failure
        assertEquals(PrivilegedErrorCodes.TIMEOUT, failure.error.errorCode)
        assertTrue(failure.error.partialResult!!.timedOut)
        assertEquals("partial", failure.error.partialResult!!.stdout)
    }

    @Test
    fun `native runner executes real shell, truncates output, and kills on timeout`() {
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return
        val runner = NativeRootCommandRunner(suPath = sh.path)

        val ok = runner.run("echo hello_out; echo hello_err >&2", folder.root, timeoutMs = 5_000L, maxOutputBytes = 64 * 1024)
        assertEquals(0, ok.exitCode)
        assertEquals("hello_out\n", ok.stdout)
        assertEquals("hello_err\n", ok.stderr)
        assertFalse(ok.timedOut)
        assertFalse(ok.truncated)

        val capped = runner.run("head -c 2048 /dev/zero | tr '\\0' 'x'", folder.root, timeoutMs = 5_000L, maxOutputBytes = 256)
        assertEquals(0, capped.exitCode)
        assertTrue(capped.truncated)
        assertEquals(256, capped.stdout.toByteArray(StandardCharsets.UTF_8).size)

        val timedOut = runner.run("sleep 10", folder.root, timeoutMs = 200L, maxOutputBytes = 4096)
        assertTrue(timedOut.timedOut)
        assertEquals(-1, timedOut.exitCode)
    }

    @Test
    fun `confirmation bus resolves approve, deny, and timeout safely`() {
        val bus = PrivilegedExecConfirmationBus(responseTimeoutMs = 2_000L)
        val approved = AtomicBoolean(false)
        val done = CountDownLatch(1)
        Thread {
            approved.set(
                bus.confirm(
                    PrivilegedExecPrompt(
                        id = "p-1",
                        source = PrivilegedExecSource.SU,
                        command = "id",
                        workingDirectory = "/workspace",
                        timeoutSeconds = 30,
                    ),
                ),
            )
            done.countDown()
        }.start()

        val deadline = System.currentTimeMillis() + 1_000L
        while (bus.currentPrompt.value == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertEquals("p-1", bus.currentPrompt.value?.id)
        bus.respond("p-1", approved = true)
        assertTrue(done.await(1, TimeUnit.SECONDS))
        assertTrue(approved.get())
        assertNull(bus.currentPrompt.value)

        val fastTimeoutBus = PrivilegedExecConfirmationBus(responseTimeoutMs = 50L)
        assertFalse(
            fastTimeoutBus.confirm(
                PrivilegedExecPrompt(
                    id = "p-timeout",
                    source = PrivilegedExecSource.SU,
                    command = "id",
                    workingDirectory = "/workspace",
                    timeoutSeconds = 30,
                ),
            ),
        )
        assertNull(fastTimeoutBus.currentPrompt.value)
    }

    @Test
    fun `rootStatus inspects file without executing su and audit logger writes JSONL`() {
        val fakeSu = File(folder.root, "fake-su").apply { writeText("#!/bin/sh\n") }
        fakeSu.setExecutable(true)
        val runnerCalls = AtomicInteger(0)
        val auditFile = File(folder.root, "audit/privileged-exec.jsonl")
        val logger = FilePrivilegedAuditLogger(auditFile)
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = FileSuBinaryInspector(fakeSu.path),
                rootCommandRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    PrivilegedExecResult(
                        source = PrivilegedExecSource.SU,
                        exitCode = 0,
                        stdout = "uid=0(root)\n",
                        stderr = "",
                        timedOut = false,
                        truncated = false,
                        durationMs = 15L,
                    )
                },
                confirmer = { true },
                auditLogger = logger,
                clock = { 1_700_000_000_000L },
            )

        val status = controller.rootStatus()
        assertEquals(fakeSu.path, status.getString("suPath"))
        assertTrue(status.getBoolean("suExists"))
        assertTrue(status.getBoolean("suExecutable"))
        assertEquals("ask", status.getString("rootExecMode"))
        assertEquals(0, runnerCalls.get())

        val exec = controller.executeSu("id")
        assertTrue(exec is PrivilegedExecOutcome.Success)
        assertEquals(1, runnerCalls.get())
        val lines = auditFile.readLines()
        assertEquals(1, lines.size)
        val entry = JSONObject(lines.single())
        assertEquals("su", entry.getString("source"))
        assertEquals("id", entry.getString("command"))
        assertEquals("approved", entry.getString("decision"))
        assertEquals(0, entry.getInt("exitCode"))
        assertEquals(15L, entry.getLong("durationMs"))
    }

    @Test
    fun `bridge routes rootStatus and suExec independently of androidDeviceControlEnabled`() {
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.DISABLED },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ -> error("must not run") },
                confirmer = { error("must not prompt") },
            )
        val bridge =
            AndroidControlBridge(
                workspaceDir = folder.root,
                isEnabled = { false },
                privilegedExec = controller,
                executor = UnusedExecutor,
                clock = { 2_000L },
            )

        val statusResp = callBridge(bridge, "rootStatus")
        assertTrue(statusResp.getBoolean("ok"))
        assertEquals("disabled", statusResp.getJSONObject("data").getString("rootExecMode"))

        val suResp = callBridge(bridge, "suExec", JSONObject().put("command", "id"))
        assertFalse(suResp.getBoolean("ok"))
        assertEquals(PrivilegedErrorCodes.ROOT_DISABLED, suResp.getString("errorCode"))

        // Existing android_* ops remain gated by androidDeviceControlEnabled.
        val deviceResp = callBridge(bridge, "deviceInfo")
        assertFalse(deviceResp.getBoolean("ok"))
        assertEquals(AndroidControlBridge.DISABLED_ERROR, deviceResp.getString("error"))
    }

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
