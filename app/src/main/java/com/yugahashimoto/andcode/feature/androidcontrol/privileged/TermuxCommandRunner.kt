package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class TermuxAppStatus(
    val packageName: String = TermuxConstantsContract.TERMUX_PACKAGE,
    val installed: Boolean,
    val versionName: String?,
    val versionCode: Long?,
    val runCommandServiceResolved: Boolean,
    val runCommandPermissionGranted: Boolean,
)

fun interface TermuxStatusProvider {
    fun inspect(): TermuxAppStatus
}

sealed interface TermuxRunOutcome {
    data class Completed(
        val result: PrivilegedExecResult,
    ) : TermuxRunOutcome

    data class TimedOut(
        val durationMs: Long,
    ) : TermuxRunOutcome

    data class Error(
        val errorCode: String,
        val message: String,
    ) : TermuxRunOutcome
}

/**
 * Injectable runner for delegating one-shot commands to the installed `com.termux` app via
 * Termux's official `RUN_COMMAND` Intent API.
 */
fun interface TermuxCommandRunner {
    fun run(
        command: String,
        workingDirectory: String,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): TermuxRunOutcome
}

/**
 * In-process correlation map between an outgoing `RUN_COMMAND` intent and the incoming
 * [TermuxResultReceiver] broadcast fired by Termux via `PendingIntent`.
 */
internal object TermuxResultDispatcher {
    private class PendingSlot {
        val latch = CountDownLatch(1)
        val result = AtomicReference<TermuxRawResult?>(null)
    }

    private val slots = ConcurrentHashMap<String, PendingSlot>()

    fun register(executionId: String) {
        slots[executionId] = PendingSlot()
    }

    fun unregister(executionId: String) {
        slots.remove(executionId)
    }

    fun deliver(
        executionId: String,
        raw: TermuxRawResult,
    ) {
        // Keep the slot in the map until await() consumes it, so a fast Termux response that
        // arrives before the calling thread enters await() is never lost as a spurious TIMEOUT.
        val slot = slots[executionId] ?: return
        slot.result.set(raw)
        slot.latch.countDown()
    }

    fun await(
        executionId: String,
        timeoutMs: Long,
    ): TermuxRawResult? {
        val slot = slots[executionId] ?: return null
        return try {
            val completed =
                try {
                    slot.latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
            if (completed) slot.result.get() else null
        } finally {
            slots.remove(executionId)
        }
    }
}

/**
 * Non-exported receiver targeted only by the one-shot [PendingIntent] AndCode hands to
 * `com.termux/.app.RunCommandService`.
 */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        if (intent == null) return
        val executionId = intent.getStringExtra(EXTRA_EXECUTION_ID)?.takeIf(String::isNotBlank) ?: return
        val bundle: Bundle? = intent.getBundleExtra(TermuxConstantsContract.EXTRA_RESULT_BUNDLE)
        val raw =
            if (bundle == null) {
                TermuxRawResult(
                    stdout = null,
                    stdoutOriginalLength = null,
                    stderr = null,
                    stderrOriginalLength = null,
                    exitCode = null,
                    errCode = 1,
                    errMsg = "Termux returned an empty result bundle.",
                )
            } else {
                TermuxRawResult(
                    stdout = bundle.getString(TermuxConstantsContract.EXTRA_RESULT_STDOUT),
                    stdoutOriginalLength =
                        bundle.getString(TermuxConstantsContract.EXTRA_RESULT_STDOUT_ORIGINAL_LENGTH)?.toIntOrNull(),
                    stderr = bundle.getString(TermuxConstantsContract.EXTRA_RESULT_STDERR),
                    stderrOriginalLength =
                        bundle.getString(TermuxConstantsContract.EXTRA_RESULT_STDERR_ORIGINAL_LENGTH)?.toIntOrNull(),
                    exitCode =
                        if (bundle.containsKey(TermuxConstantsContract.EXTRA_RESULT_EXIT_CODE)) {
                            bundle.getInt(TermuxConstantsContract.EXTRA_RESULT_EXIT_CODE)
                        } else {
                            null
                        },
                    errCode =
                        if (bundle.containsKey(TermuxConstantsContract.EXTRA_RESULT_ERR)) {
                            bundle.getInt(TermuxConstantsContract.EXTRA_RESULT_ERR)
                        } else {
                            null
                        },
                    errMsg = bundle.getString(TermuxConstantsContract.EXTRA_RESULT_ERRMSG),
                )
            }
        TermuxResultDispatcher.deliver(executionId, raw)
    }

    companion object {
        internal const val EXTRA_EXECUTION_ID = "com.yugahashimoto.andcode.extra.TERMUX_EXECUTION_ID"
    }
}

class AndroidTermuxStatusProvider(
    private val context: Context,
) : TermuxStatusProvider {
    override fun inspect(): TermuxAppStatus {
        val pm = context.packageManager
        val pkgInfo =
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(TermuxConstantsContract.TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(TermuxConstantsContract.TERMUX_PACKAGE, 0)
                }
            }.getOrNull()
        val installed = pkgInfo != null
        val versionCode =
            pkgInfo?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    it.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    it.versionCode.toLong()
                }
            }
        val serviceIntent =
            Intent(TermuxConstantsContract.ACTION_RUN_COMMAND).apply {
                setClassName(TermuxConstantsContract.TERMUX_PACKAGE, TermuxConstantsContract.RUN_COMMAND_SERVICE_CLASS)
            }
        val resolved =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveService(serviceIntent, PackageManager.ResolveInfoFlags.of(0)) != null
            } else {
                @Suppress("DEPRECATION")
                pm.resolveService(serviceIntent, 0) != null
            }
        val permissionGranted =
            ContextCompat.checkSelfPermission(context, TermuxConstantsContract.PERMISSION_RUN_COMMAND) ==
                PackageManager.PERMISSION_GRANTED
        return TermuxAppStatus(
            installed = installed,
            versionName = pkgInfo?.versionName,
            versionCode = versionCode,
            runCommandServiceResolved = resolved,
            runCommandPermissionGranted = permissionGranted,
        )
    }
}

/**
 * Delegates commands to `com.termux/.app.RunCommandService` using Termux's official `RUN_COMMAND`
 * API and receives stdout, stderr, exitCode, and error metadata via a mutable explicit
 * `PendingIntent` targeting [TermuxResultReceiver].
 *
 * Uses `startForegroundService` + `EXTRA_BACKGROUND = true` (`TermuxTask`):
 * - `RunCommandService` promotes itself to foreground immediately on Android 8+.
 * - `TermuxTask` captures clean, separate `stdout` and `stderr` pipes and always fires the
 *   `PendingIntent` callback on exit (unlike `TermuxSession` when `TermuxActivity` is not bound,
 *   where `TermuxTerminalSessionClientBase.onSessionFinished` is a no-op).
 */
class AndroidTermuxCommandRunner(
    private val context: Context,
    private val statusProvider: TermuxStatusProvider,
    private val nanoClock: () -> Long = System::nanoTime,
) : TermuxCommandRunner {
    private val requestCodes = AtomicInteger(REQUEST_CODE_BASE)

    override fun run(
        command: String,
        workingDirectory: String,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): TermuxRunOutcome {
        val status = statusProvider.inspect()
        val preflightError = checkPreflight(status)
        if (preflightError != null) return preflightError

        val executionId = UUID.randomUUID().toString()
        val startedNanos = nanoClock()
        TermuxResultDispatcher.register(executionId)

        val launchError = dispatchRunCommand(executionId, command, workingDirectory)
        if (launchError != null) {
            TermuxResultDispatcher.unregister(executionId)
            return launchError
        }

        val raw = TermuxResultDispatcher.await(executionId, timeoutMs)
        val durationMs = ((nanoClock() - startedNanos) / NANOS_PER_MILLI).coerceAtLeast(0L)
        return if (raw == null) {
            TermuxRunOutcome.TimedOut(durationMs)
        } else {
            TermuxPolicy.parseResult(raw, durationMs, maxOutputBytes)
        }
    }

    private fun checkPreflight(status: TermuxAppStatus): TermuxRunOutcome.Error? =
        when {
            !status.installed ->
                TermuxRunOutcome.Error(
                    errorCode = PrivilegedErrorCodes.TERMUX_NOT_INSTALLED,
                    message = "Termux (com.termux) is not installed on this device.",
                )
            !status.runCommandServiceResolved ->
                TermuxRunOutcome.Error(
                    errorCode = PrivilegedErrorCodes.TERMUX_NOT_INSTALLED,
                    message = "Termux RunCommandService could not be resolved on this device.",
                )
            !status.runCommandPermissionGranted ->
                TermuxRunOutcome.Error(
                    errorCode = PrivilegedErrorCodes.TERMUX_PERMISSION_DENIED,
                    message =
                        "AndCode does not have the com.termux.permission.RUN_COMMAND permission. " +
                            "Grant it from AndCode Settings when enabling Termux mode (or in Android App Info -> Permissions).",
                )
            else -> null
        }

    private fun dispatchRunCommand(
        executionId: String,
        command: String,
        workingDirectory: String,
    ): TermuxRunOutcome.Error? {
        val callbackIntent =
            Intent(context, TermuxResultReceiver::class.java).apply {
                putExtra(TermuxResultReceiver.EXTRA_EXECUTION_ID, executionId)
            }
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_ONE_SHOT
            }
        val pendingIntent =
            PendingIntent.getBroadcast(
                context,
                requestCodes.incrementAndGet(),
                callbackIntent,
                flags,
            )
        val intent =
            Intent(TermuxConstantsContract.ACTION_RUN_COMMAND).apply {
                setClassName(TermuxConstantsContract.TERMUX_PACKAGE, TermuxConstantsContract.RUN_COMMAND_SERVICE_CLASS)
                putExtra(TermuxConstantsContract.EXTRA_COMMAND_PATH, TermuxConstantsContract.TERMUX_BASH_PATH)
                putExtra(TermuxConstantsContract.EXTRA_ARGUMENTS, arrayOf("-c", command))
                putExtra(TermuxConstantsContract.EXTRA_WORKDIR, workingDirectory)
                putExtra(TermuxConstantsContract.EXTRA_BACKGROUND, true)
                putExtra(TermuxConstantsContract.EXTRA_PENDING_INTENT, pendingIntent)
            }
        return try {
            ContextCompat.startForegroundService(context, intent)
            null
        } catch (error: SecurityException) {
            TermuxRunOutcome.Error(
                errorCode = PrivilegedErrorCodes.TERMUX_PERMISSION_DENIED,
                message = "Termux denied RunCommand invocation: ${error.message ?: "missing RUN_COMMAND permission"}",
            )
        } catch (error: Exception) {
            TermuxRunOutcome.Error(
                errorCode = PrivilegedErrorCodes.TERMUX_ERROR,
                message = "Failed to start Termux RunCommandService: ${error.message ?: error::class.simpleName}",
            )
        }
    }

    private companion object {
        const val REQUEST_CODE_BASE = 52_000
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
