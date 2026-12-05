package com.yugahashimoto.andcode.feature.workspace

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ext.SdkExtensions
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.merge

data class DiscoveredServer(
    val name: String,
    val host: String,
    val port: Int,
) {
    val baseUrl: String get() = "http://$host:$port"
}

private const val OPENCODE_LEGACY_SERVICE_TYPE = "_opencode._tcp."
private const val HTTP_SERVICE_TYPE = "_http._tcp."
private const val OPENCODE_NAME_PREFIX = "opencode-"
private const val NSD_MANAGED_MULTICAST_EXTENSION = 7

internal class LanDiscovery private constructor(
    private val nsdManager: NsdManager,
    private val acquireMulticast: () -> (() -> Unit)?,
) {
    companion object {
        fun create(context: Context): LanDiscovery? {
            val appContext = context.applicationContext
            val nsdManager = appContext.getSystemService(NsdManager::class.java) ?: return null
            return LanDiscovery(nsdManager) { acquireLegacyMulticastLock(appContext) }
        }
    }

    fun discover(): Flow<DiscoveredServer> =
        merge(
            browseService(OPENCODE_LEGACY_SERVICE_TYPE) { true },
            browseService(HTTP_SERVICE_TYPE) { serviceName ->
                serviceName.startsWith(OPENCODE_NAME_PREFIX, ignoreCase = true)
            },
        ).withDiscoveryLease(acquireMulticast)

    private fun browseService(
        serviceType: String,
        nameFilter: (String) -> Boolean,
    ): Flow<DiscoveredServer> =
        callbackFlow {
            val discoveryListener =
                object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(
                        serviceType: String,
                        errorCode: Int,
                    ) {
                        close()
                    }

                    override fun onStopDiscoveryFailed(
                        serviceType: String,
                        errorCode: Int,
                    ) = Unit

                    override fun onDiscoveryStarted(serviceType: String) = Unit

                    override fun onDiscoveryStopped(serviceType: String) = Unit

                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        if (!nameFilter(serviceInfo.serviceName.orEmpty())) return
                        val resolveListener =
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(
                                    info: NsdServiceInfo,
                                    errorCode: Int,
                                ) = Unit

                                @Suppress("DEPRECATION")
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    val host = info.host?.hostAddress ?: return
                                    val rawName = info.serviceName.orEmpty()
                                    val displayName =
                                        rawName
                                            .removePrefix(OPENCODE_NAME_PREFIX)
                                            .ifBlank { host }
                                    trySend(
                                        DiscoveredServer(
                                            name = displayName,
                                            host = host,
                                            port = info.port,
                                        ),
                                    )
                                }
                            }
                        runCatching {
                            @Suppress("DEPRECATION")
                            nsdManager.resolveService(serviceInfo, resolveListener)
                        }
                    }

                    override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
                }

            runCatching {
                nsdManager.discoverServices(
                    serviceType,
                    NsdManager.PROTOCOL_DNS_SD,
                    discoveryListener,
                )
            }.onFailure { close() }

            awaitClose {
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
        }
}

// Before T extension 7, NsdManager does not manage foreground mDNS reception on Wi-Fi.
private fun acquireLegacyMulticastLock(context: Context): (() -> Unit)? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= NSD_MANAGED_MULTICAST_EXTENSION
    ) {
        return null
    }
    return runCatching {
        val wifiManager = context.getSystemService(WifiManager::class.java) ?: return null
        val lock = wifiManager.createMulticastLock("andcode:opencode-discovery")
        lock.acquire()
        val release: () -> Unit = { runCatching { lock.release() } }
        release
    }.getOrNull()
}
