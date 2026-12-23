package dev.agentic.core.network.hub

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress

data class DiscoveredDesktopHub(
    val serviceName: String,
    val host: String,
    val port: Int
)

/**
 * Discovers Desktop Antigravity Hub / language_server instances advertised on the
 * local Wi-Fi network via Android NsdManager (mDNS/DNS-SD).
 *
 * Uses a single-flight resolve queue so concurrent service discoveries never fail with
 * `NsdManager.FAILURE_ALREADY_ACTIVE`, and prefers IPv4 addresses over link-local IPv6.
 */
class DesktopHubDiscovery(context: Context) {

    companion object {
        private const val TAG = "DesktopHubDiscovery"
        private const val SERVICE_TYPE = "_antigravity._tcp."
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val _discoveredHubs = MutableStateFlow<List<DiscoveredDesktopHub>>(emptyList())
    val discoveredHubs: StateFlow<List<DiscoveredDesktopHub>> = _discoveredHubs.asStateFlow()

    private val lock = Any()
    private val pendingResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolving = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private fun pickPreferredHost(serviceInfo: NsdServiceInfo): String? {
        val candidates: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceInfo.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(serviceInfo.host)
        }
        val ipv4 = candidates.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        val nonLinkLocal = candidates.firstOrNull { !it.isLinkLocalAddress && !it.isLoopbackAddress }
        val chosen = ipv4 ?: nonLinkLocal ?: candidates.firstOrNull() ?: return null
        return chosen.hostAddress?.substringBefore('%')
    }

    private fun enqueueResolve(mgr: NsdManager, service: NsdServiceInfo) {
        synchronized(lock) {
            if (discoveryListener == null) return
            pendingResolveQueue.addLast(service)
            if (!isResolving) {
                drainNextResolveLocked(mgr)
            }
        }
    }

    private fun drainNextResolveLocked(mgr: NsdManager) {
        if (discoveryListener == null) {
            pendingResolveQueue.clear()
            isResolving = false
            return
        }
        val next = pendingResolveQueue.removeFirstOrNull()
        if (next == null) {
            isResolving = false
            return
        }
        isResolving = true
        try {
            @Suppress("DEPRECATION")
            mgr.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
                    synchronized(lock) {
                        drainNextResolveLocked(mgr)
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val hostAddr = pickPreferredHost(serviceInfo)
                    if (!hostAddr.isNullOrBlank() && serviceInfo.port > 0) {
                        val item = DiscoveredDesktopHub(
                            serviceName = serviceInfo.serviceName,
                            host = hostAddr,
                            port = serviceInfo.port
                        )
                        val cur = _discoveredHubs.value.filterNot {
                            it.host == item.host && it.port == item.port
                        }
                        _discoveredHubs.value = cur + item
                    }
                    synchronized(lock) {
                        drainNextResolveLocked(mgr)
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "resolveService error: ${e.message}")
            drainNextResolveLocked(mgr)
        }
    }

    fun startDiscovery() {
        val mgr = nsdManager ?: return
        synchronized(lock) {
            if (discoveryListener != null) return
            _discoveredHubs.value = emptyList()
            pendingResolveQueue.clear()
            isResolving = false

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    Log.d(TAG, "mDNS discovery started for $regType")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!service.serviceType.contains("antigravity", ignoreCase = true)) return
                    enqueueResolve(mgr, service)
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    _discoveredHubs.value = _discoveredHubs.value.filterNot {
                        it.serviceName == service.serviceName
                    }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    Log.d(TAG, "mDNS discovery stopped")
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "Start discovery failed: $errorCode")
                    stopDiscovery()
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "Stop discovery failed: $errorCode")
                }
            }

            discoveryListener = listener
            try {
                mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Exception) {
                Log.w(TAG, "discoverServices failed: ${e.message}")
                discoveryListener = null
            }
        }
    }

    fun stopDiscovery() {
        val mgr = nsdManager ?: return
        val listener = synchronized(lock) {
            pendingResolveQueue.clear()
            isResolving = false
            val current = discoveryListener
            discoveryListener = null
            current
        } ?: return
        try {
            mgr.stopServiceDiscovery(listener)
        } catch (_: Exception) {}
    }
}
