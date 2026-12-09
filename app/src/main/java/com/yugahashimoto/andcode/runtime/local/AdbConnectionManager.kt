package com.yugahashimoto.andcode.runtime.local

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Narrow seam over [LocalRuntimeCommandRunner] so the manager stays unit-testable without proot. */
fun interface AdbShellRunner {
    fun runShell(
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult
}

sealed interface AdbConnectionState {
    data object Disconnected : AdbConnectionState

    data class Discovered(
        val port: Int,
        val serviceName: String,
    ) : AdbConnectionState

    data class Pairing(
        val pairingPort: Int,
    ) : AdbConnectionState

    data class Connected(
        val port: Int,
    ) : AdbConnectionState

    /** [retryPort] is a wireless-debugging port to offer Connect for, when one is known. */
    data class Error(
        val message: String,
        val retryPort: Int? = null,
    ) : AdbConnectionState
}

class AdbConnectionManager(
    private val shellRunner: AdbShellRunner,
    private val connectionStore: AdbConnectionStore = InMemoryAdbConnectionStore(),
    private val nsdManagerProvider: () -> NsdManager?,
    /**
     * The device's own address on the LAN, used for pairing. Wireless debugging's pairing service
     * only answers on the LAN interface, so `adb pair localhost:<port>` fails on devices that do
     * not also bind it to loopback (Android 17 on Xiaomi, for one) with a protocol fault.
     * Returning null pairs over loopback, which is what older devices expect.
     *
     * Required on purpose: a default would let a future call site forget it and silently fall back
     * to the loopback behaviour this exists to replace.
     */
    private val localAddressProvider: () -> String?,
    /**
     * Leased around each shell invocation below rather than for as long as [state] reads
     * [AdbConnectionState.Connected] - that state is re-established every 30 seconds by
     * [startAutoReconnect] for anyone who has ever paired wireless debugging, so a lease held for
     * its whole duration would keep the device awake forever for those users. A live connection
     * still has to block the idle auto-stop, but that is a separate condition threaded through
     * [com.yugahashimoto.andcode.runtime.local.LocalRuntimeService.checkIdleStop], not this lease.
     *
     * Required rather than defaulted to a fresh [RuntimeWorkTracker] - a default here would let a
     * future call site forget it and silently disable the lease, exactly the bug the wake lock
     * rework exists to prevent. Tests that do not care about the lease construct their own tracker.
     */
    private val runtimeWork: RuntimeWorkTracker,
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
) {
    private val mutableState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
    val state: StateFlow<AdbConnectionState> = mutableState.asStateFlow()

    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    @Volatile
    private var discoveredPort: Int? = null

    @Volatile
    private var discoveredServiceName: String? = null

    @Volatile
    private var autoReconnectJob: Job? = null

    fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            mutableState.value = AdbConnectionState.Error(messages.adbRequiresAndroid11)
            return
        }
        stopDiscovery()
        val nsdManager =
            nsdManagerProvider() ?: run {
                mutableState.value = AdbConnectionState.Error(messages.adbServiceUnavailable)
                return
            }
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    // The listener only asks for this type, so a missing serviceType is not a reason
                    // to drop the result; some backends leave it null on the callback.
                    if (serviceInfo.serviceType?.contains(SERVICE_TYPE) == false) return
                    if (serviceInfo.port > 0) {
                        publishDiscovered(serviceInfo.port, serviceInfo.serviceName)
                    } else {
                        // The mDNS backend can hand over a service before its SRV record has been
                        // read, leaving the port at zero. Resolving fills in host and port; without
                        // this the card never leaves "not connected" even though the advertisement
                        // was received.
                        resolveDiscoveredService(nsdManager, serviceInfo)
                    }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    // A lost callback with a port only cancels the service on that port; the name
                    // branch covers the backend that reports the loss before the SRV record is read,
                    // while still ignoring a delayed loss for a port we have already replaced.
                    val isCurrent =
                        if (serviceInfo.port > 0) {
                            serviceInfo.port == discoveredPort
                        } else {
                            serviceInfo.serviceName == discoveredServiceName
                        }
                    if (isCurrent) {
                        discoveredPort = null
                        discoveredServiceName = null
                        mutableState.update { current ->
                            if (current is AdbConnectionState.Discovered) {
                                AdbConnectionState.Disconnected
                            } else {
                                current
                            }
                        }
                    }
                }

                override fun onDiscoveryStopped(serviceType: String) {}

                override fun onStartDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {
                    mutableState.value = AdbConnectionState.Error(messages.adbDiscoveryStartFailed(errorCode))
                    discoveryListener = null
                }

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {}
            }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { error ->
            mutableState.value = AdbConnectionState.Error(error.message?.takeIf(String::isNotBlank) ?: messages.adbDiscoveryFailed)
            discoveryListener = null
        }
    }

    fun stopDiscovery() {
        discoveryListener?.let { listener ->
            runCatching { nsdManagerProvider()?.stopServiceDiscovery(listener) }
            discoveryListener = null
        }
    }

    /**
     * Records a wireless-debugging port found over mDNS. Only an idle card turns into Discovered:
     * replacing Pairing would hide a pair in progress, and replacing Error would hide why the last
     * pair or connect failed, so an error only gains the port to offer Connect for.
     */
    @VisibleForTesting
    internal fun publishDiscovered(
        port: Int,
        serviceName: String?,
    ) {
        discoveredPort = port
        discoveredServiceName = serviceName
        mutableState.update { current ->
            when (current) {
                is AdbConnectionState.Connected, is AdbConnectionState.Pairing -> current
                is AdbConnectionState.Error -> current.copy(retryPort = port)
                else -> AdbConnectionState.Discovered(port, serviceName.orEmpty())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveDiscoveredService(
        nsdManager: NsdManager,
        serviceInfo: NsdServiceInfo,
    ) {
        runCatching {
            nsdManager.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(
                        serviceInfo: NsdServiceInfo,
                        errorCode: Int,
                    ) {
                        Log.w(TAG, "Resolving ${serviceInfo.serviceName} failed with error $errorCode")
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (serviceInfo.port > 0) {
                            publishDiscovered(serviceInfo.port, serviceInfo.serviceName)
                        } else {
                            Log.w(TAG, "Resolved ${serviceInfo.serviceName} still has no port")
                        }
                    }
                },
            )
        }.onFailure { error ->
            Log.w(TAG, "Could not resolve the discovered ADB service", error)
        }
    }

    suspend fun pair(
        pairingPort: Int,
        pairingCode: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutableState.value = AdbConnectionState.Pairing(pairingPort)
            val host =
                runCatching { localAddressProvider() }
                    .onFailure { error -> Log.w(TAG, "Could not read a LAN address; pairing over loopback", error) }
                    .getOrNull()
                    ?.takeIf(String::isNotBlank)
                    ?: LOOPBACK_HOST
            val result =
                runtimeWork.withLease(ADB_LEASE_TAG) {
                    shellRunner.runShell(
                        "echo '${pairingCode.replace("'", "'\\''")}' | adb pair $host:$pairingPort",
                        timeoutSeconds = 30L,
                    )
                }
            if (result.exitCode == 0) {
                // Paired: leave Pairing. Connect right away when wireless debugging has been seen;
                // otherwise discovery moves the card on to Discovered when it finds the port.
                val port = discoveredPort
                if (port != null) {
                    connect(port)
                } else {
                    mutableState.value = AdbConnectionState.Disconnected
                }
                Result.success(Unit)
            } else {
                val message = cleanAdbOutput(result.output).ifBlank { messages.adbPairFailed }
                mutableState.value = AdbConnectionState.Error(message, retryPort = discoveredPort)
                Result.failure(RuntimeException(message))
            }
        }

    suspend fun connect(port: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            val result =
                runtimeWork.withLease(ADB_LEASE_TAG) {
                    shellRunner.runShell(
                        "adb connect localhost:$port",
                        timeoutSeconds = CONNECT_TIMEOUT_SECONDS,
                    )
                }
            if (isConnectedOutput(result)) {
                connectionStore.saveConnectedPort(port)
                mutableState.value = AdbConnectionState.Connected(port)
                Result.success(Unit)
            } else {
                val message = cleanAdbOutput(result.output).ifBlank { messages.adbConnectFailed }
                mutableState.value = AdbConnectionState.Error(message, retryPort = port)
                Result.failure(RuntimeException(message))
            }
        }

    suspend fun disconnect(): Result<Unit> =
        withContext(Dispatchers.IO) {
            val result = runtimeWork.withLease(ADB_LEASE_TAG) { shellRunner.runShell("adb disconnect", timeoutSeconds = 10L) }
            connectionStore.clearConnectedPort()
            mutableState.value = AdbConnectionState.Disconnected
            if (result.exitCode == 0) Result.success(Unit) else Result.failure(RuntimeException(result.output))
        }

    suspend fun checkConnection(): Boolean =
        withContext(Dispatchers.IO) {
            val result = runtimeWork.withLease(ADB_LEASE_TAG) { shellRunner.runShell(checkConnectionCommand(), timeoutSeconds = 10L) }
            val connected = result.exitCode == 0 && result.output.trim() == "device"
            if (connected) {
                mutableState.update { current ->
                    if (current !is AdbConnectionState.Connected) {
                        val port =
                            (current as? AdbConnectionState.Discovered)?.port
                                ?: discoveredPort
                                ?: connectionStore.loadConnectedPort()
                        if (port != null) AdbConnectionState.Connected(port) else current
                    } else {
                        current
                    }
                }
            }
            connected
        }

    /**
     * Re-connects to the last persisted wireless-debugging port, if any. Called when the Linux
     * runtime becomes ready: the adb server lives inside proot, so it is reborn with the runtime
     * and any earlier `adb connect` is lost on every restart.
     */
    suspend fun restoreAndReconnect(): Boolean {
        val port = connectionStore.loadConnectedPort() ?: return false
        return reconnectQuietly(port)
    }

    /**
     * Periodically verifies the persisted ADB link and restores it when it drops. The loop is a
     * cheap no-op until a port has been saved, so devices that never set up wireless debugging pay
     * only a preferences read per tick.
     */
    fun startAutoReconnect(
        scope: CoroutineScope,
        intervalMs: Long = DEFAULT_HEALTH_INTERVAL_MS,
    ) {
        stopAutoReconnect()
        autoReconnectJob =
            scope.launch {
                while (isActive) {
                    delay(intervalMs)
                    ensureConnection()
                }
            }
    }

    fun stopAutoReconnect() {
        autoReconnectJob?.cancel()
        autoReconnectJob = null
    }

    private suspend fun ensureConnection() {
        val port = connectionStore.loadConnectedPort() ?: return
        if (checkConnection()) return
        reconnectQuietly(port)
    }

    /** Reconnects without surfacing an [AdbConnectionState.Error], so background retries never flap the UI. */
    private suspend fun reconnectQuietly(port: Int): Boolean =
        withContext(Dispatchers.IO) {
            val result =
                runtimeWork.withLease(ADB_LEASE_TAG) {
                    shellRunner.runShell(
                        "adb connect localhost:$port",
                        timeoutSeconds = CONNECT_TIMEOUT_SECONDS,
                    )
                }
            if (isConnectedOutput(result)) {
                connectionStore.saveConnectedPort(port)
                mutableState.value = AdbConnectionState.Connected(port)
                true
            } else {
                false
            }
        }

    /**
     * Every shell starts its own adb server, which ends with the shell, so a bare `adb get-state`
     * would always find a server with no device. Connect to the known port first, in the same shell,
     * and ask that device; with no known port there is nothing to check.
     */
    private fun checkConnectionCommand(): String {
        val port =
            (mutableState.value as? AdbConnectionState.Connected)?.port
                ?: connectionStore.loadConnectedPort()
                ?: return "adb get-state"
        return "adb connect localhost:$port >/dev/null 2>&1; adb -s localhost:$port get-state"
    }

    private fun isConnectedOutput(result: LocalRuntimeCommandResult): Boolean =
        result.exitCode == 0 && result.output.contains("connected", ignoreCase = true)

    fun destroy() {
        stopDiscovery()
        stopAutoReconnect()
    }

    companion object {
        private const val TAG = "AdbConnectionManager"
        private const val SERVICE_TYPE = "_adb-tls-connect._tcp"
        private const val CONNECT_TIMEOUT_SECONDS = 30L
        private const val DEFAULT_HEALTH_INTERVAL_MS = 30_000L
        private const val ADB_LEASE_TAG = "adb"
        private const val LOOPBACK_HOST = "localhost"
    }
}

/** adb output without the pairing prompt echo and the daemon start-up lines that surround an error. */
internal fun cleanAdbOutput(output: String): String =
    output
        .removePrefix("Enter pairing code: ")
        .lines()
        .filterNot { it.trimStart().startsWith("* daemon") }
        .joinToString("\n")
        .trim()
