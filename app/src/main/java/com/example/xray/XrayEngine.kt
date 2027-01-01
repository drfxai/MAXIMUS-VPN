package com.example.xray

import com.example.core.AppResult
import com.example.core.VpnException
import com.example.data.model.AppSettings
import com.example.data.model.EngineType
import com.example.data.model.TrafficStats
import com.example.data.model.VlessProfile
import com.example.vpn.engine.VpnEngine
import com.example.vpn.engine.NativeTunVpnEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL

interface XrayEngine : VpnEngine {
    fun start(configJson: String, protectFd: (Int) -> Boolean): AppResult<Unit>
    fun restart(configJson: String, protectFd: (Int) -> Boolean): AppResult<Unit>
}

class XrayEngineImpl private constructor() : XrayEngine, NativeTunVpnEngine {

    companion object {
        val instance: XrayEngine by lazy { XrayEngineImpl() }
        const val ENGINE_VERSION = "Xray-core via XTLS/libXray v26.12.31"
    }

    override val engineType: EngineType = EngineType.XRAY
    override val engineVersion: String = ENGINE_VERSION

    private val isRunningFlag = AtomicBoolean(false)

    /**
     * True from the moment runXray is called until stopXray returns. libXray holds one lock for its core
     * and for every server test (pingBatch keeps it for the whole test), so a stopXray on a core that is
     * not running would wait behind every queued test; with nothing running there is nothing to stop.
     */
    private val nativeCoreMayRun = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var statsJob: Job? = null

    private val txBytesCounter = AtomicLong(0)
    private val rxBytesCounter = AtomicLong(0)
    private var lastTxBytes = 0L
    private var lastRxBytes = 0L

    private var activeProfile: VlessProfile? = null
    private val metricsPort = 49227

    private val _statsFlow = MutableStateFlow(TrafficStats())
    override val statsFlow: StateFlow<TrafficStats> = _statsFlow.asStateFlow()

    override fun start(
        profile: VlessProfile,
        settings: AppSettings,
        protectSocket: (Socket) -> Boolean,
        protectDatagram: (DatagramSocket) -> Boolean
    ): AppResult<Unit> {
        return AppResult.Error(
            VpnException.XrayStartupFailed("Xray-core requires the active Android TUN descriptor."),
            "Xray-core must be started by the Android VPN service."
        )
    }

    override fun startWithTun(
        profile: VlessProfile,
        settings: AppSettings,
        tunFd: Int,
        protectFd: (Int) -> Boolean
    ): AppResult<Unit> {
        activeProfile = profile
        // Build 183: Cloudflare-hosted sites through the relay go to the second engine (CloudflareSplit); a split that
        // cannot be added never costs the connection.
        val base = XrayConfigBuilder.buildJson(profile, settings)
        val split = runCatching { com.example.vpn.connections.CloudflareSplit.applyActive(JSONObject(base)) }.getOrElse {
            com.example.xray.XrayLogManager.w("VPN", "Cloudflare sites: split not added (${it.javaClass.simpleName})")
            JSONObject(base)
        }
        val configJson = com.example.vpn.sidecar.ByedpiSidecar.addHealthInbound(split, profile).toString()
        // Post-connect speed pick: alternates measured through this core (PostConnectSpeedPick). A config the core
        // refuses with them is started again without them, so the probes can never cost the connection.
        val probes = com.example.vpn.smart.PostConnectSpeedPick.consume()
        com.example.vpn.smart.PostConnectSpeedPick.markActive(emptyList())
        if (probes.isNotEmpty()) {
            val withProbes = runCatching {
                com.example.vpn.smart.PostConnectSpeedPick.addProbes(JSONObject(configJson), probes).toString()
            }.getOrNull()
            if (withProbes != null) {
                val result = start(withProbes, tunFd, settings.dnsServer, settings.mtu, protectFd)
                if (result is AppResult.Success) {
                    com.example.vpn.smart.PostConnectSpeedPick.markActive(probes)
                    return result
                }
                XrayLogManager.appendLog("Xray refused the speed-pick probes; starting without them.", "ENGINE")
            }
        }
        return start(configJson, tunFd, settings.dnsServer, settings.mtu, protectFd)
    }

    override fun restart(
        profile: VlessProfile,
        settings: AppSettings,
        protectSocket: (Socket) -> Boolean,
        protectDatagram: (DatagramSocket) -> Boolean
    ): AppResult<Unit> {
        stop()
        return start(profile, settings, protectSocket, protectDatagram)
    }

    override fun getActiveProxyName(): String? = activeProfile?.name

    override fun start(configJson: String, protectFd: (Int) -> Boolean): AppResult<Unit> {
        return AppResult.Error(
            VpnException.XrayStartupFailed("The active Android TUN descriptor was not supplied."),
            "Cannot start Xray-core without the VPN TUN descriptor."
        )
    }

    private fun start(configJson: String, tunFd: Int, dns: String, mtu: Int, protectFd: (Int) -> Boolean): AppResult<Unit> {
        if (isRunningFlag.get()) {
            XrayLogManager.appendLog("Engine is already running. Stopping previous instance...", "ENGINE")
            stop()
        }

        XrayLogManager.appendLog("Starting native Xray-core: $ENGINE_VERSION", "ENGINE")

        try {
            val config = JSONObject(configJson)
            val env = config.optJSONObject("env") ?: JSONObject().also { config.put("env", it) }
            env.put("xray.tun.fd", tunFd.toString())
            // geoip:/geosite: rules (Iran presets, imported configs) read the bundled GeoFiles from here.
            val geoDir = GeoAssets.ensureReady()
            if (geoDir != null) GeoAssets.applyAssetLocation(config, geoDir)
            else if (configJson.contains("geosite:") || configJson.contains("geoip:")) {
                XrayLogManager.appendLog("GeoFiles unavailable; geoip:/geosite: rules in this config will fail to load.", "ERROR")
            }
            val inbounds = config.optJSONArray("inbounds") ?: org.json.JSONArray().also { config.put("inbounds", it) }
            if ((0 until inbounds.length()).none { inbounds.optJSONObject(it)?.optString("protocol") == "tun" }) {
                inbounds.put(JSONObject().apply {
                    put("tag", "android-tun-in")
                    put("port", 0)
                    put("protocol", "tun")
                    put("settings", JSONObject().apply {
                        put("name", "maximus-tun")
                        put("mtu", mtu)
                    })
                })
            }
            (0 until inbounds.length()).mapNotNull { inbounds.optJSONObject(it) }
                .filter { it.optString("protocol") == "tun" }
                .forEach { inbound ->
                    val tunSettings = inbound.optJSONObject("settings") ?: JSONObject().also { inbound.put("settings", it) }
                    tunSettings.put("mtu", mtu)
                    // "رفع تحریم سریع": AI names must match whether an app used the VPN's DNS (FakeDNS) or its own
                    // (a browser's secure DNS), so the TLS / HTTP / QUIC name is read too.
                    if (!inbound.has("sniffing") && configJson.contains(com.example.vpn.antisanction.AntiSanctionXray.AI_RULE_TAG)) {
                        val sniff = org.json.JSONArray().put("http").put("tls").put("quic")
                        if (config.has("fakedns")) sniff.put("fakedns")
                        inbound.put("sniffing", JSONObject().put("enabled", true).put("destOverride", sniff)
                            .put("routeOnly", !config.has("fakedns")))
                    }
                    // Restore domains behind FakeDNS placeholder addresses before routing.
                    else if (config.has("fakedns") && !inbound.has("sniffing")) {
                        inbound.put("sniffing", JSONObject()
                            .put("enabled", true)
                            .put("destOverride", org.json.JSONArray().put("fakedns"))
                            .put("routeOnly", false))
                    }
                    // Iran mode without FakeDNS: read the site name from TLS / HTTP so domain:ir and
                    // geosite:category-ir rules match connections apps open by IP. Route only: the dial keeps the IP.
                    else if (!inbound.has("sniffing") && configJson.contains(GeoAssets.GEOSITE_CATEGORY_IR)) {
                        inbound.put("sniffing", JSONObject()
                            .put("enabled", true)
                            .put("destOverride", org.json.JSONArray().put("http").put("tls"))
                            .put("routeOnly", true))
                    }
                }
            config.remove("metrics")
            config.remove("api")
            // Android VpnService.protect is the loop prevention mechanism; SO_MARK is Linux-root only.
            XrayConfigBuilder.stripSocketMarks(config)
            // libXray v26.12.31 refuses the nested settings.vnext / settings.servers outbounds (Xray-core #7505).
            LibXrayFormat.config(config)
            val nativeConfig = config.toString()
            XrayLogManager.appendLog("Native Xray configuration prepared with Android TUN fd $tunFd.", "ENGINE")

            val controller = createDialerController(protectFd)
            callLibXray("registerDialerController", controller)
            callLibXray("registerListenerController", controller)
            // DNS is owned by Xray's configured resolver through the proxy.
            // Never install libXray's protected direct port-53 resolver.

            txBytesCounter.set(0)
            rxBytesCounter.set(0)
            lastTxBytes = 0L
            lastRxBytes = 0L

            nativeCoreMayRun.set(true)
            val response = invokeXray("runXray", JSONObject().put("xrayJson", nativeConfig))
            if (!response.optBoolean("success", false)) {
                throw IllegalStateException(response.optString("error", "libXray rejected the configuration"))
            }
            val state = invokeXray("getXrayState")
            if (!state.optBoolean("success", false) || state.optJSONObject("data")?.optBoolean("running", false) != true) {
                throw IllegalStateException("libXray returned success but Xray-core is not running")
            }

            isRunningFlag.set(true)
            startStatsMonitor()
            XrayLogManager.appendLog("Native Xray-core started and attached to Android TUN.", "CORE")
            return AppResult.Success(Unit)
        } catch (e: Exception) {
            if (nativeCoreMayRun.getAndSet(false)) runCatching { invokeXray("stopXray") }
            runCatching { callLibXray("resetDNS") }
            isRunningFlag.set(false)
            XrayLogManager.appendLog("Failed to start Xray engine: ${e.message}", "ERROR")
            return AppResult.Error(
                VpnException.XrayStartupFailed(e.message ?: "Unknown startup failure", e),
                "Failed to initialize Xray engine: ${e.localizedMessage}"
            )
        }
    }

    override fun stop(): AppResult<Unit> {
        // Liveness checks may clear the flag after a crash. Still stop native resources.
        XrayLogManager.appendLog("Stopping native Xray-core...", "ENGINE")
        com.example.vpn.smart.PostConnectSpeedPick.markActive(emptyList())
        if (nativeCoreMayRun.getAndSet(false)) runCatching { invokeXray("stopXray") }
        runCatching { callLibXray("resetDNS") }
        isRunningFlag.set(false)
        statsJob?.cancel()
        statsJob = null

        _statsFlow.value = TrafficStats(
            txBytes = txBytesCounter.get(),
            rxBytes = rxBytesCounter.get(),
            txSpeedBps = 0,
            rxSpeedBps = 0
        )

        XrayLogManager.appendLog("Xray engine shut down cleanly.", "ENGINE")
        return AppResult.Success(Unit)
    }

    override fun restart(configJson: String, protectFd: (Int) -> Boolean): AppResult<Unit> {
        XrayLogManager.appendLog("Restarting Xray engine with new configuration...", "ENGINE")
        stop()
        return start(configJson, protectFd)
    }

    override fun isRunning(): Boolean {
        if (!isRunningFlag.get()) return false
        val running = runCatching {
            val state = invokeXray("getXrayState")
            state.optBoolean("success") && state.optJSONObject("data")?.optBoolean("running") == true
        }.getOrDefault(false)
        if (!running) isRunningFlag.set(false)
        return running
    }

    override fun getStats(): TrafficStats = _statsFlow.value

    override fun getVersion(): String = ENGINE_VERSION

    private fun invokeXray(method: String, payload: JSONObject = JSONObject()): JSONObject {
        val request = JSONObject().put("apiVersion", 3).put("method", method).put("payload", payload)
        val response = callLibXray("invoke", request.toString()) as? String
            ?: throw IllegalStateException("libXray returned no response for $method")
        return JSONObject(response)
    }

    private fun callLibXray(method: String, vararg args: Any): Any? {
        val cls = Class.forName("libXray.LibXray")
        val target = cls.methods.firstOrNull { candidate ->
            candidate.name.equals(method, ignoreCase = true) && candidate.parameterTypes.size == args.size &&
                args.indices.all { i -> candidate.parameterTypes[i].isAssignableFrom(args[i].javaClass) || candidate.parameterTypes[i].isInterface }
        } ?: throw NoSuchMethodException("libXray.$method/${args.size}")
        return target.invoke(null, *args)
    }

    private fun createDialerController(protectFd: (Int) -> Boolean): Any {
        val controllerClass = Class.forName("libXray.DialerController")
        return Proxy.newProxyInstance(controllerClass.classLoader, arrayOf(controllerClass)) { _, method, args ->
            if (method.name.equals("protectFd", ignoreCase = true) || method.name.equals("protectFD", ignoreCase = true)) {
                protectFd((args?.firstOrNull() as? Number)?.toInt() ?: -1)
            } else null
        }
    }

    override fun recordTraffic(sent: Long, received: Long) {
        if (sent > 0) txBytesCounter.addAndGet(sent)
        if (received > 0) rxBytesCounter.addAndGet(received)
    }

    private fun startStatsMonitor() {
        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive && isRunningFlag.get()) {
                delay(1000)

                val currentTx = txBytesCounter.get()
                val currentRx = rxBytesCounter.get()

                val txSpeed = (currentTx - lastTxBytes).coerceAtLeast(0)
                val rxSpeed = (currentRx - lastRxBytes).coerceAtLeast(0)

                lastTxBytes = currentTx
                lastRxBytes = currentRx

                _statsFlow.value = TrafficStats(
                    txBytes = currentTx,
                    rxBytes = currentRx,
                    txSpeedBps = txSpeed,
                    rxSpeedBps = rxSpeed
                )
            }
        }
    }

    private fun readNativeMetrics(): Pair<Long, Long>? = runCatching {
        val connection = URL("http://127.0.0.1:$metricsPort/debug/vars").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 400
            connection.readTimeout = 400
            val metrics = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                .optJSONObject("stats") ?: return null
            var tx = 0L
            var rx = 0L
            val keys = metrics.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!key.startsWith("stats_outbound>>>proxy>>>traffic>>>")) continue
                when {
                    key.endsWith(">>>uplink") -> tx += metrics.optLong(key)
                    key.endsWith(">>>downlink") -> rx += metrics.optLong(key)
                }
            }
            tx to rx
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}
