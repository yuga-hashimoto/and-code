package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class TermuxRuntimeConfig(
    val mode: () -> PrivilegedExecMode = { PrivilegedExecMode.DISABLED },
    val statusProvider: TermuxStatusProvider? = null,
    val commandRunner: TermuxCommandRunner? = null,
)

/**
 * Coordinates policy enforcement, per-call user confirmation, execution, and audit logging for
 * privileged host tools (`android_root_status`, `android_su_exec`, and Stage 2 Termux tools).
 */
class PrivilegedExecController(
    private val workspaceDir: File,
    private val rootExecMode: () -> PrivilegedExecMode,
    private val suBinaryInspector: SuBinaryInspector,
    private val rootCommandRunner: RootCommandRunner,
    private val confirmer: PrivilegedExecConfirmer,
    private val auditLogger: PrivilegedAuditLogger = NoOpPrivilegedAuditLogger,
    private val clock: () -> Long = System::currentTimeMillis,
    private val termux: TermuxRuntimeConfig = TermuxRuntimeConfig(),
) {
    private val rootSessionApproved = AtomicBoolean(false)
    private val termuxSessionApproved = AtomicBoolean(false)

    fun resetRootSession() {
        rootSessionApproved.set(false)
    }

    fun resetTermuxSession() {
        termuxSessionApproved.set(false)
    }

    fun handles(op: String): Boolean = op == OP_ROOT_STATUS || op == OP_SU_EXEC || op == OP_TERMUX_STATUS || op == OP_TERMUX_EXEC

    fun handle(
        op: String,
        args: JSONObject,
    ): JSONObject =
        when (op) {
            OP_ROOT_STATUS -> rootStatusResponse()
            OP_SU_EXEC -> suExecResponse(args)
            OP_TERMUX_STATUS -> termuxStatusResponse()
            OP_TERMUX_EXEC -> termuxExecResponse(args)
            else -> errorResponse(PrivilegedErrorCodes.POLICY_DENIED, "Unsupported privileged operation: $op")
        }

    fun rootStatus(): JSONObject {
        val status = suBinaryInspector.inspect()
        return JSONObject()
            .put("suPath", status.path)
            .put("suExists", status.exists)
            .put("suExecutable", status.executable)
            .put("rootExecMode", rootExecMode().wire)
    }

    private fun rootStatusResponse(): JSONObject = JSONObject().put("ok", true).put("data", rootStatus())

    fun termuxStatus(): JSONObject {
        val status =
            termux.statusProvider?.inspect()
                ?: TermuxAppStatus(
                    installed = false,
                    versionName = null,
                    versionCode = null,
                    runCommandServiceResolved = false,
                    runCommandPermissionGranted = false,
                )
        return JSONObject()
            .put("packageName", status.packageName)
            .put("installed", status.installed)
            .put("versionName", status.versionName ?: JSONObject.NULL)
            .put("versionCode", status.versionCode ?: JSONObject.NULL)
            .put("runCommandServiceResolved", status.runCommandServiceResolved)
            .put("runCommandPermissionGranted", status.runCommandPermissionGranted)
            .put("termuxExecMode", termux.mode().wire)
            .put("rootExecMode", rootExecMode().wire)
            .put("setupNote", TermuxConstantsContract.SETUP_NOTE)
    }

    private fun termuxStatusResponse(): JSONObject = JSONObject().put("ok", true).put("data", termuxStatus())

    private fun termuxExecResponse(args: JSONObject): JSONObject {
        val command = (args.opt("command") as? String)?.trim().orEmpty()
        if (command.isEmpty()) {
            return errorResponse(PrivilegedErrorCodes.POLICY_DENIED, "command must be a non-empty string")
        }
        val workingDirectory =
            if (args.has("workingDirectory") && !args.isNull("workingDirectory")) {
                args.opt("workingDirectory") as? String
                    ?: return errorResponse(PrivilegedErrorCodes.POLICY_DENIED, "workingDirectory must be a string")
            } else {
                null
            }
        val timeoutSeconds = parseTimeoutSeconds(args, DEFAULT_TERMUX_TIMEOUT_SECONDS, MAX_TERMUX_TIMEOUT_SECONDS)
        return when (val outcome = executeTermux(command, workingDirectory, timeoutSeconds)) {
            is PrivilegedExecOutcome.Success -> JSONObject().put("ok", true).put("data", outcome.result.toJson())
            is PrivilegedExecOutcome.Failure ->
                errorResponse(
                    errorCode = outcome.error.errorCode,
                    message = outcome.error.message,
                    partialResult = outcome.error.partialResult,
                )
        }
    }

    fun executeTermux(
        command: String,
        workingDirectory: String? = null,
        timeoutSeconds: Int = DEFAULT_TERMUX_TIMEOUT_SECONDS,
    ): PrivilegedExecOutcome {
        val clampedTimeout = timeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TERMUX_TIMEOUT_SECONDS)
        val preflightFailure = validateTermuxPreflight(command, workingDirectory)
        if (preflightFailure != null) return preflightFailure

        val validWorkDir = TermuxPolicy.validateWorkingDirectory(workingDirectory)!!
        val invokesRoot = TermuxPolicy.invokesRootInTermux(command)
        val destructiveCategory = if (invokesRoot) PrivilegedCommandPolicy.findDestructiveRootCategory(command) else null
        val decision =
            authorizeTermuxCall(
                command = command,
                workingDirectory = validWorkDir,
                timeoutSeconds = clampedTimeout,
                invokesRoot = invokesRoot,
                destructiveCategory = destructiveCategory,
            )
                ?: return failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = validWorkDir,
                    decision = PrivilegedAuditDecision.DENIED,
                    errorCode = PrivilegedErrorCodes.TERMUX_DENIED,
                    message = "User denied Termux command execution in AndCode.",
                )
        return runApprovedTermux(command, validWorkDir, clampedTimeout, invokesRoot, decision)
    }

    private fun authorizeTermuxCall(
        command: String,
        workingDirectory: String,
        timeoutSeconds: Int,
        invokesRoot: Boolean,
        destructiveCategory: DestructiveRootCategory?,
    ): PrivilegedAuditDecision? {
        val tMode = syncSessionFlag(termux.mode(), termuxSessionApproved)
        val rMode = syncSessionFlag(rootExecMode(), rootSessionApproved)
        val needTermuxConfirm = modeNeedsConfirm(tMode, termuxSessionApproved)
        val needRootConfirm = invokesRoot && modeNeedsConfirm(rMode, rootSessionApproved)
        val mandatoryDestructive = destructiveCategory != null

        if (!mandatoryDestructive && !needTermuxConfirm && !needRootConfirm) {
            val viaSession = tMode == PrivilegedExecMode.SESSION || (invokesRoot && rMode == PrivilegedExecMode.SESSION)
            return if (viaSession) PrivilegedAuditDecision.APPROVED_SESSION else PrivilegedAuditDecision.APPROVED_ALWAYS
        }

        val anyRequiresAlwaysAsk = tMode == PrivilegedExecMode.ASK || (invokesRoot && rMode == PrivilegedExecMode.ASK)
        val grantsSession =
            !mandatoryDestructive &&
                !anyRequiresAlwaysAsk &&
                (
                    grantsNewSession(tMode, termuxSessionApproved) ||
                        (invokesRoot && grantsNewSession(rMode, rootSessionApproved))
                )
        val approved =
            confirmer.confirm(
                PrivilegedExecPrompt(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    timeoutSeconds = timeoutSeconds,
                    invokesRootInTermux = invokesRoot,
                    destructiveCategory = destructiveCategory,
                    grantsSessionOnApprove = grantsSession,
                ),
            )
        if (!approved) return null
        if (!mandatoryDestructive) {
            recordSessionGrant(tMode, termuxSessionApproved)
            if (invokesRoot) recordSessionGrant(rMode, rootSessionApproved)
        }
        return PrivilegedAuditDecision.APPROVED
    }

    private fun validateTermuxPreflight(
        command: String,
        workingDirectory: String?,
    ): PrivilegedExecOutcome.Failure? {
        val validWorkDir = TermuxPolicy.validateWorkingDirectory(workingDirectory)
        val blockedReason = PrivilegedCommandPolicy.findCatastrophicPattern(command)
        return when {
            termux.mode() == PrivilegedExecMode.DISABLED ->
                failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    decision = PrivilegedAuditDecision.REJECTED_DISABLED,
                    errorCode = PrivilegedErrorCodes.TERMUX_DISABLED,
                    message = "Termux mode is disabled. Enable \"Termux command execution\" in AndCode Settings first.",
                )
            validWorkDir == null ->
                failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    decision = PrivilegedAuditDecision.REJECTED_POLICY,
                    errorCode = PrivilegedErrorCodes.POLICY_DENIED,
                    message =
                        "workingDirectory must be under ${TermuxConstantsContract.DEFAULT_TERMUX_HOME} " +
                            "or ${TermuxConstantsContract.SHARED_STORAGE_ROOT} without path traversal.",
                )
            blockedReason != null ->
                failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = validWorkDir,
                    decision = PrivilegedAuditDecision.REJECTED_POLICY,
                    errorCode = PrivilegedErrorCodes.POLICY_DENIED,
                    message = "Command rejected by safety policy: $blockedReason.",
                )
            TermuxPolicy.invokesRootInTermux(command) && rootExecMode() == PrivilegedExecMode.DISABLED ->
                failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = validWorkDir,
                    decision = PrivilegedAuditDecision.REJECTED_DISABLED,
                    errorCode = PrivilegedErrorCodes.ROOT_DISABLED,
                    message =
                        "Termux command invokes root (su/sudo/tsu), which also requires \"Root command execution\" " +
                            "to be enabled in AndCode Settings.",
                )
            else -> null
        }
    }

    private fun runApprovedTermux(
        command: String,
        workingDirectory: String,
        timeoutSeconds: Int,
        invokesRoot: Boolean,
        decision: PrivilegedAuditDecision,
    ): PrivilegedExecOutcome {
        val runner =
            termux.commandRunner
                ?: return failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    decision = decision,
                    errorCode = PrivilegedErrorCodes.TERMUX_NOT_INSTALLED,
                    message = "Termux runner is not configured.",
                )
        return when (
            val runOutcome =
                runner.run(
                    command = command,
                    workingDirectory = workingDirectory,
                    timeoutMs = timeoutSeconds * MILLIS_PER_SECOND,
                    maxOutputBytes = PrivilegedCommandPolicy.DEFAULT_MAX_OUTPUT_BYTES,
                )
        ) {
            is TermuxRunOutcome.TimedOut -> {
                val partial =
                    PrivilegedExecResult(
                        source = PrivilegedExecSource.TERMUX,
                        exitCode = -1,
                        stdout = "",
                        stderr = "",
                        timedOut = true,
                        truncated = false,
                        durationMs = runOutcome.durationMs,
                    )
                auditLogger.record(
                    PrivilegedAuditEntry(
                        timestampMs = clock(),
                        source = PrivilegedExecSource.TERMUX,
                        command = command,
                        workingDirectory = workingDirectory,
                        decision = decision,
                        exitCode = -1,
                        errorCode = PrivilegedErrorCodes.TIMEOUT,
                        durationMs = runOutcome.durationMs,
                    ),
                )
                PrivilegedExecOutcome.Failure(
                    PrivilegedExecError(
                        errorCode = PrivilegedErrorCodes.TIMEOUT,
                        message =
                            "Timed out after ${timeoutSeconds}s waiting for Termux result. " +
                                "Note: the process inside Termux may still be running.",
                        partialResult = partial,
                    ),
                )
            }
            is TermuxRunOutcome.Error ->
                failAndAudit(
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    decision = decision,
                    errorCode = runOutcome.errorCode,
                    message = runOutcome.message,
                )
            is TermuxRunOutcome.Completed -> classifyTermuxResult(command, workingDirectory, invokesRoot, decision, runOutcome.result)
        }
    }

    private fun classifyTermuxResult(
        command: String,
        workingDirectory: String,
        invokesRoot: Boolean,
        decision: PrivilegedAuditDecision,
        result: PrivilegedExecResult,
    ): PrivilegedExecOutcome =
        if (invokesRoot && PrivilegedCommandPolicy.isSuPermissionDenied(result.exitCode, result.stdout, result.stderr)) {
            auditLogger.record(
                PrivilegedAuditEntry(
                    timestampMs = clock(),
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    decision = decision,
                    exitCode = result.exitCode,
                    errorCode = PrivilegedErrorCodes.ROOT_DENIED,
                    durationMs = result.durationMs,
                ),
            )
            PrivilegedExecOutcome.Failure(
                PrivilegedExecError(
                    errorCode = PrivilegedErrorCodes.ROOT_DENIED,
                    message = "Root access inside Termux was denied by the root manager (ReSukiSU).",
                    partialResult = result,
                ),
            )
        } else {
            auditLogger.record(
                PrivilegedAuditEntry(
                    timestampMs = clock(),
                    source = PrivilegedExecSource.TERMUX,
                    command = command,
                    workingDirectory = workingDirectory,
                    decision = decision,
                    exitCode = result.exitCode,
                    errorCode = null,
                    durationMs = result.durationMs,
                ),
            )
            PrivilegedExecOutcome.Success(result)
        }

    private fun suExecResponse(args: JSONObject): JSONObject {
        val command = (args.opt("command") as? String)?.trim().orEmpty()
        if (command.isEmpty()) {
            return errorResponse(PrivilegedErrorCodes.POLICY_DENIED, "command must be a non-empty string")
        }
        val timeoutSeconds = parseTimeoutSeconds(args, DEFAULT_SU_TIMEOUT_SECONDS, MAX_SU_TIMEOUT_SECONDS)
        return when (val outcome = executeSu(command, timeoutSeconds)) {
            is PrivilegedExecOutcome.Success -> JSONObject().put("ok", true).put("data", outcome.result.toJson())
            is PrivilegedExecOutcome.Failure ->
                errorResponse(
                    errorCode = outcome.error.errorCode,
                    message = outcome.error.message,
                    partialResult = outcome.error.partialResult,
                )
        }
    }

    fun executeSu(
        command: String,
        timeoutSeconds: Int = DEFAULT_SU_TIMEOUT_SECONDS,
    ): PrivilegedExecOutcome {
        val clampedTimeout = timeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_SU_TIMEOUT_SECONDS)
        val cwd = workspaceDir.path
        val mode = rootExecMode()
        if (mode != PrivilegedExecMode.SESSION) rootSessionApproved.set(false)
        if (mode == PrivilegedExecMode.DISABLED) {
            return failAndAudit(
                source = PrivilegedExecSource.SU,
                command = command,
                workingDirectory = cwd,
                decision = PrivilegedAuditDecision.REJECTED_DISABLED,
                errorCode = PrivilegedErrorCodes.ROOT_DISABLED,
                message = "Root mode is disabled. Enable \"Root command execution\" in AndCode Settings first.",
            )
        }

        val blockedReason = PrivilegedCommandPolicy.findCatastrophicPattern(command)
        if (blockedReason != null) {
            return failAndAudit(
                source = PrivilegedExecSource.SU,
                command = command,
                workingDirectory = cwd,
                decision = PrivilegedAuditDecision.REJECTED_POLICY,
                errorCode = PrivilegedErrorCodes.POLICY_DENIED,
                message = "Command rejected by safety policy: $blockedReason.",
            )
        }

        val decision =
            authorizeSuCall(command, cwd, clampedTimeout, mode)
                ?: return failAndAudit(
                    source = PrivilegedExecSource.SU,
                    command = command,
                    workingDirectory = cwd,
                    decision = PrivilegedAuditDecision.DENIED,
                    errorCode = PrivilegedErrorCodes.ROOT_DENIED,
                    message = "User denied root command execution in AndCode.",
                )

        return runApprovedSu(command, clampedTimeout, decision)
    }

    private fun authorizeSuCall(
        command: String,
        cwd: String,
        timeoutSeconds: Int,
        mode: PrivilegedExecMode,
    ): PrivilegedAuditDecision? {
        val destructiveCategory = PrivilegedCommandPolicy.findDestructiveRootCategory(command)
        val mandatoryDestructive = destructiveCategory != null
        val canAutoApprove =
            !mandatoryDestructive &&
                (mode == PrivilegedExecMode.ALWAYS || (mode == PrivilegedExecMode.SESSION && rootSessionApproved.get()))
        if (canAutoApprove) {
            return if (mode == PrivilegedExecMode.SESSION) {
                PrivilegedAuditDecision.APPROVED_SESSION
            } else {
                PrivilegedAuditDecision.APPROVED_ALWAYS
            }
        }
        val grantsSession = !mandatoryDestructive && mode == PrivilegedExecMode.SESSION && !rootSessionApproved.get()
        val approved =
            confirmer.confirm(
                PrivilegedExecPrompt(
                    source = PrivilegedExecSource.SU,
                    command = command,
                    workingDirectory = cwd,
                    timeoutSeconds = timeoutSeconds,
                    destructiveCategory = destructiveCategory,
                    grantsSessionOnApprove = grantsSession,
                ),
            )
        if (!approved) return null
        if (grantsSession) rootSessionApproved.set(true)
        return PrivilegedAuditDecision.APPROVED
    }

    private fun runApprovedSu(
        command: String,
        timeoutSeconds: Int,
        decision: PrivilegedAuditDecision,
    ): PrivilegedExecOutcome {
        val cwd = workspaceDir.path
        val rawResult =
            try {
                rootCommandRunner.run(
                    command = command,
                    workingDirectory = workspaceDir,
                    timeoutMs = timeoutSeconds * MILLIS_PER_SECOND,
                    maxOutputBytes = PrivilegedCommandPolicy.DEFAULT_MAX_OUTPUT_BYTES,
                )
            } catch (error: Exception) {
                val msg = error.message?.takeIf(String::isNotBlank) ?: error::class.simpleName.orEmpty()
                val denied = PrivilegedCommandPolicy.isSuLaunchDenied(error)
                return failAndAudit(
                    source = PrivilegedExecSource.SU,
                    command = command,
                    workingDirectory = cwd,
                    decision = decision,
                    errorCode = if (denied) PrivilegedErrorCodes.ROOT_DENIED else PrivilegedErrorCodes.EXEC_FAILED,
                    message =
                        if (denied) {
                            "Root access was denied or /system/bin/su is hidden by the root manager (ReSukiSU): $msg"
                        } else {
                            "Failed to launch /system/bin/su: $msg"
                        },
                )
            }

        val (cappedStdout, cappedStderr, extraTruncated) =
            PrivilegedCommandPolicy.truncateCombinedOutput(
                rawResult.stdout,
                rawResult.stderr,
                PrivilegedCommandPolicy.DEFAULT_MAX_OUTPUT_BYTES,
            )
        val result =
            rawResult.copy(
                stdout = cappedStdout,
                stderr = cappedStderr,
                truncated = rawResult.truncated || extraTruncated,
            )

        return classifySuResult(command, cwd, timeoutSeconds, decision, result)
    }

    private fun classifySuResult(
        command: String,
        cwd: String,
        timeoutSeconds: Int,
        decision: PrivilegedAuditDecision,
        result: PrivilegedExecResult,
    ): PrivilegedExecOutcome =
        when {
            result.timedOut -> {
                auditLogger.record(
                    PrivilegedAuditEntry(
                        timestampMs = clock(),
                        source = PrivilegedExecSource.SU,
                        command = command,
                        workingDirectory = cwd,
                        decision = decision,
                        exitCode = result.exitCode,
                        errorCode = PrivilegedErrorCodes.TIMEOUT,
                        durationMs = result.durationMs,
                    ),
                )
                PrivilegedExecOutcome.Failure(
                    PrivilegedExecError(
                        errorCode = PrivilegedErrorCodes.TIMEOUT,
                        message = "Root command timed out after ${timeoutSeconds}s and was terminated.",
                        partialResult = result,
                    ),
                )
            }
            PrivilegedCommandPolicy.isSuPermissionDenied(result.exitCode, result.stdout, result.stderr) -> {
                auditLogger.record(
                    PrivilegedAuditEntry(
                        timestampMs = clock(),
                        source = PrivilegedExecSource.SU,
                        command = command,
                        workingDirectory = cwd,
                        decision = decision,
                        exitCode = result.exitCode,
                        errorCode = PrivilegedErrorCodes.ROOT_DENIED,
                        durationMs = result.durationMs,
                    ),
                )
                PrivilegedExecOutcome.Failure(
                    PrivilegedExecError(
                        errorCode = PrivilegedErrorCodes.ROOT_DENIED,
                        message = "Root access was denied by the root manager (ReSukiSU).",
                        partialResult = result,
                    ),
                )
            }
            else -> {
                auditLogger.record(
                    PrivilegedAuditEntry(
                        timestampMs = clock(),
                        source = PrivilegedExecSource.SU,
                        command = command,
                        workingDirectory = cwd,
                        decision = decision,
                        exitCode = result.exitCode,
                        errorCode = null,
                        durationMs = result.durationMs,
                    ),
                )
                PrivilegedExecOutcome.Success(result)
            }
        }

    private fun failAndAudit(
        source: PrivilegedExecSource,
        command: String,
        workingDirectory: String?,
        decision: PrivilegedAuditDecision,
        errorCode: String,
        message: String,
    ): PrivilegedExecOutcome.Failure {
        auditLogger.record(
            PrivilegedAuditEntry(
                timestampMs = clock(),
                source = source,
                command = command,
                workingDirectory = workingDirectory,
                decision = decision,
                exitCode = null,
                errorCode = errorCode,
                durationMs = 0L,
            ),
        )
        return PrivilegedExecOutcome.Failure(PrivilegedExecError(errorCode = errorCode, message = message))
    }

    private fun parseTimeoutSeconds(
        args: JSONObject,
        defaultSeconds: Int,
        maxSeconds: Int,
    ): Int {
        if (!args.has("timeoutSeconds") || args.isNull("timeoutSeconds")) return defaultSeconds
        val raw = args.opt("timeoutSeconds")
        val value = (raw as? Number)?.toInt() ?: defaultSeconds
        return value.coerceIn(MIN_TIMEOUT_SECONDS, maxSeconds)
    }

    private fun errorResponse(
        errorCode: String,
        message: String,
        partialResult: PrivilegedExecResult? = null,
    ): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("errorCode", errorCode)
            .put("error", "$errorCode: $message")
            .apply {
                if (partialResult != null) {
                    put("data", partialResult.toJson())
                }
            }

    companion object {
        const val OP_ROOT_STATUS = "rootStatus"
        const val OP_SU_EXEC = "suExec"
        const val OP_TERMUX_STATUS = "termuxStatus"
        const val OP_TERMUX_EXEC = "termuxExec"
        const val MIN_TIMEOUT_SECONDS = 1
        const val DEFAULT_SU_TIMEOUT_SECONDS = 30
        const val MAX_SU_TIMEOUT_SECONDS = 120
        const val DEFAULT_TERMUX_TIMEOUT_SECONDS = 60
        const val MAX_TERMUX_TIMEOUT_SECONDS = 120
        private const val MILLIS_PER_SECOND = 1_000L
    }
}

private fun syncSessionFlag(
    mode: PrivilegedExecMode,
    flag: AtomicBoolean,
): PrivilegedExecMode {
    if (mode != PrivilegedExecMode.SESSION) flag.set(false)
    return mode
}

private fun modeNeedsConfirm(
    mode: PrivilegedExecMode,
    sessionFlag: AtomicBoolean,
): Boolean = mode == PrivilegedExecMode.ASK || (mode == PrivilegedExecMode.SESSION && !sessionFlag.get())

private fun grantsNewSession(
    mode: PrivilegedExecMode,
    sessionFlag: AtomicBoolean,
): Boolean = mode == PrivilegedExecMode.SESSION && !sessionFlag.get()

private fun recordSessionGrant(
    mode: PrivilegedExecMode,
    sessionFlag: AtomicBoolean,
) {
    if (mode == PrivilegedExecMode.SESSION) sessionFlag.set(true)
}
