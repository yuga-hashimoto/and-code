package com.yugahashimoto.andcode.runtime.local

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal const val ADB_CONNECT_SERVICE_TYPE = "_adb-tls-connect._tcp"

private const val TAG = "AdbPortFinder"
private const val SEARCH_TIMEOUT_MILLIS = 8_000L

/** An announced service that does not answer, such as a phone that has left, must not use up the search. */
private const val RESOLVE_TIMEOUT_MILLIS = 1_500L
private const val MAX_REPLACEMENTS = 5

/**
 * Finds the port this phone's wireless debugging listens on right now.
 *
 * Before Android 14 a lookup that gets no answer cannot be cancelled, and until it ends every other
 * lookup of the same [NsdManager] fails. So this uses managers of its own, which [newNsdManager] must
 * not share with anyone, and leaves a blocked one behind for a new one, up to [MAX_REPLACEMENTS] times.
 */
class AdbPortFinder(
    private val newNsdManager: () -> NsdManager?,
) {
    private var manager: NsdManager? = null
    private var replacements = 0

    /** The lookup [manager] is still busy with. */
    private val unanswered = AtomicReference<NsdManager.ResolveListener?>()

    /**
     * The current port, or null when none but [failedPort] is announced within a few seconds: the
     * network can go on announcing a port for a while after it closed. Other phones announce theirs
     * the same way, so only a service at one of this phone's own addresses counts.
     *
     * Not for concurrent use.
     */
    suspend fun find(failedPort: Int): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val discovering = usableManager() ?: return null
        return withTimeoutOrNull(SEARCH_TIMEOUT_MILLIS) {
            discovering.adbServices()
                .mapNotNull { service -> withTimeoutOrNull(RESOLVE_TIMEOUT_MILLIS) { resolve(service) } }
                .mapNotNull { service -> service.port.takeIf { it > 0 && it != failedPort && isOwnAddress(service.address()) } }
                .firstOrNull()
        }
    }

    private fun usableManager(): NsdManager? {
        val current = manager
        if (current != null && unanswered.get() == null) return current
        if (current != null && replacements++ >= MAX_REPLACEMENTS) return null
        unanswered.set(null)
        return newNsdManager().also { manager = it }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(service: NsdServiceInfo): NsdServiceInfo? {
        val nsdManager = usableManager() ?: return null
        return suspendCancellableCoroutine { continuation ->
            val listener =
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(
                        serviceInfo: NsdServiceInfo,
                        errorCode: Int,
                    ) = answer(null)

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) = answer(serviceInfo)

                    private fun answer(resolved: NsdServiceInfo?) {
                        unanswered.compareAndSet(this, null)
                        if (continuation.isActive) continuation.resume(resolved)
                    }
                }
            continuation.invokeOnCancellation {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) stopResolving(nsdManager, listener)
            }
            unanswered.set(listener)
            runCatching { nsdManager.resolveService(service, listener) }
                .onFailure {
                    unanswered.compareAndSet(listener, null)
                    if (continuation.isActive) continuation.resume(null)
                }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun stopResolving(
        nsdManager: NsdManager,
        listener: NsdManager.ResolveListener,
    ) {
        runCatching { nsdManager.stopServiceResolution(listener) }
        unanswered.compareAndSet(listener, null)
    }
}

private fun NsdManager.adbServices(): Flow<NsdServiceInfo> =
    callbackFlow {
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    trySend(serviceInfo)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {
                    Log.w(TAG, "Looking for wireless debugging failed with error $errorCode")
                    close()
                }

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) = Unit
            }
        runCatching { discoverServices(ADB_CONNECT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { error ->
                Log.w(TAG, "Could not look for wireless debugging", error)
                close()
            }
        awaitClose { runCatching { stopServiceDiscovery(listener) } }
    }

@Suppress("DEPRECATION")
private fun NsdServiceInfo.address(): InetAddress? = host

private fun isOwnAddress(address: InetAddress?): Boolean =
    address != null && runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false)
