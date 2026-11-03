package com.dataproxy.network

import android.net.Network
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Asks an echo service which public IP a request over [Network] comes from.
 *
 * Control path only, never the SOCKS data path. `Network.openConnection`
 * pins both the DNS lookup and the socket to the given network, so the
 * answer is the carrier's address and not the Wi-Fi one.
 */
object PublicIpProbe {

    // IPv4 only, the family the SOCKS data path egresses over (the resolver
    // returns IPv4 first). api64 answered over IPv6, whose interface id
    // changes on every reconnect while the IPv4 clients see stays the same.
    private const val ECHO_URL = "https://api.ipify.org"
    private const val TIMEOUT_MS = 10_000

    /** The public IP as text, or null when the echo service is unreachable. */
    fun fetch(network: Network): String? {
        val conn = try {
            network.openConnection(URL(ECHO_URL)) as HttpURLConnection
        } catch (e: IOException) {
            return null
        }
        return try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            if (conn.responseCode != 200) null
            else conn.inputStream.bufferedReader().use { it.readText().trim() }
        } catch (e: IOException) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
