package com.dataproxy.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.dataproxy.MainActivity
import com.dataproxy.R
import com.dataproxy.control.ControlServer
import com.dataproxy.network.AirplaneRestorer
import com.dataproxy.network.AirplaneToggle
import com.dataproxy.network.CellularNetworkProvider
import com.dataproxy.network.CellularTechMonitor
import com.dataproxy.network.GatewayEndpoint
import com.dataproxy.network.GatewayEnrollment
import com.dataproxy.network.GatewayPrefs
import com.dataproxy.network.GatewayStatus
import com.dataproxy.network.GatewayTunnel
import com.dataproxy.network.GatewayWatchdog
import com.dataproxy.network.IpRotator
import com.dataproxy.network.PhoneInfo
import com.dataproxy.network.PublicIpProbe
import com.dataproxy.network.PublicIpTracker
import com.dataproxy.network.RotationGate
import com.dataproxy.network.RotationReport
import com.dataproxy.network.ShizukuBinderRequest
import com.dataproxy.network.ShizukuReconnect
import com.dataproxy.network.ShizukuShell
import com.dataproxy.network.WifiNetworkLink
import com.dataproxy.network.gatewayConfigProblem
import com.dataproxy.proxy.AuthConfig
import com.dataproxy.proxy.ConnectionRegistry
import com.dataproxy.proxy.Socks5Connection
import com.dataproxy.proxy.Socks5Server
import com.dataproxy.proxy.SpeedSampler
import com.dataproxy.util.AndroidPhoneReads
import com.dataproxy.util.ByteFormatter
import com.dataproxy.util.RateUnit
import com.dataproxy.util.repairAirplaneRadios
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicReference

/**
 * Long-lived host for the SOCKS5 listener.
 *
 * Foreground because:
 * 1. We need to keep TCP accept loops + worker threads alive when the UI
 *    goes away.
 * 2. We hold a cellular [android.net.Network] reference, that gets revoked
 *    if the process drops out of the foreground importance bucket.
 *
 * UI binds with [LocalBinder] for state and start/stop control; everything
 * survives unbind because we [startForeground].
 */
class ProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Incremented by every [fullCleanup], i.e. on every start AND every stop.
     * Bumping only on start would leave a stop-with-no-restart exposed: a
     * stale onFatal would still match the current cycle and flip the UI from
     * Stopped to Error after the user deliberately stopped.
     *
     * A Socks5Server's accept loop can be
     * descheduled mid-teardown and resume after a stop+restart has already
     * completed; its onFatal would then tear down the server that replaced it,
     * leaving the UI in Error with a healthy proxy killed underneath. The
     * server's own latch narrows that to a single statement, this closes it,
     * because the check is on live service state rather than on the dead
     * server's fields.
     */
    private val cycleId = java.util.concurrent.atomic.AtomicLong(0L)

    private val cellular by lazy { CellularNetworkProvider(applicationContext) }
    private val registry = ConnectionRegistry()
    private val sampler = SpeedSampler()

    private val rotator by lazy {
        IpRotator(
            blocker = AirplaneToggle::blocker,
            currentIp = ::probeCellularIp,
            reconnect = ::cycleRadio,
            airplaneStuck = { airplaneStuckReason },
        )
    }

    /** Set by [cycleRadio] when the last cycle left airplane mode on; read by the rotator. */
    @Volatile private var airplaneStuckReason: String? = null

    /** The "off" command with a read-back of the setting and retries. Lazy: needs applicationContext. */
    private val airplaneRestorer by lazy {
        AirplaneRestorer(
            isOn = { AirplaneToggle.isOn(applicationContext) },
            disable = AirplaneToggle::disable,
            log = { Log.i(TAG, it) },
        )
    }

    /** One rotation at a time, whether the LAN ControlServer or the gateway asked. */
    private val rotationGate by lazy { RotationGate(rotator, onResult = ::rememberRotatedIp) }

    // Lazy for the same reason as `cellular`: applicationContext is null
    // during <init>.
    private val wifi by lazy { WifiNetworkLink(applicationContext) }
    private val techMonitor by lazy { CellularTechMonitor(applicationContext) }

    /** Repeated in every gateway hello; kept across proxy restarts. */
    private val lastGatewayRotation = AtomicReference<RotationReport?>(null)

    /** The public cellular IP for the gateway hello; there while the tunnel is. */
    @Volatile private var ipTracker: PublicIpTracker? = null

    private var server: Socks5Server? = null
    private var controlServer: ControlServer? = null
    @Volatile private var gateway: GatewayTunnel? = null
    private var gatewayWatchdogJob: Job? = null
    private var shizukuJob: Job? = null
    private var startJob: Job? = null
    private var publishJob: Job? = null
    private var cellularWatchJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow<State>(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()
    val devices: StateFlow<List<ConnectionRegistry.DeviceSummary>> = registry.devices
    val totals: StateFlow<ConnectionRegistry.Totals> = registry.totals
    val rates: StateFlow<SpeedSampler.Rates> = sampler.rates
    // Computed: defers cellular's by-lazy init until first read (post-onCreate).
    val cellularState: StateFlow<CellularNetworkProvider.State> get() = cellular.state

    private val _gatewayStatus = MutableStateFlow<GatewayStatus>(GatewayStatus.Off)
    val gatewayStatus: StateFlow<GatewayStatus> = _gatewayStatus.asStateFlow()

    sealed interface State {
        data object Stopped : State
        data class Starting(val bindAddress: String, val port: Int) : State
        data class Running(val bindAddress: String, val port: Int) : State
        /** Listener still bound; cellular link is gone, so outbound connects fail. */
        data class Paused(val bindAddress: String, val port: Int, val reason: String) : State
        data class Error(val message: String, val kind: ErrorKind = ErrorKind.Generic) : State

        enum class ErrorKind { Generic, MobileDataUnavailable, BindFailed }
    }

    inner class LocalBinder : Binder() {
        val service: ProxyService get() = this@ProxyService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val addr = intent.getStringExtra(EXTRA_BIND_ADDRESS) ?: "0.0.0.0"
                val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                startProxy(addr, port)
            }
            ACTION_STOP -> {
                stopProxy()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopProxy()
        scope.coroutineContext[Job]?.cancel()
    }

    // ----------------------------------------------------------------- control

    fun startProxy(bindAddress: String, port: Int) {
        if (_state.value is State.Running || _state.value is State.Starting) return

        // Clear-state + kill: wipe everything from any previous cycle before
        // we touch cellular again. Idempotent on a clean slate.
        fullCleanup()
        val myCycle = cycleId.get()

        _state.value = State.Starting(bindAddress, port)
        startForegroundNow(bindAddress, port)

        cellular.start()
        startJob = scope.launch {
            val net = cellular.awaitAvailable(15_000L)
            if (_state.value !is State.Starting) return@launch
            if (net == null) {
                _state.value = State.Error(
                    message = "Mobile data is unavailable. Turn it on to start the proxy.",
                    kind = State.ErrorKind.MobileDataUnavailable,
                )
                fullCleanup()
                stopForeground(STOP_FOREGROUND_REMOVE)
                return@launch
            }
            val srv = Socks5Server(
                bindAddress = bindAddress,
                port = port,
                cellular = cellular,
                registry = registry,
                onFatal = { e ->
                    if (cycleId.get() != myCycle) return@Socks5Server
                    // The listener can die after a successful bind (the accept
                    // loop giving up), so only report BindFailed when the bind
                    // is actually what failed, otherwise the UI blames the
                    // listen address for something unrelated.
                    _state.value = State.Error(
                        message = e.message ?: "Listener failed",
                        // Keyed on Starting, not Running: a bind failure is only
                        // observable while starting. Testing for Running would
                        // send the Paused case (cellular dropped, listener
                        // still bound, accept loop then dies) down the
                        // BindFailed branch and blame an address that bound
                        // successfully long ago.
                        kind = if (_state.value is State.Starting) State.ErrorKind.BindFailed
                        else State.ErrorKind.Generic,
                    )
                    fullCleanup()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                },
                authProvider = ::currentAuthConfig,
                maxConnectionsProvider = ::currentMaxConnections,
                preferIpv6Provider = ::currentPreferIpv6,
            )
            server = srv
            srv.start()
            // Everything from the staleness check above to here is
            // non-suspending, so cancelling startJob cannot stop it. A Stop
            // landing in that window ran fullCleanup() while srv.running was
            // still false, so server?.stop() early-returned and then nulled
            // the field, leaving a bound, accepting listener on the port with
            // nothing holding a reference to it. Only a force-stop cleared it,
            // and tapping Stop during the 15s cellular wait is the ordinary
            // way to hit it. Re-check the cycle now that the outcome is known.
            if (cycleId.get() != myCycle) {
                // Deliberately does NOT null `server`: this coroutine is the
                // stale one, so a write here could land after a successor has
                // already stored its own instance and would orphan it,
                // exactly the bug being fixed. The next fullCleanup() stops
                // this (a no-op once stopped) and clears the field safely.
                srv.stop()
                return@launch
            }
            if (srv.running) {
                startControlServer(bindAddress)
                startGateway()
                // Both change the IP through Shizuku.
                if (controlServer != null || gateway != null) startShizukuReconnect()
                _state.value = State.Running(bindAddress, port)
                acquireWakeLock()
                startSampling()
                startCellularWatch(bindAddress, port)
                updateNotification(bindAddress, port, totals.value, rates.value)
            }
        }
    }

    fun stopProxy() {
        _state.value = State.Stopped
        fullCleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * Cancel every coroutine, close the server and the gateway tunnel (with
     * its claimed connections), unregister the cellular and Wi-Fi callbacks,
     * drop the process network binding, and reset counters. Called
     * on both start (to wipe leftover state) and stop. Idempotent.
     */
    private fun fullCleanup() {
        cycleId.incrementAndGet()
        startJob?.cancel(); startJob = null
        publishJob?.cancel(); publishJob = null
        cellularWatchJob?.cancel(); cellularWatchJob = null
        server?.stop(); server = null
        controlServer?.stop(); controlServer = null
        ipTracker?.stop(); ipTracker = null
        gatewayWatchdogJob?.cancel(); gatewayWatchdogJob = null
        shizukuJob?.cancel(); shizukuJob = null
        gateway?.stop(); gateway = null
        wifi.stop()
        _gatewayStatus.value = GatewayStatus.Off
        cellular.stop()
        registry.reset()
        sampler.reset()
        releaseWakeLock()
    }

    /**
     * The `POST /rotate` listener beside the SOCKS5 one. Optional: when its
     * port is taken the proxy keeps running without remote rotation.
     */
    private fun startControlServer(bindAddress: String) {
        AirplaneToggle.requestPermissionIfNeeded()
        val ctl = ControlServer(
            bindAddress = bindAddress,
            port = ControlServer.DEFAULT_PORT,
            rotation = rotationGate,
            authProvider = ::currentAuthConfig,
        )
        try {
            ctl.start()
            controlServer = ctl
        } catch (e: IOException) {
            Log.w(TAG, "control server bind failed, rotation unavailable: ${e.message}")
            ctl.stop()
        }
    }

    /**
     * The call-in tunnel to the ODI gateway, when enabled on the Listen
     * screen. Settings are read here, once per proxy start. A bad URL or a
     * missing token shows as Misconfigured instead of a tunnel that can only
     * fail.
     */
    private fun startGateway() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!GatewayPrefs.enabled(prefs)) return
        val reads = AndroidPhoneReads(applicationContext)
        repairAirplaneRadios(reads, reads::writeAirplaneRadios) { Log.i(TAG, it) }
        val url = prefs.getString(PREF_GATEWAY_URL, null) ?: GatewayEndpoint.DEFAULT_URL
        // With an enroll key compiled in and no typed token, the phone uses
        // its own token and enrolls itself; never the user's field.
        val enrollment = if (GatewayPrefs.selfEnrollActive(prefs)) {
            GatewayEnrollment(
                key = GatewayPrefs.enrollKey,
                name = GatewayPrefs.deviceName(this),
                store = GatewayPrefs.phoneIdStore(prefs),
            )
        } else null
        val token = if (enrollment != null) GatewayPrefs.ensureSelfToken(prefs)
        else prefs.getString(PREF_GATEWAY_TOKEN, "")?.trim().orEmpty()
        gatewayConfigProblem(url, token)?.let {
            _gatewayStatus.value = GatewayStatus.Misconfigured(it)
            return
        }
        val endpoint = GatewayEndpoint.parse(url) ?: return

        val tracker = PublicIpTracker(
            scope = scope,
            lookup = ::probeCellularIp,
            onChange = { gateway?.phoneInfoChanged() },
            isRotating = { rotationGate.isRunning },
            log = { Log.i(TAG, it) },
        )
        ipTracker = tracker
        tracker.start(cellular.current())
        wifi.start()
        val tunnel = GatewayTunnel(
            endpoint = endpoint,
            token = token,
            appVersion = appVersion(),
            link = wifi,
            rotation = rotationGate,
            phoneInfo = ::gatewayPhoneInfo,
            // Same handler as a LAN client: cellular DNS, cellular-bound
            // outbound sockets, counted in the registry. Auth stays at its
            // Disabled default, the tunnel is already authenticated.
            onClaimed = { socket, tunnelScope ->
                Socks5Connection(
                    clientSocket = socket,
                    cellular = cellular,
                    registry = registry,
                    scope = tunnelScope,
                    preferIpv6Provider = ::currentPreferIpv6,
                    tunnelLabel = GATEWAY_DEVICE_LABEL,
                ).handle()
            },
            onStatus = { _gatewayStatus.value = it },
            lastRotation = lastGatewayRotation,
            enrollment = enrollment,
        )
        gateway = tunnel
        tunnel.start()
        val watchdog = GatewayWatchdog(
            status = _gatewayStatus,
            recover = ::recoverGatewayLink,
            log = { Log.i(TAG, "watchdog: $it") },
        )
        gatewayWatchdogJob = scope.launch { watchdog.run() }
    }

    /** Ask for Shizuku's binder while we have none, see [ShizukuReconnect]. */
    private fun startShizukuReconnect() {
        val reconnect = ShizukuReconnect(
            connected = ShizukuShell::running,
            request = { ShizukuBinderRequest.send(applicationContext) },
            onConnected = { ShizukuShell.remember(applicationContext) },
        )
        shizukuJob = scope.launch { reconnect.run() }
    }

    /**
     * The gateway link has been down for minutes: undo what usually causes
     * it. Airplane mode left on (after a rotation whose "off" failed), and a
     * Wi-Fi callback that never reported the network. The tunnel's wait on
     * [wifi] ends by itself when the network shows up again.
     */
    private suspend fun recoverGatewayLink() {
        try {
            if (rotationGate.isRunning) {
                Log.i(TAG, "watchdog: a rotation is running, leaving airplane mode alone")
            } else if (AirplaneToggle.isOn(applicationContext)) {
                Log.w(TAG, "watchdog: airplane mode is on, turning it off")
                val stuck = airplaneRestorer.ensureOff()
                Log.i(TAG, "watchdog: airplane mode " + (stuck?.let { "still on: $it" } ?: "is off"))
            } else {
                Log.i(TAG, "watchdog: airplane mode is off")
            }
            Log.i(TAG, "watchdog: re-registering the Wi-Fi callback")
            Log.i(TAG, "watchdog: " + wifi.reregister())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "watchdog recovery failed: $e")
        }
    }

    private fun gatewayPhoneInfo(): PhoneInfo {
        val (carrier, tech) = when (val t = techMonitor.current()) {
            is CellularTechMonitor.TechState.Tech -> t.operator.ifEmpty { null } to t.label
            is CellularTechMonitor.TechState.OperatorOnly -> t.operator to null
            else -> null to null
        }
        return PhoneInfo(publicIp = ipTracker?.ip, carrier = carrier, tech = tech)
    }

    private fun rememberRotatedIp(result: IpRotator.Result) {
        ipTracker?.rotationFinished(
            when (result) {
                is IpRotator.Result.Rotated -> result.newIp
                is IpRotator.Result.Unchanged -> result.ip
                else -> null
            },
        )
    }

    private fun appVersion(): String = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    /**
     * Airplane off and on, then wait for cellular to come back as a new
     * network. Our request stays registered throughout, so the callback
     * picks the new network up; the cellular watch shows Paused meanwhile.
     */
    private suspend fun cycleRadio(): Boolean {
        val old = cellular.current()
        airplaneStuckReason = null
        try {
            val stuck = AirplaneToggle.cycle(airplaneRestorer)
            if (stuck != null) {
                Log.e(TAG, "airplane mode stuck on after the cycle: $stuck")
                airplaneStuckReason = stuck
                return false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvocationTargetException) {
            Log.w(TAG, "Shizuku call failed: ${e.targetException}")
            return false
        } catch (e: Exception) {
            // Not just IllegalStateException: any escape would end the
            // rotation job with no result, and the gateway would never get
            // its rotate_result.
            Log.w(TAG, "airplane cycle failed: ${e.message}")
            return false
        }
        return cellular.awaitReplaced(old, 45_000L) != null
    }

    /**
     * Public IPv4 over cellular. A link that has just come back can fail
     * its first request (DNS or validation still settling), so try a few
     * times before reporting no mobile data.
     */
    private suspend fun probeCellularIp(): String? {
        repeat(3) {
            cellular.awaitAvailable(15_000L)
                ?.let { net -> withContext(Dispatchers.IO) { PublicIpProbe.fetch(net) } }
                ?.let { return it }
            delay(2_000L)
        }
        return null
    }

    /**
     * Listen for cellular drops while the proxy is up.
     * Drop → Paused (listener stays, new connects fail until data is back).
     * Recovery → back to Running.
     * Every network that comes up is also reported to the IP tracker.
     */
    private fun startCellularWatch(addr: String, port: Int) {
        cellularWatchJob?.cancel()
        cellularWatchJob = scope.launch {
            cellular.state.collect { cs ->
                val cur = _state.value
                when (cs) {
                    is CellularNetworkProvider.State.Available -> {
                        ipTracker?.networkAvailable(cs.network)
                        if (cur is State.Paused) {
                            _state.value = State.Running(addr, port)
                            updateNotification(addr, port, totals.value, rates.value)
                        }
                    }
                    is CellularNetworkProvider.State.Lost,
                    is CellularNetworkProvider.State.Unavailable -> {
                        if (cur is State.Running) {
                            _state.value = State.Paused(
                                addr, port,
                                "Waiting for mobile data",
                            )
                            updateNotification(addr, port, totals.value, rates.value)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    // -------------------------------------------------------------- foreground

    private fun startForegroundNow(addr: String, port: Int) {
        val notif = buildNotification(addr, port, totals.value, rates.value)
        if (Build.VERSION.SDK_INT >= 34) {
            // specialUse (not dataSync): dataSync foreground services can't be
            // started from a BOOT_COMPLETED receiver on Android 15+, which would
            // break auto-start-on-boot. specialUse is exempt from that rule and
            // works for both UI-initiated and boot-initiated starts. DataProxy
            // ships via GitHub, not Play, so the Play specialUse review gate
            // (which doesn't affect runtime) is a non-issue. See BootReceiver.
            startForeground(
                NOTIF_ID,
                notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startSampling() {
        publishJob = scope.launch {
            while (true) {
                val (up, down) = registry.snapshotBytes()
                sampler.sample(up, down)
                registry.publish()
                when (val s = _state.value) {
                    is State.Running -> updateNotification(s.bindAddress, s.port, totals.value, rates.value)
                    is State.Paused -> updateNotification(s.bindAddress, s.port, totals.value, rates.value)
                    else -> Unit
                }
                delay(1000L)
            }
        }
    }

    private fun updateNotification(
        addr: String, port: Int,
        totals: ConnectionRegistry.Totals,
        rates: SpeedSampler.Rates,
    ) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(addr, port, totals, rates))
    }

    private fun buildNotification(
        addr: String, port: Int,
        totals: ConnectionRegistry.Totals,
        rates: SpeedSampler.Rates,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val isPaused = _state.value is State.Paused
        val title = if (isPaused) "DataProxy · paused" else "DataProxy · $addr:$port"
        val rateUnit = RateUnit.fromKey(
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_RATE_UNIT, null)
        )
        val sub = if (isPaused) "Waiting for mobile data"
        else "${totals.active} conn  ·  ↑${rateText(rates.upBps, rateUnit)}  ↓${rateText(rates.downBps, rateUnit)}"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_proxy)
            .setContentTitle(title)
            .setContentText(sub)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_power, "Stop", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "DataProxy",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Ongoing proxy status"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun rateText(bytesPerSec: Long, unit: RateUnit): String {
        val (number, label) = ByteFormatter.rate(bytesPerSec, unit)
        return "$number$label"
    }

    /**
     * Read auth settings live from the same shared prefs the UI writes to.
     * Each new SOCKS5 connection re-reads, so toggling auth on the Auth
     * screen takes effect without restarting the proxy.
     */
    private fun currentAuthConfig(): AuthConfig {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        return AuthConfig(
            enabled = prefs.getBoolean(PREF_AUTH_ENABLED, false),
            username = prefs.getString(PREF_AUTH_USERNAME, "") ?: "",
            password = prefs.getString(PREF_AUTH_PASSWORD, "") ?: "",
        )
    }

    /**
     * Read the connection cap live, same reasoning as [currentAuthConfig]:
     * [Socks5Server] calls this on every accept(), so raising or lowering it
     * on the Listen screen takes effect immediately, no restart.
     */
    private fun currentMaxConnections(): Int =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getInt(PREF_MAX_CONNECTIONS, Socks5Server.DEFAULT_MAX_CONNECTIONS)

    /** Read live per connection, so the toggle needs no proxy restart. */
    private fun currentPreferIpv6(): Boolean =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(PREF_PREFER_IPV6, false)

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "DataProxy::ProxyWakeLock",
        ).apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.dataproxy.ACTION_START"
        const val ACTION_STOP = "com.dataproxy.ACTION_STOP"
        const val EXTRA_BIND_ADDRESS = "extra.bindAddress"
        const val EXTRA_PORT = "extra.port"
        const val DEFAULT_PORT = 1080

        private const val TAG = "ProxyService"
        private const val CHANNEL_ID = "dataproxy.status"
        private const val NOTIF_ID = 1001

        // Mirrored by [com.dataproxy.ui.viewmodel.MainViewModel], must match.
        const val PREFS_NAME = "dataproxy_prefs"
        const val PREF_AUTH_ENABLED = "auth_enabled"
        const val PREF_AUTH_USERNAME = "auth_username"
        const val PREF_AUTH_PASSWORD = "auth_password"
        // 0 means unlimited; see Socks5Server.DEFAULT_MAX_CONNECTIONS for the
        // default applied when this key is absent.
        const val PREF_MAX_CONNECTIONS = "max_connections"
        // Try IPv6 addresses before IPv4 when the cellular link has IPv6. Off by default.
        const val PREF_PREFER_IPV6 = "prefer_ipv6"
        // Last-chosen listen address + port. Written by MainViewModel; read by
        // BootReceiver so an auto-start uses the same endpoint as the UI.
        const val PREF_BIND_ADDRESS = "bind_address"
        const val PREF_PORT = "port"
        // Written by MainViewModel; read here fresh on every notification
        // rebuild so a toggle made while the proxy is running takes effect
        // on the next update without a restart.
        const val PREF_RATE_UNIT = "rate_unit"
        // Call-in gateway (Listen screen). Read once per proxy start.
        const val PREF_GATEWAY_ENABLED = "gateway_enabled"
        const val PREF_GATEWAY_URL = "gateway_url"
        const val PREF_GATEWAY_TOKEN = "gateway_token"
        /** True when the user typed the token themselves: ENROLL is then never sent. */
        const val PREF_GATEWAY_TOKEN_MANUAL = "gateway_token_manual"
        /** The self-generated token; kept when the user switches to a typed one. */
        const val PREF_GATEWAY_TOKEN_SELF = "gateway_token_self"
        /** The id the gateway returned at enrollment; ENROLL is sent only while this is unset. */
        const val PREF_GATEWAY_PHONE_ID = "gateway_phone_id"

        /** How tunnelled connections show on the Devices screen. */
        const val GATEWAY_DEVICE_LABEL = "Gateway"

        fun startIntent(ctx: Context, addr: String, port: Int) =
            Intent(ctx, ProxyService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_BIND_ADDRESS, addr)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context) =
            Intent(ctx, ProxyService::class.java).setAction(ACTION_STOP)
    }
}
