package com.airhybrid.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkSnapshot(
    val hasValidatedInternet: Boolean = false,
    val isConnectedToWifi: Boolean = false,
    val isCellular: Boolean = false,
    val networkHandle: Long = 0L
)

class NetworkMonitor(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow(currentSnapshot())
    val state: StateFlow<NetworkSnapshot> = _state.asStateFlow()

    private val _networkChangeEvents = MutableSharedFlow<NetworkSnapshot>(extraBufferCapacity = 16)
    val networkChangeEvents: SharedFlow<NetworkSnapshot> = _networkChangeEvents.asSharedFlow()

    @Volatile
    private var registered = false

    @Volatile
    private var lastEmittedKey: String = ""

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onUnavailable() = refresh()
    }

    fun start() {
        if (registered) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, networkCallback)
            registered = true
        } catch (_: SecurityException) {
        } catch (_: RuntimeException) {
        }
        refresh()
    }

    fun stop() {
        if (!registered) return
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: IllegalArgumentException) {
        }
        registered = false
    }

    fun refresh() {
        val snap = currentSnapshot()
        _state.value = snap
        val key = "${snap.hasValidatedInternet}|${snap.isConnectedToWifi}|${snap.isCellular}|${snap.networkHandle}"
        if (key != lastEmittedKey) {
            lastEmittedKey = key
            _networkChangeEvents.tryEmit(snap)
        }
    }

    fun currentSnapshot(): NetworkSnapshot {
        val internet = hasInternet()
        val wifi = isConnectedToWifiRouter()
        val cellular = isCellularConnection()
        val handle = activeNetworkHandle()
        return NetworkSnapshot(
            hasValidatedInternet = internet,
            isConnectedToWifi = wifi,
            isCellular = cellular,
            networkHandle = handle
        )
    }

    private fun activeNetworkHandle(): Long {
        return runCatching {
            val net = connectivityManager.activeNetwork ?: return 0L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) net.networkHandle else net.hashCode().toLong()
        }.getOrDefault(0L)
    }

    /**
     * Checks active internet across Wi-Fi and Mobile Data (handles Android 7-9 v7 OEMs where
     * NET_CAPABILITY_VALIDATED may lag behind active Mobile Data connectivity).
     */
    fun hasInternet(): Boolean {
        return try {
            val network = connectivityManager.activeNetwork
            if (network != null) {
                val caps = connectivityManager.getNetworkCapabilities(network)
                if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || hasTransport) {
                        return true
                    }
                }
            }
            @Suppress("DEPRECATION")
            val activeInfo = connectivityManager.activeNetworkInfo
            activeInfo?.isConnected == true
        } catch (_: Exception) {
            false
        }
    }

    fun isCellularConnection(): Boolean {
        return try {
            val network = connectivityManager.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) {
            false
        }
    }

    fun isConnectedToWifiRouter(): Boolean {
        return try {
            val activeNetwork = connectivityManager.activeNetwork
            if (activeNetwork != null) {
                val activeCaps = connectivityManager.getNetworkCapabilities(activeNetwork)
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    return true
                }
            }
            @Suppress("DEPRECATION")
            val allNetworks = connectivityManager.allNetworks
            allNetworks.any { net ->
                connectivityManager.getNetworkCapabilities(net)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (_: Exception) {
            false
        }
    }
}
