package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

/**
 * The exact shell commands [AgentDisplaySession] runs, as plain strings so a test can compare them
 * character for character. The session prefixes each with `withAdbConnect(target, ...)`, which
 * reconnects the wireless link inside the same guest shell.
 *
 * Everything on the device lives under [DEVICE_DIRECTORY] or at [DEVICE_APK], both in
 * `/data/local/tmp`, which `shell` may write and apps cannot read. The helper is never run from
 * shared storage.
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

    fun push(
        target: String,
        guestApkPath: String = GUEST_STAGED_APK,
    ): String = "adb -s '$target' push '$guestApkPath' $DEVICE_APK"

    /**
     * Starts the helper detached, so it outlives this short adb shell: its own session, no hangup,
     * all three standard streams redirected.
     *
     * Before that, the directory is created (the redirect to the log needs it before the helper
     * runs) and any state file left by a helper that was killed is removed, so a stale display ID
     * is never mistaken for a fresh one.
     */
    fun start(
        target: String,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): String =
        "adb -s '$target' shell \"mkdir -p $DEVICE_DIRECTORY; rm -f $DEVICE_STATE_FILE; " +
            "CLASSPATH=$DEVICE_APK setsid nohup app_process / $HELPER_MAIN_CLASS server $width $height $densityDpi " +
            "> $DEVICE_LOG_FILE 2>&1 < /dev/null &\""

    fun readState(target: String): String = "adb -s '$target' shell cat $DEVICE_STATE_FILE"

    fun readLogTail(target: String): String = "adb -s '$target' shell tail -n 3 $DEVICE_LOG_FILE"

    /** Answers `ok` (exit 0) while a helper is running. Also the probe that finds one left by an earlier app process. */
    fun ping(target: String): String = client(target, "ping")

    fun stop(target: String): String = client(target, "stop")

    private fun client(
        target: String,
        command: String,
    ): String = "adb -s '$target' shell \"CLASSPATH=$DEVICE_APK app_process / $HELPER_MAIN_CLASS client $command\""
}
