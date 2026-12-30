package com.dataproxy.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Drives [GatewayTunnel] against an in-process fake gateway over `tcp://`
 * on loopback. The claim handler is an echo, standing in for
 * Socks5Connection, so no Android Network is involved.
 */
class GatewayTunnelTest {

    private val gateway = FakeGateway()
    private val link = LoopbackLink()
    private val statuses = CopyOnWriteArrayList<GatewayStatus>()
    private val tunnels = mutableListOf<GatewayTunnel>()
    private val logs = CopyOnWriteArrayList<String>()
    private val statusFlow = MutableStateFlow<GatewayStatus>(GatewayStatus.Off)

    private class MemStore(override var phoneId: String?) : PhoneIdStore

    private fun enrolling(store: PhoneIdStore) = GatewayEnrollment(ENROLL_KEY, NAME, store)

    @After
    fun tearDown() {
        tunnels.forEach { it.stop() }
        gateway.close()
    }

    private val echo: (Socket, CoroutineScope) -> Job = { socket, scope ->
        scope.launch {
            socket.use { s ->
                val buf = ByteArray(1024)
                val input = s.getInputStream()
                val out = s.getOutputStream()
                while (true) {
                    val n = try { input.read(buf) } catch (e: IOException) { -1 }
                    if (n < 0) break
                    out.write(buf, 0, n)
                    out.flush()
                }
            }
        }
    }

    private fun tunnel(
        rotator: IpRotator = IpRotator(blocker = { null }, currentIp = { "1.1.1.1" }, reconnect = { true }),
        lastRotation: AtomicReference<RotationReport?> = AtomicReference(null),
        timing: GatewayTunnel.Timing = GatewayTunnel.Timing(
            pingIntervalMs = 10_000L,
            deadAfterMs = 30_000L,
            backoffMs = listOf(50L),
            dataRetryMs = 50L,
            connectTimeoutMs = 2_000,
            handshakeTimeoutMs = 2_000,
            enrollRetryMs = ENROLL_RETRY_MS,
        ),
        enrollment: GatewayEnrollment? = null,
        phoneInfo: () -> PhoneInfo = { PhoneInfo("1.1.1.1", "Hallon", "4G") },
    ): GatewayTunnel = GatewayTunnel(
        endpoint = GatewayEndpoint(tls = false, host = "127.0.0.1", port = gateway.port),
        token = TOKEN,
        appVersion = "1.4",
        link = link,
        rotation = RotationGate(rotator),
        phoneInfo = phoneInfo,
        onClaimed = echo,
        onStatus = { statuses.add(it); statusFlow.value = it },
        lastRotation = lastRotation,
        timing = timing,
        log = { logs.add(it); println("tunnel: $it") },
        enrollment = enrollment,
    ).also { tunnels += it; it.start() }

    // -------------------------------------------------------------- tests

    @Test
    fun `connects, keeps its pool, pipes a claimed connection, and replaces it`() {
        val t = tunnel()
        val control = gateway.nextControl()
        assertEquals("DPX1 CONTROL $TOKEN", control.firstLine)
        assertEquals(
            GatewayMessage.Hello("1.4", "1.1.1.1", "Hallon", "4G", null),
            control.nextMessage(),
        )

        val first = gateway.nextData()
        val second = gateway.nextData()
        assertEquals("DPX1 DATA $SESSION", first.firstLine)
        assertEquals("DPX1 DATA $SESSION", second.firstLine)
        waitFor("two idle") { statuses.lastOrNull() == GatewayStatus.Connected("7", 2) }

        // Keepalives are discarded; 0x01 claims; then the bytes are the
        // client's own and come back through the handler.
        first.sendBytes(0x00, 0x00, 0x01)
        first.sendBytes(*"\u0005\u0001\u0000hello".map { it.code }.toIntArray())
        assertEquals("\u0005\u0001\u0000hello", first.readExactly(8))

        // A claim opens a replacement, so the pool stays full.
        val replacement = gateway.nextData()
        assertEquals("DPX1 DATA $SESSION", replacement.firstLine)
        waitFor("pool back to two") { statuses.lastOrNull() == GatewayStatus.Connected("7", 2) }

        // Control drop: idle data connections close, the claimed one keeps piping.
        control.socket.close()
        assertTrue("idle closed", second.readsEof())
        assertTrue("replacement closed", replacement.readsEof())
        first.sendBytes(*"more".map { it.code }.toIntArray())
        assertEquals("more", first.readExactly(4))

        // And the phone reconnects with a fresh control connection.
        assertNotNull(gateway.nextControl())

        t.stop()
        assertEquals(GatewayStatus.Off, statuses.last())
        assertTrue("claimed closed on stop", first.readsEof())
    }

    @Test
    fun `a rotation result reaches the next hello after the link drops mid-rotation`() {
        val proceed = CompletableDeferred<Unit>()
        val ips = ArrayDeque(listOf("1.1.1.1", "2.2.2.2"))
        val rotator = IpRotator(
            blocker = { null },
            currentIp = { ips.removeFirst() },
            reconnect = {
                proceed.await()
                // Airplane mode: Wi-Fi goes away while the radio cycles.
                link.network.value = null
                true
            },
            clock = { 0L },
        )
        val lastRotation = AtomicReference<RotationReport?>(null)
        tunnel(rotator = rotator, lastRotation = lastRotation)

        val control = gateway.nextControl()
        control.nextMessage() // hello
        control.send("""{"type":"rotate","id":5}""")
        assertEquals(GatewayMessage.RotateStarted(5), control.nextMessage())
        proceed.complete(Unit)

        assertTrue("phone dropped the control link with Wi-Fi", control.readsEof())
        waitFor("rotation finished") { lastRotation.get() != null }
        waitFor("waiting for Wi-Fi") { statuses.lastOrNull() == GatewayStatus.WaitingForWifi }

        link.network.value = "wifi-2"
        val expected = RotationReport(5, "1.1.1.1", "2.2.2.2", 1, 0.0)
        val again = gateway.nextControl()
        assertEquals(expected, (again.nextMessage() as GatewayMessage.Hello).lastRotation)

        // Repeated in every hello until a newer rotation replaces it.
        again.socket.close()
        val third = gateway.nextControl()
        assertEquals(expected, (third.nextMessage() as GatewayMessage.Hello).lastRotation)
    }

    @Test
    fun `a result is sent on the control link when it survives the rotation`() {
        val ips = ArrayDeque(listOf("1.1.1.1", "3.3.3.3"))
        tunnel(rotator = IpRotator({ null }, { ips.removeFirst() }, { true }, clock = { 0L }))
        val control = gateway.nextControl()
        control.nextMessage() // hello
        control.send("""{"type":"rotate","id":9}""")
        assertEquals(GatewayMessage.RotateStarted(9), control.nextMessage())
        assertEquals(
            GatewayMessage.RotateResult(RotationReport(9, "1.1.1.1", "3.3.3.3", 1, 0.0)),
            control.nextMessage(),
        )
    }

    @Test
    fun `a second rotate is refused while one runs, and a blocker refuses outright`() {
        tunnel(rotator = IpRotator({ null }, { "1.1.1.1" }, { awaitCancellation() }))
        val control = gateway.nextControl()
        control.nextMessage() // hello
        control.send("""{"type":"rotate","id":1}""")
        assertEquals(GatewayMessage.RotateStarted(1), control.nextMessage())
        control.send("""{"type":"rotate","id":2}""")
        assertEquals(GatewayMessage.RotateRefused(2, RotationGate.BUSY), control.nextMessage())
    }

    @Test
    fun `a blocked rotator is refused with its reason`() {
        tunnel(rotator = IpRotator({ "Shizuku is not running" }, { "1.1.1.1" }, { true }))
        val control = gateway.nextControl()
        control.nextMessage() // hello
        control.send("""{"type":"rotate","id":3}""")
        assertEquals(GatewayMessage.RotateRefused(3, "Shizuku is not running"), control.nextMessage())
    }

    @Test
    fun `answers pings, ignores unknown types, pings when quiet, and drops a silent link`() {
        tunnel(
            timing = GatewayTunnel.Timing(
                pingIntervalMs = 200L,
                deadAfterMs = 1_000L,
                backoffMs = listOf(50L),
                dataRetryMs = 50L,
            ),
        )
        val control = gateway.nextControl()
        control.nextMessage() // hello
        control.send("""{"type":"something_new","x":1}""")
        control.send("not json")
        control.send("""{"type":"ping"}""")
        assertEquals(GatewayMessage.Pong, control.nextMessageSkipping(GatewayMessage.Ping))

        // Quiet from here on: the phone pings, then gives up and reconnects.
        assertEquals(GatewayMessage.Ping, control.nextMessage())
        assertTrue("dead link closed", control.readsEof(5_000))
        assertNotNull(gateway.nextControl())
    }

    @Test
    fun `an ERR reply shows as Refused and is retried`() {
        gateway.controlReply = "ERR bad token"
        tunnel()
        waitFor("refused") { statuses.contains(GatewayStatus.Refused("bad token")) }
        waitFor("retried") { gateway.controlAttempts.get() >= 2 }
        assertTrue(statuses.none { it is GatewayStatus.Connected })
    }

    @Test
    fun `waits for Wi-Fi before dialling`() {
        link.network.value = null
        tunnel()
        waitFor("waiting") { statuses.lastOrNull() == GatewayStatus.WaitingForWifi }
        Thread.sleep(200)
        assertEquals(0, gateway.controlAttempts.get())
        link.network.value = "wifi"
        assertNotNull(gateway.nextControl())
    }

    @Test
    fun `logs that it is waiting for Wi-Fi, and again at every interval`() {
        link.network.value = null
        tunnel(
            timing = GatewayTunnel.Timing(
                backoffMs = listOf(50L),
                dataRetryMs = 50L,
                waitLogMs = 100L,
            ),
        )
        waitFor("first log") { logs.contains("waiting for Wi-Fi") }
        waitFor("repeated log") { logs.count { it.startsWith("still waiting for Wi-Fi") } >= 2 }
        assertEquals(0, gateway.controlAttempts.get())
        // And the waiting stops when a network shows up.
        link.network.value = "wifi"
        assertNotNull(gateway.nextControl())
    }

    @Test
    fun `a watchdog that re-seeds Wi-Fi gets a tunnel that never saw the network to dial`() {
        // The missed-onAvailable case: Wi-Fi is up, the link never learned of it.
        link.network.value = null
        tunnel()
        waitFor("waiting") { statuses.lastOrNull() == GatewayStatus.WaitingForWifi }
        val resets = AtomicInteger(0)
        val watchdogScope = CoroutineScope(Dispatchers.Default)
        try {
            watchdogScope.launch {
                GatewayWatchdog(
                    status = statusFlow,
                    recover = {
                        resets.incrementAndGet()
                        link.network.value = "wifi"
                    },
                    downAfterMs = 400L,
                ).run()
            }
            Thread.sleep(150)
            assertEquals("not before the interval", 0, resets.get())
            assertEquals(0, gateway.controlAttempts.get())

            val control = gateway.nextControl()
            assertTrue(control.nextMessage() is GatewayMessage.Hello)
            assertTrue(resets.get() >= 1)
            waitFor("connected") { statuses.lastOrNull() is GatewayStatus.Connected }
        } finally {
            watchdogScope.cancel()
        }
    }

    @Test
    fun `a rotation that leaves airplane mode on still sends rotate_result with the reason`() {
        val rotator = IpRotator(
            blocker = { null },
            currentIp = { "1.1.1.1" },
            reconnect = { false },
            airplaneStuck = { "Shizuku is not running" },
        )
        tunnel(rotator = rotator)
        val control = gateway.nextControl()
        control.nextMessage() // hello
        control.send("""{"type":"rotate","id":4}""")
        assertEquals(GatewayMessage.RotateStarted(4), control.nextMessage())
        assertEquals(
            GatewayMessage.RotateResult(RotationReport(4, error = "airplane mode stuck on: Shizuku is not running")),
            control.nextMessage(),
        )
    }

    // ----------------------------------------------------- repeated hello

    private fun info(ip: String?) = PhoneInfo(ip, "Hallon", "4G")

    private fun Conn.nextIp(): String? = (nextMessage() as GatewayMessage.Hello).publicIp

    /** A ping answered next: nothing else was on its way. */
    private fun Conn.assertNothingPending() {
        Thread.sleep(100)
        send("""{"type":"ping"}""")
        assertEquals(GatewayMessage.Pong, nextMessage())
    }

    @Test
    fun `a fresh hello follows when the IP becomes known and when it changes, none when it is the same`() {
        val first = CompletableDeferred<String?>()
        var tunnel: GatewayTunnel? = null
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val tracker = PublicIpTracker(
                scope = scope,
                lookup = { first.await() },
                onChange = { tunnel?.phoneInfoChanged() },
                isRotating = { false },
            )
            tracker.start("net-1")
            tunnel = tunnel(phoneInfo = { info(tracker.ip) })
            val control = gateway.nextControl()
            assertEquals(null, control.nextIp())

            first.complete("5.5.5.5")
            assertEquals("5.5.5.5", control.nextIp())
            tracker.rotationFinished("6.6.6.6")
            assertEquals("6.6.6.6", control.nextIp())
            tracker.rotationFinished("6.6.6.6")
            control.assertNothingPending()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a change while the first hello is being built is not overtaken by it`() {
        val ip = AtomicReference("1.1.1.1")
        val reading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val t = tunnel(phoneInfo = {
            val read = ip.get()
            if (calls.getAndIncrement() == 0) {
                reading.countDown()
                proceed.await(3, TimeUnit.SECONDS)
            }
            info(read)
        })
        val control = gateway.nextControl()
        assertTrue(reading.await(3, TimeUnit.SECONDS))
        ip.set("2.2.2.2")
        t.phoneInfoChanged() // returns at once although the first hello is stuck
        Thread.sleep(200)
        proceed.countDown()
        assertEquals("1.1.1.1", control.nextIp())
        assertEquals("2.2.2.2", control.nextIp())
    }

    @Test
    fun `concurrent changes never leave an old IP as the last hello`() {
        val version = AtomicInteger(0)
        val t = tunnel(phoneInfo = {
            val read = version.get()
            // Widens the gap between reading and writing.
            Thread.sleep(ThreadLocalRandom.current().nextLong(4))
            info("$read")
        })
        val control = gateway.nextControl()
        assertEquals("0", control.nextIp())
        val changes = 40
        (1..changes).map {
            thread {
                version.incrementAndGet()
                t.phoneInfoChanged()
            }
        }.forEach { it.join() }
        val sent = List(changes) { control.nextIp()!!.toInt() }
        assertEquals("an older IP followed a newer one: $sent", sent.sorted(), sent)
        assertEquals(changes, sent.last())
    }

    @Test
    fun `phoneInfoChanged without a live session does nothing`() {
        link.network.value = null
        val t = tunnel()
        waitFor("waiting") { statuses.lastOrNull() == GatewayStatus.WaitingForWifi }
        t.phoneInfoChanged()
        link.network.value = "wifi"
        val control = gateway.nextControl()
        assertEquals("1.1.1.1", control.nextIp())
        control.assertNothingPending()
        t.stop()
        t.phoneInfoChanged()
        assertTrue(control.readsEof())
    }

    // --------------------------------------------------------- enrollment

    @Test
    fun `first run enrolls, then connects with CONTROL`() {
        val store = MemStore(null)
        tunnel(enrollment = enrolling(store))
        val control = gateway.nextControl()
        assertEquals(listOf("ENROLL", "CONTROL"), gateway.handshakes.take(2))
        assertEquals("DPX1 ENROLL $ENROLL_KEY $TOKEN $NAME", gateway.enrollLines.single())
        assertEquals("DPX1 CONTROL $TOKEN", control.firstLine)
        assertEquals("7", store.phoneId)
        assertTrue(control.nextMessage() is GatewayMessage.Hello)
        waitFor("connected") { statuses.lastOrNull() is GatewayStatus.Connected }
        assertTrue(statuses.contains(GatewayStatus.Enrolling))
        // The shared key never reaches the logs or the status values.
        assertTrue(logs.none { it.contains(ENROLL_KEY) })
        assertTrue(statuses.none { it.toString().contains(ENROLL_KEY) })
    }

    @Test
    fun `no ENROLL once a phone id is remembered`() {
        val store = MemStore("7")
        tunnel(enrollment = enrolling(store))
        gateway.nextControl()
        assertEquals(0, gateway.enrollAttempts.get())
        assertEquals(listOf("CONTROL"), gateway.handshakes.take(1))
        assertTrue(statuses.none { it == GatewayStatus.Enrolling })
    }

    @Test
    fun `a bad token on CONTROL clears the id and enrolls again with the same token`() {
        val store = MemStore("9")
        gateway.controlReply = "ERR bad token"
        tunnel(enrollment = enrolling(store))
        waitFor("re-enrolled") { gateway.enrollAttempts.get() >= 1 }
        assertEquals("DPX1 ENROLL $ENROLL_KEY $TOKEN $NAME", gateway.enrollLines.first())
        assertEquals("CONTROL", gateway.handshakes.first())
        assertEquals("ENROLL", gateway.handshakes[1])
        // Once the gateway knows the token again, CONTROL goes through.
        gateway.controlReply = "OK 7 $SESSION 2"
        gateway.nextControl()
        assertEquals("7", store.phoneId)
    }

    @Test
    fun `a bad token with a typed token is not re-enrolled`() {
        gateway.controlReply = "ERR bad token"
        tunnel()
        waitFor("retried") { gateway.controlAttempts.get() >= 2 }
        assertEquals(0, gateway.enrollAttempts.get())
        assertTrue(statuses.contains(GatewayStatus.Refused("bad token")))
    }

    @Test
    fun `revoked on CONTROL is shown and retried at the long interval`() {
        val store = MemStore("7")
        gateway.controlReply = "ERR revoked"
        tunnel(enrollment = enrolling(store))
        waitFor("revoked") { statuses.contains(GatewayStatus.Revoked(ENROLL_RETRY_MS)) }
        waitFor("retried") { gateway.controlAttempts.get() >= 2 }
        val gap = gateway.controlTimesNs[1] - gateway.controlTimesNs[0]
        assertTrue("gap ${gap / 1_000_000} ms", gap >= (ENROLL_RETRY_MS - 50) * 1_000_000)
        assertEquals("7", store.phoneId)
        assertEquals(0, gateway.enrollAttempts.get())
    }

    @Test
    fun `an ENROLL refusal is shown and retried at the long interval, not the backoff`() {
        val store = MemStore(null)
        gateway.enrollReply = "ERR bad enroll key"
        tunnel(enrollment = enrolling(store))
        waitFor("refused") {
            statuses.contains(GatewayStatus.EnrollRefused("bad enroll key", ENROLL_RETRY_MS))
        }
        waitFor("retried") { gateway.enrollAttempts.get() >= 2 }
        val gap = gateway.enrollTimesNs[1] - gateway.enrollTimesNs[0]
        assertTrue("gap ${gap / 1_000_000} ms", gap >= (ENROLL_RETRY_MS - 50) * 1_000_000)
        assertEquals(0, gateway.controlAttempts.get())
        assertEquals(null, store.phoneId)
        assertTrue(logs.none { it.contains(ENROLL_KEY) })
    }

    @Test
    fun `revoked on ENROLL shows as revoked`() {
        gateway.enrollReply = "ERR revoked"
        tunnel(enrollment = enrolling(MemStore(null)))
        waitFor("revoked") { statuses.contains(GatewayStatus.Revoked(ENROLL_RETRY_MS)) }
        assertEquals(0, gateway.controlAttempts.get())
    }

    @Test
    fun `without an enrollment, which covers an empty key and a typed token, ENROLL is never sent`() {
        tunnel()
        gateway.nextControl()
        Thread.sleep(100)
        assertEquals(0, gateway.enrollAttempts.get())
        assertTrue(gateway.handshakes.none { it == "ENROLL" })
        assertTrue(statuses.none { it == GatewayStatus.Enrolling })
    }

    // ------------------------------------------------------------ helpers

    private fun waitFor(what: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what; statuses: $statuses")
            Thread.sleep(10)
        }
    }

    private class LoopbackLink : GatewayLink {
        override val network = MutableStateFlow<Any?>("wifi")
        override fun connect(network: Any, host: String, port: Int, timeoutMs: Int): Socket =
            Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeoutMs) }
    }

    /** One accepted connection on the fake gateway, after its handshake line. */
    private class Conn(val socket: Socket, val firstLine: String) {
        private val input = socket.getInputStream()
        private val out = socket.getOutputStream()

        fun send(line: String) {
            out.write("$line\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun sendBytes(vararg bytes: Int) {
            out.write(bytes.map { it.toByte() }.toByteArray())
            out.flush()
        }

        fun nextMessage(): GatewayMessage {
            val line = GatewayHandshake.readLine(input) ?: failNow("connection closed")
            return GatewayCodec.decode(line) ?: failNow("undecodable: $line")
        }

        fun nextMessageSkipping(skip: GatewayMessage): GatewayMessage {
            while (true) {
                val m = nextMessage()
                if (m != skip) return m
            }
        }

        fun readExactly(n: Int): String {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) fail("EOF after $off bytes")
                off += r
            }
            return String(buf, Charsets.ISO_8859_1)
        }

        /** True once the phone closes this connection (EOF or reset) within [timeoutMs]. */
        fun readsEof(timeoutMs: Int = 3_000): Boolean {
            socket.soTimeout = timeoutMs
            return try {
                @Suppress("ControlFlowWithEmptyBody")
                while (input.read() >= 0) { }
                true
            } catch (e: SocketTimeoutException) {
                false
            } catch (e: IOException) {
                true
            }
        }
    }

    private class FakeGateway : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        @Volatile var controlReply = "OK 7 $SESSION 2"
        @Volatile var enrollReply = "OK 7"
        val controlAttempts = AtomicInteger(0)
        val enrollAttempts = AtomicInteger(0)
        /** The verb of every handshake line received, in order: ENROLL, CONTROL, DATA. */
        val handshakes = CopyOnWriteArrayList<String>()
        val enrollLines = CopyOnWriteArrayList<String>()
        val controlTimesNs = CopyOnWriteArrayList<Long>()
        val enrollTimesNs = CopyOnWriteArrayList<Long>()
        private val controls = LinkedBlockingQueue<Conn>()
        private val datas = LinkedBlockingQueue<Conn>()
        private val accepted = CopyOnWriteArrayList<Socket>()

        init {
            thread(isDaemon = true, name = "fake-gateway") {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (e: IOException) { break }
                    accepted += s
                    thread(isDaemon = true) { classify(s) }
                }
            }
        }

        private fun classify(s: Socket) {
            try {
                s.soTimeout = 5_000
                val line = GatewayHandshake.readLine(s.getInputStream()) ?: return
                val conn = Conn(s, line)
                handshakes += line.split(' ').getOrElse(1) { "" }
                when {
                    line.startsWith("DPX1 ENROLL ") -> {
                        enrollLines += line
                        enrollTimesNs += System.nanoTime()
                        enrollAttempts.incrementAndGet()
                        conn.send(enrollReply)
                        s.close()
                    }
                    line.startsWith("DPX1 CONTROL ") -> {
                        controlTimesNs += System.nanoTime()
                        controlAttempts.incrementAndGet()
                        val reply = controlReply
                        conn.send(reply)
                        if (reply.startsWith("ERR")) s.close() else controls.put(conn)
                    }
                    line.startsWith("DPX1 DATA ") -> {
                        conn.send("OK")
                        datas.put(conn)
                    }
                    else -> s.close()
                }
            } catch (e: IOException) {
                runCatching { s.close() }
            }
        }

        fun nextControl(): Conn = controls.poll(5, TimeUnit.SECONDS) ?: failNow("no control connection")
        fun nextData(): Conn = datas.poll(5, TimeUnit.SECONDS) ?: failNow("no data connection")

        override fun close() {
            runCatching { server.close() }
            accepted.forEach { runCatching { it.close() } }
        }
    }

    companion object {
        private fun failNow(message: String): Nothing = throw AssertionError(message)

        private const val TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcde"
        private const val ENROLL_KEY = "enroll-key-not-real-9f2c"
        private const val NAME = "pixel-4-3f9c21"
        private const val ENROLL_RETRY_MS = 400L
        private const val SESSION ="0123456789abcdef0123456789abcdef"
    }
}
