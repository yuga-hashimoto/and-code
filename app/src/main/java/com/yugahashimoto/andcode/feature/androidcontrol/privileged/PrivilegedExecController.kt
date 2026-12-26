package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import org.json.JSONObject
import java.io.File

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
) {
    fun handles(op: String): Boolean = op == OP_ROOT_STATUS || op == OP_SU_EXEC

    fun handle(
        op: String,
        args: JSONObject,
    ): JSONObject =
        when (op) {
            OP_ROOT_STATUS -> rootStatusResponse()
            OP_SU_EXEC -> suExecResponse(args)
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
        if (mode != PrivilegedExecMode.ASK) {
            return failAndAudit(
                source = PrivilegedExecSource.SU,
                command = command,
                workingDirectory = cwd,
                decision = PrivilegedAuditDecision.REJECTED_DISABLED,
                errorCode = PrivilegedErrorCodes.ROOT_DISABLED,
                message = "Root mode is disabled. Enable \"Root command execution\" (Ask every time) in AndCode Settings first.",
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

        val approved =
            confirmer.confirm(
                PrivilegedExecPrompt(
                    source = PrivilegedExecSource.SU,
                    command = command,
                    workingDirectory = cwd,
                    timeoutSeconds = clampedTimeout,
                ),
            )
        if (!approved) {
            return failAndAudit(
                source = PrivilegedExecSource.SU,
                command = command,
                workingDirectory = cwd,
                decision = PrivilegedAuditDecision.DENIED,
                errorCode = PrivilegedErrorCodes.ROOT_DENIED,
                message = "User denied root command execution in AndCode.",
            )
        }

        return runApprovedSu(command, clampedTimeout)
    }

    private fun runApprovedSu(
        command: String,
        timeoutSeconds: Int,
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
                return failAndAudit(
                    source = PrivilegedExecSource.SU,
                    command = command,
                    workingDirectory = cwd,
                    decision = PrivilegedAuditDecision.APPROVED,
                    errorCode = PrivilegedErrorCodes.EXEC_FAILED,
                    message = "Failed to launch /system/bin/su: $msg",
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

        return classifySuResult(command, cwd, timeoutSeconds, result)
    }

    private fun classifySuResult(
        command: String,
        cwd: String,
        timeoutSeconds: Int,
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
                        decision = PrivilegedAuditDecision.APPROVED,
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
                        decision = PrivilegedAuditDecision.APPROVED,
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
                        decision = PrivilegedAuditDecision.APPROVED,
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
        const val MIN_TIMEOUT_SECONDS = 1
        const val DEFAULT_SU_TIMEOUT_SECONDS = 30
        const val MAX_SU_TIMEOUT_SECONDS = 120
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
