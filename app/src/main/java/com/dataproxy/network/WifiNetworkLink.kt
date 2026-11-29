package com.dataproxy.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException

/**
 * The Wi-Fi side for [GatewayTunnel]: every tunnel socket goes over the
 * Wi-Fi [Network], never cellular (that carries the proxied traffic) and
 * never via bindProcessToNetwork (see the invariant in CLAUDE.md). With no
 * Wi-Fi, [network] is null and the tunnel waits.
 *
 * Listens with registerNetworkCallback, not requestNetwork: the tunnel uses
 * Wi-Fi when it is there and must not hold it up.
 */
class WifiNetworkLink(context: Context) : GatewayLink {

    private val cm = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _network = MutableStateFlow<Any?>(null)
    override val network: StateFlow<Any?> = _network.asStateFlow()

    // One callback object for the whole process, re-registered each cycle,
    // the same pattern CellularNetworkProvider settled on.
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "wifi available: $network")
            _network.value = network
        }

        override fun onLost(network: Network) {
            if (_network.value == network) {
                Log.d(TAG, "wifi lost: $network")
                _network.value = null
            }
        }
    }

    private var registered = false

    @Synchronized
    fun start() {
        if (registered) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, callback)
        registered = true
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
        _network.value = null
    }

    /**
     * Resolves over Wi-Fi's own resolver (the gateway is reached over Wi-Fi by
     * design) and binds each socket to the Wi-Fi network before connecting.
     * Tries every address, like the SOCKS path does.
     */
    override fun connect(network: Any, host: String, port: Int, timeoutMs: Int): Socket {
        val wifi = network as Network
        val addresses = wifi.getAllByName(host)
        var lastError: IOException? = null
        for (address in addresses) {
            val socket = Socket()
            try {
                wifi.bindSocket(socket)
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                return socket
            } catch (e: IOException) {
                lastError = e
                runCatching { socket.close() }
            }
        }
        throw lastError ?: UnknownHostException(host)
    }

    companion object {
        private const val TAG = "WifiNetworkLink"
    }
}
