package com.dataproxy.ui.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dataproxy.assistant.AssistantAirplane
import com.dataproxy.network.CellularNetworkProvider
import com.dataproxy.network.CellularTechMonitor
import com.dataproxy.network.GatewayEndpoint
import com.dataproxy.network.GatewayPrefs
import com.dataproxy.network.GatewayStatus
import com.dataproxy.network.NetworkInterfaceLister
import com.dataproxy.network.ShizukuBinderRequest
import com.dataproxy.network.ShizukuShell
import com.dataproxy.network.ShizukuStatus
import com.dataproxy.proxy.ConnectionRegistry
import com.dataproxy.proxy.Socks5Server
import com.dataproxy.proxy.SpeedSampler
import com.dataproxy.service.ProxyService
import com.dataproxy.ui.components.PhoneSetupFacts
import com.dataproxy.ui.components.PhoneSetupState
import com.dataproxy.ui.components.ShizukuAction
import com.dataproxy.ui.components.phoneSetupState
import com.dataproxy.ui.theme.ThemeMode
import com.dataproxy.util.AndroidPhoneReads
import com.dataproxy.util.AntiKillPreferences
import com.dataproxy.util.PhoneSetup
import com.dataproxy.util.RateUnit
import com.dataproxy.util.SetupStep
import com.dataproxy.util.keepsWifi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs: SharedPreferences =
        app.getSharedPreferences(ProxyService.PREFS_NAME, Context.MODE_PRIVATE)

    private val _bindAddress = MutableStateFlow(
        prefs.getString(ProxyService.PREF_BIND_ADDRESS, "0.0.0.0") ?: "0.0.0.0"
    )
    val bindAddress: StateFlow<String> = _bindAddress.asStateFlow()

    private val _port = MutableStateFlow(prefs.getInt(ProxyService.PREF_PORT, ProxyService.DEFAULT_PORT))
    val port: StateFlow<Int> = _port.asStateFlow()

    private val _interfaces = MutableStateFlow<List<NetworkInterfaceLister.Candidate>>(emptyList())
    val interfaces: StateFlow<List<NetworkInterfaceLister.Candidate>> = _interfaces.asStateFlow()

    private val _serviceState = MutableStateFlow<ProxyService.State>(ProxyService.State.Stopped)
    val serviceState: StateFlow<ProxyService.State> = _serviceState.asStateFlow()

    private val _devices = MutableStateFlow<List<ConnectionRegistry.DeviceSummary>>(emptyList())
    val devices: StateFlow<List<ConnectionRegistry.DeviceSummary>> = _devices.asStateFlow()

    private val _totals = MutableStateFlow(ConnectionRegistry.Totals(0L, 0L, 0))
    val totals: StateFlow<ConnectionRegistry.Totals> = _totals.asStateFlow()

    private val _rates = MutableStateFlow(SpeedSampler.Rates(0L, 0L))
    val rates: StateFlow<SpeedSampler.Rates> = _rates.asStateFlow()

    private val _cellular =
        MutableStateFlow<CellularNetworkProvider.State>(CellularNetworkProvider.State.Idle)
    val cellular: StateFlow<CellularNetworkProvider.State> = _cellular.asStateFlow()

    private val techMonitor = CellularTechMonitor(app).also { it.start(viewModelScope) }
    val cellularTech: StateFlow<CellularTechMonitor.TechState> = techMonitor.state

    private val _authEnabled = MutableStateFlow(
        prefs.getBoolean(ProxyService.PREF_AUTH_ENABLED, false)
    )
    val authEnabled: StateFlow<Boolean> = _authEnabled.asStateFlow()

    private val _authUsername = MutableStateFlow(
        prefs.getString(ProxyService.PREF_AUTH_USERNAME, "") ?: ""
    )
    val authUsername: StateFlow<String> = _authUsername.asStateFlow()

    private val _authPassword = MutableStateFlow(
        prefs.getString(ProxyService.PREF_AUTH_PASSWORD, "") ?: ""
    )
    val authPassword: StateFlow<String> = _authPassword.asStateFlow()

    private val _maxConnections = MutableStateFlow(
        prefs.getInt(ProxyService.PREF_MAX_CONNECTIONS, Socks5Server.DEFAULT_MAX_CONNECTIONS)
    )
    val maxConnections: StateFlow<Int> = _maxConnections.asStateFlow()

    private val _preferIpv6 = MutableStateFlow(
        prefs.getBoolean(ProxyService.PREF_PREFER_IPV6, false)
    )
    val preferIpv6: StateFlow<Boolean> = _preferIpv6.asStateFlow()

    /** True when an enroll key is compiled in: the card offers self-enrollment. */
    val gatewayEnrollAvailable: Boolean = GatewayPrefs.enrollAvailable

    /** The name this phone enrolls under, e.g. pixel-4-3f9c21. */
    val gatewayName: String = GatewayPrefs.deviceName(app)

    private val _gatewayManual = MutableStateFlow(
        // Also adopts a token typed before enrollment existed, and makes the
        // phone's own token on first launch.
        if (!gatewayEnrollAvailable) false
        else if (GatewayPrefs.selfEnrollActive(prefs)) {
            GatewayPrefs.ensureSelfToken(prefs)
            false
        } else true
    )
    /** The user types the token instead of self-enrolling. */
    val gatewayManual: StateFlow<Boolean> = _gatewayManual.asStateFlow()

    private val _gatewayEnabled = MutableStateFlow(
        GatewayPrefs.enabled(prefs)
    )
    val gatewayEnabled: StateFlow<Boolean> = _gatewayEnabled.asStateFlow()

    private val _gatewayUrl = MutableStateFlow(
        prefs.getString(ProxyService.PREF_GATEWAY_URL, null) ?: GatewayEndpoint.DEFAULT_URL
    )
    val gatewayUrl: StateFlow<String> = _gatewayUrl.asStateFlow()

    private val _gatewayToken = MutableStateFlow(
        prefs.getString(ProxyService.PREF_GATEWAY_TOKEN, "") ?: ""
    )
    val gatewayToken: StateFlow<String> = _gatewayToken.asStateFlow()

    private val _gatewayStatus = MutableStateFlow<GatewayStatus>(GatewayStatus.Off)
    val gatewayStatus: StateFlow<GatewayStatus> = _gatewayStatus.asStateFlow()

    private val _themeMode = MutableStateFlow(
        ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, null))
    )
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _rateUnit = MutableStateFlow(
        RateUnit.fromKey(prefs.getString(ProxyService.PREF_RATE_UNIT, null))
    )
    val rateUnit: StateFlow<RateUnit> = _rateUnit.asStateFlow()

    private val _autoStartOnBoot = MutableStateFlow(AntiKillPreferences.autoStartOnBoot(app))
    val autoStartOnBoot: StateFlow<Boolean> = _autoStartOnBoot.asStateFlow()

    /** The Anti-Kill screen's Gateway phone card; null when there is none to show. */
    private val _phoneSetup = MutableStateFlow<PhoneSetupState?>(null)
    val phoneSetup: StateFlow<PhoneSetupState?> = _phoneSetup.asStateFlow()

    private val phoneReads = AndroidPhoneReads(app)
    private var setupRunning = false
    private var setupFailures = emptyMap<SetupStep, String>()
    private var shizukuAskedAt = 0L

    private var bound: ProxyService? = null
    private val collectors = mutableListOf<Job>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? ProxyService.LocalBinder)?.service ?: return
            bound = service
            mirror(service)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            bound = null
            collectors.forEach { it.cancel() }
            collectors.clear()
        }
    }

    private fun mirror(service: ProxyService) {
        collectors.forEach { it.cancel() }
        collectors.clear()
        collectors += service.state.onEach { _serviceState.value = it }.launchIn(viewModelScope)
        collectors += service.devices.onEach { _devices.value = it }.launchIn(viewModelScope)
        collectors += service.totals.onEach { _totals.value = it }.launchIn(viewModelScope)
        collectors += service.rates.onEach { _rates.value = it }.launchIn(viewModelScope)
        collectors += service.cellularState.onEach { _cellular.value = it }.launchIn(viewModelScope)
        collectors += service.gatewayStatus.onEach { _gatewayStatus.value = it }.launchIn(viewModelScope)
    }

    fun bind() {
        val ctx = getApplication<Application>()
        ctx.bindService(
            Intent(ctx, ProxyService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
    }

    fun unbind() {
        val ctx = getApplication<Application>()
        runCatching { ctx.unbindService(connection) }
        collectors.forEach { it.cancel() }
        collectors.clear()
        bound = null
    }

    fun refreshInterfaces() {
        _interfaces.value = NetworkInterfaceLister.list()
    }

    fun selectBindAddress(addr: String) {
        _bindAddress.value = addr
        prefs.edit().putString(ProxyService.PREF_BIND_ADDRESS, addr).apply()
    }

    fun selectPort(p: Int) {
        _port.value = p
        prefs.edit().putInt(ProxyService.PREF_PORT, p).apply()
    }

    fun setAuthEnabled(enabled: Boolean) {
        _authEnabled.value = enabled
        prefs.edit().putBoolean(ProxyService.PREF_AUTH_ENABLED, enabled).apply()
    }

    fun setAuthUsername(value: String) {
        _authUsername.value = value
        prefs.edit().putString(ProxyService.PREF_AUTH_USERNAME, value).apply()
    }

    fun setAuthPassword(value: String) {
        _authPassword.value = value
        prefs.edit().putString(ProxyService.PREF_AUTH_PASSWORD, value).apply()
    }

    /** Clamped to >= 0. 0 means unlimited, same sentinel Socks5Server reads. */
    fun setMaxConnections(value: Int) {
        val clamped = value.coerceAtLeast(0)
        _maxConnections.value = clamped
        prefs.edit().putInt(ProxyService.PREF_MAX_CONNECTIONS, clamped).apply()
    }

    fun setPreferIpv6(enabled: Boolean) {
        _preferIpv6.value = enabled
        prefs.edit().putBoolean(ProxyService.PREF_PREFER_IPV6, enabled).apply()
    }

    fun setGatewayEnabled(enabled: Boolean) {
        _gatewayEnabled.value = enabled
        prefs.edit().putBoolean(ProxyService.PREF_GATEWAY_ENABLED, enabled).apply()
    }

    fun setGatewayUrl(value: String) {
        _gatewayUrl.value = value
        prefs.edit().putString(ProxyService.PREF_GATEWAY_URL, value).apply()
    }

    /** Switch between self-enrollment and a token the user types. */
    fun setGatewayManual(manual: Boolean) {
        _gatewayToken.value = GatewayPrefs.setManual(prefs, manual)
        _gatewayManual.value = manual
    }

    fun setGatewayToken(value: String) {
        _gatewayToken.value = value
        prefs.edit().putString(ProxyService.PREF_GATEWAY_TOKEN, value).apply()
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        AntiKillPreferences.setAutoStartOnBoot(getApplication(), enabled)
        _autoStartOnBoot.value = enabled
    }

    /** Read the phone again for the card; the screen calls this while it is open. */
    fun refreshPhoneSetup() {
        viewModelScope.launch { updatePhoneSetup() }
    }

    private suspend fun updatePhoneSetup() {
        val app = getApplication<Application>()
        val facts = withContext(Dispatchers.Default) {
            val shizuku = ShizukuShell.status(app)
            // With the proxy off nobody else asks, and Shizuku started just now
            // would go unnoticed.
            val now = SystemClock.elapsedRealtime()
            if (shizuku == ShizukuStatus.NotRunning && now - shizukuAskedAt >= SHIZUKU_ASK_MS) {
                shizukuAskedAt = now
                ShizukuBinderRequest.send(app)
            }
            ShizukuShell.remember(app)
            val assistant = phoneReads.isAssistant()
            PhoneSetupFacts(
                gatewayEnabled = _gatewayEnabled.value,
                assistant = assistant,
                assistantStarting = assistant && !AssistantAirplane.active(app),
                wasAssistant = AssistantAirplane.wasRole(app),
                shizuku = shizuku,
                allowedBefore = ShizukuShell.allowedBefore(app),
                restartedSinceShizuku = ShizukuShell.restartedSinceSeen(app),
                wifiStaysOn = keepsWifi(phoneReads.airplaneRadios()),
                secureSettings = phoneReads.hasSecureSettings(),
                notifications = phoneReads.notificationsAllowed(),
                battery = phoneReads.batteryExempt(),
                gateway = _gatewayStatus.value,
                selfEnrolled = gatewayEnrollAvailable && !_gatewayManual.value,
            )
        }
        _phoneSetup.value = phoneSetupState(
            facts.copy(busy = setupRunning, failures = setupFailures),
        )
    }

    fun runPhoneSetup() {
        if (setupRunning) return
        setupRunning = true
        setupFailures = emptyMap()
        viewModelScope.launch {
            try {
                updatePhoneSetup()
                val app = getApplication<Application>()
                val setup = PhoneSetup(
                    ShizukuShell, phoneReads, app.packageName,
                    enableAssistant = { AssistantAirplane.setComponentsEnabled(app, it) },
                )
                setupFailures = withContext(Dispatchers.Default) { setup.run() }
            } finally {
                setupRunning = false
            }
            updatePhoneSetup()
        }
    }

    fun onShizukuAction(action: ShizukuAction) {
        val app = getApplication<Application>()
        // Each of these can fail on a phone without a browser or a launcher
        // entry; the card then simply stays as it was.
        runCatching {
            when (action) {
                ShizukuAction.Allow -> ShizukuShell.requestPermission()
                ShizukuAction.Download -> app.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD_URL))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                ShizukuAction.Open -> app.startActivity(
                    checkNotNull(app.packageManager.getLaunchIntentForPackage(ShizukuShell.PACKAGE))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }.onFailure { Log.w("MainViewModel", "Shizuku action $action failed: $it") }
    }

    fun cycleThemeMode() {
        val next = when (_themeMode.value) {
            ThemeMode.System -> ThemeMode.Light
            ThemeMode.Light -> ThemeMode.Dark
            ThemeMode.Dark -> ThemeMode.System
        }
        _themeMode.value = next
        prefs.edit().putString(KEY_THEME_MODE, next.key).apply()
    }

    fun cycleRateUnit() {
        val next = if (_rateUnit.value == RateUnit.BytesPerSecond) RateUnit.Mbps else RateUnit.BytesPerSecond
        _rateUnit.value = next
        prefs.edit().putString(ProxyService.PREF_RATE_UNIT, next.key).apply()
    }

    fun start() {
        runCatching {
            val ctx = getApplication<Application>()
            val intent = ProxyService.startIntent(ctx, _bindAddress.value, _port.value)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }
    }

    fun stop() {
        val ctx = getApplication<Application>()
        ctx.startService(ProxyService.stopIntent(ctx))
    }

    override fun onCleared() {
        super.onCleared()
        techMonitor.stop()
        unbind()
    }

    companion object {
        private const val KEY_THEME_MODE = "theme_mode"
        private const val SHIZUKU_ASK_MS = 3_000L
        private const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    }
}
