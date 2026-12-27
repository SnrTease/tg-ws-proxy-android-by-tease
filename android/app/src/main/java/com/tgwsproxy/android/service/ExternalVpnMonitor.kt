package com.tgwsproxy.android.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.tgwsproxy.android.core.NetPlatform
import com.tgwsproxy.android.core.ProxyLog
import com.tgwsproxy.android.core.brief
import com.tgwsproxy.android.vpn.CallsVpnState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Monitors whether another (external) VPN is currently active on the device and,
 * when enabled, attempts to bind proxy sockets to the underlying physical network
 * (Wi-Fi / Cellular) if the external VPN allows bypass (`allowBypass = true`).
 *
 * If the external VPN blocks bypass (Android default), binding fails cleanly and
 * proxy sockets continue flowing over the default system route.
 */
object ExternalVpnMonitor {
    enum class BypassStatus {
        OFF,
        BYPASS_ACTIVE,
        BLOCKED_BY_VPN,
        NO_UNDERLYING_NETWORK,
    }

    data class State(
        val externalVpnActive: Boolean = false,
        val underlyingLabel: String = "",
        val bypassEnabled: Boolean = true,
        val bypassStatus: BypassStatus = BypassStatus.OFF,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val knownNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()

    @Volatile
    private var installed = false

    @Volatile
    private var bypassEnabled = true

    @Volatile
    private var underlyingNetwork: Network? = null

    @Volatile
    private var bypassBlocked = false

    @Volatile
    private var lastLoggedBlock = false

    @Volatile
    private var cm: ConnectivityManager? = null

    fun install(context: Context, initialBypassEnabled: Boolean) {
        if (installed) return
        installed = true
        bypassEnabled = initialBypassEnabled
        val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm = manager

        // Seed currently active networks immediately.
        try {
            @Suppress("DEPRECATION")
            for (n in manager.allNetworks) {
                manager.getNetworkCapabilities(n)?.let { caps ->
                    knownNetworks[n] = caps
                }
            }
        } catch (_: Exception) {
        }

        // Use a permissive request (no NET_CAPABILITY_NOT_VPN filter) so we see both VPN and physical networks.
        val allInternetReq = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val vpnReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                manager.getNetworkCapabilities(network)?.let { knownNetworks[network] = it }
                recompute()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                knownNetworks[network] = networkCapabilities
                recompute()
            }

            override fun onLost(network: Network) {
                knownNetworks.remove(network)
                bypassBlocked = false
                lastLoggedBlock = false
                recompute()
            }
        }

        try {
            manager.registerNetworkCallback(allInternetReq, cb)
            manager.registerNetworkCallback(vpnReq, cb)
        } catch (e: Exception) {
            ProxyLog.w("ExternalVpnMonitor: failed to register network callback: ${e.brief()}")
        }

        NetPlatform.socketBinder = ::bindIfNeeded
        recompute()
    }

    fun setBypassEnabled(enabled: Boolean) {
        bypassEnabled = enabled
        bypassBlocked = false
        lastLoggedBlock = false
        recompute()
    }

    fun onOwnVpnStateChanged() {
        recompute()
    }

    private fun bindIfNeeded(socket: Socket): Boolean {
        val st = _state.value
        if (!st.externalVpnActive || !bypassEnabled) return false
        val net = underlyingNetwork ?: return false
        return try {
            net.bindSocket(socket)
            if (bypassBlocked) {
                bypassBlocked = false
                lastLoggedBlock = false
                recompute()
            }
            true
        } catch (e: Exception) {
            if (!lastLoggedBlock) {
                lastLoggedBlock = true
                ProxyLog.i("External VPN blocked direct socket bypass (${e.brief()}); using default route")
            }
            bypassBlocked = true
            recompute()
            false
        }
    }

    private fun recompute() {
        var anyVpn = false
        var bestPhysical: Network? = null
        var bestScore = -1
        var bestLabel = ""

        // Refresh default network caps too so instant VPN switches reflect promptly.
        val manager = cm
        if (manager != null) {
            manager.activeNetwork?.let { active ->
                try {
                    manager.getNetworkCapabilities(active)?.let { knownNetworks[active] = it }
                } catch (_: Exception) {
                }
            }
        }

        for ((net, caps) in knownNetworks) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                anyVpn = true
                continue
            }
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val (score, label) = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3 to "Ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2 to "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1 to "LTE"
                else -> 0 to ""
            }
            if (score > bestScore) {
                bestScore = score
                bestPhysical = net
                bestLabel = label
            }
        }

        val externalVpn = anyVpn && !CallsVpnState.isActive
        underlyingNetwork = if (externalVpn) bestPhysical else null
        if (!externalVpn) {
            bypassBlocked = false
            lastLoggedBlock = false
        }

        val bypassStatus = when {
            !externalVpn || !bypassEnabled -> BypassStatus.OFF
            bestPhysical == null -> BypassStatus.NO_UNDERLYING_NETWORK
            bypassBlocked -> BypassStatus.BLOCKED_BY_VPN
            else -> BypassStatus.BYPASS_ACTIVE
        }

        _state.value = State(
            externalVpnActive = externalVpn,
            underlyingLabel = bestLabel,
            bypassEnabled = bypassEnabled,
            bypassStatus = bypassStatus,
        )
    }
}
