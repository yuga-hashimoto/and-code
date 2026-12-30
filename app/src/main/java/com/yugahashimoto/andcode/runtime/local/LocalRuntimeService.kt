package com.yugahashimoto.andcode.runtime.local

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal enum class LocalRuntimeServiceCommand {
    InstallAndStart,
    InstallFullDevelopmentTools,
    Reinstall,
    Update,
    Rollback,
    Delete,
    KeepAlive,
    StopKeepAlive,
    StopRuntime,
    Ignore,
}

internal fun localRuntimeServiceCommand(action: String?): LocalRuntimeServiceCommand =
    when (action) {
        LocalRuntimeService.ACTION_INSTALL_AND_START -> LocalRuntimeServiceCommand.InstallAndStart
        LocalRuntimeService.ACTION_INSTALL_FULL_DEVELOPMENT_TOOLS -> LocalRuntimeServiceCommand.InstallFullDevelopmentTools
        LocalRuntimeService.ACTION_REINSTALL -> LocalRuntimeServiceCommand.Reinstall
        LocalRuntimeService.ACTION_UPDATE -> LocalRuntimeServiceCommand.Update
        LocalRuntimeService.ACTION_ROLLBACK -> LocalRuntimeServiceCommand.Rollback
        LocalRuntimeService.ACTION_DELETE -> LocalRuntimeServiceCommand.Delete
        LocalRuntimeService.ACTION_KEEP_ALIVE -> LocalRuntimeServiceCommand.KeepAlive
        LocalRuntimeService.ACTION_STOP_KEEP_ALIVE -> LocalRuntimeServiceCommand.StopKeepAlive
        LocalRuntimeService.ACTION_STOP_RUNTIME -> LocalRuntimeServiceCommand.StopRuntime
        else -> LocalRuntimeServiceCommand.Ignore
    }

internal fun localRuntimeInstallAgents(ids: Array<String>?): Set<LocalAgent> =
    ids?.mapNotNull { id -> LocalAgent.entries.firstOrNull { it.id == id } }
        ?.toSet()
        ?.takeIf(Set<LocalAgent>::isNotEmpty)
        ?: setOf(LocalAgent.OPEN_CODE)

internal fun localRuntimeDevelopmentToolGroups(ids: Array<String>?): Set<DevelopmentToolGroup> =
    if (ids == null) DevelopmentToolGroup.ALL else DevelopmentToolGroup.fromIds(ids.asIterable())

internal fun localRuntimeNeedsWakeLock(
    status: LocalRuntimeStatus,
    hasActiveWork: Boolean,
): Boolean =
    when (status) {
        is LocalRuntimeStatus.Installing,
        is LocalRuntimeStatus.Updating,
        -> true
        is LocalRuntimeStatus.Ready -> hasActiveWork
        LocalRuntimeStatus.NotInstalled,
        is LocalRuntimeStatus.Broken,
        is LocalRuntimeStatus.UnsupportedAbi,
        -> false
    }

internal fun localRuntimeShouldRenewWakeLock(
    status: LocalRuntimeStatus,
    hasActiveWork: Boolean,
    keepAliveActive: Boolean,
): Boolean = keepAliveActive || localRuntimeNeedsWakeLock(status, hasActiveWork)

@Suppress("LongParameterList")
internal suspend fun runWakeLockRenewalLoop(
    status: LocalRuntimeStatus,
    hasActiveWork: Boolean,
    keepAliveActive: Boolean,
    renewalIntervalMillis: Long = LocalRuntimeService.WAKELOCK_RENEWAL_INTERVAL_MILLIS,
    isActive: () -> Boolean = { true },
    onSync: () -> Unit,
) {
    onSync()
    while (isActive() && localRuntimeShouldRenewWakeLock(status, hasActiveWork, keepAliveActive)) {
        delay(renewalIntervalMillis)
        if (!isActive()) break
        onSync()
    }
}

/**
 * Foreground service that executes long-running local runtime maintenance operations (install,
 * reinstall, update, rollback, delete, optional dev-tools install) and keeps the app promoted with
 * CPU/Wi-Fi locks only while an on-demand OpenCode ACP turn or maintenance operation is active.
 *
 * There is no persistent `opencode serve` daemon, watchdog, or idle-stop timer: the service stops
 * itself automatically as soon as its work completes.
 */
class LocalRuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val operationTracker = LatestOperationTracker(scope = scope, onIdle = ::stopIfIdle)
    private lateinit var app: AndCodeApplication
    private lateinit var manager: LocalRuntimeManager
    private lateinit var runtimeWork: RuntimeWorkTracker
    private var inForeground = false
    private val keepAliveState = MutableStateFlow(false)
    private val keepAliveActive: Boolean get() = keepAliveState.value

    // The hold is kept only by the "keep between replies" setting (#1012): the notification offers Stop.
    private val betweenTurnsState = MutableStateFlow(false)

    // The notification keeps the time this service started (#1036): a re-post for a new state then
    // doesn't read "just now", so a time that resets means the service was started again.
    private val startedAt = System.currentTimeMillis()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var shuttingDown = false

    override fun onCreate() {
        super.onCreate()
        app = application as AndCodeApplication
        manager = app.localRuntimeManager
        runtimeWork = app.runtimeWork
        createChannel()
        inForeground = enterForeground()
        if (!inForeground) return
        syncWakeLock(manager.state.value, runtimeWork.active.value)
        scope.launch {
            combine(manager.state, betweenTurnsState) { status, _ -> status }.collectLatest { status ->
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, notification(status))
            }
        }
        scope.launch {
            combine(manager.state, runtimeWork.active, keepAliveState, ::Triple).collectLatest { (status, hasActiveWork, keepAlive) ->
                runWakeLockRenewalLoop(
                    status = status,
                    hasActiveWork = hasActiveWork,
                    keepAliveActive = keepAlive,
                    isActive = { !shuttingDown },
                    onSync = { syncWakeLock(status, hasActiveWork) },
                )
            }
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val command = localRuntimeServiceCommand(intent?.action)
        if (!inForeground || !enterForeground()) {
            inForeground = false
            stopSelf()
            return START_NOT_STICKY
        }
        when (command) {
            LocalRuntimeServiceCommand.InstallAndStart -> {
                val agents = localRuntimeInstallAgents(intent?.getStringArrayExtra(EXTRA_AGENTS))
                val installFullDevelopmentTools = intent?.getBooleanExtra(EXTRA_FULL_DEVELOPMENT_TOOLS, false) == true
                launchOperation { manager.installAndStart(agents, installFullDevelopmentTools) }
            }
            LocalRuntimeServiceCommand.InstallFullDevelopmentTools -> {
                val groups = localRuntimeDevelopmentToolGroups(intent?.getStringArrayExtra(EXTRA_DEVELOPMENT_TOOL_GROUPS))
                launchOperation { manager.installDevelopmentToolGroups(groups) }
            }
            LocalRuntimeServiceCommand.Reinstall -> {
                launchOperation { manager.reinstall() }
            }
            LocalRuntimeServiceCommand.Update -> {
                launchOperation { manager.updateToLatest() }
            }
            LocalRuntimeServiceCommand.Rollback -> {
                launchOperation { manager.rollback() }
            }
            LocalRuntimeServiceCommand.Delete -> {
                keepAliveState.value = false
                betweenTurnsState.value = false
                launchOperation { manager.deleteRuntime() }
            }
            LocalRuntimeServiceCommand.KeepAlive -> {
                keepAliveState.value = true
                betweenTurnsState.value = intent?.getBooleanExtra(EXTRA_BETWEEN_TURNS, false) == true
                syncWakeLock(manager.state.value, hasActiveWork = true)
            }
            LocalRuntimeServiceCommand.StopKeepAlive -> {
                keepAliveState.value = false
                betweenTurnsState.value = false
                stopIfIdle()
            }
            // "Stop" on the notification (#1012), offered only while no turn runs: ends the OpenCode
            // server and every kept hold, Codex's included. The service stops once that is done; the
            // next message starts the runtime again.
            LocalRuntimeServiceCommand.StopRuntime -> {
                LocalRuntimeStops.request()
                keepAliveState.value = false
                betweenTurnsState.value = false
                launchOperation { manager.stop() }
            }
            LocalRuntimeServiceCommand.Ignore -> {
                stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun launchOperation(block: suspend () -> Unit) {
        operationTracker.launch {
            runtimeWork.withLease(RUNTIME_OPERATION_LEASE_TAG) { block() }
        }
    }

    private fun stopIfIdle() {
        val opRunning = operationTracker.isActive
        if (!opRunning && !keepAliveActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun enterForeground(): Boolean =
        runCatching { startForeground(NOTIFICATION_ID, notification(manager.state.value)) }
            .onFailure { error -> Log.w(TAG, "Could not enter the foreground", error) }
            .isSuccess

    override fun onDestroy() {
        operationTracker.cancel()
        scope.cancel()
        shutDownWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Synchronized
    private fun syncWakeLock(
        status: LocalRuntimeStatus,
        hasActiveWork: Boolean,
    ) {
        if (shuttingDown || (!keepAliveActive && !localRuntimeNeedsWakeLock(status, hasActiveWork))) {
            releaseLocks()
            return
        }
        val lock =
            wakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
        runCatching { lock?.acquire(WAKELOCK_TIMEOUT_MILLIS) }
            .onFailure { error -> Log.w(TAG, "Could not hold the CPU awake", error) }
        val lockType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
        val wifi =
            wifiLock ?: getSystemService(WifiManager::class.java)
                ?.createWifiLock(lockType, WIFI_LOCK_TAG)
                ?.apply { setReferenceCounted(false) }
                ?.also { wifiLock = it }
        runCatching { wifi?.acquire() }
            .onFailure { error -> Log.w(TAG, "Could not hold Wi-Fi awake", error) }
    }

    @Synchronized
    private fun releaseLocks() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
                    .onFailure { error -> Log.w(TAG, "Could not let the CPU sleep", error) }
            }
        }
        wifiLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
                    .onFailure { error -> Log.w(TAG, "Could not release the Wi-Fi lock", error) }
            }
        }
    }

    @Synchronized
    private fun shutDownWakeLock() {
        shuttingDown = true
        releaseLocks()
    }

    private fun notification(status: LocalRuntimeStatus): android.app.Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val state =
            when (status) {
                LocalRuntimeStatus.NotInstalled ->
                    NotificationState(
                        getString(R.string.app_name),
                        getString(R.string.notification_runtime_not_installed),
                    )
                is LocalRuntimeStatus.Installing ->
                    NotificationState(
                        getString(R.string.notification_runtime_setting_up),
                        status.step,
                        status.progress == null,
                        ((status.progress ?: 0f) * 100).toInt(),
                    )
                is LocalRuntimeStatus.Updating ->
                    NotificationState(
                        getString(R.string.notification_runtime_updating),
                        status.step,
                        status.progress == null,
                        ((status.progress ?: 0f) * 100).toInt(),
                    )
                is LocalRuntimeStatus.Ready ->
                    NotificationState(
                        getString(R.string.notification_runtime_ready),
                        getString(R.string.capability_version, status.version),
                    )
                is LocalRuntimeStatus.Broken -> NotificationState(getString(R.string.notification_runtime_broken), status.reason)
                is LocalRuntimeStatus.UnsupportedAbi ->
                    NotificationState(
                        getString(R.string.notification_runtime_unsupported_device),
                        getString(R.string.unsupported_abi, status.abi),
                    )
            }
        val builder =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(state.title)
                .setContentText(state.text)
                .setContentIntent(openIntent)
                .setWhen(startedAt)
        if (status is LocalRuntimeStatus.Ready && betweenTurnsState.value) {
            val stopIntent =
                PendingIntent.getService(
                    this,
                    STOP_REQUEST_CODE,
                    Intent(this, LocalRuntimeService::class.java).setAction(ACTION_STOP_RUNTIME),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(0, getString(R.string.notification_runtime_stop), stopIntent)
        }
        return builder
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(
                if (state.indeterminate || state.progress > 0) 100 else 0,
                state.progress,
                state.indeterminate,
            )
            .build()
    }

    private fun createChannel() {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.local_runtime_screen_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_local_runtime_description)
            }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private data class NotificationState(
        val title: String,
        val text: String,
        val indeterminate: Boolean = false,
        val progress: Int = 0,
    )

    companion object {
        private const val TAG = "LocalRuntimeService"
        private const val CHANNEL_ID = "local_opencode_runtime"
        private const val NOTIFICATION_ID = 4107
        private const val WAKELOCK_TAG = "opencode:runtime"
        private const val WIFI_LOCK_TAG = "opencode:runtime-wifi"
        private const val WAKELOCK_TIMEOUT_MILLIS = 10 * 60 * 1000L
        internal const val WAKELOCK_RENEWAL_INTERVAL_MILLIS = 5 * 60 * 1000L
        private const val RUNTIME_OPERATION_LEASE_TAG = "runtime-op"
        const val ACTION_INSTALL_AND_START = "com.yugahashimoto.andcode.local.INSTALL_AND_START"
        const val ACTION_INSTALL_FULL_DEVELOPMENT_TOOLS = "com.yugahashimoto.andcode.local.INSTALL_FULL_DEVELOPMENT_TOOLS"
        const val ACTION_REINSTALL = "com.yugahashimoto.andcode.local.REINSTALL"
        const val ACTION_UPDATE = "com.yugahashimoto.andcode.local.UPDATE"
        const val ACTION_ROLLBACK = "com.yugahashimoto.andcode.local.ROLLBACK"
        const val ACTION_DELETE = "com.yugahashimoto.andcode.local.DELETE"
        const val ACTION_KEEP_ALIVE = "com.yugahashimoto.andcode.local.KEEP_ALIVE"
        const val ACTION_STOP_KEEP_ALIVE = "com.yugahashimoto.andcode.local.STOP_KEEP_ALIVE"
        const val ACTION_STOP_RUNTIME = "com.yugahashimoto.andcode.local.STOP_RUNTIME"
        private const val STOP_REQUEST_CODE = 1

        /** Ids of the agents an install should provision; see [LocalRuntimeInstaller.install]. */
        const val EXTRA_AGENTS = "com.yugahashimoto.andcode.local.AGENTS"
        const val EXTRA_FULL_DEVELOPMENT_TOOLS = "com.yugahashimoto.andcode.local.FULL_DEVELOPMENT_TOOLS"
        const val EXTRA_DEVELOPMENT_TOOL_GROUPS = "com.yugahashimoto.andcode.local.DEVELOPMENT_TOOL_GROUPS"
        const val EXTRA_BETWEEN_TURNS = "com.yugahashimoto.andcode.local.BETWEEN_TURNS"

        fun send(
            context: Context,
            action: String,
            agents: Set<LocalAgent> = emptySet(),
            installFullDevelopmentTools: Boolean = false,
            developmentToolGroups: Set<DevelopmentToolGroup>? = null,
            betweenTurns: Boolean = false,
        ): Boolean {
            val intent = Intent(context, LocalRuntimeService::class.java).setAction(action)
            if (betweenTurns) intent.putExtra(EXTRA_BETWEEN_TURNS, true)
            if (agents.isNotEmpty()) intent.putExtra(EXTRA_AGENTS, agents.map(LocalAgent::id).toTypedArray())
            if (installFullDevelopmentTools) intent.putExtra(EXTRA_FULL_DEVELOPMENT_TOOLS, true)
            if (developmentToolGroups != null) {
                intent.putExtra(EXTRA_DEVELOPMENT_TOOL_GROUPS, DevelopmentToolGroup.toIds(developmentToolGroups).toTypedArray())
            }
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { error -> Log.w(TAG, "Foreground start refused for $action", error) }
                .isSuccess
        }
    }
}

class LocalRuntimeServiceController(private val context: Context) {
    fun installAndStart(
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools: Boolean = false,
    ) {
        LocalRuntimeService.send(
            context,
            LocalRuntimeService.ACTION_INSTALL_AND_START,
            agents,
            installFullDevelopmentTools,
        )
    }

    fun installFullDevelopmentTools() {
        installDevelopmentToolGroups(DevelopmentToolGroup.ALL)
    }

    fun installDevelopmentToolGroups(groups: Set<DevelopmentToolGroup>) {
        LocalRuntimeService.send(
            context,
            LocalRuntimeService.ACTION_INSTALL_FULL_DEVELOPMENT_TOOLS,
            developmentToolGroups = groups,
        )
    }

    fun reinstall() {
        LocalRuntimeService.send(context, LocalRuntimeService.ACTION_REINSTALL)
    }

    fun update() {
        LocalRuntimeService.send(context, LocalRuntimeService.ACTION_UPDATE)
    }

    fun rollback() {
        LocalRuntimeService.send(context, LocalRuntimeService.ACTION_ROLLBACK)
    }

    fun delete() {
        LocalRuntimeService.send(context, LocalRuntimeService.ACTION_DELETE)
    }

    /** [betweenTurns]: only the "keep between replies" setting wants the hold, so the notification offers Stop. */
    fun startKeepAlive(betweenTurns: Boolean = false) {
        LocalRuntimeService.send(context, LocalRuntimeService.ACTION_KEEP_ALIVE, betweenTurns = betweenTurns)
    }

    fun stopKeepAlive() {
        runCatching {
            context.startService(
                Intent(context, LocalRuntimeService::class.java).setAction(LocalRuntimeService.ACTION_STOP_KEEP_ALIVE),
            )
        }
    }
}
