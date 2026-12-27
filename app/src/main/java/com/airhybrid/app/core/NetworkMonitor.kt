package com.airhybrid.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkSnapshot(
    val hasValidatedInternet: Boolean = false,
    val isConnectedToWifi: Boolean = false
)

class NetworkMonitor(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow(currentSnapshot())
    val state: StateFlow<NetworkSnapshot> = _state.asStateFlow()

    @Volatile
    private var registered = false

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
        _state.value = currentSnapshot()
    }

    fun currentSnapshot(): NetworkSnapshot {
        val internet = hasInternet()
        val wifi = isConnectedToWifiRouter()
        return NetworkSnapshot(hasValidatedInternet = internet, isConnectedToWifi = wifi)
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
