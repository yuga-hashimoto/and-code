package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

/**
 * The exact shell commands [AgentDisplaySession] runs, as plain strings so a test can compare them
 * character for character. The session prefixes each with `withAdbConnect(target, ...)`, which
 * reconnects the wireless link inside the same guest shell.
 *
 * Everything on the device lives under [DEVICE_DIRECTORY] or at [DEVICE_APK], both in
 * `/data/local/tmp`. That directory is `drwxrwx--x`: apps cannot list it but can reach a file in it
 * by path, so the file modes (600 and 700) and the hash checks below are what keep other apps from
 * replacing the helper or planting a state file. The helper is never run from shared storage.
 */
internal object AgentDisplayCommands {
    const val HELPER_MAIN_CLASS = "com.yugahashimoto.andcode.agentdisplay.Main"
    const val DEVICE_APK = "/data/local/tmp/andcode-agent-display.apk"
    const val DEVICE_DIRECTORY = "/data/local/tmp/andcode-agent-display"
    const val DEVICE_STATE_FILE = "$DEVICE_DIRECTORY/state.json"
    const val DEVICE_LOG_FILE = "$DEVICE_DIRECTORY/helper.log"

    /** Where the helper APK sits inside the guest after [HelperApkSource] staged it. */
    const val GUEST_STAGED_APK = "/workspace/.and-code/agent-display/helper.apk"

    /** Hash of the copy already on the device. Fails, with no output, when there is none. */
    fun sha256(target: String): String = "adb -s '$target' shell sha256sum $DEVICE_APK"

    /**
     * Copies the staged helper, then makes it readable and writable by `shell` only. `adb push`
     * keeps the source's mode, and an earlier build left the file world-writable: any app can reach
     * `/data/local/tmp` by path, so a writable APK would let it run code as `shell`.
     */
    fun push(
        target: String,
        guestApkPath: String = GUEST_STAGED_APK,
    ): String = "adb -s '$target' push '$guestApkPath' $DEVICE_APK && adb -s '$target' shell chmod 600 $DEVICE_APK"

    /**
     * Starts the helper detached, so it outlives this short adb shell: its own session, no hangup,
     * all three standard streams redirected.
     *
     * Everything it writes must be private to `shell`, so:
     * - `umask 077` makes every file the helper and the log redirect create mode 600;
     * - the directory is created and then chmod-ed to 700 before anything is written (it may exist
     *   from an earlier build with wider rights), and the old state file and log are removed, so no
     *   old file keeps its old mode and a stale display ID is never mistaken for a fresh one;
     * - the APK is chmod-ed to 600 and its SHA-256 is checked against [sha256] before `app_process`
     *   runs it. On a mismatch nothing runs: it prints [HASH_MISMATCH_MESSAGE] and exits 3.
     */
    fun start(
        target: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        sha256: String,
    ): String =
        "adb -s '$target' shell \"umask 077; mkdir -p $DEVICE_DIRECTORY; chmod 700 $DEVICE_DIRECTORY; " +
            "rm -f $DEVICE_STATE_FILE $DEVICE_LOG_FILE; chmod 600 $DEVICE_APK; ${verifyApk(sha256)}; " +
            "CLASSPATH=$DEVICE_APK setsid nohup app_process / $HELPER_MAIN_CLASS server $width $height $densityDpi " +
            "> $DEVICE_LOG_FILE 2>&1 < /dev/null &\""

    fun readState(target: String): String = "adb -s '$target' shell cat $DEVICE_STATE_FILE"

    fun readLogTail(target: String): String = "adb -s '$target' shell tail -n 3 $DEVICE_LOG_FILE"

    /** Answers `ok` (exit 0) while a helper is running. Also the probe that finds one left by an earlier app process. */
    fun ping(
        target: String,
        sha256: String,
    ): String = client(target, "ping", sha256)

    fun stop(
        target: String,
        sha256: String,
    ): String = client(target, "stop", sha256)

    /** Prints `ok <rootTaskId> <displayId>` for the task that has focus now. */
    fun focused(
        target: String,
        sha256: String,
    ): String = client(target, "focused", sha256)

    /** Gives focus back to [rootTaskId]; see [AgentDisplayFocus]. */
    fun refocus(
        target: String,
        sha256: String,
        rootTaskId: Int,
    ): String = client(target, "refocus $rootTaskId", sha256)

    /**
     * The client commands run `app_process` from the same APK, so they check its hash too, rather
     * than trusting a file another app might have replaced while it was still world-writable.
     * (Mode 600 alone would cover files written from now on, not one left by an earlier build.)
     */
    private fun client(
        target: String,
        command: String,
        sha256: String,
    ): String =
        "adb -s '$target' shell \"${verifyApk(sha256)}; " +
            "CLASSPATH=$DEVICE_APK app_process / $HELPER_MAIN_CLASS client $command\""

    /**
     * Launches [component] (`package/class`) on the agent display. Activity Manager only starts an
     * activity on a display the caller does not own when it runs as `shell`, which is why this goes
     * through adb rather than the app's own `startActivity`.
     */
    fun startApp(
        target: String,
        displayId: Int,
        component: String,
    ): String = adbShell(target, "am start --display $displayId -n ${shellQuote(component)}")

    /** Opens [url] with `ACTION_VIEW` on the agent display. */
    fun startUrl(
        target: String,
        displayId: Int,
        url: String,
    ): String = adbShell(target, "am start --display $displayId -a android.intent.action.VIEW -d ${shellQuote(url)}")

    /** Sends one key (only [KEYCODE_BACK] is used) to the agent display only. */
    fun keyEvent(
        target: String,
        displayId: Int,
        keyCode: Int,
    ): String = "adb -s '$target' shell input -d $displayId keyevent $keyCode"

    /**
     * `adb shell` joins its arguments and hands them to a second shell on the device, so a value
     * is parsed twice: once by the guest shell and once by the device's. Quoting the whole device
     * command as one argument, with [shellQuote] inside it for each value, survives both.
     */
    private fun adbShell(
        target: String,
        deviceCommand: String,
    ): String = "adb -s '$target' shell ${shellQuote(deviceCommand)}"

    const val KEYCODE_BACK = 4

    private fun verifyApk(sha256: String): String {
        require(SHA256_HEX.matches(sha256)) { "not a SHA-256: $sha256" }
        return "sha256sum $DEVICE_APK | grep -q '^$sha256 ' || { echo '$HASH_MISMATCH_MESSAGE'; exit 3; }"
    }

    const val HASH_MISMATCH_MESSAGE = "agent display helper does not match the expected hash, not running it"
    private val SHA256_HEX = Regex("[0-9a-f]{64}")
}

/** [value] as one POSIX shell word: single-quoted, with each embedded quote written as `'\''`. */
internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
