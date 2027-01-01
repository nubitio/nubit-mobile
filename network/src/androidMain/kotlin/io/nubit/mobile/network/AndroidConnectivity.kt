package io.nubit.mobile.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The network Android routes the app through. One for the whole app: it watches for as long as the process lives. */
@SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE comes with this library's manifest.
public class AndroidConnectivity(context: Context) : Connectivity {
    private val state = MutableStateFlow(true)
    override val online: StateFlow<Boolean> = state

    init {
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        state.value = manager.activeNetwork
            ?.let { manager.getNetworkCapabilities(it) }
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        manager.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    state.value = true
                }

                override fun onLost(network: Network) {
                    state.value = false
                }
            },
        )
    }
}
