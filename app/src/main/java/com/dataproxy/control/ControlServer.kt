package com.dataproxy.control

import android.util.Log
import com.dataproxy.network.IpRotator
import com.dataproxy.proxy.AuthConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64

/**
 * A tiny HTTP/1.1 listener beside the SOCKS5 one, for remote control by a
 * runner on the same LAN. One route: `POST /rotate` starts an IP rotation
 * (202 with its id), `GET /rotate` reports it (`rotating`, then the old and
 * new IP or an error). Expect connection errors in between, while airplane
 * mode has Wi-Fi down.
 *
 * Auth is HTTP Basic with the SOCKS5 username and password, read live like
 * the proxy reads them. With SOCKS auth off the route is open too; with it on
 * and blank credentials, every request is refused (fails closed, same as
 * the SOCKS side).
 *
 * The listener is an ordinary socket on the Wi-Fi side; it is never bound
 * to cellular (see the bindProcessToNetwork invariant).
 */
class ControlServer(
    private val bindAddress: String,
    private val port: Int,
    private val rotator: IpRotator,
    private val authProvider: () -> AuthConfig,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var job: Job? = null
    private var rotationId = 0
    @Volatile private var lastResult: IpRotator.Result? = null

    /** Binds and starts accepting; throws IOException when the bind fails. */
    fun start() {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(bindAddress), port))
        }
        serverSocket = socket
        Log.i(TAG, "control listening on $bindAddress:$port")
        scope.launch {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                // An uncaught exception in a launch on Android kills the
                // process, so a client that times out or resets mid-request
                // must end here.
                launch {
                    try {
                        client.use { handle(it) }
                    } catch (e: IOException) {
                        Log.w(TAG, "control request failed: ${e.message}")
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope.cancel()
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
        val requestLine = reader.readLine() ?: return
        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
            .mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon < 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
            }
            .toMap()
        val (method, path) = requestLine.split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }

        val (status, body) = when {
            !authorized(headers["authorization"]) -> 401 to JSONObject().put("error", "unauthorized")
            path != "/rotate" -> 404 to JSONObject().put("error", "not found")
            method == "POST" -> begin()
            method == "GET" -> 200 to status()
            else -> 405 to JSONObject().put("error", "use POST to start, GET for progress")
        }
        writeResponse(client, status, body)
    }

    /**
     * Start a rotation in the background and answer at once: airplane mode
     * takes Wi-Fi down mid-rotation, which would cut a waiting response.
     */
    @Synchronized
    private fun begin(): Pair<Int, JSONObject> {
        if (job?.isActive == true) {
            return 409 to JSONObject().put("error", "a rotation is already running").put("id", rotationId)
        }
        rotator.blocker()?.let { return 503 to JSONObject().put("error", it) }
        rotationId++
        lastResult = null
        job = scope.launch { lastResult = rotator.rotate() }
        return 202 to JSONObject().put("id", rotationId).put("rotating", true)
    }

    @Synchronized
    private fun status(): JSONObject {
        val body = JSONObject().put("id", rotationId).put("rotating", job?.isActive == true)
        when (val result = lastResult) {
            is IpRotator.Result.Rotated -> body
                .put("old_ip", result.oldIp)
                .put("new_ip", result.newIp)
                .put("attempts", result.attempts)
                .put("seconds", result.millis / 1000.0)
            is IpRotator.Result.Unchanged -> body
                .put("old_ip", result.ip)
                .put("new_ip", result.ip)
                .put("attempts", result.attempts)
                .put("seconds", result.millis / 1000.0)
                .put("error", "the carrier handed back the same IP")
            is IpRotator.Result.NotReady -> body.put("error", result.reason)
            IpRotator.Result.NoMobileData -> body.put("error", "mobile data did not come back")
            null -> Unit
        }
        return body
    }

    private fun authorized(header: String?): Boolean {
        val auth = authProvider()
        if (!auth.enabled) return true
        if (auth.username.isEmpty() || auth.password.isEmpty()) return false
        if (header == null || !header.startsWith("Basic ")) return false
        val decoded = runCatching {
            String(Base64.getDecoder().decode(header.removePrefix("Basic ").trim()), Charsets.UTF_8)
        }.getOrNull() ?: return false
        return decoded == "${auth.username}:${auth.password}"
    }

    private fun writeResponse(client: Socket, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val reason = REASONS.getValue(status)
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            if (status == 401) append("WWW-Authenticate: Basic realm=\"DataProxy\"\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = client.getOutputStream()
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    companion object {
        private const val TAG = "ControlServer"
        const val DEFAULT_PORT = 1081
        private const val READ_TIMEOUT_MS = 10_000
        private val REASONS = mapOf(
            200 to "OK",
            202 to "Accepted",
            401 to "Unauthorized",
            404 to "Not Found",
            405 to "Method Not Allowed",
            409 to "Conflict",
            503 to "Service Unavailable",
        )
    }
}
