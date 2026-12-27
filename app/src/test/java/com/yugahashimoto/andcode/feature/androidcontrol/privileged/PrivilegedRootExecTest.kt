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
        assertEquals(listOf("disabled", "ask"), descriptor.options)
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
                "r''m -rf /",
                "r\"\"m -rf /",
                "r\\m -rf /",
                "re''boot",
                "set\\enforce 0",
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
    fun `audit logger caps entries to maxEntries and clear removes the file`() {
        val auditFile = File(folder.root, "audit/privileged-exec.jsonl")
        val logger = FilePrivilegedAuditLogger(auditFile, maxEntries = 3)
        repeat(5) { idx ->
            logger.record(
                PrivilegedAuditEntry(
                    timestampMs = 1_000L + idx,
                    source = PrivilegedExecSource.SU,
                    command = "cmd-$idx",
                    workingDirectory = "/workspace",
                    decision = PrivilegedAuditDecision.APPROVED,
                    exitCode = 0,
                    errorCode = null,
                    durationMs = 10L,
                ),
            )
        }
        val kept = auditFile.readLines().map { JSONObject(it).getString("command") }
        assertEquals(listOf("cmd-2", "cmd-3", "cmd-4"), kept)

        logger.clear()
        assertFalse(auditFile.exists())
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
        assertTrue(status.getBoolean("deviceSecure"))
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
    fun `bridge gates rootStatus and suExec behind androidDeviceControlEnabled`() {
        var androidControlEnabled = false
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
                isEnabled = { androidControlEnabled },
                privilegedExec = controller,
                executor = UnusedExecutor,
                clock = { 2_000L },
            )

        // With master switch OFF, privileged ops are rejected just like every other android_* op.
        val blockedStatus = callBridge(bridge, "rootStatus")
        assertFalse(blockedStatus.getBoolean("ok"))
        assertEquals(AndroidControlBridge.DISABLED_ERROR, blockedStatus.getString("error"))

        val blockedSu = callBridge(bridge, "suExec", JSONObject().put("command", "id"))
        assertFalse(blockedSu.getBoolean("ok"))
        assertEquals(AndroidControlBridge.DISABLED_ERROR, blockedSu.getString("error"))

        // With master switch ON, privileged ops route to PrivilegedExecController.
        androidControlEnabled = true
        val statusResp = callBridge(bridge, "rootStatus")
        assertTrue(statusResp.getBoolean("ok"))
        assertEquals("disabled", statusResp.getJSONObject("data").getString("rootExecMode"))

        val suResp = callBridge(bridge, "suExec", JSONObject().put("command", "id"))
        assertFalse(suResp.getBoolean("ok"))
        assertEquals(PrivilegedErrorCodes.ROOT_DISABLED, suResp.getString("errorCode"))
    }

    @Test
    fun `root command is refused with DEVICE_NOT_SECURE when device has no screen lock`() {
        val confirmerCalls = AtomicInteger(0)
        val runnerCalls = AtomicInteger(0)
        val controller =
            PrivilegedExecController(
                workspaceDir = folder.root,
                rootExecMode = { PrivilegedExecMode.ASK },
                suBinaryInspector = { SuBinaryStatus("/system/bin/su", exists = true, executable = true) },
                rootCommandRunner = { _, _, _, _ ->
                    runnerCalls.incrementAndGet()
                    error("must not execute without screen lock")
                },
                confirmer = {
                    confirmerCalls.incrementAndGet()
                    true
                },
                deviceLockChecker = { false },
            )

        assertFalse(controller.rootStatus().getBoolean("deviceSecure"))
        val outcome = controller.executeSu("id")
        assertTrue(outcome is PrivilegedExecOutcome.Failure)
        val failure = outcome as PrivilegedExecOutcome.Failure
        assertEquals(PrivilegedErrorCodes.DEVICE_NOT_SECURE, failure.error.errorCode)
        assertEquals(0, confirmerCalls.get())
        assertEquals(0, runnerCalls.get())
    }

    @Test
    fun `PrivilegedExecMode fromWire normalizes legacy session and always values to disabled`() {
        assertEquals(PrivilegedExecMode.ASK, PrivilegedExecMode.fromWire("ask"))
        assertEquals(PrivilegedExecMode.DISABLED, PrivilegedExecMode.fromWire("disabled"))
        assertEquals(PrivilegedExecMode.DISABLED, PrivilegedExecMode.fromWire("session"))
        assertEquals(PrivilegedExecMode.DISABLED, PrivilegedExecMode.fromWire("always"))
        assertEquals(PrivilegedExecMode.DISABLED, PrivilegedExecMode.fromWire(null))
    }

    @Test
    fun `biometric authenticators use BIOMETRIC_STRONG or DEVICE_CREDENTIAL on API 30+ and BIOMETRIC_WEAK or DEVICE_CREDENTIAL below`() {
        val expectedStrongOrCredential =
            androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val expectedWeakOrCredential =
            androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
        assertEquals(expectedWeakOrCredential, PrivilegedBiometricAuth.allowedAuthenticators(sdkInt = 26))
        assertEquals(expectedWeakOrCredential, PrivilegedBiometricAuth.allowedAuthenticators(sdkInt = 29))
        assertEquals(expectedStrongOrCredential, PrivilegedBiometricAuth.allowedAuthenticators(sdkInt = 30))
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
