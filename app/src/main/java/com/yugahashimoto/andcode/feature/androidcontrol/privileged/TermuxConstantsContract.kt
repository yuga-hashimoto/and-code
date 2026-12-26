package com.yugahashimoto.andcode.feature.androidcontrol.privileged

/**
 * Contract constants verified directly against Termux v0.118.3 (`TermuxConstants.java`,
 * `RunCommandService.java`, `ResultSender.java`, and `Errno.java`).
 */
object TermuxConstantsContract {
    const val TERMUX_PACKAGE = "com.termux"
    const val RUN_COMMAND_SERVICE_CLASS = "com.termux.app.RunCommandService"
    const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

    const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

    // Result Bundle keys delivered by Termux ResultSender into the caller's PendingIntent.
    const val EXTRA_RESULT_BUNDLE = "result"
    const val EXTRA_RESULT_STDOUT = "stdout"
    const val EXTRA_RESULT_STDOUT_ORIGINAL_LENGTH = "stdout_original_length"
    const val EXTRA_RESULT_STDERR = "stderr"
    const val EXTRA_RESULT_STDERR_ORIGINAL_LENGTH = "stderr_original_length"
    const val EXTRA_RESULT_EXIT_CODE = "exitCode"
    const val EXTRA_RESULT_ERR = "err"
    const val EXTRA_RESULT_ERRMSG = "errmsg"

    /** Matches `Errno.ERRNO_SUCCESS.getCode()` (`Activity.RESULT_OK = -1`) in termux-shared. */
    const val ERRNO_SUCCESS = -1

    const val TERMUX_BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    const val DEFAULT_TERMUX_HOME = "/data/data/com.termux/files/home"
    const val SHARED_STORAGE_ROOT = "/storage/emulated/0"

    const val SETUP_NOTE =
        "In Termux, manually enable external apps by setting allow-external-apps=true in " +
            "~/.termux/termux.properties and running termux-reload-settings (or restarting Termux). " +
            "Termux cannot access AndCode's private /workspace; share files through /storage/emulated/0/ " +
            "(after running termux-setup-storage)."
}
