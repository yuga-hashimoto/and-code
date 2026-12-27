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
import java.net.InetAddress
import java.net.NetworkInterface

/** Narrow seam over [LocalRuntimeCommandRunner] so the manager stays unit-testable without proot. */
fun interface AdbShellRunner {
    fun runShell(
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult

    /**
     * Runs [deviceCommand] in the shell of the device [target] without a guest shell, which takes a fraction of the time.
     * Null means that it did not run, so the caller has to use [runShell]. Any result means that it may have run.
     */
    fun runOnDevice(
        target: String,
        deviceCommand: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult? = null

    /**
     * Sends [line] to the abstract socket [socketName] on the device [target], without any shell, and returns the line it
     * answers. Null when there is no answer for whatever reason, so [line] must be something that can be sent twice.
     */
    fun askOnDevice(
        target: String,
        socketName: String,
        line: String,
        timeoutSeconds: Long,
    ): String? = null
}

sealed interface AdbConnectionState {
    data object Disconnected : AdbConnectionState

    data class ManuallyDisconnected(
        val retryPort: Int,
    ) : AdbConnectionState

    data class Discovered(
        val port: Int,
        val serviceName: String,
    ) : AdbConnectionState

    data class Pairing(
        val pairingPort: Int,
    ) : AdbConnectionState

    data class Connected(
        val port: Int,
        val observedSerial: String? = null,
    ) : AdbConnectionState {
        val target: String get() = observedSerial ?: "127.0.0.1:$port"
    }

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
    private val interfaceAddresses: () -> Set<String> = {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }
            .toSet()
    },
    /**
     * Runs commands against the app's long-lived adb server while it is up. Only the check of a
     * saved port does: `adb devices` must keep asking the default server, which is where a guest
     * terminal's connections are.
     */
    private val appServerRunner: AdbShellRunner = shellRunner,
    /** That server, once there is one, to tell it how the check went. */
    private val appServer: () -> AppAdbServer? = { null },
) {
    private val mutableState =
        MutableStateFlow<AdbConnectionState>(
            connectionStore.manuallyDisconnectedPort()?.let { AdbConnectionState.ManuallyDisconnected(it) }
                ?: AdbConnectionState.Disconnected,
        )
    val state: StateFlow<AdbConnectionState> = mutableState.asStateFlow()

    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    @Volatile
    private var discoveredPort: Int? = null

    @Volatile
    private var discoveredServiceName: String? = null

    @Volatile
    private var autoReconnectJob: Job? = null

    /** Keeps a connect or disconnect by the user from landing between an automatic reconnect's check and its save. */
    private val savedPortLock = Any()

    fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            mutableState.value = AdbConnectionState.Error(messages.adbRequiresAndroid11)
            return
        }
        stopDiscovery()
        val nsdManager =
            nsdManagerProvider() ?: run {
                reportDiscoveryFailure(messages.adbServiceUnavailable)
                return
            }
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    // The listener only asks for this type, so a missing serviceType is not a reason
                    // to drop the result; some backends leave it null on the callback.
                    if (serviceInfo.serviceType?.contains(ADB_CONNECT_SERVICE_TYPE) == false) return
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
                    reportDiscoveryFailure(messages.adbDiscoveryStartFailed(errorCode))
                    discoveryListener = null
                }

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {}
            }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(ADB_CONNECT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { error ->
            reportDiscoveryFailure(error.message?.takeIf(String::isNotBlank) ?: messages.adbDiscoveryFailed)
            discoveryListener = null
        }
    }

    @VisibleForTesting
    internal fun reportDiscoveryFailure(message: String) {
        mutableState.update { current ->
            when (current) {
                is AdbConnectionState.Connected, is AdbConnectionState.Pairing -> current
                is AdbConnectionState.ManuallyDisconnected -> current
                is AdbConnectionState.Error -> current.copy(retryPort = current.retryPort ?: connectionStore.manuallyDisconnectedPort())
                is AdbConnectionState.Discovered -> AdbConnectionState.Error(message, retryPort = current.port)
                AdbConnectionState.Disconnected -> AdbConnectionState.Error(message, retryPort = connectionStore.manuallyDisconnectedPort())
            }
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
                is AdbConnectionState.ManuallyDisconnected -> current.copy(retryPort = port)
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
                    mutableState.value =
                        connectionStore.manuallyDisconnectedPort()?.let { AdbConnectionState.ManuallyDisconnected(it) }
                            ?: AdbConnectionState.Disconnected
                }
                Result.success(Unit)
            } else {
                val message = cleanAdbOutput(result.output).ifBlank { messages.adbPairFailed }
                val retryPort = discoveredPort ?: connectionStore.manuallyDisconnectedPort()
                mutableState.value = AdbConnectionState.Error(message, retryPort = retryPort)
                Result.failure(RuntimeException(message))
            }
        }

    suspend fun connect(port: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (connectionStore.manuallyDisconnectedPort() != null) {
                val existing = listDevices()?.let { localDevice(it, port) }
                if (existing != null) {
                    connectionStore.resumeObservation()
                    mutableState.value = existing
                    return@withContext Result.success(Unit)
                }
            }
            val result =
                runtimeWork.withLease(ADB_LEASE_TAG) {
                    shellRunner.runShell(
                        "adb connect localhost:$port",
                        timeoutSeconds = CONNECT_TIMEOUT_SECONDS,
                    )
                }
            if (isConnectedOutput(result)) {
                synchronized(savedPortLock) {
                    connectionStore.saveConnectedPort(port)
                    mutableState.value = AdbConnectionState.Connected(port)
                }
                Result.success(Unit)
            } else {
                val message = cleanAdbOutput(result.output).ifBlank { messages.adbConnectFailed }
                mutableState.value = AdbConnectionState.Error(message, retryPort = port)
                Result.failure(RuntimeException(message))
            }
        }

    // The guest adb server is shared. Even a targeted adb disconnect can drop another
    // client's transport. Detach AndCode and remember the user's choice across restarts.
    suspend fun disconnect(): Result<Unit> {
        synchronized(savedPortLock) {
            val port = (mutableState.value as? AdbConnectionState.Connected)?.port ?: connectionStore.loadConnectedPort()
            if (port != null) {
                connectionStore.markDisconnected(port)
                mutableState.value = AdbConnectionState.ManuallyDisconnected(port)
            }
        }
        return Result.success(Unit)
    }

    // A guest terminal may already have connected to this phone by IP, including a VPN
    // interface. Observe that transport without opening a second one or opting into reconnect.
    suspend fun refreshExistingConnection() {
        withContext(Dispatchers.IO) {
            val before = mutableState.value
            if (connectionStore.manuallyDisconnectedPort() != null) return@withContext
            if (before is AdbConnectionState.Pairing || (before is AdbConnectionState.Connected && before.observedSerial == null)) {
                return@withContext
            }
            val output = listDevices() ?: return@withContext
            val device = localDevice(output)
            mutableState.update { current ->
                when {
                    current !== before && current !is AdbConnectionState.Discovered -> current
                    device != null -> device
                    current is AdbConnectionState.Connected -> AdbConnectionState.Disconnected
                    else -> current
                }
            }
        }
    }

    private suspend fun listDevices(): String? =
        try {
            val result = runtimeWork.withLease(ADB_LEASE_TAG) { shellRunner.runShell("adb devices", timeoutSeconds = 10L) }
            result.output.takeIf { result.exitCode == 0 }
        } catch (error: java.io.IOException) {
            Log.w(TAG, "Could not list ADB devices", error)
            null
        }

    private fun localDevice(
        output: String,
        requiredPort: Int? = null,
    ): AdbConnectionState.Connected? {
        val hosts = runCatching { interfaceAddresses() }.getOrDefault(emptySet()) + setOf(LOOPBACK_HOST, "127.0.0.1")
        return output.lineSequence().mapNotNull { line ->
            val serial = line.substringBefore('\t')
            val host = serial.substringBeforeLast(':', "").removeSurrounding("[", "]")
            if (line.substringAfter('\t', "").trim() != "device" || !isLocalHost(host, hosts)) return@mapNotNull null
            val port = serial.substringAfterLast(':').toIntOrNull() ?: return@mapNotNull null
            if (port !in 1..65535 || '\'' in serial) return@mapNotNull null
            AdbConnectionState.Connected(port, observedSerial = serial)
        }.firstOrNull { requiredPort == null || it.port == requiredPort }
    }

    suspend fun checkConnection(): Boolean =
        withContext(Dispatchers.IO) {
            val before = mutableState.value
            if (connectionStore.manuallyDisconnectedPort() != null) return@withContext false
            val port = (before as? AdbConnectionState.Connected)?.port ?: connectionStore.loadConnectedPort()
            if (port == null || (before is AdbConnectionState.Connected && before.observedSerial != null)) {
                refreshExistingConnection()
                return@withContext mutableState.value is AdbConnectionState.Connected
            }
            val command = checkConnectionCommand(port)
            val result = runtimeWork.withLease(ADB_LEASE_TAG) { appServerRunner.runShell(command, timeoutSeconds = 10L) }
            val connected = result.exitCode == 0 && cleanAdbOutput(result.output) == "device"
            if (connected && before !is AdbConnectionState.Pairing) {
                mutableState.compareAndSet(before, AdbConnectionState.Connected(port))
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
     *
     * Android picks a new port when wireless debugging restarts, as after a reboot or a change of
     * network, so once the saved port fails [findPort], given that port, is asked for the current one.
     *
     * Every check and retry starts a PRoot and mostly an adb server too. After a failed one, neither
     * is tried again until [isListening] says that something accepts connections on the saved port,
     * so that leaving wireless debugging off does not cost thousands of adb server starts a day.
     */
    fun startAutoReconnect(
        scope: CoroutineScope,
        intervalMs: Long = DEFAULT_HEALTH_INTERVAL_MS,
        isListening: suspend (port: Int) -> Boolean = { true },
        findPort: suspend (failedPort: Int) -> Int? = { null },
    ) {
        stopAutoReconnect()
        autoReconnectJob =
            scope.launch {
                var failures = 0
                while (isActive) {
                    delay(intervalMs)
                    // Looking for the port keeps the Wi-Fi radio busy, so do it less often once the
                    // first tries found nothing: wireless debugging is probably just off.
                    val search = findPort.takeIf { failures < EAGER_SEARCHES || failures % SEARCH_EVERY == 0 }
                    if (ensureConnection(search, isListening.takeIf { failures > 0 })) failures = 0 else failures++
                }
            }
    }

    fun stopAutoReconnect() {
        autoReconnectJob?.cancel()
        autoReconnectJob = null
    }

    /** Returns false when there is a saved port and no connection. */
    private suspend fun ensureConnection(
        findPort: (suspend (Int) -> Int?)?,
        isListening: (suspend (Int) -> Boolean)?,
    ): Boolean {
        if ((mutableState.value as? AdbConnectionState.Connected)?.observedSerial != null) {
            refreshExistingConnection()
            return true
        }
        val port = connectionStore.loadConnectedPort() ?: return true
        val worthTrying = isListening == null || isListening(port)
        if (worthTrying && checkConnection()) {
            appServer()?.onLinkOk()
            return true
        }
        // The connection held by the app's server may be dead while adb still calls it connected,
        // so the retry below goes through a fresh server.
        withContext(Dispatchers.IO) { appServer()?.onLinkFailed() }
        val reconnected =
            (worthTrying && reconnectQuietly(port)) || (findPort != null && followMovedPort(port, findPort))
        if (reconnected) appServer()?.onLinkOk()
        return reconnected
    }

    private suspend fun followMovedPort(
        savedPort: Int,
        findPort: suspend (Int) -> Int?,
    ): Boolean {
        val port = findPort(savedPort)?.takeIf { it != savedPort } ?: return false
        return reconnectQuietly(port, savedPort)
    }

    /**
     * Reconnects without surfacing an [AdbConnectionState.Error], so background retries never flap the
     * UI. On success [port] takes the place of [savedPort], unless the user has changed that meanwhile.
     */
    private suspend fun reconnectQuietly(
        port: Int,
        savedPort: Int = port,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val before = mutableState.value
            if (connectionStore.loadConnectedPort() != savedPort || before is AdbConnectionState.Pairing) return@withContext false
            val result =
                runtimeWork.withLease(ADB_LEASE_TAG) {
                    shellRunner.runShell(
                        "adb connect localhost:$port",
                        timeoutSeconds = CONNECT_TIMEOUT_SECONDS,
                    )
                }
            isConnectedOutput(result) &&
                synchronized(savedPortLock) {
                    // Never restore a port cleared while the command was in flight.
                    val adopted =
                        connectionStore.loadConnectedPort() == savedPort &&
                            mutableState.compareAndSet(before, AdbConnectionState.Connected(port))
                    if (adopted && port != savedPort) connectionStore.saveConnectedPort(port)
                    adopted
                }
        }

    // A fresh guest shell may need to start its own server and reconnect first.
    private fun checkConnectionCommand(port: Int): String = "adb connect localhost:$port >/dev/null 2>&1; adb -s localhost:$port get-state"

    private fun isConnectedOutput(result: LocalRuntimeCommandResult): Boolean =
        result.exitCode == 0 &&
            cleanAdbOutput(result.output).let { it.startsWith("connected to ") || it.startsWith("already connected to ") }

    fun destroy() {
        stopDiscovery()
        stopAutoReconnect()
    }

    companion object {
        private const val TAG = "AdbConnectionManager"
        private const val CONNECT_TIMEOUT_SECONDS = 30L
        private const val DEFAULT_HEALTH_INTERVAL_MS = 30_000L

        /** Failed checks in a row that each look for a new port, then only every [SEARCH_EVERY]th does. */
        private const val EAGER_SEARCHES = 4
        private const val SEARCH_EVERY = 10
        internal const val ADB_LEASE_TAG = "adb"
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

// IPv6 serials may use compressed notation while NetworkInterface reports expanded addresses.
// Only parse numeric literals here: never resolve a device name from adb output through DNS.
private fun isLocalHost(
    host: String,
    hosts: Set<String>,
): Boolean {
    if (host in hosts) return true
    val address = parseIpv6(host) ?: return false
    return hosts.any { parseIpv6(it) == address }
}

private fun parseIpv6(host: String): InetAddress? {
    val literal = host.substringBefore('%')
    if (':' !in literal || !literal.all { it in "0123456789abcdefABCDEF:." }) return null
    return runCatching { InetAddress.getByName(literal) }.getOrNull()
}
