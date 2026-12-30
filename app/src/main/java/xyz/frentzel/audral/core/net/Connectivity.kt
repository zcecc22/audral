package xyz.frentzel.audral.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the phone's default network is good for. */
enum class NetworkState { OFFLINE, METERED, UNMETERED }

/** Follows the default network for as long as the process lives. */
class Connectivity(context: Context) {
    private val current = MutableStateFlow(NetworkState.OFFLINE)
    val state: StateFlow<NetworkState> = current

    init {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        fun read(capabilities: NetworkCapabilities?) {
            current.value = when {
                capabilities == null -> NetworkState.OFFLINE
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> NetworkState.UNMETERED
                else -> NetworkState.METERED
            }
        }
        read(manager.getNetworkCapabilities(manager.activeNetwork))
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = read(networkCapabilities)
            override fun onLost(network: Network) = read(null)
        })
    }
}
