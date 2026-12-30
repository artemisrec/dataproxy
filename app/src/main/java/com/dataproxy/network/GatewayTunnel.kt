package com.dataproxy.network

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** What the Listen screen shows for the call-in gateway. */
sealed interface GatewayStatus {
    data object Off : GatewayStatus
    /** The settings cannot work (bad URL, no token); the tunnel did not start. */
    data class Misconfigured(val reason: String) : GatewayStatus
    data object WaitingForWifi : GatewayStatus
    data object Connecting : GatewayStatus
    data class Connected(val phoneId: String, val idle: Int) : GatewayStatus
    /** The gateway answered `ERR <reason>` to the control handshake. */
    data class Refused(val reason: String) : GatewayStatus
    /** First-run self-enrollment is in flight. */
    data object Enrolling : GatewayStatus
    /** The gateway answered `ERR <reason>` to ENROLL; the next try is in [retryMs]. */
    data class EnrollRefused(val reason: String, val retryMs: Long) : GatewayStatus
    /** `ERR revoked` on ENROLL or CONTROL: the operator revoked this phone. */
    data class Revoked(val retryMs: Long) : GatewayStatus
    data class Reconnecting(val error: String) : GatewayStatus
}

/**
 * The network every tunnel socket goes over. In the app this is Wi-Fi only
 * ([WifiNetworkLink]); tests plug in loopback.
 */
interface GatewayLink {
    /** The usable network, null while there is none. A new value means it changed. */
    val network: StateFlow<Any?>

    /** A plain TCP socket connected to [host]:[port] over [network]. */
    fun connect(network: Any, host: String, port: Int, timeoutMs: Int): Socket
}

/** The parts of the hello that describe the phone's cellular side. */
data class PhoneInfo(val publicIp: String?, val carrier: String?, val tech: String?)

/**
 * The phone side of the DPX1 call-in protocol (docs/gateway-protocol.md):
 * the phone dials out to the gateway, so prod can use it as a SOCKS5 proxy
 * from behind NAT.
 *
 * One control connection (handshake, hello, ping/pong, rotate; hello again on
 * [phoneInfoChanged]) plus an idle pool of data connections. When the gateway
 * claims a data connection with `0x01`, the socket goes to [onClaimed] (in
 * the app, a [com.dataproxy.proxy.Socks5Connection], so the outbound side is
 * the usual cellular path) and a replacement idle connection is opened at once.
 *
 * Owned by [com.dataproxy.service.ProxyService]: started with the proxy when
 * the gateway is enabled, stopped in its fullCleanup().
 */
class GatewayTunnel(
    private val endpoint: GatewayEndpoint,
    private val token: String,
    private val appVersion: String,
    private val link: GatewayLink,
    private val rotation: RotationGate,
    private val phoneInfo: () -> PhoneInfo,
    /** Runs one claimed connection; the returned job ends when it does. */
    private val onClaimed: (Socket, CoroutineScope) -> Job,
    private val onStatus: (GatewayStatus) -> Unit,
    /** The last rotation result, repeated in every hello. Outlives this tunnel. */
    private val lastRotation: AtomicReference<RotationReport?> = AtomicReference(null),
    private val timing: Timing = Timing(),
    private val sslSocketFactory: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    /**
     * Null: never send ENROLL (no key compiled in, or a token the user typed).
     * Otherwise the token is self-generated and ENROLL is sent whenever
     * [GatewayEnrollment.store] holds no phone id.
     */
    private val enrollment: GatewayEnrollment? = null,
) {
    data class Timing(
        val pingIntervalMs: Long = 20_000L,
        /** Nothing received for this long: the control link is dead. Also the idle data read timeout. */
        val deadAfterMs: Long = 60_000L,
        val backoffMs: List<Long> = Backoff.DEFAULT_STEPS_MS,
        /** Pause before reopening a data connection that failed or closed unclaimed. */
        val dataRetryMs: Long = 1_000L,
        val connectTimeoutMs: Int = 10_000,
        val handshakeTimeoutMs: Int = 10_000,
        /** Wait after any ENROLL refusal, and after `ERR revoked` on CONTROL, instead of the backoff. */
        val enrollRetryMs: Long = 60_000L,
        /** How often the wait for Wi-Fi logs that it is still going. */
        val waitLogMs: Long = 60_000L,
    )

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> log("unexpected tunnel error: $e") },
    )

    /** Guards status publication, so nothing is published after [stop] or for a dead session. */
    private val statusLock = Any()
    /** Makes reading [phoneInfo] and writing the hello one step, so older info never follows newer. */
    private val helloLock = Any()
    @Volatile private var stopped = false
    @Volatile private var session: Session? = null
    /** The control socket between dial and handshake, so [stop] can close it. */
    @Volatile private var dialing: Socket? = null
    /** Claimed connections still running, closed by [stop]. */
    private val claimed = ConcurrentHashMap.newKeySet<Socket>()

    fun start() {
        scope.launch { runLoop() }
    }

    /** Idempotent. Closes the control link, the idle pool and every claimed connection. */
    fun stop() {
        synchronized(statusLock) { stopped = true }
        scope.cancel()
        closeQuietly(dialing)
        session?.end("stopped")
        claimed.snapshot().forEach(::closeQuietly)
        claimed.clear()
        onStatus(GatewayStatus.Off)
    }

    /**
     * [phoneInfo] has new values: send a fresh hello on the live control
     * connection. Without one this does nothing, the next connect sends a
     * hello anyway. Returns at once; the write runs on the tunnel's scope.
     */
    fun phoneInfoChanged() {
        val s = session ?: return
        scope.launch { if (s.alive) sendHello(s) }
    }

    // -------------------------------------------------------------- control

    /** [waitMs] replaces the backoff step when set (the 60 s enrollment retry). */
    private data class SessionEnd(val status: GatewayStatus, val gotThrough: Boolean, val waitMs: Long? = null)

    private suspend fun runLoop() {
        val backoff = Backoff(timing.backoffMs)
        var retrying = false
        while (currentCoroutineContext().isActive) {
            val net = link.network.value
            if (net == null) {
                publish(GatewayStatus.WaitingForWifi)
                log("waiting for Wi-Fi")
                var waitedMs = 0L
                while (withTimeoutOrNull(timing.waitLogMs) { link.network.first { it != null } } == null) {
                    waitedMs += timing.waitLogMs
                    log("still waiting for Wi-Fi after ${waitedMs / 1000} s")
                }
                // A fresh network starts the backoff over too.
                backoff.reset()
                retrying = false
                continue
            }
            if (!retrying) publish(GatewayStatus.Connecting)
            val end = runSession(net)
            if (end.gotThrough) backoff.reset()
            publish(end.status)
            retrying = true
            val step = backoff.next()
            val wait = end.waitMs ?: step
            log("control link down (${end.status}), retrying in $wait ms")
            // Cut the wait short when the network changes, e.g. Wi-Fi coming
            // back after an airplane-mode rotation.
            withTimeoutOrNull(wait) { link.network.first { it != net } }
        }
    }

    /** Dial and send one handshake line; the open socket and the gateway's one-line answer. */
    private fun exchange(net: Any, line: String): Pair<Socket, String> {
        val sock = dial(net)
        dialing = sock
        try {
            if (stopped) throw IOException("stopped")
            sock.soTimeout = timing.handshakeTimeoutMs
            sock.getOutputStream().apply {
                write(line.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val reply = GatewayHandshake.readLine(sock.getInputStream())
                ?: throw IOException("gateway closed the connection")
            return sock to reply
        } catch (e: Throwable) {
            closeQuietly(sock)
            throw e
        } finally {
            dialing = null
        }
    }

    /**
     * ENROLL on a connection of its own (the gateway closes it after the
     * answer). Null when enrolled, so CONTROL follows at once; otherwise the
     * end of this attempt. The line carries the enroll key and is never logged.
     */
    private fun enroll(net: Any, enr: GatewayEnrollment): SessionEnd? {
        publish(GatewayStatus.Enrolling)
        val reply = try {
            val (sock, reply) = exchange(net, GatewayHandshake.enrollLine(enr.key, token, enr.name))
            closeQuietly(sock)
            reply
        } catch (e: Exception) {
            return SessionEnd(GatewayStatus.Reconnecting(describe(e)), gotThrough = false)
        }
        return when (val r = GatewayHandshake.parseEnrollReply(reply)) {
            is GatewayHandshake.EnrollReply.Ok -> {
                enr.store.phoneId = r.phoneId
                log("enrolled as phone ${r.phoneId} (${enr.name})")
                null
            }
            is GatewayHandshake.EnrollReply.Err -> {
                log("enrollment refused: ${r.reason}")
                val status = if (r.reason == REVOKED) GatewayStatus.Revoked(timing.enrollRetryMs)
                else GatewayStatus.EnrollRefused(r.reason, timing.enrollRetryMs)
                SessionEnd(status, gotThrough = false, waitMs = timing.enrollRetryMs)
            }
        }
    }

    private suspend fun runSession(net: Any): SessionEnd {
        val enr = enrollment
        if (enr != null && enr.store.phoneId == null) {
            enroll(net, enr)?.let { return it }
        }
        val (sock, reply) = try {
            exchange(net, GatewayHandshake.controlLine(token))
        } catch (e: Exception) {
            return SessionEnd(GatewayStatus.Reconnecting(describe(e)), gotThrough = false)
        }
        return when (val r = GatewayHandshake.parseControlReply(reply)) {
            is GatewayHandshake.ControlReply.Err -> {
                closeQuietly(sock)
                log("gateway refused: ${r.reason}")
                when {
                    r.reason == REVOKED ->
                        SessionEnd(GatewayStatus.Revoked(timing.enrollRetryMs), gotThrough = false, waitMs = timing.enrollRetryMs)
                    // A self-generated token the gateway no longer knows
                    // (its phone was deleted): enroll again with the same one.
                    r.reason == BAD_TOKEN && enr != null -> {
                        enr.store.phoneId = null
                        SessionEnd(GatewayStatus.Refused(r.reason), gotThrough = false)
                    }
                    else -> SessionEnd(GatewayStatus.Refused(r.reason), gotThrough = false)
                }
            }
            is GatewayHandshake.ControlReply.Ok -> {
                val reason = runControl(Session(sock, r.phoneId, r.sessionId, net), r.poolSize)
                SessionEnd(GatewayStatus.Reconnecting(reason), gotThrough = true)
            }
        }
    }

    /** Runs one accepted control connection until it drops; returns why it dropped. */
    private fun runControl(s: Session, poolSize: Int): String {
        synchronized(statusLock) {
            if (stopped) { s.end("stopped"); return "stopped" }
            session = s
        }
        log("connected as phone ${s.phoneId}, pool $poolSize")
        try {
            s.socket.soTimeout = 0
            sendHello(s)
            publishConnected(s)

            s.scope.launch { keepAlive(s) }
            s.scope.launch {
                link.network.first { it != s.net }
                s.end("Wi-Fi changed")
            }
            repeat(poolSize) { s.scope.launch { dataWorker(s) } }

            return readControl(s)
        } finally {
            s.end("control connection closed")
            synchronized(statusLock) { if (session === s) session = null }
        }
    }

    private fun sendHello(s: Session): Unit = synchronized(helloLock) {
        val info = runCatching(phoneInfo).getOrElse {
            log("phone info unavailable: $it")
            PhoneInfo(null, null, null)
        }
        s.send(
            GatewayMessage.Hello(appVersion, info.publicIp, info.carrier, info.tech, lastRotation.get()),
        )
    }

    private fun readControl(s: Session): String {
        val reader = s.socket.getInputStream().bufferedReader(Charsets.UTF_8)
        try {
            while (true) {
                val line = reader.readLine() ?: return s.endReason ?: "gateway closed the control connection"
                s.lastReceivedNs = System.nanoTime()
                if (line.isBlank()) continue
                when (val m = GatewayCodec.decode(line)) {
                    null -> log("ignoring malformed control line")
                    GatewayMessage.Ping -> s.send(GatewayMessage.Pong)
                    is GatewayMessage.Rotate -> rotate(s, m.id)
                    // Pong only refreshes lastReceivedNs. Unknown types are
                    // ignored for forward compatibility, and phone-to-gateway
                    // types have no meaning in this direction.
                    else -> Unit
                }
            }
        } catch (e: IOException) {
            return s.endReason ?: describe(e)
        }
    }

    /** Ping after [Timing.pingIntervalMs] of sending nothing; drop after [Timing.deadAfterMs] of hearing nothing. */
    private suspend fun keepAlive(s: Session) {
        val tick = (timing.pingIntervalMs / 4).coerceIn(10L, 1_000L)
        val pingNs = TimeUnit.MILLISECONDS.toNanos(timing.pingIntervalMs)
        val deadNs = TimeUnit.MILLISECONDS.toNanos(timing.deadAfterMs)
        while (s.alive) {
            delay(tick)
            val now = System.nanoTime()
            if (now - s.lastReceivedNs >= deadNs) {
                s.end("nothing from the gateway for ${timing.deadAfterMs / 1000} s")
                return
            }
            if (now - s.lastSentNs >= pingNs) s.send(GatewayMessage.Ping)
        }
    }

    private fun rotate(s: Session, id: Int) {
        val attempt = rotation.tryStart(
            scope,
            // Under the gate, before the rotation launches, so rotate_started
            // always precedes rotate_result on the wire.
            onStart = { s.send(GatewayMessage.RotateStarted(id)) },
            onDone = { result ->
                val report = RotationReport.of(id, result)
                lastRotation.set(report)
                log("rotation $id finished: $report")
                // Airplane mode usually took Wi-Fi and this control link down
                // meanwhile; the next hello carries the result then.
                session?.takeIf { it.alive }?.send(GatewayMessage.RotateResult(report))
            },
        )
        when (attempt) {
            is RotationGate.Attempt.Started -> log("rotation $id started")
            RotationGate.Attempt.Busy -> s.send(GatewayMessage.RotateRefused(id, RotationGate.BUSY))
            is RotationGate.Attempt.Blocked -> s.send(GatewayMessage.RotateRefused(id, attempt.reason))
        }
    }

    // ----------------------------------------------------------------- data

    /** Keeps one idle data connection open for [s], replacing it whenever it is claimed or lost. */
    private suspend fun dataWorker(s: Session) {
        while (s.alive) {
            val claimedSocket = try {
                openIdle(s)
            } catch (e: Exception) {
                if (s.alive) log("data connection failed: ${describe(e)}")
                null
            }
            if (claimedSocket != null) handOff(claimedSocket)
            else if (s.alive) delay(timing.dataRetryMs)
        }
    }

    /**
     * Open a data connection and idle it until the gateway claims it.
     * Returns the claimed socket, or null when it ended unclaimed.
     */
    private fun openIdle(s: Session): Socket? {
        val sock = dial(s.net)
        s.idleSockets.add(sock)
        var counted = false
        var handedOver = false
        try {
            // After the add: end() closes whatever is in the set, so a socket
            // dialled while the session was ending is caught by one side.
            if (!s.alive) return null
            sock.soTimeout = timing.handshakeTimeoutMs
            val input = sock.getInputStream()
            sock.getOutputStream().apply {
                write(GatewayHandshake.dataLine(s.sessionId).toByteArray(Charsets.US_ASCII))
                flush()
            }
            val line = GatewayHandshake.readLine(input) ?: throw IOException("gateway closed the data connection")
            val reply = GatewayHandshake.parseDataReply(line)
            if (reply is GatewayHandshake.DataReply.Err) {
                log("data connection refused: ${reply.reason}")
                return null
            }
            // The gateway sends 0x00 every 25 s while idle; hearing nothing
            // for this long means the connection is gone.
            sock.soTimeout = timing.deadAfterMs.toInt()
            s.idleCount.incrementAndGet()
            counted = true
            publishConnected(s)
            while (true) {
                when (val b = input.read()) {
                    -1 -> return null
                    KEEPALIVE -> continue
                    CLAIM -> {
                        handedOver = true
                        return sock
                    }
                    else -> throw IOException("unexpected byte 0x%02x on an idle data connection".format(b))
                }
            }
        } finally {
            s.idleSockets.remove(sock)
            if (counted) {
                s.idleCount.decrementAndGet()
                publishConnected(s)
            }
            if (!handedOver) closeQuietly(sock)
        }
    }

    private fun handOff(sock: Socket) {
        runCatching { sock.soTimeout = 0 }
        claimed.add(sock)
        // Same handshake as the idle set: stop() clears `stopped` first, then
        // sweeps `claimed`, so a claim racing it is closed by one side.
        if (stopped) {
            claimed.remove(sock)
            closeQuietly(sock)
            return
        }
        try {
            onClaimed(sock, scope).invokeOnCompletion { claimed.remove(sock) }
        } catch (e: Exception) {
            log("claimed connection failed to start: ${describe(e)}")
            claimed.remove(sock)
            closeQuietly(sock)
        }
    }

    // -------------------------------------------------------------- helpers

    /** A connected socket to the gateway over the link's network, with TLS when the URL says so. */
    private fun dial(net: Any): Socket {
        val raw = link.connect(net, endpoint.host, endpoint.port, timing.connectTimeoutMs)
        runCatching { raw.tcpNoDelay = true }
        runCatching { raw.keepAlive = true }
        if (!endpoint.tls) return raw
        try {
            val ssl = sslSocketFactory().createSocket(raw, endpoint.host, endpoint.port, true) as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            ssl.soTimeout = timing.handshakeTimeoutMs
            ssl.startHandshake()
            // SSLSocket checks the chain but not the name on Android; this is
            // the documented check (endpointIdentificationAlgorithm above is
            // the JSSE one, kept as a second line).
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(endpoint.host, ssl.session)) {
                throw SSLPeerUnverifiedException("certificate does not match ${endpoint.host}")
            }
            return ssl
        } catch (t: Throwable) {
            closeQuietly(raw)
            throw t
        }
    }

    private fun publish(status: GatewayStatus) = synchronized(statusLock) {
        if (!stopped) onStatus(status)
    }

    private fun publishConnected(s: Session) = synchronized(statusLock) {
        if (!stopped && s.alive) onStatus(GatewayStatus.Connected(s.phoneId, s.idleCount.get()))
    }

    private inner class Session(
        val socket: Socket,
        val phoneId: String,
        val sessionId: String,
        val net: Any,
    ) {
        /** Pinger, network watcher and pool workers. Not a child of the control read, so ending never waits on a dial. */
        val scope = CoroutineScope(this@GatewayTunnel.scope.coroutineContext + SupervisorJob(this@GatewayTunnel.scope.coroutineContext[Job]))
        @Volatile var alive = true
            private set
        @Volatile var endReason: String? = null
            private set
        @Volatile var lastSentNs = System.nanoTime()
        @Volatile var lastReceivedNs = System.nanoTime()
        val idleCount = AtomicInteger(0)
        val idleSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        private val out = socket.getOutputStream()

        /** Write one message; a failed write ends the session. */
        fun send(message: GatewayMessage) {
            val bytes = (GatewayCodec.encode(message) + "\n").toByteArray(Charsets.UTF_8)
            try {
                synchronized(this) {
                    out.write(bytes)
                    out.flush()
                }
                lastSentNs = System.nanoTime()
            } catch (e: IOException) {
                end("write failed: ${describe(e)}")
            }
        }

        /** Idempotent. Closes the control socket and every idle data connection; claimed ones keep running. */
        fun end(reason: String) {
            synchronized(statusLock) {
                if (!alive) return
                alive = false
                endReason = reason
            }
            scope.cancel()
            closeQuietly(socket)
            idleSockets.snapshot().forEach(::closeQuietly)
        }
    }

    companion object {
        private const val TAG = "GatewayTunnel"
        private const val REVOKED = "revoked"
        private const val BAD_TOKEN = "bad token"
        private const val KEEPALIVE = 0x00
        private const val CLAIM = 0x01

        private fun describe(e: Throwable): String =
            e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

        private fun closeQuietly(socket: Socket?) {
            runCatching { socket?.close() }
        }
    }
}
