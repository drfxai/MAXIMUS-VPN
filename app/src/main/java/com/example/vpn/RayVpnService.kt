package com.example.vpn

import kotlinx.coroutines.ensureActive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.core.SecretRedactor
import com.example.data.database.AppDatabase
import com.example.data.model.AppSettings
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.RoutingMode
import com.example.data.model.VlessProfile
import com.example.data.repository.ServerRepository
import com.example.data.repository.SettingsRepository
import com.example.vpn.engine.EngineSelectionPolicy
import com.example.vpn.engine.VpnEngine
import com.example.vpn.engine.NativeTunVpnEngine
import com.example.xray.XrayConfigBuilder
import com.example.xray.XrayEngine
import com.example.xray.XrayEngineImpl
import com.example.xray.XrayLogManager
import java.net.DatagramSocket
import java.net.Socket
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress

class RayVpnService : VpnService() {

    companion object {
        /** Block sentences older builds wrote into a failure message, replaced when the block's state changes. */
        private val LEGACY_BLOCK_NOTICES = listOf("Traffic stays blocked; disconnect to use the network without the VPN.")

        /** Linux TCP_MAXSEG (netinet/tcp.h); android.system.OsConstants does not export it. */
        private const val TCP_MAXSEG = 2
        const val ACTION_CONNECT = "com.drfxai.maximusvpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.drfxai.maximusvpn.ACTION_DISCONNECT"
        const val ACTION_RECONNECT = "com.drfxai.maximusvpn.ACTION_RECONNECT"
        /** "Try another server" on a connection whose large downloads stall: the stall failover, asked by the user. */
        const val ACTION_TRY_ANOTHER_SERVER = "com.drfxai.maximusvpn.ACTION_TRY_ANOTHER_SERVER"
        /** Issue #463: "Keep rescuing" on the protection-lost warning ([com.example.vpn.safety.UnprotectedWarning]). */
        const val ACTION_KEEP_RESCUING = "com.drfxai.maximusvpn.ACTION_KEEP_RESCUING"
        /** Issue #463: "Block traffic" on the protection-lost warning: no more automatic rescue, the block stays. */
        const val ACTION_BLOCK_TRAFFIC = "com.drfxai.maximusvpn.ACTION_BLOCK_TRAFFIC"
        /** The high-priority channel of the protection-lost warning. */
        const val ALERT_CHANNEL_ID = "maximus_vpn_alerts"
        const val ALERT_NOTIFICATION_ID = 1002
        /** A session of the current Connect reached CONNECTED (issue #463: never released silently after that). */
        @Volatile internal var verifiedThisConnect = false
        const val EXTRA_PROFILE_ID = "com.drfxai.maximusvpn.EXTRA_PROFILE_ID"
        const val EXTRA_SMART = "com.drfxai.maximusvpn.EXTRA_SMART"
        /** Smart Connect limited to one subscription's configs (its "Auto" group, SubscriptionGroup). */
        const val EXTRA_SMART_GROUP = "com.drfxai.maximusvpn.EXTRA_SMART_GROUP"
        /** "Connect anyway": start the selected server even though its real pre-flight failed. */
        const val EXTRA_FORCE = "com.drfxai.maximusvpn.EXTRA_FORCE"
        /**
         * The power button: connect the config selected in Nodes exactly as saved. No remembered route,
         * disguise, other server, emergency transport, recovery or revival replaces it, and it is started
         * without a pre-flight; the traffic check after start reports whether it carries traffic.
         * Smart Connect is the separate, explicit search ([EXTRA_SMART]).
         */
        const val EXTRA_EXACT = "com.drfxai.maximusvpn.EXTRA_EXACT"
        /** Who asked for an ACTION_DISCONNECT ([StopOrigin.key]); absent means [StopOrigin.UNKNOWN]. */
        const val EXTRA_STOP_ORIGIN = "com.drfxai.maximusvpn.EXTRA_STOP_ORIGIN"
        /** The connection state the stop came from, as the UI saw it before it showed "Stopping" (build 179, N8). */
        const val EXTRA_STOP_FROM = "com.drfxai.maximusvpn.EXTRA_STOP_FROM"
        /** The session was started by the power button itself (not a pick in a list); see [ConnectOrigin]. */
        const val EXTRA_POWER_BUTTON = "com.drfxai.maximusvpn.EXTRA_POWER_BUTTON"
        private const val SUBSCRIPTION_REFRESH_DELAY_MS = 5_000L
        /** How long a connect may spend in the LAB's fast recovery before it reports no verified path. */
        internal const val FAST_RECOVERY_MS = 300_000L
        /** Issue #463: a first wave with less of the saved phase left than this is not started (the search goes on). */
        private const val MIN_FIRST_WAVE_MS = 3_000L
        /** How often a Smart Connect retry ([scheduleSmartRetry]) checks whether its attempt ended. */
        private const val SMART_RETRY_POLL_MS = 2_000L
        // The agent's last resort: revive dead Cloudflare-fronted configs. Bounded so a failed connect
        // does not hang; revival keeps the winning recipe for next time even if this run is cut short.
        internal const val CONFIG_REVIVE_MS = 60_000L
        /** Re-check interval for a connection whose last checks all passed. */
        private const val PING_HEALTHY_MS = 30_000L
        /** How often the TUN meter is read while the first engine-port check runs (device traffic may prove the path first). */
        private const val TUN_EARLY_POLL_MS = 1_500L
        /** How long a clean-address scan may take before the connect goes on without one. */
        private const val CLEAN_IP_SCAN_LIMIT_MS = 15_000L
        /** How long stage E waits for the CDN lookup and the SNI-proxy check before scanning without them. */
        private const val CLEAN_IP_LOOKUP_MS = 4_000L
        /** Requests through a new tunnel before it counts as unverified, and the pause between them. */
        private const val VERIFY_ATTEMPTS = 3
        private const val VERIFY_RETRY_MS = 1_500L
        private const val SLOW_VERIFY_STEP_MS = 25_000L
        /** How long tun.forwarded waits for other apps' traffic before it says "waiting" (not a failure). */
        // 120 s (was 90 s): HTTPS failures need a few ended flows to several destinations before TLS_FAILING can show.
        private const val TUN_FORWARD_WINDOW_MS = 120_000L
        private const val TUN_FORWARD_POLL_MS = 3_000L
        /** After the first window: how often the meter is read again until other apps' traffic is seen. */
        private const val TUN_FORWARD_LATE_POLL_MS = 10_000L
        private const val SLOW_VERIFY_CONFIG_MS = 90_000L
        /** How often the connect deadline looks at the state ([ConnectDeadline]). */
        private const val DEADLINE_POLL_MS = 1_000L
        /** How long a deadline give-up waits for the hung attempt to release the connect lock. */
        private const val DEADLINE_LOCK_MS = 5_000L
        /** The whole filtered-site check of a just-verified path (two references, ~8 s each). */
        private const val FILTERED_PROBE_LIMIT_MS = 20_000L
        /** Moves to the next working path after a stalled download, per Smart Connect. */
        private const val MAX_STALL_SWITCHES = com.example.vpn.smart.StallFailover.MAX_SWITCHES

        const val NOTIFICATION_CHANNEL_ID = "maximus_vpn_channel"
        const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_ACCENT = 0xFFD4AF37.toInt()

        private val _vpnState = MutableStateFlow(ConnectionState())
        val vpnState: StateFlow<ConnectionState> = _vpnState.asStateFlow()

        /**
         * True while the current VPN interface leaves this app out (separate engine programs need that).
         * The app's own web pages, such as the God Mode browser, would then load over the normal connection.
         */
        @Volatile var appOutsideVpn = false
            private set

        /** Set at each Connect: true only when the Smart Connect button started the session. */
        @Volatile private var smartStarted = false

        /** Every published state says whether Smart Connect owns the session, so only its button lights up. */
        private fun stamped(state: ConnectionState): ConnectionState {
            val smart = smartStarted && state.status != ConnectionStatus.DISCONNECTED
            return if (state.smartSession == smart) state else state.copy(smartSession = smart)
        }

        fun updateState(state: ConnectionState) {
            // A connect attempt the user's Stop fenced off is still unwinding: it no longer owns the state (StopFence).
            if (!StopFence.admits()) return
            val previous = _vpnState.value
            val next = stamped(state)
            _vpnState.value = next
            if (next.status == ConnectionStatus.CONNECTED) verifiedThisConnect = true
            stageChange(previous, next)
        }

        /** Changes the state atomically, so concurrent watchers never overwrite each other's fields. */
        fun mutateState(change: (ConnectionState) -> ConnectionState) {
            if (!StopFence.admits()) return
            while (true) {
                val current = _vpnState.value
                val next = stamped(change(current))
                if (_vpnState.compareAndSet(current, next)) {
                    if (next.status == ConnectionStatus.CONNECTED) verifiedThisConnect = true
                    stageChange(current, next)
                    return
                }
            }
        }

        /** Every published status change also goes to the connection's stage timeline (analytics screen, logcat). */
        private fun stageChange(previous: ConnectionState, next: ConnectionState) {
            if (previous === next) return
            runCatching { com.example.vpn.diagnostics.EngineStages.onStateChange(previous, next) }
            runCatching { recordEngineOutcome(previous, next) }
        }

        /**
         * Every failed attempt of one engine is written to the engine ledger for this network (build 178 field report: after
         * many Aether, Psiphon, Lantern and Tor attempts the report's engine list said "nothing tested on this network
         * yet"; only engine start-up failures were recorded). A chain's failure does not say which hop failed: not recorded.
         */
        private fun recordEngineOutcome(previous: ConnectionState, next: ConnectionState) {
            if (next.status != ConnectionStatus.FAILED || previous.status == ConnectionStatus.FAILED) return
            val profile = next.activeProfile ?: previous.activeProfile ?: return
            val engine = com.example.vpn.diagnostics.EngineStages.engineOf(profile)
            if (engine == "none") return
            val app = com.example.RayApplication.instance
            val network = runCatching { com.example.vpn.smart.NetworkIdentity.current(app) }
                .getOrElse { com.example.vpn.smart.NetworkKey.current(app) }
            val reason = next.failureStage?.name?.let { "$it: " }.orEmpty() + (next.errorMessage ?: "failed")
            // Build 179 (N4): every connection's own result on this network, chains included, for the LAB, Diagnostics
            // and the Home card.
            com.example.vpn.engine.registry.EngineLedger.shared.pathFailed(engine, network, reason)
            if ("→" in engine) return
            com.example.vpn.engine.registry.EngineLedger.shared.failed(engine.substringBefore('/'), network, reason)
        }

        private fun newId(): String = java.util.UUID.randomUUID().toString().take(12)

        /** Never a profile id: marks a recovery search that follows an engine's failed carrier search. */
        internal const val ENGINE_FAILED_MARKER = "__engine-carriers-failed__"
        /** Never a profile id: this connect runs Shir o Khorshid as the fallback of a failed direct Psiphon (PsiphonFallbackLadder). */
        internal const val PSIPHON_LADDER_MARKER = "__psiphon-ladder__"
        /**
         * Never a profile id: the saved servers stalled or froze in this session (see [StallFailover]), so the
         * search skips them and the selected server and goes on with the later stages (E-G).
         */
        internal const val XRAY_EXHAUSTED_MARKER = "__xray-bulk-exhausted__"
        /**
         * Never a profile id: the run of an automatic Aether lead that Smart Connect held back on a cf=0 network
         * ([com.example.vpn.smart.SmartConnectPlan.deferAether]) now that nothing else carried traffic; the saved
         * servers and recovery engines it waited for are not searched again.
         */
        internal const val AETHER_LAST_MARKER = "__aether-last__"
        private val _lockdown = MutableStateFlow(com.example.vpn.safety.MaximusVpnSupervisor.Lockdown.UNKNOWN)
        private val _environment = MutableStateFlow<com.example.vpn.smart.NetworkEnvironment.Report?>(null)
        /** How hostile the network looked at the last connect. */
        val environment: StateFlow<com.example.vpn.smart.NetworkEnvironment.Report?> = _environment.asStateFlow()

        /** Whether Android keeps traffic blocked if this app's process dies; read at each connect. */
        val lockdown: StateFlow<com.example.vpn.safety.MaximusVpnSupervisor.Lockdown> = _lockdown.asStateFlow()
    }

    // Safety net: any unexpected error in a VPN coroutine becomes a clean FAILED state instead of
    // crashing the whole app ("Maximus VPN closed because this app has a bug"). The user can then
    // retry or stop, which tears the connection down normally.
    private val serviceExceptionHandler = CoroutineExceptionHandler { _, e ->
        if (e is CancellationException) return@CoroutineExceptionHandler
        runCatching { XrayLogManager.e("VPN", "Unhandled error in a VPN coroutine: ${e.message}", e) }
        runCatching {
            val state = _vpnState.value
            // A Connect that already ended FAILED with its own reason keeps it (PR #381 Iran re-verification: "Aether
            // gateway scan did not reach a serving tunnel" was replaced by this generic line a few ms later).
            if (UnfinishedConnect.keepFailure(state.status, state.errorMessage)) return@runCatching
            updateState(
                state.copy(
                    status = ConnectionStatus.FAILED,
                    errorMessage = "Unexpected error while connecting. Please try again."
                )
            )
        }
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + serviceExceptionHandler)
    private val connectionMutex = Mutex()
    private var connectJob: Job? = null
    /** Single-flight rules: stale failover or auto-reconnect work is dropped, one teardown and one switch at a time. */
    private val lifecycle = ConnectionLifecycle(ConnectionLifecycle.PROCESS)
    private var durationJob: Job? = null
    private var pingJob: Job? = null

    private val supervisor = com.example.vpn.safety.MaximusVpnSupervisor { XrayLogManager.i("VPN", it) }
    private val protectionRequested: Boolean get() = supervisor.protectionRequested
    private val engineBreaker = com.example.vpn.engine.registry.EngineCircuitBreaker()
    /** The last server-name lookup met a blocked DNS answer. */
    @Volatile private var dnsPoisoned = false
    /** GOD MODE: server names are looked up only over DNS-over-HTTPS (see OperatingModePolicy). */
    @Volatile private var privateServerLookup = false
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunnelManager: TunnelManager? = null
    /** The separate engine program carrying traffic for the current profile, if any. */
    @Volatile private var sidecar: com.example.vpn.sidecar.RunningEngine? = null
    private var sidecarForwardProfile: VlessProfile? = null
    private var sidecarNetwork: String? = null
    private var sidecarOwnerFingerprint: String? = null

    /**
     * The local port of the engine program this session forwards to, when there is one. The app is left
     * out of its own tunnel then (Android refuses it the VPN network), so checks go through this port.
     */
    @Volatile private var engineEndpoint: com.example.vpn.verify.Socks5.Endpoint? = null
    /** The running engine's carrier relays through another hop (WARP through Lantern or a saved server). */
    @Volatile private var relayedCarrier = false

    private fun isRelayedCarrier(running: VlessProfile): Boolean = runCatching {
        com.example.vpn.engine.ProfileExtras.read(running).optBoolean(com.example.vpn.connections.ConnectionEngineRunner.RELAY_FOLLOW_UP)
    }.getOrDefault(false)
    /** The Smart Connect search of the current attempt: what each stage tested and verified. */
    @Volatile private var search: com.example.vpn.smart.SearchTracker? = null
    /** Network, MTU the tunnel was built with, and the configured MTU, for the MTU test (TunMtuTrial). */
    @Volatile private var tunMtu: Triple<String, Int, Int>? = null

    /** The upload and download check of the current attempt. */
    private var trafficCheckJob: Job? = null
    /** Smart Connect's quality monitor for the current attempt ([checkQuality]). */
    private var qualityJob: Job? = null
    /** The session's tun.forwarded watch (self-excluded sessions only); separate so the relay gate never waits on it. */
    private var tunForwardJob: Job? = null

    /** The YouTube path check of the current Psiphon attempt ([launchVideoPathProbe]). */
    private var videoProbeJob: Job? = null

    /** Unlock mode's DNS-only session, when that mode is connected (never alongside a tunnel). */
    @Volatile private var unlockSession: com.example.vpn.unlock.UnlockDnsSession? = null

    /** The remembered route (network, recipe id) the current session runs on, once verified. */
    @Volatile private var activeRoute: Pair<String, String>? = null

    private class Replay(val owner: VlessProfile, val profile: VlessProfile, val recovery: com.example.vpn.connectivity.DerivedRecoveryCandidate?)

    /**
     * Rebuilds the exact path of [recipe] from the saved config it names, or null when that config was
     * deleted or changed, or the alternate or recovered copy no longer applies. [resolved] is the config
     * with its name already resolved, when the caller has it. Engine programs are never replayed this way:
     * they cannot be tested before they start.
     */
    private suspend fun replayRoute(recipe: com.example.vpn.smart.RouteRecipe, network: String, resolved: VlessProfile?): Replay? {
        val owner = serverRepository.getAllProfilesOnce().firstOrNull { it.id == recipe.profileId } ?: return null
        if (owner.effectiveFingerprint != recipe.profileFingerprint) return null
        if (com.example.vpn.sidecar.Sidecars.isEngineProfile(owner) || owner.profileType == ProfileType.XRAY_JSON) return null
        val base = when {
            recipe.endpoint != null && !isLiteralIp(owner.address) -> com.example.vpn.smart.RouteRecipe.pinEndpoint(owner, recipe.endpoint)
            // Scanner v2 automatic mode: a "clean IP" config (literal address) with a verified clean edge on this network.
            recipe.endpoint != null && recipe.endpoint != owner.address.trim().removePrefix("[").removeSuffix("]") &&
                com.example.vpn.cleanip.CdnEdgeScanner.fronted(owner) -> com.example.vpn.cleanip.AutoCleanIp.pin(owner, recipe.endpoint)
            resolved != null -> resolved
            isLiteralIp(owner.address) -> owner
            else -> resolveEndpoint(owner)
        }
        var recovery: com.example.vpn.connectivity.DerivedRecoveryCandidate? = null
        val path = when {
            recipe.recoveryKey != null -> {
                recovery = com.example.RayApplication.instance.bpbRecovery.active(owner, network, base = base,
                    context = com.example.RayApplication.instance.recoveryContext(network))
                    ?.takeIf { it.recoveryProfileKey == recipe.recoveryKey } ?: return null
                recovery.profile
            }
            recipe.variantKey != null -> com.example.vpn.stealth.StealthVariants.of(base).firstOrNull { it.key == recipe.variantKey }?.profile ?: return null
            else -> base
        }
        com.example.vless.VlessValidator.validate(path)
        com.example.vpn.engine.RuntimeCapabilities.requireSupported(path)
        return Replay(owner, path, recovery)
    }

    /**
     * Remembers the path that just carried verified traffic as a route for [network]: references and
     * non-secret settings only. Returns its key, or null for paths that cannot be replayed (engine
     * programs, configs that are not in the server list).
     */
    private suspend fun recordRoute(network: String, owner: VlessProfile, path: VlessProfile, variant: String?, latencyMs: Long): Pair<String, String>? = runCatching {
        if (com.example.vpn.sidecar.Sidecars.isEngineProfile(owner) || owner.profileType == ProfileType.XRAY_JSON) return@runCatching null
        if (serverRepository.getAllProfilesOnce().none { it.id == owner.id }) return@runCatching null
        val recovery = activeRecovery
        val now = System.currentTimeMillis()
        // Scanner v2: a connect through this network's clean-IP override keeps the override's kind and lifetime.
        val override = runCatching { com.example.RayApplication.instance.cleanIpOverrides.get(network, owner.id, owner.effectiveFingerprint) }.getOrNull()
            ?.takeIf { recovery == null && variant == null && it.ip == path.address.trim().removePrefix("[").removeSuffix("]") }
        val recipe = com.example.vpn.smart.RouteRecipe(
            network = network, profileId = owner.id, profileFingerprint = owner.effectiveFingerprint,
            variantKey = if (recovery == null) variant else null,
            recoveryKey = recovery?.recoveryProfileKey,
            endpoint = path.address.takeIf { recovery == null && isLiteralIp(it) && (!isLiteralIp(owner.address) || override != null) },
            kind = if (override != null) com.example.vpn.cleanip.AutoCleanIp.KIND else com.example.vpn.stealth.ConnectionKind.of(path),
            latencyMs = latencyMs, verifiedAt = now,
            expiresAt = if (override != null) override.at + com.example.vpn.cleanip.AutoCleanIp.TTL_MS else now + com.example.vpn.smart.RouteBook.TTL_MS
        )
        networkMemory.routes.recordVerified(recipe)
        network to recipe.id
    }.onFailure { XrayLogManager.w("SMART", "Could not remember the route: ${it.javaClass.simpleName}") }.getOrNull()
    private var activeEngine: VpnEngine = XrayEngineImpl.instance
    /** Engine name and start time the connected notification shows next to its timer. */
    @Volatile private var notificationCore = "Xray"
    @Volatile private var notificationSince = 0L
    private var failoverManager: com.example.vpn.smart.FailoverManager? = null
    private val serviceTxBytes = java.util.concurrent.atomic.AtomicLong(0)
    private val serviceRxBytes = java.util.concurrent.atomic.AtomicLong(0)
    private val protectionFailureHandled = java.util.concurrent.atomic.AtomicBoolean(false)

    private lateinit var serverRepository: ServerRepository
    private lateinit var settingsRepository: SettingsRepository
    private var activeProfile: VlessProfile? = null
    /** The recovery candidate this session runs on, when a derived copy carried its traffic. */
    @Volatile private var activeRecovery: com.example.vpn.connectivity.DerivedRecoveryCandidate? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var handoffJob: Job? = null
    private val handoffPolicy = com.example.vpn.connectivity.NetworkHandoffPolicy()
    private var settingsObserverJob: Job? = null
    private var lastObservedMode: com.example.data.model.OperationalMode? = null
    private var lastObservedKillSwitch: Boolean? = null

    override fun onCreate() {
        super.onCreate()
        com.example.vpn.sidecar.Sidecars.nativeLibraryDir = applicationInfo.nativeLibraryDir
        com.example.vpn.sidecar.EngineDownloads.init(this)
        EngineBudgetHint.attemptSource = { _vpnState.value.attemptId }
        com.example.vpn.sidecar.Sidecars.openAsset = { name -> assets.open(name) }
        com.example.vpn.sidecar.Sidecars.torStarter = { torrc, port -> com.example.vpn.sidecar.TorInApp.start(this, torrc, port) }
        val db = AppDatabase.getInstance(applicationContext)
        serverRepository = ServerRepository(db.serverProfileDao())
        settingsRepository = com.example.RayApplication.instance.settingsRepository
        createNotificationChannel()
        registerNetworkCallback()
        observeSettingsFlow()
        // Real-delay probes must bypass this VPN while it exists.
        com.example.xray.RealDelayProbe.socketProtector = { fd -> safeProtectFd(fd) }
        // Smart Connect races: a second-target retry that rescued nobody is not repeated for a minute (RetryMemory).
        com.example.xray.RealDelayProbe.skipUselessRetry = true
        // Clean-IP scans and checks measure the phone's network, not this VPN (or its blocking interface).
        com.example.panels.CleanIpOptimizer.socketProtector = { socket -> vpnInterface == null || safeProtectSocket(socket) }
        // Build 181: the Aether MASQUE SNI pre-check measures the phone's network, not this VPN.
        com.example.vpn.connections.AetherSniProbe.socketProtector = { socket -> vpnInterface == null || safeProtectSocket(socket) }
        com.example.vpn.sidecar.WebTunnelEndpoints.socketProtector = { socket -> vpnInterface == null || safeProtectSocket(socket) }
        // A node's TCP ping measures the phone's own path to the server, not this VPN.
        com.example.vpn.ServerTester.tcpSocketProtector = { socket -> vpnInterface == null || safeProtectSocket(socket) }
        // The TLS record-slicing bridge dials the real server outside this VPN, like the probes.
        com.example.vpn.stealth.recordslice.RecordSliceBridges.protect = { socket -> vpnInterface == null || safeProtectSocket(socket) }
        com.example.vpn.stealth.recordslice.RecordSliceBridges.resolve = { host -> bridgeResolve(host) }
        com.example.vpn.stealth.recordslice.RecordSliceBridges.setMss = { socket, mss -> setSocketMss(socket, mss) }
        com.example.vpn.stealth.recordslice.RecordSliceBridges.log = { line -> XrayLogManager.i("STEALTH", line) }
        // Unlock DNS checks and upstream questions leave beside whichever interface this service holds.
        com.example.vpn.unlock.UnlockDns.protector = com.example.vpn.unlock.UnlockDnsWire.Protector(
            udp = { socket -> vpnInterface == null || safeProtectDatagram(socket) },
            tcp = { socket -> vpnInterface == null || safeProtectSocket(socket) }
        )
        com.example.vpn.unlock.UnlockDns.onChoiceChanged = { onUnlockChoiceChanged() }
        // Background upkeep may measure beside this service's traffic block (OwnVpnWindow).
        com.example.vpn.automation.OwnVpnWindow.host = upkeepWindowHost
        // Each connect stage and error also goes to the app log, which mirrors to logcat (EngineStages).
        com.example.vpn.diagnostics.EngineStages.sink = { entry ->
            XrayLogManager.log("STAGE", entry.line(), if (entry.error) com.example.xray.LogLevel.WARN else com.example.xray.LogLevel.INFO)
        }
    }

    private fun observeSettingsFlow() {
        settingsObserverJob?.cancel()
        settingsObserverJob = serviceScope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                val prevMode = lastObservedMode
                lastObservedMode = settings.operationalMode
                val prevKillSwitch = lastObservedKillSwitch
                lastObservedKillSwitch = settings.killSwitchEnabled
                // B21: only a failed Connect's held block is re-evaluated; a running connect is left alone.
                if (prevKillSwitch == true && !settings.killSwitchEnabled && _vpnState.value.status == ConnectionStatus.FAILED) {
                    serviceScope.launch { onKillSwitchTurnedOff() }
                }
                if (prevMode != null && prevMode != settings.operationalMode && _vpnState.value.isTunnelUp) {
                    handleLiveModeSwitch(prevMode, settings.operationalMode)
                }
            }
        }
    }

    /** Rebuild routing under the new policy without bootstrapping an unchanged reviewed sidecar. */
    private suspend fun handleLiveModeSwitch(
        oldMode: com.example.data.model.OperationalMode,
        newMode: com.example.data.model.OperationalMode
    ) {
        val ticket = lifecycle.current()
        val unlock = com.example.data.model.OperationalMode.UNLOCK
        if (newMode == unlock || oldMode == unlock) {
            connectionMutex.withLock {
                if (!lifecycle.isCurrent(ticket) || !_vpnState.value.isTunnelUp ||
                    settingsRepository.getSettings().operationalMode != newMode) return@withLock
                lifecycle.newIntent()
                if (newMode == unlock) {
                    // A tunnel becomes the DNS-only session; the engines stop with it.
                    XrayLogManager.i("VPN", "Mode switched to Unlock: replacing the tunnel with the DNS-only session.")
                    com.example.vpn.sidecar.EngineReaper.stopAll()
                    com.example.vpn.sidecar.EngineHandoff.clear()
                    connectUnlockLocked()
                } else {
                    // Unlock has no server to carry into a tunnel mode: stop, and Connect starts the new mode.
                    XrayLogManager.i("VPN", "Mode switched from Unlock to ${newMode.name}: Unlock DNS stopped; Connect starts the new mode.")
                    disconnectLocked()
                }
            }
            return
        }
        connectionMutex.withLock {
            if (!lifecycle.isCurrent(ticket) || !_vpnState.value.isTunnelUp ||
                settingsRepository.getSettings().operationalMode != newMode) return@withLock
            val profile = activeProfile ?: return@withLock
            val engine = com.example.vpn.sidecar.Sidecars.forProfile(profile)
            val retain = com.example.vpn.sidecar.ModeSwitchReuse.allowed(
                engine?.id, _vpnState.value.isConnected, sidecar?.isAlive == true,
                sidecarForwardProfile != null && sidecarOwnerFingerprint == profile.effectiveFingerprint,
                sidecarNetwork != null && sidecarNetwork == ledgerNetwork()
            ) && (newMode != com.example.data.model.OperationalMode.GHOST_RIDER || engine?.id == "tor")
            XrayLogManager.i("VPN", "Mode switched from ${oldMode.name} to ${newMode.name}; " +
                if (retain) "applying routing while preserving the running ${engine?.id} engine; traffic will be reverified."
                else "applying routing with a fresh engine start.")
            lifecycle.newIntent() // Older queued failover must not undo the user's new mode (especially TRADE).
            connectLocked(profile, reuseSidecar = if (retain) sidecarForwardProfile else null)
        }
    }

    /** Records whether Android blocks traffic if the app dies, and says what to change when it does not. */
    private fun checkLockdown() {
        val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            com.example.vpn.safety.MaximusVpnSupervisor.lockdownOf(Build.VERSION.SDK_INT, { isAlwaysOn }, { isLockdownEnabled })
        } else {
            com.example.vpn.safety.MaximusVpnSupervisor.Lockdown.UNKNOWN
        }
        _lockdown.value = state
        com.example.vpn.safety.MaximusVpnSupervisor.lockdownAdvice(state, settingsRepository.getSettings().operationalMode)
            ?.let { XrayLogManager.w("VPN", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_KEEP_RESCUING || intent?.action == ACTION_BLOCK_TRAFFIC) {
            onUnprotectedChoice(if (intent?.action == ACTION_KEEP_RESCUING) com.example.vpn.safety.UnprotectedWarning.Choice.KEEP_RESCUING
                else com.example.vpn.safety.UnprotectedWarning.Choice.BLOCK_TRAFFIC)
            return START_STICKY
        }
        if (intent?.action == ACTION_TRY_ANOTHER_SERVER) {
            val s = _vpnState.value
            val running = s.activeProfile
            val attemptId = s.attemptId
            if (s.isConnected && running != null && attemptId != null) {
                XrayLogManager.i("FAILOVER", "Try another server: asked by the user.")
                switchAfterStall(attemptId, com.example.vpn.smart.NetworkKey.current(this), running, userAsked = true)
            }
            // Keeps the session's restart policy: this start only acts on the running session.
            return START_STICKY
        }
        if (intent?.action != ACTION_DISCONNECT) {
            stopService(Intent(this, com.example.vpn.share.LocalProxyService::class.java))
        }
        val action = intent?.action
        if ((action == null || action == ACTION_CONNECT || action == ACTION_RECONNECT) &&
            settingsRepository.getSettings().operationalMode == com.example.data.model.OperationalMode.UNLOCK) {
            com.example.vpn.diagnostics.EngineStages.noProfileEngine = "unlock"
            return startUnlock(action)
        }
        if (action == ACTION_CONNECT) com.example.vpn.diagnostics.EngineStages.noProfileEngine = "none"
        if (action == ACTION_CONNECT && !_vpnState.value.isTunnelUp &&
            (!_vpnState.value.isBusy || _vpnState.value.status == ConnectionStatus.PREPARING)) {
            // Show "connecting" the moment the button is tapped. The protective interface, the stop of
            // the previous engine and the connect lock below can take a while, and until now the button
            // looked unresponsive during them.
            smartStarted = intent.getBooleanExtra(EXTRA_SMART, false)
            updateState(_vpnState.value.copy(status = ConnectionStatus.PREPARING, errorMessage = null, stopReason = null))
        }
        if (action == null || action == ACTION_CONNECT || action == ACTION_RECONNECT) {
            // Firewall type by behaviour: a few handshakes on the phone's own network, in the background, at most once
            // per network per day; never delays this Connect (NetworkFirewalls uses it only when confident).
            runCatching { com.example.vpn.connectivity.FirewallProbe.atConnect(this, serviceScope) }
            supervisor.requestProtection()
            checkLockdown()
            if (!showForegroundNotification("Protecting traffic while connecting...")) return START_NOT_STICKY
            try { ensureBlockingInterface() } catch (e: Exception) {
                updateState(ConnectionState(status = ConnectionStatus.FAILED, errorMessage = "Unable to establish traffic protection"))
                return START_NOT_STICKY
            }
        }
        if (action == null) {
            // Android can restart an Always-on VPN with a null intent after process death.
            if (!showForegroundNotification("Starting Always-on Maximus VPN...")) return START_NOT_STICKY
            lifecycle.newIntent()
            userSession = false
            failoverStarted = false
            verifiedThisConnect = false
            userConnectAt = 0L
            connectJob?.cancel()
            val connectTicket = lifecycle.current()
            connectJob = serviceScope.launch(AttemptTicket(connectTicket)) { settleConnect(connectTicket) {
                val selectedId = settingsRepository.getSettings().selectedProfileId
                val selected = selectedId?.let { com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService, it) ?: serverRepository.getProfileById(it) }
                val unavailable = com.example.vpn.connections.BuiltinConnections.unavailablePick(selectedId, selected != null, resolvedProfile = selected)
                val profile = if (unavailable != null) null else selected ?: serverRepository.getAllProfilesOnce().firstOrNull()
                if (profile != null) {
                    connect(profile)
                } else {
                    updateState(_vpnState.value.copy(
                        status = ConnectionStatus.FAILED,
                        errorMessage = unavailable ?: "Always-on VPN has no selected server profile."
                    ))
                    if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                    if (!protectionRequested) stopSelf()
                }
            } }
            deadlineTried.clear()
            deadlineFallbacks = 0
            armConnectDeadline(connectTicket)
            return START_STICKY
        }
        val profileId = intent?.getStringExtra(EXTRA_PROFILE_ID)
        val smart = intent?.getBooleanExtra(EXTRA_SMART, false) == true
        val force = intent?.getBooleanExtra(EXTRA_FORCE, false) == true
        // The user's own pick of one connection (engine list, an engine's page, the pinned power button): only that
        // connection runs; Smart Connect alone may choose, change or chain engines (ManualEnginePick).
        val exact = ManualEnginePick.manual(smart = smart, exact = intent?.getBooleanExtra(EXTRA_EXACT, false) == true)

        when (action) {
            ACTION_CONNECT -> {
                val fgOk = showForegroundNotification("Starting Maximus VPN...")
                if (!fgOk) {
                    XrayLogManager.e("VPN", "Aborting onStartCommand: startForeground failed.")
                    updateState(_vpnState.value.copy(
                        status = ConnectionStatus.FAILED,
                        errorMessage = "Foreground notification could not be started."
                    ))
                    if (!protectionRequested) stopSelf()
                    return START_NOT_STICKY
                }

                lifecycle.newIntent()
                // Smart Connect's data check (ThroughputVerdict, StallWatch) follows the user's setting for this Connect.
                com.example.vpn.verify.EngineThroughput.enabled = runCatching { settingsRepository.getSettings().throughputCheck }.getOrDefault(true)
                // "Time from connect to verified traffic" runs from this tap, across any fallback (ConnectTiming).
                userConnectAt = System.currentTimeMillis()
                userSession = true
                // Issue #463: a new Connect by the user: nothing the failover started or verified before carries over.
                failoverStarted = false
                verifiedThisConnect = false
                cancelUnprotectedWarning()
                runCatching { com.example.vpn.autopilot.ChurnGuard.shared.onUserConnect() }
                // The user's choice for this session: reconnects and mode switches keep it until the next Connect.
                exactSession = exact
                // "رفع تحریم سریع": its failed connect keeps the block, so AI apps never reach the services from Iran.
                antiSanctionSession = profileId == com.example.vpn.antisanction.AntiSanctionChain.PROFILE_ID
                powerButtonSession = intent?.getBooleanExtra(EXTRA_POWER_BUTTON, false) == true
                manualSameEngineRetries = 0
                recoveryCheckRetries = 0
                smartStarted = smart
                smartGroup = if (smart) intent?.getStringExtra(EXTRA_SMART_GROUP)?.trim()?.takeIf { it.isNotEmpty() } else null
                smartRetries = 0
                cancelSmartRetry()
                connectJob?.cancel()
                // Engines of the attempt this Connect replaces stop now, so the new attempt does not wait behind them.
                com.example.vpn.sidecar.EngineReaper.stopAll()
                com.example.vpn.sidecar.EngineHandoff.clear()
                val connectTicket = lifecycle.current()
                deadlineTried.clear()
                deadlineFallbacks = 0
                connectJob = serviceScope.launch(AttemptTicket(connectTicket)) { settleConnect(connectTicket) {
                    val profile = if (!profileId.isNullOrBlank()) {
                        com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService, profileId)
                            ?: serverRepository.getProfileById(profileId)
                    } else null
                    val selectedId = if (profile == null) settingsRepository.getSettings().selectedProfileId else null
                    val selected = selectedId?.let { com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService, it) ?: serverRepository.getProfileById(it) }
                    // A built-in that cannot run here (no ECH server, no relay) never falls through to a saved config.
                    val unavailable = com.example.vpn.connections.BuiltinConnections.unavailablePick(profileId, profile != null, resolvedProfile = profile)
                        ?: com.example.vpn.connections.BuiltinConnections.unavailablePick(selectedId, selected != null, resolvedProfile = selected)

                    val targetProfile = if (unavailable != null) null else profile
                        ?: selected
                        ?: serverRepository.getAllProfilesOnce().firstOrNull()

                    if (targetProfile != null) {
                        // Build 180 (A5): Smart Connect logged "aether/auto · connect requested" though Aether never ran.
                        com.example.vpn.diagnostics.EngineStages.begin(com.example.vpn.diagnostics.EngineStages.connectLabel(smart, targetProfile))
                        deadlineTried += targetProfile.id
                        connect(targetProfile, smart = smart, startedByUser = true, force = force)
                    } else {
                        val err = unavailable ?: "No valid server profile found to connect."
                        XrayLogManager.e("VPN", err)
                        updateState(_vpnState.value.copy(
                            status = ConnectionStatus.FAILED,
                            errorMessage = err
                        ))
                        if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                        if (!protectionRequested) stopSelf()
                    }
                } }
                armConnectDeadline(connectTicket)
            }
            ACTION_DISCONNECT -> {
                // ACTION_DISCONNECT can arrive through startForegroundService() when the
                // app is backgrounded. Android 14 still requires that service to call
                // startForeground() before doing any asynchronous teardown.
                if (!showForegroundNotification("Stopping Maximus VPN...")) {
                    if (!protectionRequested) stopSelf()
                    return START_NOT_STICKY
                }
                // A failover or auto-reconnect that fires from now on belongs to an older intent and is dropped.
                // Every attempt started before this Stop is fenced off: one still unwinding a blocking step can no
                // longer change the state, the notification, or hand over to another connect (StopFence).
                // Build 178 field report: sessions ended 1-11 s after Connect with no reason. Every Stop now says who asked.
                val stopOrigin = StopOrigin.of(intent?.getStringExtra(EXTRA_STOP_ORIGIN))
                val stopReason = recordStop(stopOrigin, intent?.getStringExtra(EXTRA_STOP_FROM))
                pendingStopReason = stopReason
                StopFence.fence(lifecycle.newIntent())
                connectJob?.cancel()
                connectJob = null
                deadlineJob?.cancel()
                deadlineJob = null
                cancelSmartRetry()
                // Show the stop at once, and end every engine still starting, so the cancelled attempt
                // unwinds immediately instead of after its current round of tests (see Abandonable).
                if (_vpnState.value.status != ConnectionStatus.DISCONNECTED) {
                    updateState(_vpnState.value.copy(status = ConnectionStatus.DISCONNECTING, stopReason = stopReason))
                } else {
                    mutateState { it.copy(stopReason = stopReason) }
                }
                com.example.vpn.sidecar.EngineReaper.stopAll()
                com.example.vpn.sidecar.EngineHandoff.clear()
                // A test of the cancelled attempt still inside a blocking step can start or keep an engine after this
                // moment (2026-12-08: libradiance.so from Smart Connect's Lantern race ran ~10 min after Stop). Swept again
                // shortly after the teardown while nothing new started; untracked processes in the LAB folders are killed.
                com.example.vpn.sidecar.EngineReaper.sweepAfterStop(
                    roots = listOf(java.io.File(noBackupFilesDir, "lab-engines")),
                    stillStopped = { _vpnState.value.status.let { it == ConnectionStatus.DISCONNECTED || it == ConnectionStatus.DISCONNECTING ||
                        it == ConnectionStatus.FAILED } },
                    log = { XrayLogManager.w("VPN", it) })
                serviceScope.launch {
                    // A second Disconnect while one runs joins it instead of tearing down twice.
                    lifecycle.singleTeardown { userDisconnect() }
                }
            }
            ACTION_RECONNECT -> {
                val fgOk = showForegroundNotification("Reconnecting Maximus VPN...")
                if (!fgOk) {
                    if (!protectionRequested) stopSelf()
                    return START_NOT_STICKY
                }
                lifecycle.newIntent()
                connectJob?.cancel()
                val connectTicket = lifecycle.current()
                connectJob = serviceScope.launch(AttemptTicket(connectTicket)) { settleConnect(connectTicket) {
                    val profile = activeProfile
                    if (profile != null) {
                        connect(profile)
                    } else {
                        updateState(_vpnState.value.copy(
                            status = ConnectionStatus.FAILED,
                            errorMessage = "Cannot reconnect: no active server profile."
                        ))
                        if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                        if (!protectionRequested) stopSelf()
                    }
                } }
                armConnectDeadline(connectTicket)
            }
        }

        return if (action == ACTION_CONNECT || action == ACTION_RECONNECT) START_STICKY else START_NOT_STICKY
    }

    /** Profile ids tried in this Connect: the user's pick and each deadline fallback (see [ConnectDeadline]). */
    private val deadlineTried: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    @Volatile private var deadlineFallbacks = 0
    private var deadlineJob: Job? = null

    /**
     * Watches the Connect started with [ticket]: an attempt that carries no verified traffic within its budget
     * ([ConnectDeadline]) is stopped with a reason, and the path verified on this network or the next built-in takes
     * over. 2026-11-25 engine test: failing engines held the tunnel for 3-7+ minutes with no internet and no message.
     * Ends at the first verified connection, the user's Stop, or a newer Connect (the ticket is no longer current).
     */
    private fun armConnectDeadline(ticket: Long) {
        deadlineJob?.cancel()
        deadlineJob = serviceScope.launch {
            var watched: String? = null
            var since = System.currentTimeMillis()
            var budget = ConnectDeadline.ENGINE_MS
            var engineProfile = true
            var unverifiedSince: Long? = null
            // Build 179 (N1): a restart of the same manual pick keeps the first attempt's clock and announced window.
            var anchorProfile: String? = null
            var anchorSince: Long? = null
            var anchorReadyBy: Long? = null
            var anchorAttempt: String? = null
            // Attempts whose deadline already fired: their state may linger until the next attempt publishes its own.
            val fired = mutableSetOf<String>()
            while (isActive && lifecycle.isCurrent(ticket) && StopFence.admits(ticket)) {
                delay(DEADLINE_POLL_MS)
                val s = _vpnState.value
                val now = System.currentTimeMillis()
                when (s.status) {
                    // Verified: from here failover and the session's own checks own it.
                    ConnectionStatus.CONNECTED, ConnectionStatus.DEGRADED -> return@launch
                    ConnectionStatus.DISCONNECTED -> return@launch
                    ConnectionStatus.FAILED -> if (connectJob?.isActive != true) return@launch else continue
                    else -> Unit
                }
                if (s.attemptId != null && s.attemptId in fired) continue
                val profile = s.activeProfile
                val key = (s.attemptId ?: "pending") + "|" + (profile?.id ?: "")
                if (key != watched) {
                    watched = key
                    val same = profile != null && profile.id == anchorProfile
                    since = ManualCheckFailure.anchoredSince(exactSession, same, anchorSince, now)
                    if (!(exactSession && same)) {
                        anchorProfile = profile?.id
                        anchorSince = now
                        anchorReadyBy = null
                        anchorAttempt = null
                    }
                    // A manual pick of direct Psiphon also gets the time its own region rotation needs.
                    // Build 184: Smart Connect gives direct Psiphon and Shir o Khorshid the longer search (SmartLongSearch).
                    budget = profile?.let { runCatching { ConnectDeadline.budgetMs(it, manual = exactSession, smart = smartStarted) }.getOrNull() }
                        ?: ConnectDeadline.ENGINE_MS
                    engineProfile = profile == null || runCatching { com.example.vpn.sidecar.Sidecars.isEngineProfile(profile) }.getOrDefault(true)
                    unverifiedSince = null
                }
                if (s.status == ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED) {
                    if (unverifiedSince == null) unverifiedSince = now
                } else unverifiedSince = null
                val start = if (engineProfile) since else unverifiedSince ?: now
                // A manual pick waits out the readiness window its engine announced (EngineBudgetHint), so the stage
                // text and the deadline say the same thing; Smart Connect keeps its own shorter limit.
                if (exactSession && anchorReadyBy == null) {
                    anchorReadyBy = EngineBudgetHint.readyBy(s.attemptId)
                    if (anchorReadyBy != null) anchorAttempt = s.attemptId
                }
                // V1.0.5: a later announcement of the same attempt (its carrier test finished) still counts; a restart of
                // the pick keeps the first attempt's window (Build 179, N1).
                val currentReadyBy = EngineBudgetHint.readyBy(s.attemptId)
                // A restart of the pick (new attempt id) keeps the first attempt's window as a floor, and a later
                // announcement of the restarted attempt (Tor's bootstrap still advancing) still extends it.
                val effective = ConnectDeadline.effectiveBudget(budget, start,
                    if (exactSession) ConnectDeadline.manualReadyBy(anchorReadyBy, currentReadyBy) else currentReadyBy,
                    manual = exactSession)
                if (!ConnectDeadline.expired(s.status, engineProfile, start, now, effective)) continue
                s.attemptId?.let { fired += it }
                onConnectDeadline(ticket, s, effective)
                // The next attempt (a fallback) gets its own budget; a give-up ends with FAILED.
                watched = null
            }
        }
    }

    /** A profile a deadline may fall back to, when this build can run it here. */
    private suspend fun fallbackProfile(id: String): VlessProfile? = runCatching {
        val method = com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod.entries.firstOrNull { it.id == id }
        if (method?.missingDependency() != null) return@runCatching null
        (com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService, id) ?: serverRepository.getProfileById(id))
            ?.takeIf { com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null }
    }.getOrNull()

    /** What this network's latest measurement says, for [com.example.vpn.smart.SmartTiers] (only a fresh one counts). */
    private fun smartTierSignals(network: String?): com.example.vpn.smart.SmartTiers.Signals = runCatching {
        val now = System.currentTimeMillis()
        val last = com.example.vpn.smart.NetworkCapabilityDetector.last
        val fresh = network != null && com.example.vpn.smart.SmartConnectPlan.freshReading(last, network, now) != null
        val cf = network != null && com.example.vpn.connections.CloudflareFilterMemory.knownNow(network,
            freshFiltered = com.example.vpn.smart.SmartConnectPlan.cloudflareBlocked(last, network, now),
            freshReachable = fresh && last?.cloudflareReachable == true, now = now)
        com.example.vpn.smart.SmartTiers.signals(last.takeIf { fresh }, network, cf)
    }.getOrDefault(com.example.vpn.smart.SmartTiers.Signals())

    private suspend fun onConnectDeadline(ticket: Long, state: ConnectionState, budgetMs: Long) {
        if (!lifecycle.isCurrent(ticket) || !StopFence.admits(ticket)) return
        val profile = state.activeProfile
        val engine = com.example.vpn.diagnostics.EngineStages.engineOf(profile)
        val name = profile?.name?.let { com.example.core.SecretRedactor.redact(it) } ?: engine
        val seconds = (budgetMs / 1000).toInt()
        com.example.vpn.diagnostics.EngineStages.record(engine, "deadline",
            "no verified traffic within ${seconds}s (${com.example.vpn.diagnostics.EngineStages.stageName(state.status)})", error = true)
        runCatching {
            com.example.vpn.diagnostics.events.EventLog.event("connect.deadline", com.example.vpn.diagnostics.events.Severity.WARN,
                attributes = mapOf("engine" to engine, "status" to state.status.name, "budget.s" to seconds.toString(),
                    "fallbacks" to deadlineFallbacks.toString()),
                result = "FAIL", stage = com.example.vpn.diagnostics.FailureStage.TIMEOUT)
        }
        profile?.let { deadlineTried += it.id }
        val network = runCatching { com.example.vpn.smart.NetworkIdentity.current(this) }.getOrNull()
        // A path that cannot carry traffic here now is not the one to hand over to next time.
        if (network != null && profile != null) runCatching { networkMemory.winners.forget(network, profile.id) }
        // 2027-01-01: a UDP carrier (WireGuard, H3, WebRTC) that reached the deadline without traffic is evidence of the
        // UDP disruption; the next tier choice on this network goes to TCP transports first (SmartTiers.Tier.UDP_DISRUPTED).
        if (network != null && com.example.vpn.smart.UdpDisruptionBook.isUdpCarrier(profile?.id))
            com.example.vpn.smart.UdpDisruptionBook.recordNoTraffic(network)
        val settings = settingsRepository.getSettings()
        val locked = com.example.vpn.safety.OperatingModePolicy.of(settings.operationalMode).lockExit
        val tried = deadlineTried.toSet()
        val manualPick = exactSession
        val verified = if (manualPick) null else network?.let { net ->
            runCatching { networkMemory.winners.best(net, tried) { id -> !ConnectDeadline.ispExit(id) }?.profileId }.getOrNull()
        }
        // Build 181 (3.6): Smart Connect's next built-ins follow how hard this network is filtered (SmartTiers).
        val tierSignals = smartTierSignals(network)
        val tier = com.example.vpn.smart.SmartTiers.tier(tierSignals)
        val tieredPlain = com.example.vpn.smart.SmartTiers.candidates(tierSignals, ConnectDeadline.CANDIDATES,
            relay = com.example.vpn.connections.CloudflareRelayRuntime.smartReady())
        // How this network blocks (BlockSignature) orders the next built-ins too: UDP-heavy ones left out when UDP is cut.
        val tiered = if (exactSession) tieredPlain else runCatching {
            val cap = com.example.vpn.smart.NetworkCapabilityDetector.last
            val cls = com.example.vpn.smart.BlockAware.classify(this, cap,
                iranLike = com.example.vpn.connectivity.NetworkFirewalls.detect(network) != com.example.vpn.connectivity.NetworkFirewalls.Firewall.OTHER ||
                    com.example.vpn.lab.ExperimentPlanner.cloudflareBlocked(cap))
            com.example.vpn.smart.BlockAware.log(cls, "deadline fallback")
            val profiles = tieredPlain.associateWith { fallbackProfile(it) }
            val ordered = com.example.vpn.smart.BlockAwareOrder.order(tieredPlain, cls) { id ->
                profiles[id]?.let { com.example.vpn.smart.BlockAware.traits(it) } ?: com.example.vpn.smart.BlockAwareOrder.Traits() }
            com.example.vpn.smart.BlockAware.describe(ordered) { it }?.let { XrayLogManager.i("SMART", "$it (deadline fallback)") }
            ordered.items
        }.getOrDefault(tieredPlain)
        // Build 181 (3.3): Iranian conduits only for a Smart fallback on a whitelist / near-shutdown network (read once).
        com.example.vpn.sidecar.ShirokhorshidSidecar.iranConduitsAllowedOnce =
            !manualPick && com.example.vpn.smart.SmartTiers.allowIranianConduits(tier)
        if (!manualPick) com.example.vpn.diagnostics.EngineStages.record("smart", "tier",
            "${tier.title}: next ${tiered.filter { it !in tried }.take(3).joinToString()}")
        val runnable = if (manualPick) emptySet() else
            (tiered + listOfNotNull(verified)).filter { fallbackProfile(it) != null }.toSet()
        // The user's own pick (not Smart Connect) ends here with a reason: never another engine or chain.
        val decision = ConnectDeadline.decide(
            stopped = !lifecycle.isCurrent(ticket) || !StopFence.admits(ticket), exitLocked = locked,
            fallbacksSoFar = deadlineFallbacks, tried = tried, verifiedHere = verified, runnable = { it in runnable },
            candidates = tiered, manualPick = manualPick)
        when (decision) {
            ConnectDeadline.Decision.Stopped -> return
            is ConnectDeadline.Decision.Fallback -> {
                val next = fallbackProfile(decision.profileId) ?: return
                deadlineFallbacks++
                deadlineTried += next.id
                val nextName = com.example.core.SecretRedactor.redact(next.name)
                XrayLogManager.w("VPN", "[DEADLINE] $engine carried no verified traffic within ${seconds}s; trying $nextName " +
                    "(${decision.why}).")
                com.example.vpn.diagnostics.EngineStages.record(com.example.vpn.diagnostics.EngineStages.engineOf(next), "fallback",
                    "after $engine: ${decision.why}")
                // The hung attempt ends now; its engines stop so the next one does not wait behind them.
                connectJob?.cancel()
                com.example.vpn.sidecar.EngineReaper.stopAll()
                com.example.vpn.sidecar.EngineHandoff.clear()
                withContext(AttemptTicket(ticket)) {
                    runCatching { showForegroundNotification(getString(com.example.R.string.connect_deadline_fallback, name, seconds, nextName)) }
                }
                connectJob = serviceScope.launch(AttemptTicket(ticket)) { settleConnect(ticket) {
                    connect(next, smart = false, exclude = deadlineTried.toSet(), ticket = ticket)
                } }
            }
            is ConnectDeadline.Decision.GiveUp -> {
                val why = getString(when (decision.reason) {
                    ConnectDeadline.GiveUpReason.EXIT_LOCKED -> com.example.R.string.connect_deadline_reason_locked
                    ConnectDeadline.GiveUpReason.MANUAL_PICK -> com.example.R.string.connect_deadline_reason_manual
                    ConnectDeadline.GiveUpReason.FALLBACKS_USED -> com.example.R.string.connect_deadline_reason_exhausted
                    ConnectDeadline.GiveUpReason.NONE_LEFT -> com.example.R.string.connect_deadline_reason_none_left
                })
                // Build 177: "Traffic stays blocked" was shown while Daily + Kill Switch off released the block.
                val message = getString(com.example.R.string.connect_deadline_failed, name, seconds, why,
                    failureNotice(afterFailedConnect()))
                XrayLogManager.e("VPN", "[DEADLINE] $engine carried no verified traffic within ${seconds}s; stopping (${decision.reason}).")
                // Build 181: a near-shutdown network gets a clear status instead of a bare failure.
                if (!manualPick && tier == com.example.vpn.smart.SmartTiers.Tier.NEAR_SHUTDOWN) {
                    XrayLogManager.w("VPN", "[SMART] ${com.example.vpn.smart.SmartTiers.nearShutdownStatus()}")
                    com.example.vpn.diagnostics.EngineStages.record("smart", "near-shutdown",
                        com.example.vpn.smart.SmartTiers.nearShutdownStatus(), error = true)
                }
                connectJob?.cancel()
                com.example.vpn.sidecar.EngineReaper.stopAll()
                com.example.vpn.sidecar.EngineHandoff.clear()
                withContext(AttemptTicket(ticket)) {
                    val locked2 = StopFence.acquireWithin(connectionMutex, DEADLINE_LOCK_MS)
                    try {
                        if (!lifecycle.isCurrent(ticket) || !StopFence.admits()) return@withContext
                        disconnectResources()
                        updateState(_vpnState.value.copy(status = ConnectionStatus.FAILED, errorMessage = message,
                            failureStage = com.example.vpn.diagnostics.FailureStage.TIMEOUT))
                        endFailedSession(getString(com.example.R.string.connect_deadline_notification))
                    } finally {
                        if (locked2) connectionMutex.unlock()
                    }
                }
            }
        }
    }

    /** Build 184: the automatic Psiphon / Shir o Khorshid retry after a failed Smart search ([com.example.vpn.smart.SmartLongSearch]). */
    private var smartRetryJob: Job? = null
    /** Retries [smartRetryJob] started since the user's last Connect. */
    @Volatile private var smartRetries = 0

    private fun cancelSmartRetry() {
        smartRetryJob?.cancel()
        smartRetryJob = null
    }

    /**
     * Build 184: Smart Connect's search for the Connect with [ticket] ended without a connection. While the session stays
     * Smart Connect's and the service stays up (traffic protection kept), direct Psiphon (its own ladder goes on to Shir
     * o Khorshid) is tried again every [com.example.vpn.smart.SmartLongSearch.RETRY_INTERVAL_MS], at most
     * [com.example.vpn.smart.SmartLongSearch.MAX_RETRIES] times since the user's Connect. Each retry is one attempt: when
     * it fails (its deadline, or a failed start) the next one waits its interval; no new fallback ladder runs. The
     * user's Stop, a new Connect or a mode switch (a newer ticket) ends the timer, and a verified connection ends it too;
     * nothing runs for a manual pick. Only a delay waits between retries: no engine runs and no request is sent meanwhile.
     * Idempotent: a give-up during a retry leaves the running timer to schedule the next one.
     */
    private fun scheduleSmartRetry(ticket: Long, manual: Boolean, exitLocked: Boolean) {
        if (!lifecycle.isCurrent(ticket) || !StopFence.admits(ticket)) return
        if (smartRetryJob?.isActive == true) return
        if (!com.example.vpn.smart.SmartLongSearch.retryAfterGiveUp(smart = smartStarted, manual = manual,
                exitLocked = exitLocked, serviceStays = protectionRequested, retriesSoFar = smartRetries)) return
        val search = com.example.vpn.smart.SmartLongSearch
        smartRetryJob = serviceScope.launch {
            while (isActive && smartRetries < search.MAX_RETRIES) {
                val retry = smartRetries + 1
                XrayLogManager.i("SMART", search.scheduledText(retry))
                com.example.vpn.diagnostics.EngineStages.record("smart", "retry scheduled",
                    "in ${search.RETRY_INTERVAL_MS / 60_000} min ($retry of ${search.MAX_RETRIES})")
                delay(search.RETRY_INTERVAL_MS)
                fun current() = lifecycle.isCurrent(ticket) && StopFence.admits(ticket)
                if (!search.retryDue(smart = smartStarted, manual = exactSession, current = current(),
                        status = _vpnState.value.status) || connectJob?.isActive == true) return@launch
                val next = search.RETRY_PROFILES.firstNotNullOfOrNull { fallbackProfile(it) } ?: return@launch
                if (!current() || !protectionRequested) return@launch
                smartRetries = retry
                deadlineTried.clear()
                deadlineTried += next.id
                // One attempt: when it runs out of time the deadline gives up at once instead of a new fallback ladder.
                deadlineFallbacks = ConnectDeadline.MAX_FALLBACKS
                val nextName = com.example.core.SecretRedactor.redact(next.name)
                XrayLogManager.i("SMART", "Smart Connect retry $retry of ${search.MAX_RETRIES}: $nextName.")
                com.example.vpn.diagnostics.EngineStages.record(com.example.vpn.diagnostics.EngineStages.engineOf(next), "retry",
                    "Smart Connect retry $retry of ${search.MAX_RETRIES}")
                runCatching {
                    com.example.vpn.diagnostics.events.EventLog.event("smart.retry", attributes = mapOf(
                        "retry" to retry.toString(), "profile" to next.id))
                }
                withContext(AttemptTicket(ticket)) {
                    runCatching { showForegroundNotification(getString(com.example.R.string.smart_retry_running, retry, search.MAX_RETRIES)) }
                }
                val attempt = serviceScope.launch(AttemptTicket(ticket)) { settleConnect(ticket) {
                    connect(next, smart = false, ticket = ticket)
                } }
                connectJob = attempt
                armConnectDeadline(ticket)
                // Wait for this retry's outcome: verified traffic ends the timer; a failure (the attempt ended and the state
                // says FAILED) goes round to the next interval.
                while (isActive) {
                    delay(SMART_RETRY_POLL_MS)
                    if (!current()) return@launch
                    val status = _vpnState.value.status
                    if (status == ConnectionStatus.CONNECTED || status == ConnectionStatus.DEGRADED ||
                        status == ConnectionStatus.DISCONNECTED) return@launch
                    if (status == ConnectionStatus.FAILED && connectJob?.isActive != true) break
                }
                if (!protectionRequested) return@launch
            }
        }
    }

    /**
     * Runs one connect job's [block]. When the job ends (returns or throws) while it is still the newest request and the
     * state still says "connecting", the state becomes FAILED with a reason instead of an endless spinner
     * ([UnfinishedConnect], build 175: direct Psiphon showed "Preparing" for 18 minutes after its start ended silently).
     */
    private suspend fun settleConnect(ticket: Long, block: suspend () -> Unit) {
        var error: Throwable? = null
        try {
            block()
        } catch (e: Throwable) {
            error = e
            throw e
        } finally {
            val cancelled = kotlinx.coroutines.currentCoroutineContext()[Job]?.isCancelled == true
            val state = _vpnState.value
            if (UnfinishedConnect.stuck(state.status, lifecycle.isCurrent(ticket), cancelled) && StopFence.admits()) {
                val reason = UnfinishedConnect.reason(error)
                runCatching {
                    XrayLogManager.e("VPN", "[DIAGNOSTICS] $reason")
                    com.example.vpn.diagnostics.events.EventLog.event("connect.unfinished",
                        com.example.vpn.diagnostics.events.Severity.ERROR, attributes = mapOf(
                            "status" to state.status.name, "error" to (error?.javaClass?.simpleName ?: "none")),
                        result = "FAIL", stage = com.example.vpn.diagnostics.FailureStage.UNKNOWN)
                }
                val shown = runCatching { getString(com.example.R.string.connect_unfinished_message) }.getOrDefault(reason)
                updateState(_vpnState.value.copy(status = ConnectionStatus.FAILED, errorMessage = shown,
                    failureStage = com.example.vpn.diagnostics.FailureStage.UNKNOWN))
                runCatching { showForegroundNotification(getString(com.example.R.string.connect_unfinished_notification)) }
            }
        }
    }

    /**
     * [smart]: race the saved servers with real requests first ([profile] leads) and connect the fastest
     * that works; [exclude] are servers to leave out (one the watchdog just gave up on).
     */
    private suspend fun connect(
        profile: VlessProfile,
        smart: Boolean = false,
        exclude: Set<String> = emptySet(),
        /** The user pressed Connect (not failover, reconnect or Always-on); see FailClosedPolicy. */
        startedByUser: Boolean = false,
        /** The user chose "Connect anyway" for a server whose real pre-flight failed (see PathGate). */
        force: Boolean = false,
        /** Automatic work (failover, auto-reconnect) carries the intent it started in; a newer one drops it. */
        ticket: Long? = null,
        /** Start [profile] exactly as given for this attempt only (the ~16 KB freeze retry, see [onFreeze]). */
        pinned: Boolean = false,
        /** Issue #463: a failover replacement verified before the old tunnel was stopped ([failoverMakeBeforeBreak]). */
        preverified: com.example.vpn.smart.ServerRace.Winner? = null,
        /** Issue #463: the failover preparation just raced the first wave's paths; this search does not race them again. */
        skipFirstWave: Boolean = false
    ): Unit = connectionMutex.withLock {
        if (ticket != null && !lifecycle.isCurrent(ticket)) {
            XrayLogManager.i("VPN", "Dropped an automatic reconnect: a newer Connect or Disconnect came after it.")
            return@withLock
        }
        connectLocked(profile, smart, exclude, startedByUser, force, pinned = pinned, preverified = preverified, skipFirstWave = skipFirstWave)
    }

    /** The session was started with the power button: only the selected config, as saved (see [EXTRA_EXACT]). */
    @Volatile private var exactSession = false
    /** The session is "رفع تحریم سریع" (AntiSanctionChain): an AI kill switch, see [afterFailedConnect]. */
    @Volatile private var antiSanctionSession = false
    /** Restarts of the same engine after a manual pick's first traffic check failed, in this Connect ([ManualCheckFailure]). */
    @Volatile private var manualSameEngineRetries = 0
    /** Recovery-found paths dropped at once after a failed traffic check, in this Connect ([com.example.vpn.smart.IranFastPath.dropRecoveryPathNow]). */
    @Volatile private var recoveryCheckRetries = 0
    /** The session was started by the power button itself; false for a pick in a list or an engine page (N2). */
    @Volatile private var powerButtonSession = false
    /** The user's Connect tap not yet followed by verified traffic; 0 otherwise ([ConnectTiming]). */
    @Volatile private var userConnectAt = 0L
    /** The session was started by the user's Connect (not Always-on); see [endFailedSession]. */
    @Volatile private var userSession = false
    /**
     * Issue #463: the running attempt was started by the failover (or a hand-off from the Autopilot), not by the user's
     * Connect: its failure is never released as the user's own failed Connect ([com.example.vpn.safety.UnprotectedWarning]).
     */
    @Volatile private var failoverStarted = false

    /**
     * Paths that also carried traffic when Smart Connect compared them, best first: the next one is used when
     * the download check finds the chosen one stalls (see [switchAfterStall]). Cleared by every user Connect.
     */
    @Volatile private var smartRunnersUp: List<com.example.vpn.smart.ServerRace.Winner> = emptyList()

    /** The post-connect speed pick already ran (or switched) since the user's last Connect: never twice. */
    @Volatile private var speedPickRan = false
    @Volatile private var stallSwitches = 0
    /** Quality monitor actions taken since the user's last Connect ([com.example.vpn.smart.QualityMonitor.MAX_ACTIONS]). */
    @Volatile private var qualityActions = 0
    /** Issue #463: the last measured download rate (bytes per second) and the attempt it was measured in. */
    @Volatile private var linkRate: Pair<String, Long>? = null
    /** When the last quality move of this Connect was made (0: none), for QualityMonitor's hysteresis. */
    @Volatile private var qualityLastActionAt = 0L
    /** Lantern was already restarted for speed since the user's last Connect. */
    @Volatile private var qualityLanternRotated = false
    /** The later Smart Connect stages already ran after a stall or freeze since the user's Connect. */
    @Volatile private var stallEscalated = false

    /** The same-server retry a ~16 KB freeze started ([onFreeze]); its own transfer check decides what follows. */
    private data class FreezeRescue(val serverId: String, val variantId: String, val rescue: com.example.vpn.smart.FreezeFailover.Rescue,
                                    /** The Uplink Shield MSS ladder step the variant runs at, when it is a shield retry. */
                                    val mss: Int? = null)
    @Volatile private var freezeRescue: FreezeRescue? = null
    /** Servers that already had their same-server freeze retry since the user's Connect. */
    private val freezeRescued: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    @Volatile private var freezeSwitches = 0

    /** The subscription this session's Smart Connect and failover pick from ("Auto" on its header), or null for every server. */
    @Volatile private var smartGroup: String? = null

    /** What worked on each carrier or Wi-Fi: stealth alternates, kinds of connection, probe time limits. */
    private val networkMemory: com.example.vpn.smart.NetworkMemory get() = com.example.RayApplication.instance.networkMemory

    /**
     * Races the saved servers other than [exclude] (see ServerRace) and returns the fastest that works.
     * When none works as saved (a network that filters every kind), the best-ranked one is tried in
     * disguise with [finder] (its saved form was just tested, so that step is skipped).
     */
    private suspend fun raceServers(
        exclude: Set<String>,
        network: String,
        timeoutSec: Int,
        finder: com.example.vpn.stealth.StealthPathFinder,
        /** Only the selected server that just failed preflight may be retried in disguise. */
        retryDisguisedProfileId: String? = null,
        /**
         * The user pressed Smart Connect: compare several working paths (rechecked, LAB results and measured
         * speeds on [routeNetwork] counted) instead of taking the first that answers (see ServerRace).
         */
        compare: Boolean = false,
        /** Paths that work now (the selected server just passed) and compete in the comparison. */
        seed: List<com.example.vpn.smart.ServerRace.Winner> = emptyList(),
        routeNetwork: String = network
    ): com.example.vpn.smart.ServerRace.Winner? {
        // Profiles carried by an engine program cannot be measured before it runs, so they are not raced.
        val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
            .filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
        val group = smartGroup
        val all = com.example.vpn.smart.SubscriptionGroup.limit(saved, group)
        if (group != null) XrayLogManager.i("SMART", if (all.size < saved.size)
            "Auto group: racing the ${all.size} config(s) of ${com.example.vpn.smart.SubscriptionGroup.describe(group)}."
            else "Auto group: ${com.example.vpn.smart.SubscriptionGroup.describe(group)} has no config to race; using every saved server.")
        val intel = runCatching { com.example.RayApplication.instance.iranIntel.current() }.getOrNull()
        // What the LAB's Full Analysis found working here, and what the download check measured through each server here.
        val proven = if (compare) runCatching { com.example.RayApplication.instance.lab.provenOn(routeNetwork).toSet() }.getOrDefault(emptySet())
            else emptySet()
        val speeds = networkMemory.speeds
        val penalty = { p: VlessProfile -> speeds.penaltyMs(routeNetwork, p.id) }
        if (proven.isNotEmpty()) XrayLogManager.i("SMART", "${proven.size} config(s) the LAB's Full Analysis found working here go first.")
        val ranked = com.example.vpn.smart.ServerRace.rank(
            all, networkMemory.workingKinds(network), networkMemory.recentFailures(network), exclude = exclude + seed.map { it.owner.id },
            limit = com.example.vpn.smart.ServerRace.FULL_LIMIT,
            adjust = { p -> intel?.adjustmentFor(p, network)?.value ?: 0.0 },
            preferred = proven, penaltyMs = penalty
        )
        // UDP where UDP is blocked, IPv6 where there is no IPv6: skipped, not hammered (TransportCapabilityEngine).
        val ordered = com.example.vpn.connectivity.TransportCapabilityEngine.order(ranked, transportCapabilities(network)).let {
            // Issue #463: automatic picks never start a UDP-only path where the network profile says UDP is filtered.
            com.example.vpn.netaware.NetworkAware.withoutUdpWhereFiltered(it, com.example.vpn.netaware.NetworkAware.udpFiltered(routeNetwork)).first
        }.let { list ->
            // MAXIMUS Autopilot (P0 item 5): where UDP has not been proven open on this network, Hysteria2 / TUIC / QUIC paths
            // race last (after every TCP path), never first: build 221's Hysteria2 verified and died ~107 s later.
            val prof = networkMemory.profiles.profile(routeNetwork)
            val (udp, tcp) = list.partition { com.example.vpn.netaware.PathScorer.udpLast(com.example.vpn.netaware.PathFamily.of(it), prof) }
            tcp + udp
        }.let { list ->
            // Autopilot v2: only a strong signal (conditions measured at this Connect, what each path kind did on this
            // network, failed uploads) moves a config; within a bucket the race's own order (speeds, LAB, intel) holds.
            if (!autopilotOn()) list else {
                val bonus = autopilotBonus(routeNetwork)
                com.example.vpn.autopilot.AutopilotScore.reorder(list, bonus).also { re ->
                    if (re != list) com.example.vpn.netaware.NetworkDecisionLog.record("autopilot", "race order adjusted: " +
                        re.take(5).joinToString("; ") { "${com.example.core.SecretRedactor.redact(it.name)} " +
                            "(${pathKindOf(it).label}, ${"%+.0f".format(java.util.Locale.US, bonus(it))})" })
                }
            }
        }.let { list -> carrierOrder(list, routeNetwork) }
        // Servers that failed a real request on this network moments ago are not raced again (ConnectivityBrain).
        val book = com.example.vpn.connectivity.ConnectivityBrain.book
        val freezes = networkMemory.freezes
        // Frozen here, and every saved server on the same IPv4 /16 as a frozen one (FrozenGuard.widen; build 151).
        val frozenIds = freezes.frozen(network)
        val frozenHere = com.example.vpn.smart.FrozenGuard.widen(frozenIds, all)
        if (frozenHere.size > frozenIds.size) XrayLogManager.i("SMART", "${frozenHere.size - frozenIds.size} server(s) share a /16 " +
            "with a server frozen on this network; treated as frozen here.")
        // Never down to nothing: the oldest-skipped come back (unfrozen first) when fewer than a few are left (PoolRefill).
        val refill = com.example.vpn.smart.PoolRefill.refill(ordered,
            failedAt = { book.recentFailureAt(com.example.vpn.connectivity.PathRef.of(it)) }, frozen = { it.id in frozenHere })
        val fresh = if (book.session()?.networkKey == routeNetwork) {
            val verifiedOrder = book.eligibleInOrder(refill.candidates, com.example.vpn.connectivity.PathRef::of)
            val verifiedIds = verifiedOrder.mapTo(hashSetOf()) { it.id }
            verifiedOrder + refill.candidates.filterNot { it.id in verifiedIds }
        } else refill.candidates
        if (refill.skipped > 0) XrayLogManager.i("SMART", com.example.vpn.smart.PoolRefill.describe(refill))
        // Last-known-good servers on this network (they passed the upload/download check here) are tested first,
        // and servers that showed the ~16 KB freeze here go to the back while they cool down (FreezeBook).
        val lastGoodIds = freezes.lastGood(network).filter { it !in exclude }
        val eligibleLastGood = if (lastGoodIds.isEmpty()) emptyList() else com.example.vpn.smart.ServerRace.rank(
            all.filter { it.id in lastGoodIds }, exclude = exclude + seed.map { it.owner.id }, limit = lastGoodIds.size
        ).filter { book.eligibility(com.example.vpn.connectivity.PathRef.of(it)).automatic }
        val freezeOrder = com.example.vpn.smart.FreezeBook.order(fresh, lastGoodIds, frozenHere, eligibleLastGood)
        XrayLogManager.i("SMART", freezeOrder.describe())
        // A server frozen here does not compete (a stealth form of it meets the same per-connection cap); it is
        // the last resort only when nothing else is left (FrozenGuard).
        val guard = com.example.vpn.smart.FrozenGuard.split(seed, freezeOrder.profiles, frozenHere, { it.owner.id }, { it.id })
        if (guard.leftOut > 0) XrayLogManager.i("SMART", "Left out ${guard.leftOut} server(s) frozen on this network; used only if nothing else works.")
        val candidates = guard.candidates
        val raceSeed = guard.seed
        if (ordered.size < ranked.size) {
            XrayLogManager.i("SMART", "Skipped ${ranked.size - ordered.size} servers whose transport this network does not carry.")
        }
        val dead = all.filter { it.id == retryDisguisedProfileId && (it.id !in frozenHere || candidates.isEmpty()) }
        if (candidates.isEmpty() && dead.isEmpty()) return raceSeed.firstOrNull() ?: guard.lastResortSeed.firstOrNull()
        XrayLogManager.i("SMART", "Testing ${candidates.size} other servers on ${com.example.vpn.smart.NetworkKey.describe(network)}" +
            if (compare) "; comparing the working ones before choosing." else ".")
        val resolve = { p: VlessProfile -> if (p.profileType != ProfileType.XRAY_JSON && !isLiteralIp(p.address)) resolveEndpoint(p) else p }
        val raceJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        // MAXIMUS Autopilot (P0 item 1): every host of the pool is looked up at once through the DNS ladder before the race,
        // so no candidate waits behind another's DNS and none is dropped only because its turn came too late.
        runCatching { prefetchHosts(dead + candidates) }.onFailure { if (it is CancellationException) throw it }
        // Abandonable: a Stop returns from here at once; the round already running finishes on its own.
        com.example.vpn.Abandonable.run {
            com.example.vpn.smart.ServerRace(probe = ::probeAll,
                fallback = { p -> if (p.profileType == ProfileType.XRAY_JSON || isLiteralIp(p.address)) null
                    else ladderFallback(p, p.address.trim().removePrefix("[").removeSuffix("]")) },
                onUnresolved = { left -> unresolvedForRescue = left }
            ).run(candidates, resolve,
                timeoutSec.coerceAtLeast(com.example.vpn.smart.ServerRace.FULL_MIN_TIMEOUT_SEC),
                maxBatches = com.example.vpn.smart.ServerRace.FULL_BATCHES, onFailure = {
                networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(it))
                runCatching { networkMemory.profiles.recordConnectFailure(routeNetwork, it.effectiveFingerprint,
                    com.example.vpn.netaware.PathFamily.of(it), kind = pathKindOf(it).code) }
            }, disguiseOnly = dead, shouldStop = { raceJob?.isActive == false },
                contenders = if (compare) com.example.vpn.smart.ContenderPick.CONTENDERS else 1,
                seed = raceSeed, preferred = proven, penaltyMs = penalty)
        }?.let { return it }
        guard.lastResortSeed.firstOrNull()?.let {
            XrayLogManager.w("SMART", "Only the selected server answered, and it froze on this network before; using it as the last resort.")
            return it
        }
        if (compare) return null
        val best = candidates.firstOrNull() ?: return null
        val choice = com.example.vpn.Abandonable.run { runCatching { finder.choose(best, resolve, all.filterNot { it.id in exclude }, firstFailed = true) }.getOrNull() } ?: return null
        return choice.latencyMs?.let { com.example.vpn.smart.ServerRace.Winner(choice.profile, choice.owner, it) }
    }

    /**
     * True when real lookups on [network] in the last day saw its DNS answer server names with block pages.
     * A connect that skips the lookup (cached answer, IP address, private lookup) must not call the network open.
     */
    private fun dnsTamperedOn(network: String?): Boolean = runCatching {
        com.example.RayApplication.instance.dnsResilience.profile(network, EndpointResolver.DOH_ENDPOINTS).tamperedNames.isNotEmpty()
    }.getOrDefault(false)

    /** What this network was measured to carry, plus how UDP kinds fared here lately. */
    private fun transportCapabilities(network: String): com.example.vpn.connectivity.TransportCapabilityEngine.Capabilities {
        val working = networkMemory.workingKinds(network)
        val failing = networkMemory.recentFailures(network)
        val udpKinds = setOf("QUIC", "WireGuard")
        val udpFailing = (failing.any { it in udpKinds } && working.none { it in udpKinds }) ||
            // Issue #463: the network profile's UDP-filtered verdict (kept for days, not 30 minutes).
            com.example.vpn.netaware.NetworkAware.udpFiltered(com.example.vpn.netaware.NetworkAware.key(this))
        // Measurements older than ten minutes may describe another network: treated as not measured.
        val measured = com.example.vpn.smart.NetworkCapabilityDetector.last
            ?.takeIf { System.currentTimeMillis() - it.measuredAt < 10 * 60_000L }
        return com.example.vpn.connectivity.TransportCapabilityEngine.capabilities(
            measured,
            com.example.vpn.connectivity.TransportCapabilityEngine.History(
                udpFailures = if (udpFailing) com.example.vpn.connectivity.TransportCapabilityEngine.IMPAIRED_AFTER else 0
            )
        )
    }

    /**
     * A CDN-fronted server (WebSocket, HTTPUpgrade, XHTTP, gRPC or H2 over TLS; Cloudflare, Fastly, CloudFront
     * or Gcore) whose address is blocked usually still answers on another edge of the same CDN: this looks for
     * one ([com.example.vpn.cleanip.CleanEdgePlan]) and returns the same server reached through it, if it
     * carries two real requests. Cloudflare is not scanned on a network that proxies Cloudflare TLS by name.
     */
    private suspend fun cleanIpPath(
        profile: VlessProfile,
        timeoutSec: Int,
        /** The config's CDN when the caller already looked it up; null looks it up here. */
        knownCdn: com.example.vpn.cleanip.Cdn? = null
    ): com.example.vpn.smart.ServerRace.Winner? {
        if (!com.example.vpn.cleanip.CdnEdgeScanner.fronted(profile)) return null
        val started = System.currentTimeMillis()
        val app = com.example.RayApplication.instance
        val finder = app.cdnCleanIps
        val scanNetwork = ledgerNetwork()
        // The CDN lookup (a DNS answer for a domain address) and the SNI-proxy check do blocking network I/O:
        // each runs in the service scope and is only waited on briefly. A check that finishes later is still
        // remembered for this network, so the next connect here knows.
        val cdn = knownCdn ?: bounded(CLEAN_IP_LOOKUP_MS) { finder.cdnOf(profile) }
        val proxied = if ((cdn ?: com.example.vpn.cleanip.Cdn.CLOUDFLARE) != com.example.vpn.cleanip.Cdn.CLOUDFLARE) false
            else app.cleanIpCache.sniProxied(scanNetwork)
                ?: bounded(CLEAN_IP_LOOKUP_MS) { finder.cloudflareProxied(scanNetwork, app.networkCountry()) }
        val decision = com.example.vpn.cleanip.CleanEdgePlan.decide(profile, cdn, proxied)
        if (!decision.runs) {
            XrayLogManager.i("SMART", "Clean-edge scan skipped: ${decision.skipped}.")
            return null
        }
        showForegroundNotification("Looking for a verified clean path...")
        val scope = com.example.vpn.connectivity.EndpointScoringEngine.destinationScope(scanNetwork, profile)
        val endpointScores = app.endpointScores
        val cached = endpointScores.validated(scope)
        // Candidates must pass TLS with this server's own name (and, for Cloudflare WebSocket, its WebSocket/HTTP
        // exchange), not just a TCP connect: on a filtered network nearly every CDN address accepts TCP and then
        // drops TLS. Addresses that worked here before are tested first; what passes before the time limit is kept.
        val found = java.util.Collections.synchronizedList(mutableListOf<String>())
        if (decision.websocketScan) withTimeoutOrNull(CLEAN_IP_SCAN_LIMIT_MS) {
            try {
                com.example.panels.CleanIpOptimizer().scan(profile, targetPort = profile.port, enableSpeedTest = false,
                    candidateCount = 48, preferred = endpointScores.remembered(scope, limit = 4),
                    enough = 6, onAccepted = { found += it.ip },
                    assertNetwork = {
                        check(ledgerNetwork() == scanNetwork) { "Network changed during clean-IP scan" }
                    }) { }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                XrayLogManager.w("SMART", "Clean-IP scan stopped: ${e.message}")
            }
        }
        val websocket = synchronized(found) { found.toList() }
        val remaining = CLEAN_IP_SCAN_LIMIT_MS - (System.currentTimeMillis() - started)
        // XHTTP, gRPC and H2 configs, Fastly/CloudFront/Gcore fronts, and too few WebSocket edges: handshake-ranked
        // edges of the config's own CDN with its own TLS name, cached per network (fresh cache answers at once).
        val handshake = if (!com.example.vpn.cleanip.CleanEdgePlan.topUp(decision, websocket.size, remaining)) emptyList() else
            withTimeoutOrNull(remaining) {
                runCatching {
                    finder.find(profile, scanNetwork, app.networkCountry(), preferred = websocket, speedTop = 0, checkProxy = false,
                        knownCdn = decision.cdn)
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .onSuccess { f -> XrayLogManager.i("SMART", "${f.cdn?.label ?: "CDN"} edges for ${profile.transport}: ${f.ips.size}${if (f.fromCache) " (remembered here)" else ""}.") }
                    .getOrNull()?.ips
            }.orEmpty()
        if (ledgerNetwork() != scanNetwork) return null
        val candidates = com.example.vpn.cleanip.CleanEdgePlan.candidates(cached, websocket, handshake)
        if (candidates.isEmpty()) return null
        val attempt = kotlinx.coroutines.currentCoroutineContext()[Job]
        return com.example.vpn.Abandonable.run {
            com.example.vpn.smart.CleanPathRace.select(profile, candidates,
                probe = { paths -> probeAll(paths, timeoutSec) },
                cancelled = { attempt?.isActive == false || ledgerNetwork() != scanNetwork })
        }?.also {
            endpointScores.record(listOf(com.example.vpn.connectivity.EndpointScoringEngine.Measurement(
                it.profile.address, scope, System.currentTimeMillis(), true, it.latencyMs)))
            XrayLogManager.i("SMART", "A clean ${decision.cdn?.label ?: "CDN"} path carried two real requests (${it.latencyMs} ms).")
        }
    }

    /** [block] on the service scope, waited on for at most [ms]; null when it took longer or failed. It keeps running. */
    private suspend fun <T> bounded(ms: Long, block: () -> T): T? {
        val job = serviceScope.async(Dispatchers.IO) { runCatching(block).getOrNull() }
        return withTimeoutOrNull(ms) { job.await() }
    }

    /**
     * GOD MODE's last step before reporting no path: Cloudflare WARP on the WireGuard path, which needs
     * no server of the user's. The first use registers a device over the phone's own network.
     */
    private suspend fun warpPath(timeoutSec: Int): com.example.vpn.smart.ServerRace.Winner? {
        showForegroundNotification("Trying Cloudflare WARP...")
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val network = cm?.allNetworks.orEmpty().firstOrNull { n ->
            cm?.getNetworkCapabilities(n)?.let { caps ->
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        } ?: return null
        val warp = runCatching {
            com.example.vpn.warp.WarpProvider.profile(this) { url ->
                network.openConnection(url, java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
            }
        }.onFailure { XrayLogManager.w("SMART", "Cloudflare WARP registration failed: ${it.message}") }.getOrNull() ?: return null
        if (com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(warp) != null) return null
        val outcome = com.example.vpn.Abandonable.run { probe(warp, timeoutSec) }
        return (outcome as? com.example.xray.RealDelayProbe.Outcome.Delay)?.let {
            XrayLogManager.i("SMART", "Cloudflare WARP carries traffic (${it.latencyMs} ms).")
            com.example.vpn.smart.ServerRace.Winner(warp, warp, it.latencyMs)
        }
    }

    /** One real request per profile; each result counts towards the search stage that is running. */
    private fun probeAll(profiles: List<VlessProfile>, timeoutSec: Int): List<com.example.xray.RealDelayProbe.Outcome> =
        run {
            // The stage shows the requests under way, not "0 tested", while a batch runs (2026-12-07 Iranian-link test).
            search?.testing(profiles.size)
            try { com.example.xray.RealDelayProbe.measure(profiles, timeoutSec) } finally { search?.testingDone(profiles.size) }
        }.also { outcomes ->
            val tracker = search ?: return@also
            outcomes.forEach { o ->
                when (o) {
                    is com.example.xray.RealDelayProbe.Outcome.Delay -> tracker.count(carried = true)
                    is com.example.xray.RealDelayProbe.Outcome.Failed -> tracker.count(carried = false)
                    is com.example.xray.RealDelayProbe.Outcome.NotRun -> Unit
                }
            }
        }

    private fun probe(profile: VlessProfile, timeoutSec: Int): com.example.xray.RealDelayProbe.Outcome = probeAll(listOf(profile), timeoutSec).first()

    /**
     * A recovered copy's real request: one with a fork-only field (the oob recipe's dialMode) goes through an isolated
     * fork sidecar, since stock Xray would drop that field and test another path; any other through [stock].
     */
    private fun probeRecovered(profile: VlessProfile, timeoutSec: Int,
                               stock: (VlessProfile) -> com.example.xray.RealDelayProbe.Outcome): com.example.xray.RealDelayProbe.Outcome {
        if (!com.example.vpn.sidecar.ForkXraySidecar.applies(profile)) return stock(profile)
        val r = com.example.vpn.lab.EngineProbe.test(this, com.example.vpn.sidecar.ForkXraySidecar, profile, timeoutSec, record = false)
        return com.example.vpn.connectivity.ForkAwareProbe.outcome(r.stage.carriesTraffic, r.notTested, r.latencyMs, r.failure)
    }

    /**
     * Build 181 Phase 5 (B): the Smart ECH decision for [profile] when Xray carries it, or null (no ECH added). A manual
     * ECHConfigList always applies; automatic ECH needs a Cloudflare front and, on a manual pick, ECH that carried
     * traffic on this network before (a Smart pick tries it). A stale key is fetched by DoH first, and an outer name not
     * yet seen here gets one short Smart SNI probe (≤3 s), so a blocked outer name is skipped instead of costing an attempt.
     */
    /**
     * Build 181 Phase 6: the decision for a config of the user's own ECH-enabled server when Xray carries it, or null
     * (not such a config). A decision that does not apply means plain TLS to that server on this network (cooldown).
     */
    private fun personalEchFor(profile: VlessProfile): com.example.vpn.smartsni.PersonalEch.Decision? {
        if (EngineSelectionPolicy.select(profile) != EngineSelectionPolicy.Runtime.XRAY) return null
        val net = com.example.vpn.connections.BuiltinMethodMemory.network()
        val d = com.example.vpn.smartsni.PersonalEch.decide(profile, net)
        if (d.entry == null) return null
        XrayLogManager.i("SMART", "Personal server ECH: " + if (d.applies) "on, outer name ${d.entry.outer}" else "off (${d.reason})")
        return d
    }

    private fun smartEchFor(profile: VlessProfile, smartPick: Boolean): com.example.vpn.smartsni.SmartEch.Decision? {
        if (EngineSelectionPolicy.select(profile) != EngineSelectionPolicy.Runtime.XRAY) return null
        val ech = com.example.vpn.smartsni.SmartEch
        val sni = com.example.vpn.smartsni.SmartSni
        val net = com.example.vpn.connections.BuiltinMethodMemory.network()
        val log: (String) -> Unit = { XrayLogManager.i("SMART", it) }
        if (com.example.vpn.smartsni.SmartSniSettings.manualEchConfig.isBlank()) {
            if (!com.example.vpn.smartsni.SmartSniSettings.smartEch || profile.echConfigList.isNotBlank() || !ech.cloudflareFronted(profile)) return null
            if (!smartPick && ech.state(net).okAt <= 0) return null
            val state = ech.refresh(net, log = log)
            val outer = state.outer
            if (outer != null && outer !in sni.ranked(net) && outer !in sni.cooling(net)) {
                val p = sni.probe(net, listOf(outer), com.example.vpn.cleanip.CdnRanges.sample(com.example.vpn.cleanip.Cdn.CLOUDFLARE, 2), 3_000L, log).firstOrNull()
                if (p != null && p.verdict !in setOf(com.example.vpn.smartsni.SmartSni.Verdict.PASSED, com.example.vpn.smartsni.SmartSni.Verdict.REACHED, com.example.vpn.smartsni.SmartSni.Verdict.SKIPPED))
                    sni.rotate(net, outer)
            }
        }
        val d = ech.decide(profile, net)
        log("Smart ECH: " + if (d.applies) "on, outer name ${d.outer} (${d.reason})" else "off (${d.reason})")
        return d.takeIf { it.applies }
    }

    private suspend fun connectLocked(
        userProfile: VlessProfile,
        smart: Boolean = false,
        exclude: Set<String> = emptySet(),
        startedByUser: Boolean = false,
        force: Boolean = false,
        reuseSidecar: VlessProfile? = null,
        pinned: Boolean = false,
        preverified: com.example.vpn.smart.ServerRace.Winner? = null,
        skipFirstWave: Boolean = false
    ): Unit = withContext(Dispatchers.IO) {
        ConnectRun(userProfile, smart, exclude, startedByUser, force, reuseSidecar, pinned, preverified, skipFirstWave).execute()
    }

    /**
     * One [connectLocked] run. Its steps were one ~1,900-line coroutine (103k dex code units, 767 registers, 1,085 try
     * blocks); on the Iran rig a deadline cancelling it during Aether startup aborted ART ("String cannot be cast to
     * Boolean" with a pending JobCancellationException). The same steps now run as separate suspend functions that
     * share the values one step hands to the next as properties of this run.
     */
    private inner class ConnectRun(
        val userProfile: VlessProfile,
        val smart: Boolean = false,
        val exclude: Set<String> = emptySet(),
        val startedByUser: Boolean = false,
        val force: Boolean = false,
        val reuseSidecar: VlessProfile? = null,
        val pinned: Boolean = false,
        /** Issue #463: a failover replacement that carried a real request before the old tunnel was stopped. */
        val preverified: com.example.vpn.smart.ServerRace.Winner? = null,
        /** Issue #463: the failover preparation already raced the first wave's paths on this network. */
        val skipFirstWave: Boolean = false
    ) {
        // The saved profile the connection belongs to; a same-server switch below can change it.
        // sing-box when preferred, or when Xray 26.x would refuse a plain-VLESS link (build 228).
        private var requestedProfile = if (!com.example.vpn.sidecar.Sidecars.isEngineProfile(userProfile)) {
            com.example.vpn.sidecar.SingBoxSidecar.autoRoute(userProfile,
                preferSingBox = settingsRepository.getSettings().preferredEngine == EngineType.SING_BOX,
                singBoxBundled = com.example.vpn.sidecar.Sidecars.isBundled(com.example.vpn.sidecar.SingBoxSidecar)).also {
                if (it !== userProfile && com.example.vpn.sidecar.SingBoxSidecar.xrayRefusesPlainVless(userProfile) &&
                    settingsRepository.getSettings().preferredEngine != EngineType.SING_BOX)
                    XrayLogManager.i("SING-BOX", "Plain VLESS without TLS: Xray refuses it, running '${userProfile.name}' on sing-box")
            }
        } else userProfile
        // Engines receive [profile]; a hostname endpoint is replaced by its resolved IP below.
        private var profile = requestedProfile
        // Correlation: a session runs from the user's Connect to Disconnect; every attempt (failover,
        // reconnect, mode switch) gets its own id, so a late result of an old attempt is ignored.
        private val previous = _vpnState.value
        private val sessionId = if (startedByUser || previous.sessionId == null || previous.status == ConnectionStatus.DISCONNECTED) newId()
            else previous.sessionId
        private val attemptId = newId()
        private val selectedId = if (startedByUser || previous.selectedProfileId == null) userProfile.id else previous.selectedProfileId
        init {
            // A user's Connect ends a pinned restart that was under way; nothing of it carries over.
            if (startedByUser) {
                pinnedRestartNote = null
                psiphonAvoid = null
                com.example.vpn.smart.FailoverManager.resetPinnedRecovery()
            }
        }
        private val restartNote = pinnedRestartNote
        private fun fresh(status: ConnectionStatus, error: String? = null, stage: com.example.vpn.diagnostics.FailureStage? = null) = ConnectionState(
            status = status, activeProfile = requestedProfile, errorMessage = error, failureStage = stage,
            sessionId = sessionId, attemptId = attemptId, selectedProfileId = selectedId,
            attemptedProfileId = requestedProfile.id, networkGeneration = previous.networkGeneration,
            search = search?.progress()?.takeIf { it.attemptId == attemptId },
            pinnedRestartOf = restartNote?.name, suggestedProfileId = restartNote?.suggestedId,
            suggestedProfileName = restartNote?.suggestedName
        )
        init {
            // A new connect the user asked for supersedes a background WARP-relay retry from an earlier one, and gets
            // its own (single) background relay switch.
            if (startedByUser) {
                aetherRelayPending = null
                aetherRelaySwitched = false
                aetherRelayExit = null
            }
        }
        private val connectStartedAt = System.currentTimeMillis()
        init {
            com.example.vpn.diagnostics.ConnectionMetrics.connectAttempts.incrementAndGet()
            // Every test in this connect feeds, and reads, the evidence of the current network session.
            com.example.vpn.connectivity.ConnectivityBrain.refreshSession()
        }
        private val book = com.example.vpn.connectivity.ConnectivityBrain.book
        private val ladder = com.example.vpn.connectivity.RecoveryMachine { s ->
            mutateState { if (it.attemptId == attemptId) it.copy(recoveryStage = s.title) else it }
        }
        private fun recentlyFailed(p: VlessProfile) = !force &&
            book.eligibility(com.example.vpn.connectivity.PathRef.of(p)) == com.example.vpn.connectivity.PathEligibility.RECENTLY_FAILED
        init {
            psiphonDirectStartFailed = false
            shirokhorshidStartFailed = false
            psiphonChainAllowed = false
        }

        // Values one step of the run hands to a later one.
        private lateinit var check: Pair<Long?, com.example.vpn.diagnostics.FailureStage?>
        private lateinit var engineId: String
        private lateinit var failure: com.example.vpn.safety.FailClosedPolicy.Failure
        private lateinit var finder: com.example.vpn.stealth.StealthPathFinder
        private lateinit var gate: com.example.vpn.smart.PathGate.Decision
        private lateinit var interfaceIp: String
        private lateinit var network: String
        private lateinit var plan: com.example.vpn.smart.SmartConnectPlan
        private lateinit var policy: com.example.vpn.safety.OperatingModePolicy
        private lateinit var routeLabel: String
        private lateinit var routeNetwork: String
        private lateinit var settings: com.example.data.model.AppSettings
        private lateinit var timeouts: com.example.vpn.smart.NetworkMemory.Timeouts
        private lateinit var tracker: com.example.vpn.smart.SearchTracker
        private var aetherHeldBack: Boolean = false
        private var aetherLast: Boolean = false
        private var amnezia: com.example.vpn.engine.AmneziaNativeEngine? = null
        private var chosenVariant: String? = null
        private var cleanIpDeferred: Boolean = false
        private var cloudflareBlocked: Boolean = false
        private var compare: Boolean = false
        private var currentNetwork: Boolean = false
        private var deferredAether: VlessProfile? = null
        private var echDecision: com.example.vpn.smartsni.SmartEch.Decision? = null
        private var engineCarriersFailed: Boolean = false
        private var engineChain: com.example.vpn.sidecar.EngineChain.Chain? = null
        private var antiSanctionRun: Boolean = false
        private var antiSanction: com.example.vpn.antisanction.AntiSanctionSession.Started? = null
        private var exact: Boolean = false
        private var filteredBlocked: Boolean = false
        private var firstFailed: Boolean = false
        private var initialResolutionFailed: Boolean = false
        private var lockExit: Boolean = false
        private var personalEch: com.example.vpn.smartsni.PersonalEch.Decision? = null
        private lateinit var pfd: android.os.ParcelFileDescriptor
        private var provenDead: Boolean = false
        private var raceFirst: Boolean = false
        private var raced: Boolean = false
        /** The path came from this run's recovery search (stage F), not from a saved server or a remembered route. */
        private var foundByRecovery: Boolean = false
        private var recoveryExhausted: Boolean = false
        private var safeMtu: Int = 0
        private var selectedFrozenLogged: Boolean = false
        private var sidecarEngine: com.example.vpn.sidecar.SidecarEngine? = null
        private var startTime: Long = 0L
        private var xrayExhausted: Boolean = false
        /** Issue #463: this network's profile when the search was planned (null before [observeNetworkProfile]). */
        private var netProfile: com.example.vpn.netaware.NetworkProfileBook.Profile? = null
        /** Why the path was chosen, when the network-aware engine chose it (first wave, manual UDP warning). */
        private var netWhy: com.example.vpn.netaware.DecisionReason.Why? = null
        /** Configs left out of the automatic pick on this network, with why. */
        private val netSkipped = mutableListOf<com.example.vpn.netaware.DecisionReason.Skipped>()
        /** The selected config is UDP-only and this network filters UDP: an automatic search does not start on it. */
        private var udpSkipSelected: Boolean = false
        /**
         * Issue #463: Smart Connect's time boxes apply (saved phase, then the rescue phase with every recovery engine
         * time-boxed). A manual pick, a locked exit or "Connect anyway" keep their own limits.
         */
        private val smartBoxed: Boolean get() = raceFirst && !lockExit && !force && !exact
        /** A make-before-break swap: when the old tunnel was stopped for the verified replacement (0: not a swap). */
        private val swapStartedAt: Long = if (preverified != null) System.currentTimeMillis() else 0L

        /** What is left of the saved phase ([com.example.vpn.netaware.ConnectBudget.savedPhaseMs]); null when not time-boxed. */
        private fun savedPhaseLeftMs(): Long? {
            if (!smartBoxed) return null
            return com.example.vpn.netaware.ConnectBudget.savedSearchLeftMs(netProfile?.learned == true,
                System.currentTimeMillis() - connectStartedAt)
        }

        private suspend fun frozenWide(): Set<String> {
            if (!raceFirst) return emptySet()
            val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                .filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
            return com.example.vpn.smart.FrozenGuard.widen(networkMemory.freezes.frozen(network), saved)
        }

        private suspend fun frozenHold(p: VlessProfile): Boolean {
            if (!raceFirst) return false
            val frozen = frozenWide()
            if (p.id !in frozen) return false
            val others = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                .filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }.map { it.id }
            val hold = !com.example.vpn.smart.FrozenGuard.stealthAllowed(p.id, frozen, others)
            // The session's selected server froze here (or sits on a frozen /16): say so once, and let Smart pick.
            // A pinned config (power button, Trade) never gets here: raceFirst is off for it.
            if (hold && !selectedFrozenLogged) {
                selectedFrozenLogged = true
                val sameRange = p.id !in networkMemory.freezes.frozen(network)
                XrayLogManager.i("SMART", com.example.vpn.smart.FrozenGuard.selectedFrozenLine(
                    com.example.core.SecretRedactor.redact(p.name), sameRange))
                com.example.vpn.diagnostics.events.EventLog.event("smart.selected_frozen", attributes = mapOf(
                    "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(p.id) ?: "none"),
                    "reason" to if (sameRange) "same /16 as a frozen server" else "frozen on this network"))
            }
            return hold
        }

        private fun adopt(win: com.example.vpn.smart.ServerRace.Winner) {
            com.example.vless.VlessValidator.validate(win.profile)
            com.example.vpn.engine.RuntimeCapabilities.requireSupported(win.profile)
            requestedProfile = win.owner
            activeProfile = win.owner
            profile = win.profile
            raced = true
            chosenVariant = win.variantKey
            win.variantKey?.let { networkMemory.variants(network)[win.owner.id] = it }
            com.example.vpn.stealth.StealthPathFinder.rememberFingerprint(networkMemory.variants(network), win.owner, win.profile, win.variantKey)
            com.example.vpn.stealth.StealthPathFinder.rememberKind(networkMemory.variants(network), win.owner, win.variantKey)
            networkMemory.recordSuccess(network, com.example.vpn.stealth.ConnectionKind.of(win.profile), win.latencyMs)
            mutateState { it.copy(activeProfile = win.owner, attemptedProfileId = win.owner.id) }
        }

        /**
         * Issue #463: reads this network's profile, feeds it the classification just made (UDP filtered, DNS poisoned,
         * heavy), and decides what an automatic search must not start on (a UDP-only selected config where UDP is
         * filtered). A manual pick of such a config is allowed and gets a clear warning instead.
         */
        private fun observeNetworkProfile() {
            runCatching {
                val now = System.currentTimeMillis()
                val book = networkMemory.profiles
                val report = _environment.value
                if (report != null) {
                    val signals = report.signals
                    if (com.example.vpn.smart.NetworkEnvironment.Signal.UDP_FILTERED in signals) book.recordUdp(routeNetwork, filtered = true)
                    if (com.example.vpn.smart.NetworkEnvironment.Signal.DNS_POISONED in signals)
                        book.recordDns(routeNetwork, com.example.vpn.netaware.NetworkProfileBook.DnsStatus.POISONED)
                    if (report.level == com.example.vpn.smart.NetworkEnvironment.Level.HEAVY ||
                        report.level == com.example.vpn.smart.NetworkEnvironment.Level.NO_VERIFIED_EGRESS) book.recordHeavy(routeNetwork, true)
                }
                // A fresh measurement that found every UDP probe silent counts too; an open reading never lifts a verdict
                // learned from a UDP config dying here (Irancell answers UDP DNS while it cuts QUIC data).
                val measured = com.example.vpn.smart.NetworkCapabilityDetector.last
                    ?.takeIf { com.example.vpn.smart.SmartConnectPlan.freshReading(it, routeNetwork, now) != null }
                if (measured != null && com.example.vpn.smart.NetworkClassifier.summarize(measured).udpBlocked) book.recordUdp(routeNetwork, filtered = true)
                val prof = book.profile(routeNetwork)
                netProfile = prof
                netWhy = null
                netSkipped.clear()
                val label = com.example.vpn.netaware.NetworkAware.label(network)
                com.example.vpn.netaware.NetworkDecisionLog.record("network", "$label: ${prof.summary(now)}" +
                    (report?.let { "; level ${it.level.name.lowercase()}" } ?: ""))
                val udpSelected = com.example.vpn.netaware.PathFamily.of(requestedProfile) == com.example.vpn.netaware.PathFamily.Family.UDP
                val safe = com.example.core.SecretRedactor.redact(requestedProfile.name)
                udpSkipSelected = udpSelected && prof.udpFiltered(now) && raceFirst && !lockExit && !force
                if (udpSkipSelected) {
                    netSkipped += com.example.vpn.netaware.DecisionReason.Skipped(safe, com.example.vpn.netaware.PathScorer.SkipReason.UDP_FILTERED)
                    com.example.vpn.netaware.NetworkDecisionLog.record("skip", "$safe: needs UDP, UDP is filtered on $label; not picked automatically")
                } else if (udpSelected && prof.udpFiltered(now) && (exact || !raceFirst)) {
                    // The user's own pick: started as chosen, with an honest warning (smart-only fallbacks stay off).
                    netWhy = com.example.vpn.netaware.DecisionReason.Why.MANUAL_UDP_WARNING
                    XrayLogManager.w("SMART", "$safe needs UDP, and UDP is filtered on $label: it may disconnect. " +
                        "Smart Connect would pick a TCP path here.")
                    val warning = com.example.vpn.netaware.DecisionReason(network = label, udpFiltered = true, heavy = prof.heavyNow(now),
                        chosen = safe, why = com.example.vpn.netaware.DecisionReason.Why.MANUAL_UDP_WARNING)
                    mutateState { if (it.attemptId == attemptId) it.copy(networkDecision = warning) else it }
                    com.example.vpn.netaware.NetworkDecisionLog.record("manual", warning.englishLine())
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

        /**
         * The hard budget left for the saved-path search after the first wave: the rest of the saved phase (15 s on a
         * learned network, 30 s elsewhere, counted from Connect), or null for the existing stage limits (not Smart).
         */
        private fun savedSearchBudgetMs(): Long? = if (netProfile == null) null else savedPhaseLeftMs()

        /**
         * The saved phase ended without a path: the user gets a clear result now (no saved path answered on this
         * network within the phase), and the rescue tiers run next, time-boxed.
         */
        private fun onSavedSearchBudget() {
            if (raced) return
            provenDead = true
            firstFailed = true
            runCatching { tracker.finishRunning(verified = false) }
            val phaseMs = com.example.vpn.netaware.ConnectBudget.savedPhaseMs(netProfile?.learned == true)
            val label = com.example.vpn.netaware.NetworkAware.label(network)
            val rescueSec = com.example.vpn.netaware.ConnectBudget.RESCUE_MS / 1000
            XrayLogManager.w("SMART", "No saved server carried traffic on $label within ${phaseMs / 1000}s " +
                "(${System.currentTimeMillis() - connectStartedAt} ms since Connect); trying the rescue methods next (up to ${rescueSec}s).")
            showForegroundNotification("No saved server answered on $label; trying rescue methods (up to ${rescueSec}s)...")
            com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "saved phase (${phaseMs / 1000} s) ended without a path; " +
                "rescue tiers next: ${com.example.vpn.netaware.RescuePlan.ORDER.drop(1).joinToString(" → ") { it.title }}")
        }

        /**
         * Issue #463, make-before-break: the failover replacement already carried a real request through a separate test
         * core while the old tunnel stood, so this connect adopts it directly: the search is skipped and the dead window
         * is only the tunnel rebuild and the start of the new core.
         */
        private fun adoptPreverified() {
            val win = preverified ?: return
            if (raced || !raceFirst) return
            runCatching { adopt(win) }.onFailure {
                if (it is CancellationException) throw it
                XrayLogManager.w("FAILOVER", "The verified replacement could not be used (${com.example.core.SecretRedactor.redact(it.message.orEmpty())}); " +
                    "the failover search runs.")
                return
            }
            netWhy = com.example.vpn.netaware.DecisionReason.Why.RACE_WINNER
            val name = com.example.core.SecretRedactor.redact(win.owner.name)
            XrayLogManager.i("FAILOVER", "Make-before-break: $name carried a real request in ${win.latencyMs} ms before the old tunnel " +
                "was stopped; switching to it.")
            com.example.vpn.netaware.NetworkDecisionLog.record("failover", "make-before-break: $name verified before the switch; " +
                "search skipped")
        }

        /**
         * Issue #463, first wave: on a network with a learned, heavy or UDP-filtered profile, the last good path and the
         * best scored saved TCP paths are resolved through the DNS ladder (system DNS, DoH, cache, clean IP) and raced
         * together: one parallel batch of real requests, [com.example.vpn.netaware.ConnectBudget.PER_RACER_SEC] each,
         * [com.example.vpn.netaware.ConnectBudget.LEARNED_NETWORK_MS] in all. The fastest verified path wins. UDP-only
         * configs are left out where UDP is filtered. Saved configs only (the same pool and visibility rules as the
         * saved-server race); engine routes keep their own remembered-route replay.
         */
        private suspend fun raceFirstWave() {
            if (raced || !raceFirst || lockExit || force || xrayExhausted || aetherLast) return
            if (skipFirstWave) {
                com.example.vpn.netaware.NetworkDecisionLog.record("race", "first wave skipped: the failover preparation just raced it")
                return
            }
            val started = System.currentTimeMillis()
            val prof = netProfile ?: return
            // The first wave is part of the saved phase: it never runs past it.
            val waveMs = minOf(com.example.vpn.netaware.ConnectBudget.LEARNED_NETWORK_MS,
                savedPhaseLeftMs() ?: com.example.vpn.netaware.ConnectBudget.LEARNED_NETWORK_MS)
            if (waveMs < MIN_FIRST_WAVE_MS) return
            if (!prof.learned && !prof.heavyNow(started) && !prof.udpFiltered(started)) return
            val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                .filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
            val pool = com.example.vpn.smart.SubscriptionGroup.limit(saved, smartGroup)
            val frozen = com.example.vpn.smart.FrozenGuard.widen(networkMemory.freezes.frozen(network), pool)
            val eligible = com.example.vpn.smart.ServerRace.rank(pool, exclude = exclude + frozen,
                limit = com.example.vpn.smart.ServerRace.FULL_LIMIT).filterNot { recentlyFailed(it) }
            val wave = com.example.vpn.netaware.NetworkAware.firstWave(eligible, prof, started, bonus = autopilotBonus(routeNetwork),
                // On-device agent: race width tuned per network from its failure rate (within the connect budget's 3..5).
                width = if (autopilotOn()) com.example.vpn.agent.AiAgent.raceWidth(routeNetwork) else com.example.vpn.netaware.ConnectBudget.RACE_WIDTH)
            wave.ranking.skipped.forEach { sk ->
                sk.skip?.let { netSkipped += com.example.vpn.netaware.DecisionReason.Skipped(sk.candidate.label, it) }
            }
            com.example.vpn.netaware.NetworkDecisionLog.record("score",
                com.example.vpn.netaware.PathScorer.describe(wave.ranking).joinToString("; ").ifBlank { "no saved config to score" })
            if (wave.racers.isEmpty()) return
            showForegroundNotification("Racing the paths that worked on this network...")
            val attempt = kotlinx.coroutines.currentCoroutineContext()[Job]
            // Every candidate's name through the DNS ladder at once; a slow resolver never holds the others up.
            val resolved = com.example.vpn.netaware.BudgetedRace<VlessProfile>(
                perRacerMs = com.example.vpn.netaware.ConnectBudget.RESOLVE_MS,
                totalMs = minOf(com.example.vpn.netaware.ConnectBudget.RESOLVE_MS + 500L, waveMs)
            ).settle(wave.racers.map { p ->
                com.example.vpn.netaware.BudgetedRace.Racer<VlessProfile>(com.example.core.SecretRedactor.redact(p.name)) {
                    if (p.profileType == ProfileType.XRAY_JSON || isLiteralIp(p.address)) p
                    else bounded(com.example.vpn.netaware.ConnectBudget.RESOLVE_MS) { resolveEndpoint(p) }
                }
            }, stop = { attempt?.isActive == false })
            val pairs = wave.racers.zip(resolved).mapNotNull { (owner, path) -> path?.let { owner to it } }
            if (pairs.isEmpty()) {
                com.example.vpn.netaware.NetworkDecisionLog.record("race", "first wave: no candidate resolved; the search goes on")
                return
            }
            val left = (waveMs - (System.currentTimeMillis() - started)).coerceAtLeast(1_000L)
            val outcomes = withTimeoutOrNull(left) {
                com.example.vpn.Abandonable.run { probeAll(pairs.map { it.second }, com.example.vpn.netaware.ConnectBudget.PER_RACER_SEC) }
            }
            val elapsed = System.currentTimeMillis() - started
            if (outcomes == null || outcomes.size != pairs.size) {
                com.example.vpn.netaware.NetworkDecisionLog.record("race", "first wave: no verified path within ${elapsed} ms; the search goes on")
                return
            }
            val laps = pairs.zip(outcomes).map { (pair, outcome) ->
                val name = com.example.core.SecretRedactor.redact(pair.first.name)
                when (outcome) {
                    is com.example.xray.RealDelayProbe.Outcome.Delay -> "$name verified in ${outcome.latencyMs} ms"
                    is com.example.xray.RealDelayProbe.Outcome.Failed -> {
                        networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(pair.second))
                        networkMemory.profiles.recordConnectFailure(routeNetwork, pair.first.effectiveFingerprint,
                            com.example.vpn.netaware.PathFamily.of(pair.first), kind = pathKindOf(pair.first).code)
                        "$name failed"
                    }
                    is com.example.xray.RealDelayProbe.Outcome.NotRun -> "$name not run"
                }
            }
            val verified = pairs.zip(outcomes).mapNotNull { (pair, outcome) ->
                (outcome as? com.example.xray.RealDelayProbe.Outcome.Delay)?.let {
                    com.example.vpn.smart.ServerRace.Winner(pair.second, pair.first, it.latencyMs)
                }
            }.sortedBy { it.latencyMs }
            com.example.vpn.netaware.NetworkDecisionLog.record("race", "first wave (${pairs.size} parallel, ${elapsed} ms): " +
                laps.joinToString("; "))
            val winner = verified.firstOrNull() ?: return
            adopt(winner)
            smartRunnersUp = verified.drop(1)
            netWhy = if (winner.owner.effectiveFingerprint == prof.lastGood) com.example.vpn.netaware.DecisionReason.Why.LAST_GOOD
                else com.example.vpn.netaware.DecisionReason.Why.RACE_WINNER
            XrayLogManager.i("SMART", "First wave: ${com.example.core.SecretRedactor.redact(winner.owner.name)} carried a real " +
                "request in ${winner.latencyMs} ms (${pairs.size} raced in parallel, ${elapsed} ms).")
        }

        /** Issue #463: what this connect taught the network profile, and the reason shown on Home and in the report. */
        private fun recordNetworkAwareSuccess(timeToTrafficMs: Long, latencyMs: Long?) {
            runCatching {
                val book = networkMemory.profiles
                val family = com.example.vpn.netaware.PathFamily.of(profile)
                book.recordSuccess(routeNetwork, requestedProfile.effectiveFingerprint, family, timeToTrafficMs, latencyMs,
                    kind = pathKindOf(requestedProfile).code)
                val host = requestedProfile.address.trim().removePrefix("[").removeSuffix("]")
                if (host.isNotBlank() && !isLiteralIp(host) && isLiteralIp(profile.address) &&
                    !com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile)) {
                    networkMemory.addresses.recordVerified(routeNetwork, host, profile.address.trim().removePrefix("[").removeSuffix("]"))
                }
                val now = System.currentTimeMillis()
                val label = com.example.vpn.netaware.NetworkAware.label(network)
                val why = netWhy ?: if (exact) com.example.vpn.netaware.DecisionReason.Why.MANUAL_PICK
                    else com.example.vpn.netaware.DecisionReason.Why.BEST_SCORE
                val reason = com.example.vpn.netaware.DecisionReason(
                    network = label,
                    udpFiltered = book.profile(routeNetwork).udpFiltered(now),
                    heavy = book.profile(routeNetwork).heavyNow(now),
                    skipped = netSkipped.toList(),
                    chosen = com.example.core.SecretRedactor.redact(requestedProfile.name),
                    why = why,
                    dnsStep = lastLadderStep
                )
                lastLadderStep = null
                mutateState { if (it.attemptId == attemptId) it.copy(networkDecision = reason) else it }
                XrayLogManager.i("NETAWARE", reason.englishLine())
                com.example.vpn.netaware.NetworkDecisionLog.record("decision", reason.englishLine() +
                    " Time to verified traffic: $timeToTrafficMs ms.")
                if (swapStartedAt > 0L) {
                    val deadMs = System.currentTimeMillis() - swapStartedAt
                    XrayLogManager.i("FAILOVER", "Make-before-break swap: the tunnel was rebuilt on the verified replacement and carried " +
                        "traffic again after $deadMs ms.")
                    com.example.vpn.netaware.NetworkDecisionLog.record("failover", "make-before-break swap: dead window $deadMs ms " +
                        "(tunnel rebuild, core start, traffic check)")
                }
            }
        }

        /**
         * MAXIMUS Autopilot, connected half (P0 items 1, 2, 3, 7): for a Smart Connect session on the native Xray core, the
         * pool's names are prefetched for the failover, and [com.example.vpn.autopilot.AutopilotLoop] runs: throughput
         * samples into the network profile, a warm standby on hard networks, proactive make-before-break rotation before
         * the kill window (default 120-150 s jittered, learned per network), switching behind the same TUN. A manual pick,
         * a locked exit, "Connect anyway", engine programs and chains never get it.
         */
        private fun startAutopilot() {
            stopAutopilot()
            if (!smartBoxed || !settings.autoFailoverEnabled || exactSession) return
            val autopilotV2 = settings.autopilotEnabled
            if (autopilotV2) com.example.vpn.autopilot.AutopilotStatus.phase(com.example.vpn.autopilot.AutopilotStatus.Phase.PROTECTING)
            runCatching { com.example.vpn.autopilot.AutopilotStatus.update { it.copy(kind = pathKindOf(requestedProfile).code) } }
            val network = routeNetwork
            val ticket = lifecycle.current()
            val running = com.example.vpn.autopilot.CoreSwap.Running(tunOpen = vpnInterface != null,
                nativeXray = activeEngine === XrayEngineImpl.instance, engineProgram = sidecar != null || sidecarEngine != null,
                chain = engineChain != null, overlay = antiSanctionRun, amnezia = amnezia != null, mtu = safeMtu)
            val swappable = com.example.vpn.autopilot.CoreSwap.decide(running, com.example.vpn.autopilot.CoreSwap.Next(
                runsOnNativeXray = true, needsEngineProgram = false, needsChain = false, needsOverlay = false, mtu = safeMtu))
            val runSettings = settings
            swapHost = if (swappable.mode != com.example.vpn.autopilot.CoreSwap.Mode.HOT_SWAP) null else SwapHost(
                running = { profile }, owner = { requestedProfile }, settings = runSettings,
                adopt = { owner, path, deadMs ->
                    requestedProfile = owner
                    activeProfile = owner
                    profile = path
                    activeRoute = null
                    val now = System.currentTimeMillis()
                    val route = com.example.data.model.ConnectionRoute.label(path)
                    mutateState { if (it.attemptId == attemptId) it.copy(status = ConnectionStatus.CONNECTED, verifiedAt = now,
                        activeProfile = owner, attemptedProfileId = owner.id, activeRoute = route, errorMessage = null,
                        failureStage = null) else it }
                    runCatching {
                        networkMemory.profiles.recordSuccess(network, owner.effectiveFingerprint,
                            com.example.vpn.netaware.PathFamily.of(path), deadMs, null, kind = pathKindOf(owner).code)
                        val host = owner.address.trim().removePrefix("[").removeSuffix("]")
                        if (host.isNotBlank() && !isLiteralIp(host) && isLiteralIp(path.address))
                            networkMemory.addresses.recordVerified(network, host, path.address.trim().removePrefix("[").removeSuffix("]"))
                    }
                    failoverManager?.startMonitoring(path, runSettings)
                    showConnectedNotification()
                })
            val prof = networkMemory.profiles.profile(network)
            val now = System.currentTimeMillis()
            val hard = prof.heavyNow(now) || prof.udpFiltered(now) || prof.dnsBroken(now) ||
                (prof.lastDeathAt > 0 && now - prof.lastDeathAt < com.example.vpn.autopilot.RotationPolicy.HEALTHY_AFTER_MS)
            val random = java.security.SecureRandom()
            val label: (VlessProfile) -> String = { com.example.core.SecretRedactor.redact(it.name) }
            var lastThroughputAt = 0L
            autopilotJob = serviceScope.launch {
                // The pool's names answered ahead of need: a failover or a rotation never waits on DNS (build 221: "0 checked").
                runCatching { prefetchHosts(autopilotPool(network)) }.onFailure { if (it is CancellationException) throw it }
                if (swapHost == null) {
                    com.example.vpn.netaware.NetworkDecisionLog.record("autopilot", "rotation off for this session: ${swappable.why}")
                    return@launch
                }
                if (!autopilotV2) {
                    // Autopilot off in Settings: the failover watchdog still guards the session; no proactive rotation.
                    com.example.vpn.netaware.NetworkDecisionLog.record("autopilot", "rotation off: Autopilot is turned off in Settings")
                    return@launch
                }
                val loop = com.example.vpn.autopilot.AutopilotLoop<VlessProfile>(
                    network = network, hard = hard, clock = System::currentTimeMillis,
                    burned = com.example.vpn.autopilot.BurnedRoutes.shared, standby = warmStandby,
                    routeId = { it.effectiveFingerprint }, signature = com.example.vpn.autopilot.DiversityGuard::signatureOf, label = label,
                    planFor = {
                        val p = networkMemory.profiles.profile(network)
                        com.example.vpn.autopilot.RotationPolicy.plan(p.deathMs, p.deathBytes, hard, p.lastDeathAt,
                            System.currentTimeMillis(), random.nextDouble(), random.nextDouble())
                    },
                    // Autopilot v2: the standby is kept proven on every network while the Autopilot is on.
                    keepWarm = hard || autopilotV2,
                    // On-device agent: the re-proof interval it tuned for this network (30–120 s; 60 s by default).
                    standbyRefreshMs = { if (autopilotV2) com.example.vpn.agent.AiAgent.standbyRefreshMs(network) else com.example.vpn.autopilot.WarmStandby.REFRESH_MS })
                runCatching {
                    loop.run(com.example.vpn.autopilot.AutopilotLoop.Hooks<VlessProfile>(
                        running = { swapHost?.owner?.invoke() },
                        rxBytes = { _vpnState.value.downloadBytes },
                        totalBytes = { _vpnState.value.let { it.downloadBytes + it.uploadBytes } },
                        rttMs = { _vpnState.value.pingMs },
                        // Issue #463: the early trigger reads the watchdog's real checks failed in a row (never the window
                        // count, which tunnel-error reports inflate).
                        failedProbes = { failoverManager?.consecutiveFailures() ?: 0 },
                        candidates = {
                            val pool = autopilotPool(network)
                            val bps = linkRate?.takeIf { it.first == _vpnState.value.attemptId }?.second
                            runCatching { com.example.vpn.autopilot.ChurnGuard.shared.order(pool, { it.id }, { it.address },
                                swapHost?.running?.invoke()?.address, runningSlow = bps != null &&
                                    bps < com.example.vpn.autopilot.QualityFloor.FLOOR_BYTES_PER_SECOND) }.getOrDefault(pool)
                        },
                        mayLeave = { com.example.vpn.autopilot.ChurnGuard.shared.mayLeave() },
                        onStandby = { ready -> com.example.vpn.autopilot.AutopilotStatus.update { it.copy(standbyReady = ready) } },
                        resolve = { p ->
                            if (p.profileType == ProfileType.XRAY_JSON || isLiteralIp(p.address)) p
                            else bounded(com.example.vpn.netaware.ConnectBudget.RESOLVE_MS) { resolveEndpoint(p) }
                        },
                        verify = { paths ->
                            replacementLatencies(paths)
                        },
                        switchTo = { owner, path, latencyMs, reason -> autopilotSwitch(owner, path, latencyMs, ticket, reason.label) },
                        onThroughput = { p, kbps ->
                            val t = System.currentTimeMillis()
                            if (t - lastThroughputAt >= THROUGHPUT_RECORD_MS) {
                                lastThroughputAt = t
                                runCatching { networkMemory.profiles.recordThroughput(network, p.effectiveFingerprint, kbps) }
                            }
                        },
                        log = { line ->
                            XrayLogManager.i("AUTOPILOT", line)
                            com.example.vpn.netaware.NetworkDecisionLog.record("autopilot", line)
                        },
                        stop = { !lifecycle.isCurrent(ticket) || !_vpnState.value.isTunnelUp }
                    ))
                }.onFailure { if (it is CancellationException) throw it
                    XrayLogManager.w("AUTOPILOT", "Autopilot loop stopped: ${it.javaClass.simpleName}") }
            }
        }

        suspend fun execute() {
            try {
                if (checkPermissionAndProfile()) return
                if (planSearch()) return
                // Issue #463: under Smart Connect the saved phase (first wave plus the saved-path search) has a hard budget
                // (15 s on a learned network, 30 s elsewhere); past it the user gets a clear result and the rescue tiers
                // (DNS tunnel, no-config, Psiphon / Tor / Lantern last) run time-boxed instead of minutes of "preparing".
                val savedBudget = savedSearchBudgetMs()
                if (savedBudget == null) {
                    if (searchRememberedAndSelected()) return
                    if (searchStealthAndOthers()) return
                } else {
                    val ended = if (savedBudget <= 0L) null
                        else withTimeoutOrNull(savedBudget) { searchRememberedAndSelected() || searchStealthAndOthers() }
                    if (ended == true) return
                    if (ended == null) onSavedSearchBudget()
                }
                if (searchRecovery()) return
                if (buildTunnel()) return
                if (startEngine()) return
                if (verifyConnection()) return
                finishConnected()
            } catch (e: CancellationException) {
                disconnectResources()
                throw e
            } catch (e: Exception) {
                onRunFailed(e)
            }
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun checkPermissionAndProfile(): Boolean {
            supervisor.requestProtection()
            ensureBlockingInterface()
            disconnectResources(preserveSidecar = reuseSidecar != null)
            protectionFailureHandled.set(false)

            // 1. Diagnostic step 1: Validate Android VPN permission
            val prepareIntent = VpnService.prepare(this@RayVpnService)
            if (prepareIntent != null) {
                val err = "VPN permission is not granted by user (VpnService.prepare returned intent)."
                XrayLogManager.e("VPN", "[DIAGNOSTICS] 1. VpnService.prepare() check: Permission DENIED.")
                updateState(fresh(ConnectionStatus.FAILED, "VPN permission not granted by Android system."))
                if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                if (!protectionRequested) stopSelf()
                return true
            }
            XrayLogManager.i("VPN", "[DIAGNOSTICS] 1. VpnService.prepare() check: Permission GRANTED.")

            activeProfile = profile
            policy = com.example.vpn.safety.OperatingModePolicy.of(settingsRepository.getSettings().operationalMode)
            dnsPoisoned = false
            privateServerLookup = policy.privateServerLookup
            settings = policy.apply(settingsRepository.getSettings())
            // Trade mode and the power button pin the config: never race, never switch it for anything.
            // A freeze retry ([pinned]) runs its derived config as given; the session itself stays unpinned.
            exact = exactSession || reuseSidecar != null || pinned
            lockExit = policy.lockExit || exact
            raceFirst = !lockExit && (smart || policy.alwaysSmartConnect)
            // Smart Connect pressed by the user compares working paths; failover and reconnects take the first.
            compare = raceFirst && smart && startedByUser && !force
            if (startedByUser) {
                smartRunnersUp = emptyList()
                speedPickRan = false
                stallSwitches = 0
                qualityActions = 0
                qualityLastActionAt = 0L
                qualityLanternRotated = false
                stallEscalated = false
                freezeRescue = null
                freezeRescued.clear()
                freezeSwitches = 0
            }

            updateState(fresh(ConnectionStatus.PREPARING))

            // 2. Diagnostic step 2: Start foreground service immediately
            if (!showForegroundNotification("Preparing VPN interface...")) {
                XrayLogManager.e("VPN", "[DIAGNOSTICS] 2. Foreground service start FAILED.")
                updateState(_vpnState.value.copy(
                    status = ConnectionStatus.FAILED,
                    errorMessage = "Failed to start foreground service notification."
                ))
                if (!protectionRequested) stopSelf()
                return true
            }
            XrayLogManager.i("VPN", "[DIAGNOSTICS] 2. Foreground service started successfully.")

            // Routes are remembered per network, telling Wi-Fi networks apart (NetworkIdentity); a route
            // learned on one network is only ever a candidate on it, never on another.
            routeNetwork = runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }
                .getOrElse { com.example.vpn.smart.NetworkKey.current(this@RayVpnService) }
            activeRoute = null

            // Network classifier (2026-12-03 roadmap, phase 1): the first seconds of Smart Connect, and the user's own
            // engine pick before it starts, take a local network profile (UDP, Cloudflare over several edges, SNI-filter
            // and DNS-tampering hints) unless one was measured on this network minutes ago. At most
            // NetworkClassifier.WAIT_MS; what it finds steers the Cloudflare reading below, the Aether budget and the
            // Smart Connect candidates. A saved-server pick is not delayed by it.
            if (smart || com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile)) {
                val classifiedAt = System.currentTimeMillis()
                // Autopilot v2: DoH per resolver, domestic vs international round trip and the link MTU, measured beside
                // the classifier (bounded by LinkTimingProbe.BUDGET_MS, inside the classifier's own wait).
                val autopilotProbe = smart && autopilotOn()
                if (autopilotProbe) com.example.vpn.autopilot.AutopilotStatus.phase(com.example.vpn.autopilot.AutopilotStatus.Phase.CHECKING)
                val timingJob = if (!autopilotProbe) null else serviceScope.async {
                    runCatching { com.example.vpn.autopilot.LinkTimingProbe.measure(this@RayVpnService) }.getOrNull()
                }
                val measured = runCatching { com.example.vpn.smart.NetworkClassifier.beforeConnect(this@RayVpnService, routeNetwork) }.getOrNull()
                val summary = com.example.vpn.smart.NetworkClassifier.summarize(measured)
                if (timingJob != null) {
                    val timing = runCatching { withTimeoutOrNull(com.example.vpn.autopilot.LinkTimingProbe.BUDGET_MS) { timingJob.await() } }.getOrNull()
                    observeConditions(routeNetwork, measured, timing, System.currentTimeMillis() - classifiedAt)
                }
                XrayLogManager.i("SMART", "Network profile: " + (if (measured == null) "not measured in time" else summary.line()) +
                    " (${System.currentTimeMillis() - classifiedAt} ms).")
                com.example.vpn.diagnostics.events.EventLog.event("network.profile", attributes = mapOf(
                    "udp" to summary.udp.name, "cloudflare" to summary.cloudflare.name,
                    "edges" to "${summary.edgesOk ?: "-"}/${summary.edgesTried ?: "-"}",
                    "sni" to (summary.sniFilterHint?.toString() ?: "unknown"),
                    "dns" to (summary.dnsPoisoningHint?.toString() ?: "unknown")))
            }

            // cf=0: WARP needs Cloudflare, so an automatic Aether lead is not started first. The saved servers and the
            // recovery engines go first and Aether runs at the very end (the PathGate step below). Not when the user
            // picked Aether (power button, Aether page), nor when Aether carried traffic on this network before.
            // Build 179 (N5): a cf=0 reading is fresh for only 10 min; the one measured on this network earlier (or a WARP
            // data-plane hold here) still counts, so Smart Connect does not lead with Aether on a known cf=0 network.
            cloudflareBlocked = runCatching {
                val now = System.currentTimeMillis()
                val last = com.example.vpn.smart.NetworkCapabilityDetector.last
                val fresh = com.example.vpn.smart.SmartConnectPlan.freshReading(last, routeNetwork, now) != null
                com.example.vpn.connections.CloudflareFilterMemory.knownNow(routeNetwork,
                    freshFiltered = com.example.vpn.smart.SmartConnectPlan.cloudflareBlocked(last, routeNetwork, now),
                    freshReachable = fresh && last?.cloudflareReachable == true, now = now)
            }.getOrDefault(false).let { known ->
                // Build 183 (Build 182 device test): with no reading on this network Smart Connect led with Aether (h2-clean,
                // 15 s) and measured the network only after it failed (80 s instead of 29 s). Smart Connect now measures
                // Cloudflare TLS first (one handshake, ≤ ~6 s) before an automatic Aether lead; cf=0 puts WARP last.
                val fresh = runCatching { com.example.vpn.smart.SmartConnectPlan.freshReading(
                    com.example.vpn.smart.NetworkCapabilityDetector.last, routeNetwork, System.currentTimeMillis()) != null }.getOrDefault(false)
                if (!com.example.vpn.connections.CloudflareFilterMemory.measureFirst(known = known, freshReading = fresh, smart = smart,
                        aether = com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile), lockExit = lockExit, force = force,
                        verifiedHere = runCatching { aetherVerifiedOn(routeNetwork, requestedProfile, settings) }.getOrDefault(false))) known
                else {
                    val cf = runCatching { com.example.vpn.smart.NetworkCapabilityDetector.quickCloudflareTls(this@RayVpnService) }.getOrNull()
                    XrayLogManager.i("SMART", "Network check before Aether: Cloudflare TLS " +
                        when (cf) { true -> "answers"; false -> "is filtered (cf=0): WARP goes last"; null -> "not measured" } + ".")
                    if (cf == false) com.example.vpn.connections.CloudflareFilterMemory.record(routeNetwork)
                    cf == false
                }
            }
            aetherLast = AETHER_LAST_MARKER in exclude
            deferredAether = null
            // No saved server to lead with: Aether is held back like a failed engine, so the recovery engines run first.
            aetherHeldBack = false
            if (com.example.vpn.smart.SmartConnectPlan.deferAether(cloudflareBlocked,
                    aether = com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile), smart = smart, force = force,
                    lockExit = lockExit, verifiedHere = aetherVerifiedOn(routeNetwork, requestedProfile, settings),
                    alreadyLast = aetherLast || ENGINE_FAILED_MARKER in exclude || XRAY_EXHAUSTED_MARKER in exclude)) {
                deferredAether = requestedProfile
                val alternate = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                    .firstOrNull { it.id != requestedProfile.id && it.id !in exclude &&
                        !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) &&
                        com.example.vpn.subscription.SubscriptionPreset.autoSelectable(it) }
                    ?.let { alt ->
                        com.example.vpn.sidecar.SingBoxSidecar.autoRoute(alt, settings.preferredEngine == EngineType.SING_BOX,
                            com.example.vpn.sidecar.Sidecars.isBundled(com.example.vpn.sidecar.SingBoxSidecar))
                    }
                com.example.vpn.diagnostics.events.EventLog.event("smart.aether.deferred", attributes = mapOf(
                    "reason" to "cloudflare blocked (cf=0)", "lead" to if (alternate != null) "saved server" else "recovery engines"))
                if (alternate != null) {
                    requestedProfile = alternate
                    profile = alternate
                    activeProfile = alternate
                    mutateState { if (it.attemptId == attemptId) it.copy(activeProfile = alternate, attemptedProfileId = alternate.id) else it }
                    XrayLogManager.i("SMART", "Cloudflare is blocked on this network (cf=0): Aether (WARP) waits for the end of the search; " +
                        "saved servers go first.")
                } else {
                    aetherHeldBack = true
                    XrayLogManager.i("SMART", "Cloudflare is blocked on this network (cf=0) and no saved server is available: " +
                        "recovery engines go first, Aether (WARP) last.")
                }
            }

            // Direct Psiphon failed to start on this network in the last 6 h: an automatic connect starts with Psiphon
            // over Lantern instead of spending another 2 x 120 s on direct (PsiphonChainMemory). Never when pinned.
            if (com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile) &&
                com.example.vpn.connections.PsiphonChainMemory.preferChain(routeNetwork)) {
                val chain = com.example.vpn.connections.PsiphonChainMemory.chainProfile()
                if (com.example.vpn.connections.PsiphonChainMemory.mayUseChain(direct = true, smart = smart,
                        autoFailover = settings.autoFailoverEnabled, fallback = settings.powerButtonFallback,
                        exact = exact, exitLocked = lockExit, force = force, chainAlreadyTried = chain.id in exclude,
                        chainAvailable = com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(chain) == null)) {
                    com.example.vpn.diagnostics.events.EventLog.event("psiphon.chain_first", attributes = mapOf(
                        "reason" to com.example.vpn.connections.PsiphonChainMemory.describe(routeNetwork)))
                    XrayLogManager.i("SMART", "Psiphon: " + com.example.vpn.connections.PsiphonChainMemory.describe(routeNetwork) + ".")
                    requestedProfile = chain
                    profile = chain
                    activeProfile = chain
                    mutateState { if (it.attemptId == attemptId) it.copy(activeProfile = chain, attemptedProfileId = chain.id) else it }
                }
            }
            // Whether a failed direct Psiphon start may hand over to Psiphon over Lantern in this connect (the failure
            // handler's own check). startSidecar reads it to skip a TCP-only retry the first start already disproved.
            psiphonChainAllowed = com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile) &&
                com.example.vpn.connections.PsiphonChainMemory.chainProfile().let { chain ->
                    com.example.vpn.connections.PsiphonChainMemory.mayUseChain(direct = true, smart = smart,
                        autoFailover = settings.autoFailoverEnabled, fallback = settings.powerButtonFallback,
                        exact = exact, exitLocked = lockExit, force = force, chainAlreadyTried = chain.id in exclude,
                        chainAvailable = com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(chain) == null)
                }

            // 3. Diagnostic step 3: Validate VLESS Profile Configuration
            failure = com.example.vpn.safety.FailClosedPolicy.Failure.INVALID_PROFILE
            initialResolutionFailed = false
            try {
                // The user's per-profile fake-TTL SNI spoof: ByeDPI is locked to one IPv4, so a server name is resolved
                // here with the same lookup Smart Connect's fake-SNI recovery uses. No usable public IPv4 (or the name
                // does not resolve): this connect drops the spoof and goes on as a plain profile below.
                if (com.example.vpn.sidecar.FakeTtlSpoof.isOptIn(profile)) {
                    failure = com.example.vpn.safety.FailClosedPolicy.Failure.UNRESOLVABLE_SERVER
                    profile = com.example.vpn.sidecar.FakeTtlSpoof.forConnect(profile, { resolveEndpoint(it) }) { XrayLogManager.w("VPN", it) }
                    // ByeDPI missing from this build (or not downloaded): the profile still connects, without the spoof.
                    if (com.example.vpn.sidecar.FakeTtlSpoof.isOptIn(profile)) com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(profile)?.let {
                        XrayLogManager.w("VPN", "Fake-TTL SNI spoof skipped for this connect ($it); connecting without it.")
                        profile = com.example.vpn.sidecar.FakeTtlSpoof.disable(profile)
                    }
                    failure = com.example.vpn.safety.FailClosedPolicy.Failure.INVALID_PROFILE
                }
                // Engine programs (Mihomo, Psiphon, the DNS tunnel) look up their own servers privately.
                if (profile.profileType != ProfileType.XRAY_JSON && !com.example.vpn.sidecar.Sidecars.isEngineProfile(profile) &&
                    !isLiteralIp(profile.address)) {
                    // Resolve outside the tunnel: once traffic is captured, DNS for the proxy itself
                    // would loop back into the VPN.
                    failure = com.example.vpn.safety.FailClosedPolicy.Failure.UNRESOLVABLE_SERVER
                    profile = try {
                        resolveEndpoint(profile)
                    } catch (e: Exception) {
                        // A Stop or a deadline cancelling the run is not a name that failed to resolve.
                        if (e is CancellationException) throw e
                        // The name does not resolve here now (DNS blocked or poisoned), but an address it
                        // resolved to carried verified traffic on this network: dial that address. TLS still
                        // checks the server's name; the pre-flight below still has to pass.
                        val known = if (policy.lockExit) null else networkMemory.routes.forNetwork(routeNetwork)
                            .firstOrNull { it.profileId == requestedProfile.id && it.endpoint != null &&
                                it.profileFingerprint == requestedProfile.effectiveFingerprint }?.endpoint
                        if (known != null) {
                            XrayLogManager.w("VPN", "Server name did not resolve; trying its previously verified address.")
                            com.example.vpn.smart.RouteRecipe.pinEndpoint(profile, known)
                        } else if (!lockExit && !force && (smart || policy.alwaysSmartConnect || settings.autoFailoverEnabled)) {
                            initialResolutionFailed = true
                            XrayLogManager.w("SMART", "Selected server DNS failed; continuing with alternate paths and recovery engines.")
                            profile
                        } else throw e
                    }
                    failure = com.example.vpn.safety.FailClosedPolicy.Failure.INVALID_PROFILE
                    if (!initialResolutionFailed) XrayLogManager.i("VPN", "[DIAGNOSTICS] 3. Server host resolved outside the tunnel")
                }
                com.example.vless.VlessValidator.validate(profile)
                com.example.vpn.engine.RuntimeCapabilities.requireSupported(profile)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                XrayLogManager.e("VPN", "Profile validation error: ${e.message}", e)
                val release = com.example.vpn.safety.FailClosedPolicy.mayReleaseBlock(
                    failure, startedByUser, settingsRepository.getSettings().operationalMode, settingsRepository.getSettings().killSwitchEnabled)
                if (release) supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.INVALID_PROFILE_BY_USER)
                disconnectResources()
                updateState(fresh(
                    ConnectionStatus.FAILED,
                    if (release) "Cannot use this profile: ${e.localizedMessage}"
                        else "Traffic blocked: ${e.localizedMessage}. Disconnect to use the network without the VPN.",
                    if (failure == com.example.vpn.safety.FailClosedPolicy.Failure.UNRESOLVABLE_SERVER)
                        com.example.vpn.diagnostics.FailureStage.DNS_RESOLUTION_FAILED else com.example.vpn.diagnostics.FailureStage.of(e)
                ))
                if (release) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    showForegroundNotification("Traffic blocked: server unreachable")
                }
                return true
            }
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun planSearch(): Boolean {
            val safeName = com.example.core.SecretRedactor.redact(profile.name)
            XrayLogManager.i("VPN", "[DIAGNOSTICS] 3. Profile configuration validated for '$safeName'")

            // 3a. Smart Connect and failover: the chosen server first, then a race of the other saved
            // servers. What worked on this carrier or Wi-Fi (NetworkMemory) orders the race and sets the
            // probe time limits. The probe's sockets bypass the traffic-blocking interface.
            network = com.example.vpn.smart.NetworkKey.current(this@RayVpnService)
            timeouts = networkMemory.timeouts(network)
            // Uplink Shield: a network where the MSS clamp cleared the 16 KB upload stall gets the ladder step that
            // worked there (1360, 1220 or 1140) on every connect.
            com.example.vpn.stealth.recordslice.UplinkShield.networkMss = networkMemory.shield.activeMss(network)
            // XHTTP speed profile (xmux, post size/interval, padding) for this network; the link's own values win.
            com.example.xray.XhttpProfiles.networkKey = network
            // Smart Connect: a server that froze on this network (~16 KB cap) is neither retried as selected nor in a
            // stealth form while another saved server has not frozen here (FrozenGuard).
            // Build 151: the same /16 as a frozen server counts as frozen (FrozenGuard.widen), in every stage A-G.
            selectedFrozenLogged = false
            // Build 177: every manual pick logged "Network: … open" / "Assessment: filtering looks heavy" (flipping
            // between connects) and a "not tried directly" line per engine. The reading is still kept (metered checks
            // use it); only Smart Connect, which acts on it, reports it, and only when it changed (SmartSearchLog).
            val smartReport = SmartSearchLog.reports(exact)
            runCatching { com.example.vpn.smart.NetworkEnvironment.observe(this@RayVpnService, networkMemory, dnsPoisoned || dnsTamperedOn(network)) }
                .onSuccess { report ->
                    _environment.value = report
                    if (!smartReport) return@onSuccess
                    val fresh = SmartSearchLog.changed(network, report.describe())
                    if (fresh) XrayLogManager.i("SMART", "Network: ${report.describe()}")
                    // What was measured and what the app concludes from it are separate events.
                    val signals = report.signals.joinToString(",") { it.name }
                    com.example.vpn.diagnostics.events.EventLog.event("network.signals", attributes = mapOf("signals" to signals.ifEmpty { "none" }))
                    com.example.vpn.diagnostics.events.EventLog.event("network.assessment", attributes = mapOf(
                        "level" to report.level.name, "based.on" to signals.ifEmpty { "no failure signals" }
                    ), kind = com.example.vpn.diagnostics.events.DiagEvent.Kind.ASSESSMENT)
                    if (fresh && policy.mode == com.example.data.model.OperationalMode.DAILY && com.example.vpn.smart.NetworkEnvironment.suggestsGodMode(report)) {
                        XrayLogManager.w("SMART", "Assessment: filtering looks ${report.level.name.lowercase()} " +
                            "(based on: ${report.signals.joinToString { it.name.lowercase().replace('_', ' ') }}); GOD MODE proxies everything and tests every server.")
                    }
                }
            // Issue #463: the persistent network profile (UDP / DNS / heavy verdicts, learned paths) steers this search.
            observeNetworkProfile()
            // Which stages this connect may run, steered by what was measured on this network (not by guesses).
            plan = com.example.vpn.smart.SmartConnectPlan.of(com.example.vpn.smart.SmartConnectPlan.Input(
                godMode = policy.mode == com.example.data.model.OperationalMode.GOD_MODE,
                lockExit = lockExit, exact = exact && !policy.lockExit,
                enginePick = com.example.vpn.connections.BuiltinConnections.isBuiltin(userProfile.id),
                force = force, mayMove = raceFirst || settings.autoFailoverEnabled,
                reading = com.example.vpn.smart.SmartConnectPlan.freshReading(
                    com.example.vpn.smart.NetworkCapabilityDetector.last, routeNetwork, System.currentTimeMillis()),
                cloudflareBlocked = cloudflareBlocked
            ))
            tracker = com.example.vpn.smart.SearchTracker(attemptId, plan) { p ->
                mutateState { if (it.attemptId == attemptId) it.copy(search = p) else it }
            }
            search = tracker
            if (smartReport) {
                plan.reading?.let { XrayLogManager.i("SMART", "Measured network: ${it.summary()}.") }
                plan.transportsSkipped.forEach { (t, why) -> XrayLogManager.i("SMART", "${t.title} not tried directly: $why.") }
            } else if (plan.transportsSkipped.isNotEmpty()) {
                XrayLogManager.i("SMART", SmartSearchLog.manualLine(com.example.core.SecretRedactor.redact(userProfile.name)))
            }
            if (plan.cloudflareLast) XrayLogManager.i("SMART", "Cloudflare is blocked on this network (cf=0): clean IP for Cloudflare fronts, WARP, MASQUE " +
                "and Matrix move to the end of the search.")
            raced = false
            // What the pre-flight proved (PathGate): a real request failed on the selected path, or an
            // engine that can only be judged after it starts was chosen.
            // An engine profile (Aether) that just failed its own carrier search in this attempt (see the
            // NoVerifiedPath recovery below) counts as proven dead, so the recovery stages run for it.
            engineCarriersFailed = (ENGINE_FAILED_MARKER in exclude || aetherHeldBack) &&
                com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile)
            // A stall or freeze failover used up the saved servers: they all carry small requests here, so testing
            // them again would only pick one that stalls; the search goes straight on to stages E-G.
            xrayExhausted = XRAY_EXHAUSTED_MARKER in exclude
            if (xrayExhausted) {
                listOf(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE, com.example.vpn.smart.SearchStage.SELECTED,
                    com.example.vpn.smart.SearchStage.SAME_SERVER, com.example.vpn.smart.SearchStage.OTHER_SERVERS).forEach {
                    tracker.skip(it, "Saved servers stalled or froze on bulk downloads in this session")
                }
            }
            // The run of Aether held back to the end: everything before it was already searched.
            if (aetherLast) {
                listOf(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE, com.example.vpn.smart.SearchStage.SELECTED,
                    com.example.vpn.smart.SearchStage.SAME_SERVER, com.example.vpn.smart.SearchStage.OTHER_SERVERS).forEach {
                    tracker.skip(it, "Searched before Aether: Cloudflare is blocked on this network")
                }
            }
            provenDead = initialResolutionFailed || engineCarriersFailed || xrayExhausted
            // The clean Cloudflare address scan was held back to the end of the search (cf=0).
            cleanIpDeferred = false
            // Which stealth alternate carried the traffic, for the route recipe recorded once it is verified.
            chosenVariant = null
            activeRecovery = null
            finder = com.example.vpn.stealth.StealthPathFinder(
                // The finder tries the selected path alone first; once that carried nothing, the rest of its
                // tests (disguises, other kinds on the same server) belong to stage C.
                probe = { p, t ->
                    probeAll(p, t).also { out ->
                        if (tracker.runningStage == com.example.vpn.smart.SearchStage.SELECTED &&
                            out.none { it is com.example.xray.RealDelayProbe.Outcome.Delay }) tracker.start(com.example.vpn.smart.SearchStage.SAME_SERVER)
                    }
                },
                memory = networkMemory.variants(network),
                firstTimeoutSec = timeouts.firstSec,
                alternateTimeoutSec = timeouts.alternateSec
            )
            // Recheck the exact successful engine recipe before scanning unrelated servers or registering WARP.
            // In comparison mode only replay a recently verified Lantern route before testing the selected server.
            // 2026-12-07 Iranian-link test: Lantern connected in 25 s while Smart Connect spent minutes on saved servers
            // first. On a link that looks like Iran's filter, Lantern is raced first even with nothing remembered here.
            // Build 200 Iran rig: on a fresh install the firewall probe (started at Connect) named the block a few seconds
            // after this decision; a search that could fetch Lantern now waits briefly for it (IranFastPath.PROBE_WAIT_MS).
            // Issue #463: under Smart Connect's time boxes nothing waits before the saved race (the probe only steers
            // Lantern, which now runs in the rescue phase).
            if (!raced && !smartBoxed && runCatching { com.example.vpn.smart.IranFastPath.waitForProbe(smartSearch = raceFirst, lockExit = lockExit,
                    force = force, lanternInstalled = com.example.vpn.sidecar.LanternRelayHop.available(),
                    lanternDownloadable = com.example.vpn.sidecar.Sidecars.canDownload(com.example.vpn.sidecar.RadianceSidecar)) }
                    .getOrDefault(false) && com.example.vpn.connectivity.FirewallProbe.inFlight) {
                withTimeoutOrNull(com.example.vpn.smart.IranFastPath.PROBE_WAIT_MS) {
                    while (com.example.vpn.connectivity.FirewallProbe.inFlight) delay(250)
                }
            }
            val blockIranian = runCatching { com.example.vpn.smart.BlockAware.classify(this@RayVpnService,
                com.example.vpn.smart.NetworkCapabilityDetector.last, iranLike = false).also {
                    com.example.vpn.smart.BlockAware.log(it, "connect") }.iranian }.getOrDefault(false)
            val iranLike = com.example.vpn.smart.IranFastPath.iranLike(runCatching {
                com.example.vpn.smart.IranFastPath.filteredLikeIran(
                    firewall = com.example.vpn.connectivity.NetworkFirewalls.detect(routeNetwork),
                    cloudflareBlocked = cloudflareBlocked, level = _environment.value?.level,
                    states = plan.reading?.let { it.restrictions + it.primary }.orEmpty())
            }.getOrDefault(false), blockIranian)
            // Lantern is an in-app download: on such a link, fetch it now so the race below (and stage F) can use it.
            if (!raced && runCatching { com.example.vpn.smart.IranFastPath.fetchLantern(smartSearch = raceFirst, lockExit = lockExit,
                    force = force, lanternInstalled = com.example.vpn.sidecar.LanternRelayHop.available(),
                    lanternDownloadable = com.example.vpn.sidecar.Sidecars.canDownload(com.example.vpn.sidecar.RadianceSidecar),
                    iranLike = iranLike) }.getOrDefault(false) && smartBoxed) {
                // Issue #463: the download starts for the rescue phase and the next connect; the saved race never waits for it.
                runCatching { com.example.vpn.sidecar.EngineDownloads.download(this@RayVpnService, com.example.vpn.sidecar.RadianceSidecar.binary) }
                XrayLogManager.i("SMART", "This network looks like Iran's filter and Lantern is not on this phone yet: its download " +
                    "started; the saved servers are raced first meanwhile.")
            } else if (!raced && runCatching { com.example.vpn.smart.IranFastPath.fetchLantern(smartSearch = raceFirst, lockExit = lockExit,
                    force = force, lanternInstalled = com.example.vpn.sidecar.LanternRelayHop.available(),
                    lanternDownloadable = com.example.vpn.sidecar.Sidecars.canDownload(com.example.vpn.sidecar.RadianceSidecar),
                    iranLike = iranLike) }.getOrDefault(false)) {
                val binary = com.example.vpn.sidecar.RadianceSidecar.binary
                XrayLogManager.i("SMART", "This network looks like Iran's filter and Lantern is not on this phone yet: downloading it first " +
                    "(up to ${com.example.vpn.smart.IranFastPath.LANTERN_FETCH_MS / 1000}s).")
                showForegroundNotification("Downloading Lantern for this network...")
                runCatching { com.example.vpn.sidecar.EngineDownloads.download(this@RayVpnService, binary) }
                val fetched = withTimeoutOrNull(com.example.vpn.smart.IranFastPath.LANTERN_FETCH_MS) {
                    while (!com.example.vpn.sidecar.LanternRelayHop.available()) {
                        if (com.example.vpn.sidecar.EngineDownloads.progress.value[binary] is com.example.vpn.sidecar.EngineDownloads.Progress.Failed) break
                        delay(500)
                    }
                    com.example.vpn.sidecar.LanternRelayHop.available()
                } ?: false
                XrayLogManager.i("SMART", if (fetched) "Lantern downloaded; it is raced first." else
                    "Lantern did not download in time (${com.example.vpn.sidecar.EngineDownloads.progress.value[binary] ?: "still downloading"}); the search goes on.")
            }
            val lanternFirst = iranLike && runCatching {
                com.example.vpn.smart.IranFastPath.lanternFirst(
                    smartSearch = raceFirst, lockExit = lockExit, force = force,
                    lanternInstalled = com.example.vpn.sidecar.LanternRelayHop.available(),
                    firewall = com.example.vpn.connectivity.NetworkFirewalls.detect(routeNetwork),
                    // The block signature counts as Iran's filter here too (IranFastPath.iranLike).
                    cloudflareBlocked = cloudflareBlocked || blockIranian, level = _environment.value?.level,
                    states = plan.reading?.let { it.restrictions + it.primary }.orEmpty())
            }.getOrDefault(false)
            // Issue #463: a failover replacement verified before the old tunnel stopped is adopted as is (make-before-break).
            adoptPreverified()
            // Issue #463: the last good path and the best scored saved TCP paths race first, in parallel, time-boxed.
            raceFirstWave()
            // Issue #463: under Smart Connect's time boxes a remembered engine route (Lantern, Psiphon, Tor...) is not
            // replayed before the saved servers: it runs in the rescue phase, where the routes verified on this network go
            // first. The decision log shows the saved paths were raced first.
            if (!raced && smartBoxed && !aetherLast && !xrayExhausted) {
                com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "remembered engine routes" +
                    (if (lanternFirst) " and Lantern-first" else "") + " deferred to the rescue phase: saved paths are raced first")
                if (lanternFirst) XrayLogManager.i("SMART", "This network looks like Iran's filter: the saved servers are raced first " +
                    "(time-boxed), then Lantern and the other recovery engines.")
            }
            if (!raced && raceFirst && !lockExit && !force && !aetherLast && !xrayExhausted && !smartBoxed) {
                val learnedHere = netProfile?.learned == true
                val replayBudget = (if (lanternFirst) maxOf(com.example.vpn.smart.IranFastPath.LANTERN_FIRST_MS, if (compare) 30_000L else 0L)
                    else if (compare) 30_000L else 90_000L).let {
                        // A learned network: the remembered engine route gets at most the unknown-heavy budget, not 90 s.
                        if (learnedHere) minOf(it, com.example.vpn.netaware.ConnectBudget.UNKNOWN_HEAVY_MS) else it
                    }
                if (lanternFirst) XrayLogManager.i("SMART", "This network looks like Iran's filter: Lantern is raced first " +
                    "(up to ${replayBudget / 1000}s), then the saved servers.")
                val earlyOutcome = withTimeoutOrNull(replayBudget) {
                    com.example.RayApplication.instance.lab.fastRecovery(
                        exclude = exclude, deadlineMs = System.currentTimeMillis() + replayBudget,
                        engineWindow = { test -> engineWindow(test) }, mode = settings.operationalMode,
                        rememberedOnly = true, rememberedRadianceOnly = compare || lanternFirst, lanternFirst = lanternFirst
                    ) { showForegroundNotification(if (lanternFirst) "Trying Lantern first on this network..."
                        else "Rechecking the engine route that worked here...") }
                }
                val early = earlyOutcome?.result
                if (early != null) {
                    tracker.start(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE)
                    tracker.add(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE, tested = early.tested, verified = 1)
                    tracker.finish(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE, verified = true,
                        note = "Remembered engine carried fresh traffic on this network.")
                    com.example.vless.VlessValidator.validate(early.profile)
                    com.example.vpn.engine.RuntimeCapabilities.requireSupported(early.profile)
                    requestedProfile = early.profile
                    activeProfile = early.profile
                    profile = early.profile
                    raced = true
                    mutateState { it.copy(activeProfile = early.profile, attemptedProfileId = early.profile.id) }
                    XrayLogManager.i("SMART", "Previously working engine route passed fresh traffic checks on this network.")
                }
            }
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun searchRememberedAndSelected(): Boolean {


            // Stage A: the exact route that carried verified traffic on this network before. The chosen
            // config's own route first; with Smart Connect, then the best other remembered route. Each has
            // to carry a real request here now; a failure counts against it and the normal search goes on.
            if (!raced && !lockExit && !force && !xrayExhausted && !aetherLast) {
                // Smart Connect replays only a route whose upload and download went through here and whose
                // download did not stall since; anything weaker competes in the comparison instead.
                val frozenA = frozenWide()
                val udpFilteredHere = netProfile?.udpFiltered(System.currentTimeMillis()) == true
                val remembered = networkMemory.routes.forNetwork(routeNetwork).filter {
                    it.profileId !in exclude && it.profileId !in frozenA &&
                        !(udpFilteredHere && it.kind in setOf("QUIC", "WireGuard")) &&
                        (!compare || it.bidirectional && networkMemory.speeds.sample(routeNetwork, it.profileId)?.stalled != true)
                }
                val ordered = remembered.filter { it.profileId == requestedProfile.id } +
                    if (raceFirst) remembered.filter { it.profileId != requestedProfile.id }.take(1) else emptyList()
                if (ordered.isNotEmpty()) showForegroundNotification("Trying the route that worked here before...")
                if (ordered.isEmpty()) tracker.skip(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE, "No route remembered for this network")
                else tracker.start(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE)
                for (recipe in ordered.take(2)) {
                    if (raced) break
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // An error (the name does not resolve right now) skips the route; only a config that changed,
                    // was deleted, or lost its alternate drops it.
                    val rebuilt = runCatching { replayRoute(recipe, network, if (recipe.profileId == requestedProfile.id) profile else null) }
                    val replay = rebuilt.getOrNull()
                    if (replay == null) {
                        if (rebuilt.isSuccess) networkMemory.routes.drop(routeNetwork, recipe.id)
                        continue
                    }
                    if (recentlyFailed(replay.profile)) continue
                    val outcome = com.example.vpn.Abandonable.run { probe(replay.profile, timeouts.firstSec) }
                    // A network change during the request makes its answer describe another network.
                    val still = runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }.getOrNull() == routeNetwork
                    when {
                        !still -> break
                        outcome is com.example.xray.RealDelayProbe.Outcome.Delay -> {
                            requestedProfile = replay.owner
                            activeProfile = replay.owner
                            profile = replay.profile
                            raced = true
                            chosenVariant = recipe.variantKey
                            activeRecovery = replay.recovery
                            networkMemory.recordSuccess(network, com.example.vpn.stealth.ConnectionKind.of(replay.profile), outcome.latencyMs)
                            mutateState { it.copy(activeProfile = replay.owner, attemptedProfileId = replay.owner.id) }
                            XrayLogManager.i("SMART", "The route that worked on this network before carried traffic again " +
                                "(${recipe.kind}, ${outcome.latencyMs} ms).")
                            if (recipe.kind == com.example.vpn.cleanip.AutoCleanIp.KIND) XrayLogManager.i("CLEANIP",
                                "IP optimized: ${com.example.core.SecretRedactor.redact(replay.owner.name)} uses this network's verified clean edge " +
                                "(SNI and Host unchanged; its own address stays the fallback).")
                        }
                        outcome is com.example.xray.RealDelayProbe.Outcome.Failed -> {
                            networkMemory.routes.recordFailure(routeNetwork, recipe.id)
                            networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(replay.profile))
                            XrayLogManager.i("SMART", "The route that worked here before carried no traffic now; searching.")
                            if (recipe.kind == com.example.vpn.cleanip.AutoCleanIp.KIND) XrayLogManager.i("CLEANIP",
                                "Optimized IP carried no traffic now; falling back to the config's own address.")
                        }
                        else -> Unit
                    }
                }
                if (ordered.isNotEmpty()) tracker.finish(com.example.vpn.smart.SearchStage.REMEMBERED_ROUTE, verified = raced)
            }


            firstFailed = initialResolutionFailed || engineCarriersFailed || xrayExhausted
            // The engine's carriers were all just tried and none carried traffic: not tested again here.
            if (raceFirst && !raced && !engineCarriersFailed && !xrayExhausted && !aetherLast) {
                // The chosen server alone first, so a working one costs a single request; only when it
                // carries no traffic are the other servers raced (several kinds of connection per round).
                showForegroundNotification("Finding the fastest server...")
                ladder.advance(com.example.vpn.connectivity.RecoveryStage.ORDINARY_PREFLIGHT)
                tracker.start(com.example.vpn.smart.SearchStage.SELECTED)
                val first = finder.firstPath(requestedProfile, profile)
                chosenVariant = first.variantKey
                val frozenFirst = frozenHold(requestedProfile)
                val skip = recentlyFailed(first.profile) || frozenFirst || udpSkipSelected
                if (udpSkipSelected) XrayLogManager.i("SMART", "Selected server skipped: it needs UDP, and UDP is filtered on this network.")
                else if (frozenFirst) XrayLogManager.i("SMART", com.example.vpn.smart.FrozenGuard.skipLine(com.example.core.SecretRedactor.redact(requestedProfile.name)))
                else if (skip) XrayLogManager.i("SMART", "Selected server skipped: it failed a real request on this network moments ago.")
                when (val outcome = if (initialResolutionFailed) com.example.xray.RealDelayProbe.Outcome.Failed("selected server DNS resolution failed", request = false)
                    else if (skip) com.example.xray.RealDelayProbe.Outcome.Failed("failed moments ago on this network", request = false)
                    else com.example.vpn.Abandonable.run { probe(first.profile, timeouts.firstSec) }) {
                    is com.example.xray.RealDelayProbe.Outcome.Delay -> {
                        profile = first.profile
                        raced = true
                        networkMemory.recordSuccess(network, com.example.vpn.stealth.ConnectionKind.of(first.profile), outcome.latencyMs)
                        tracker.finish(com.example.vpn.smart.SearchStage.SELECTED, verified = true)
                        // Smart Connect: the selected server answering is not enough; it competes with the best
                        // other servers, the ones the LAB proved here first, and the most stable, fastest one wins.
                        if (compare) {
                            showForegroundNotification("Comparing the fastest servers...")
                            tracker.start(com.example.vpn.smart.SearchStage.OTHER_SERVERS)
                            val selected = com.example.vpn.smart.ServerRace.Winner(first.profile, requestedProfile, outcome.latencyMs, first.variantKey)
                            val best = raceServers(exclude + requestedProfile.id, network, timeouts.alternateSec, finder,
                                compare = true, seed = listOf(selected), routeNetwork = routeNetwork)
                            if (best == null) {
                                raced = false
                                firstFailed = true
                                provenDead = true
                                chosenVariant = null
                                ladder.advance(com.example.vpn.connectivity.RecoveryStage.SAVED_PROFILE_RACE)
                            } else if (best.owner.id != requestedProfile.id) {
                                adopt(best)
                            } else {
                                chosenVariant = best.variantKey
                            }
                            smartRunnersUp = best?.runnersUp.orEmpty()
                            tracker.finish(com.example.vpn.smart.SearchStage.OTHER_SERVERS, verified = raced)
                        }
                    }
                    is com.example.xray.RealDelayProbe.Outcome.Failed -> {
                        firstFailed = true
                        provenDead = true
                        // A frozen server that was not tested says nothing about its kind of connection here.
                        if (!frozenFirst) networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(first.profile))
                        // A skipped retest is a result too: it failed a real request here moments ago.
                        if (skip) tracker.count(carried = false)
                        tracker.finish(com.example.vpn.smart.SearchStage.SELECTED, verified = false)
                        ladder.advance(com.example.vpn.connectivity.RecoveryStage.SAVED_PROFILE_RACE)
                        tracker.start(com.example.vpn.smart.SearchStage.OTHER_SERVERS)
                        raceServers(exclude + requestedProfile.id, network, timeouts.alternateSec, finder,
                            retryDisguisedProfileId = requestedProfile.id.takeUnless { it in exclude }, compare = compare, routeNetwork = routeNetwork)?.let {
                            adopt(it)
                            if (compare) smartRunnersUp = it.runnersUp
                        }
                        tracker.finish(com.example.vpn.smart.SearchStage.OTHER_SERVERS, verified = raced)
                    }
                    is com.example.xray.RealDelayProbe.Outcome.NotRun -> tracker.finish(com.example.vpn.smart.SearchStage.SELECTED, verified = false,
                        note = "The path test could not run")
                }
            }
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun searchStealthAndOthers(): Boolean {

            // 3a. A recovery candidate that carried traffic for this config on this network before (FIX BPB
            // or earlier recovery): a derived copy, the saved config itself is unchanged. One request decides;
            // a failure counts towards its rollback and the normal path search continues.
            if (!raced && !lockExit && !xrayExhausted && !aetherLast && !frozenHold(requestedProfile)) {
                val recovery = runCatching { com.example.RayApplication.instance.bpbRecovery.active(requestedProfile, network, base = profile,
                    context = com.example.RayApplication.instance.recoveryContext(network)) }.getOrNull()
                if (recovery != null) {
                    showForegroundNotification("Trying the recovered settings...")
                    if (recovery.clearsEch) XrayLogManager.i("RECOVERY", "Recovered settings ${recovery.recoveryProfileKey} remove the config's ECH; its server name is visible while they are used.")
                    tracker.start(com.example.vpn.smart.SearchStage.SAME_SERVER)
                    when (val outcome = com.example.vpn.Abandonable.run { probeRecovered(recovery.profile, timeouts.firstSec) { probe(it, timeouts.firstSec) } }) {
                        is com.example.xray.RealDelayProbe.Outcome.Delay -> {
                            profile = recovery.profile
                            raced = true
                            activeRecovery = recovery
                            com.example.RayApplication.instance.bpbRecovery.recordOutcome(recovery, success = true)
                            XrayLogManager.i("RECOVERY", "Recovered settings ${recovery.recoveryProfileKey} carried traffic (${outcome.latencyMs} ms).")
                        }
                        is com.example.xray.RealDelayProbe.Outcome.Failed -> {
                            com.example.RayApplication.instance.bpbRecovery.recordOutcome(recovery, success = false)
                            XrayLogManager.w("RECOVERY", "Recovered settings ${recovery.recoveryProfileKey} carried no traffic; trying other paths.")
                        }
                        is com.example.xray.RealDelayProbe.Outcome.NotRun -> Unit
                    }
                    tracker.finish(com.example.vpn.smart.SearchStage.SAME_SERVER, verified = raced)
                }
            }

            // 3b. Find a path that carries traffic before the core starts: the saved profile, its stealth
            // alternates (split handshake, other fingerprint, ECH, UDP junk) or another kind on the same
            // server. The probe's sockets bypass the traffic-blocking interface (RealDelayProbe.socketProtector).
            val frozenStealth = !raced && !lockExit && frozenHold(requestedProfile)
            if (frozenStealth) {
                // TLS fingerprint, split handshake or ECH do not beat a per-connection byte cap: no stealth form of it.
                XrayLogManager.i("STEALTH", com.example.vpn.smart.FrozenGuard.skipLine(com.example.core.SecretRedactor.redact(requestedProfile.name)))
                provenDead = true
            }
            if (!raced && !lockExit && !xrayExhausted && !aetherLast && !frozenStealth && com.example.vpn.stealth.StealthVariants.of(profile).isNotEmpty()) {
                showForegroundNotification("Finding a working route...")
                ladder.advance(com.example.vpn.connectivity.RecoveryStage.SAFE_VARIANTS)
                // Without Smart Connect the finder's first test is the selected server itself (stage B).
                tracker.start(if (firstFailed) com.example.vpn.smart.SearchStage.SAME_SERVER else com.example.vpn.smart.SearchStage.SELECTED)
                val resolvedRequested = profile
                val siblings = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                    .filterNot { it.id in exclude }
                // 2026-12-07 Iranian-link test: stage C showed "0 tested" for minutes. A search that may move on gets a cap
                // (IranFastPath.STAGE_C_CAP_MS); past it the server counts as carrying nothing here and the search goes on.
                val stageCap = if (raceFirst) com.example.vpn.smart.IranFastPath.STAGE_C_CAP_MS else Long.MAX_VALUE
                val choice = withTimeoutOrNull(stageCap) { com.example.vpn.Abandonable.run { finder.choose(
                    requested = requestedProfile,
                    resolve = { p ->
                        if (p.id == requestedProfile.id) resolvedRequested
                        else if (p.profileType != ProfileType.XRAY_JSON && !com.example.vpn.sidecar.Sidecars.isEngineProfile(p) &&
                            !isLiteralIp(p.address)) resolveEndpoint(p) else p
                    },
                    siblings = siblings,
                    firstFailed = firstFailed
                ) } } ?: com.example.vpn.stealth.StealthPathFinder.Choice(resolvedRequested, requestedProfile, "as saved").also {
                    XrayLogManager.i("SMART", "Stage C found nothing within ${stageCap / 1000}s; the search goes on.")
                }
                if (choice.owner.id != requestedProfile.id) {
                    com.example.vless.VlessValidator.validate(choice.profile)
                    com.example.vpn.engine.RuntimeCapabilities.requireSupported(choice.profile)
                    requestedProfile = choice.owner
                    activeProfile = choice.owner
                    mutateState { it.copy(activeProfile = choice.owner, attemptedProfileId = choice.owner.id) }
                }
                profile = choice.profile
                chosenVariant = choice.variantKey
                choice.latencyMs?.let {
                    raced = true
                    networkMemory.recordSuccess(network, com.example.vpn.stealth.ConnectionKind.of(choice.profile), it)
                }
                if (choice.nothingWorked) provenDead = true
                tracker.finishRunning(verified = choice.latencyMs != null)
                // Nothing on this server carried traffic: try the other saved servers now rather than
                // starting a dead connection and waiting for the watchdog.
                if (choice.nothingWorked) networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(requestedProfile))
                if (choice.nothingWorked && !raceFirst && settings.autoFailoverEnabled) {
                    showForegroundNotification("Server not answering, trying others...")
                    tracker.start(com.example.vpn.smart.SearchStage.OTHER_SERVERS)
                    raceServers(exclude + requestedProfile.id + userProfile.id, network, timeouts.alternateSec, finder)
                        ?.let { adopt(it) }
                    tracker.finish(com.example.vpn.smart.SearchStage.OTHER_SERVERS, verified = raced)
                }
                if (choice.nothingWorked && !raced) tracker.start(com.example.vpn.smart.SearchStage.EMERGENCY)
                // Nothing worked, and the server sits behind a CDN: its address may be blocked while other
                // edges of the same CDN are not. Scan for one and try the same server there.
                // cf=0: the clean-address scan waits for the end of the search (after the recovery engines), unless the
                // config sits on Fastly, CloudFront or Gcore, which a Cloudflare block does not touch (CleanEdgePlan.timing).
                if (choice.nothingWorked && !raced) {
                    val early = plan.early(com.example.vpn.smart.EmergencyTransport.CLEAN_IP)
                    val deferred = plan.deferred(com.example.vpn.smart.EmergencyTransport.CLEAN_IP)
                    val front = if (!early && deferred && com.example.vpn.cleanip.CdnEdgeScanner.fronted(requestedProfile))
                        bounded(CLEAN_IP_LOOKUP_MS) { com.example.RayApplication.instance.cdnCleanIps.frontOf(requestedProfile) } else null
                    when (com.example.vpn.cleanip.CleanEdgePlan.timing(early, deferred, front)) {
                        com.example.vpn.cleanip.CleanEdgePlan.Timing.EARLY -> {
                            if (!early) XrayLogManager.i("SMART", "Cloudflare is blocked here, but this config is fronted by " +
                                "${front?.label}: its clean edges are tried now, not at the end.")
                            cleanIpPath(requestedProfile, timeouts.alternateSec, knownCdn = front)?.let { adopt(it) }
                        }
                        com.example.vpn.cleanip.CleanEdgePlan.Timing.DEFERRED -> cleanIpDeferred = true
                        com.example.vpn.cleanip.CleanEdgePlan.Timing.NONE -> Unit
                    }
                }
                // Sidecar engines must carry requests before selection. The shared recovery pool below
                // tests MASQUE, Psiphon, saved Tor bridges and chains serially in DAILY and GOD MODE;
                // choosing several untested engines here used to overwrite the earlier choices with Tor.
                if (choice.nothingWorked) tracker.finish(com.example.vpn.smart.SearchStage.EMERGENCY, verified = raced)
            }

            // Always a pre-flight: a server that was not tested above (no Smart Connect, no stealth variants)
            // gets one real request now, so a dead server is never started blindly.
            // The power button skips it: the user's config is started as chosen and checked after start.
            if (!raced && !provenDead && !force && !exact && !com.example.vpn.sidecar.Sidecars.isEngineProfile(profile)) {
                ladder.advance(com.example.vpn.connectivity.RecoveryStage.ORDINARY_PREFLIGHT)
                tracker.start(com.example.vpn.smart.SearchStage.SELECTED)
                if (recentlyFailed(profile)) {
                    provenDead = true
                    XrayLogManager.i("SMART", "Selected server not retried: it failed a real request on this network moments ago.")
                } else {
                    showForegroundNotification("Testing ${profile.name}...")
                    when (val outcome = com.example.vpn.Abandonable.run { probe(profile, timeouts.firstSec) }) {
                        is com.example.xray.RealDelayProbe.Outcome.Delay -> {
                            raced = true
                            networkMemory.recordSuccess(network, com.example.vpn.stealth.ConnectionKind.of(profile), outcome.latencyMs)
                        }
                        is com.example.xray.RealDelayProbe.Outcome.Failed -> {
                            provenDead = true
                            networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(profile))
                        }
                        is com.example.xray.RealDelayProbe.Outcome.NotRun -> Unit
                    }
                }
                tracker.finish(com.example.vpn.smart.SearchStage.SELECTED, verified = raced)
            }
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        /**
         * One more pass down the DNS ladder for [left] (the race found no address for them), in parallel, then one real-request
         * batch through the resolved ones; the fastest that carried traffic, or null.
         */
        private suspend fun retryUnresolved(left: List<VlessProfile>): com.example.vpn.smart.ServerRace.Winner? {
            val job = kotlinx.coroutines.currentCoroutineContext()[Job]
            val candidates = left.filter { it.id !in exclude }.take(com.example.xray.RealDelayProbe.MAX_BATCH)
            if (candidates.isEmpty()) return null
            val resolved = com.example.vpn.netaware.BudgetedRace<VlessProfile>(perRacerMs = com.example.vpn.netaware.ConnectBudget.RESOLVE_MS,
                totalMs = com.example.vpn.netaware.ConnectBudget.RESOLVE_MS).settle(candidates.map { p ->
                com.example.vpn.netaware.BudgetedRace.Racer<VlessProfile>(com.example.core.SecretRedactor.redact(p.name)) {
                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) { runCatching { resolveEndpoint(p) }.getOrNull() }
                }
            }) { job?.isActive == false }
            val pairs = candidates.zip(resolved).mapNotNull { (owner, path) -> path?.let { owner to it } }
            if (pairs.isEmpty()) return null
            val outcomes = com.example.vpn.Abandonable.run {
                com.example.xray.RealDelayProbe.measure(pairs.map { it.second }, com.example.vpn.netaware.ConnectBudget.PER_RACER_SEC)
            }
            return pairs.zip(outcomes).mapNotNull { (pair, o) ->
                (o as? com.example.xray.RealDelayProbe.Outcome.Delay)?.let { com.example.vpn.smart.ServerRace.Winner(pair.second, pair.first, it.latencyMs) }
            }.minByOrNull { it.latencyMs }
        }

        private suspend fun searchRecovery(): Boolean {

            // A Stop pressed during the earlier probes unwinds here, before the long recovery stages begin,
            // so the connection attempt can always be cancelled rather than running on for minutes.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()

            // Issue #463: under Smart Connect every rescue step below shares one time box (25 s, 10 s per engine), started
            // only now that the saved phase is over, so it can never delay or block the saved-config race.
            val box = if (smartBoxed && !raced && provenDead) com.example.vpn.netaware.RescueBox(System.currentTimeMillis()) else null
            if (box != null) {
                com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "saved paths raced first " +
                    "(${box.startedAt - connectStartedAt} ms since Connect); ${box.describe()}")
            }
            // MAXIMUS Autopilot (P0 item 4): every later rung keeps a reserved slot of the box, so an early step (WARP, the
            // unresolved-candidate retry) can never starve the engine rounds into "no engine was tried" (build 221).
            val deferredLater = cleanIpDeferred || plan.deferred(com.example.vpn.smart.EmergencyTransport.WARP)
            /**
             * Runs a rescue step inside the box (cut to what is left of it after [pending]'s reserves), or as before without
             * one; null when skipped.
             */
            suspend fun <T> boxed(wantedMs: Long, what: String,
                                  pending: com.example.vpn.autopilot.RescueLadder.Pending = com.example.vpn.autopilot.RescueLadder.Pending(false, false, false),
                                  step: suspend () -> T?): T? {
                if (box == null) return step()
                val windowMs = com.example.vpn.autopilot.RescueLadder.window(wantedMs, box.remaining(System.currentTimeMillis()), pending)
                if (windowMs == null) {
                    com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "$what skipped: the rescue time box is used up " +
                        "(the later rungs keep their reserved time)")
                    return null
                }
                return withTimeoutOrNull(windowMs) { step() }
            }
            val beforeEngines = com.example.vpn.autopilot.RescueLadder.Pending(light = true, heavy = true, deferred = deferredLater)

            if (!raced && provenDead && !force && !lockExit && (raceFirst || settings.autoFailoverEnabled) &&
                plan.early(com.example.vpn.smart.EmergencyTransport.WARP)) {
                tracker.start(com.example.vpn.smart.SearchStage.EMERGENCY)
                boxed(com.example.vpn.netaware.ConnectBudget.RESCUE_ENGINE_MS, "WARP", beforeEngines) { warpPath(timeouts.alternateSec) }?.let { adopt(it) }
                tracker.finish(com.example.vpn.smart.SearchStage.EMERGENCY, verified = raced)
            }

            // MAXIMUS Autopilot (P0 item 1): candidates no DNS rung answered in the race are not dropped. A need-driven clean-IP
            // scan is asked for, and they get one more parallel pass down the ladder (DoH may answer now; a paired clean IP may
            // exist) with one real-request batch, inside the box.
            val unresolved = unresolvedForRescue
            unresolvedForRescue = emptyList()
            if (!raced && provenDead && !force && !lockExit && box != null && unresolved.isNotEmpty()) {
                runCatching {
                    com.example.vpn.automation.AutomationScheduler.trigger(this@RayVpnService,
                        com.example.vpn.automation.AutomationTrigger.CONNECT_FAILED, setOf(com.example.vpn.automation.AutomationTask.CLEAN_IP_SCAN))
                }
                com.example.vpn.netaware.NetworkDecisionLog.record("dns", "${unresolved.size} candidate(s) had no address in the race; " +
                    "retried down the ladder in the rescue phase")
                boxed(com.example.vpn.netaware.ConnectBudget.RESCUE_ENGINE_MS, "unresolved candidates", beforeEngines) {
                    retryUnresolved(unresolved)
                }?.let { adopt(it) }
            }

            // Escalation before giving up: the LAB's fast recovery (Connect goal) over every other saved family
            // and the built-in recovery engines, stopping at the first path that carries a real request.
            recoveryExhausted = false
            if (!raced && provenDead && !force && !lockExit && (raceFirst || settings.autoFailoverEnabled)) {
                ladder.advance(com.example.vpn.connectivity.RecoveryStage.RECOVERY_ENGINES)
                showForegroundNotification("No server answered; trying recovery methods...")
                tracker.start(com.example.vpn.smart.SearchStage.RECOVERY)
                val skipRefs = setOf(com.example.vpn.connectivity.PathRef.of(requestedProfile), com.example.vpn.connectivity.PathRef.of(userProfile))
                // Issue #463: under Smart Connect Psiphon / Tor / Lantern run last, inside the rescue box (every network,
                // learned or not); a manual flow keeps the existing window.
                val recoveryMs = box?.remaining(System.currentTimeMillis())
                    ?: com.example.vpn.netaware.ConnectBudget.recoveryMs(timeBoxed = false, default = FAST_RECOVERY_MS)
                if (box != null) com.example.vpn.netaware.NetworkDecisionLog.record("rescue",
                    "recovery engines time-boxed: ${recoveryMs / 1000} s left, ${box.engineMs / 1000} s per engine")
                val deadline = box?.deadlineMs ?: (System.currentTimeMillis() + recoveryMs)
                val outcome = runCatching {
                    withTimeoutOrNull(recoveryMs + 1_000L) {
                        com.example.RayApplication.instance.lab.fastRecovery(skipRefs + exclude + requestedProfile.id + userProfile.id + frozenWide(), deadline,
                            engineWindow = { test -> engineWindow(test) }, mode = settings.operationalMode,
                            resolveForRecovery = { p -> if (isLiteralIp(p.address)) p else resolveEndpoint(p) },
                            heldBackAether = deferredAether,
                            smartLongSearch = smartStarted && !exactSession,
                            timeBox = box, rescueDeferred = deferredLater) { step ->
                            tracker.note(com.example.vpn.smart.SearchStage.RECOVERY, step)
                            showForegroundNotification(step)
                        }
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    XrayLogManager.w("SMART", "Recovery search stopped: ${it.message}")
                }.getOrElse {
                    com.example.vpn.lab.LabController.FastRecoveryOutcome(null, 0, false,
                        "recovery interrupted by ${it.javaClass.simpleName}")
                } ?: com.example.vpn.lab.LabController.FastRecoveryOutcome(null, 0, false,
                    "recovery time limit reached; unfinished engines were stopped")
                val found = outcome?.result
                outcome?.let { tracker.add(com.example.vpn.smart.SearchStage.RECOVERY, tested = it.tested, verified = if (found != null) 1 else 0) }
                tracker.finish(com.example.vpn.smart.SearchStage.RECOVERY, verified = found != null, note = outcome?.why)
                if (found != null) {
                    var chosen = found.profile
                    if (!found.engine && chosen.profileType != ProfileType.XRAY_JSON && !isLiteralIp(chosen.address)) chosen = resolveEndpoint(chosen)
                    com.example.vless.VlessValidator.validate(chosen)
                    com.example.vpn.engine.RuntimeCapabilities.requireSupported(chosen)
                    requestedProfile = found.profile
                    activeProfile = found.profile
                    profile = chosen
                    raced = true
                    foundByRecovery = true
                    ladder.advance(com.example.vpn.connectivity.RecoveryStage.FIRST_VERIFIED_PATH)
                    mutateState { it.copy(activeProfile = found.profile, attemptedProfileId = found.profile.id) }
                    XrayLogManager.i("SMART", "Recovery found ${found.family.title} (${com.example.core.SecretRedactor.redact(found.profile.name)}) " +
                        "after ${found.tested} test(s); it carried a real request.")
                } else {
                    recoveryExhausted = outcome?.exhausted == true
                    XrayLogManager.w("SMART", "Recovery found no path: ${outcome.why}.")
                    // Irancell, cf=0: the held-back Aether already had its one capped WARP attempt before Tor.
                    if (outcome?.irancellWarpTried == true) deferredAether = null
                }
            }

            // cf=0: the Cloudflare-based emergency transports held back above run now, after the recovery engines.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!raced && provenDead && !force && !lockExit && (raceFirst || settings.autoFailoverEnabled) &&
                (cleanIpDeferred || plan.deferred(com.example.vpn.smart.EmergencyTransport.WARP))) {
                tracker.start(com.example.vpn.smart.SearchStage.EMERGENCY)
                showForegroundNotification("Trying Cloudflare-based methods last...")
                if (cleanIpDeferred) boxed(com.example.vpn.netaware.ConnectBudget.RESCUE_ENGINE_MS, "clean IP (Cloudflare blocked here)",
                    com.example.vpn.autopilot.RescueLadder.Pending(false, false, plan.deferred(com.example.vpn.smart.EmergencyTransport.WARP))) {
                    cleanIpPath(requestedProfile, timeouts.alternateSec) }?.let { adopt(it) }
                if (!raced && plan.deferred(com.example.vpn.smart.EmergencyTransport.WARP)) boxed(com.example.vpn.netaware.ConnectBudget.RESCUE_ENGINE_MS,
                    "WARP (Cloudflare blocked here)") { warpPath(timeouts.alternateSec) }?.let { adopt(it) }
                tracker.finish(com.example.vpn.smart.SearchStage.EMERGENCY, verified = raced)
            }

            // Last resort for the agent: when every saved server and recovery engine failed, revive the
            // dead Cloudflare-fronted configs (ECH, fragment, fingerprint, clean IP) and connect the one
            // that comes back. Bounded in time; never in Trade (its exit is pinned). The winning recipe is
            // saved to the ledger, so even a cut-short run helps the next connect.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Issue #463: inside the rescue box revival runs only on what is left of it.
            val reviveMs = if (box == null) CONFIG_REVIVE_MS else box.stepWindow(CONFIG_REVIVE_MS, System.currentTimeMillis())
            if (box != null && reviveMs == null && !raced && recoveryExhausted)
                com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "config revival skipped: the rescue time box is used up")
            if (!raced && provenDead && !force && !lockExit && recoveryExhausted && reviveMs != null &&
                (raceFirst || settings.autoFailoverEnabled)) {
                ladder.advance(com.example.vpn.connectivity.RecoveryStage.RECOVERY_ENGINES)
                showForegroundNotification("Reviving configurations...")
                tracker.start(com.example.vpn.smart.SearchStage.REVIVAL)
                mutateState { if (it.attemptId == attemptId) it.copy(reviving = true) else it }
                val reviveDeadline = System.currentTimeMillis() + (reviveMs ?: CONFIG_REVIVE_MS)
                val attemptJob = kotlinx.coroutines.currentCoroutineContext()[Job]
                val frozenG = frozenWide()
                val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                    .filter { com.example.vpn.subscription.SubscriptionPreset.autoSelectable(it) }
                    .filterNot { it.id in exclude }
                    .let { list -> list.filterNot { it.id in frozenG }.ifEmpty { list } }
                val report = com.example.vpn.Abandonable.run {
                    runCatching {
                        com.example.RayApplication.instance.configRevival.run(
                            // Stops on its own deadline, and also the moment the user presses Stop (the attempt is cancelled).
                            saved, network, cancelled = { System.currentTimeMillis() > reviveDeadline || attemptJob?.isActive == false }
                        ) { p -> if (attemptJob?.isActive != false) p.current?.let { showForegroundNotification(it) } }
                    }.onFailure { XrayLogManager.w("SMART", "Config revival stopped: ${com.example.core.SecretRedactor.redact(it.message.orEmpty())}") }.getOrNull()
                }
                report?.results?.let { rs ->
                    val ok = setOf(com.example.vpn.lab.ConfigRevival.Outcome.REVIVED, com.example.vpn.lab.ConfigRevival.Outcome.ALREADY_WORKING)
                    tracker.add(com.example.vpn.smart.SearchStage.REVIVAL,
                        tested = rs.map { r -> if (r.outcome == com.example.vpn.lab.ConfigRevival.Outcome.ALREADY_WORKING) 1 else r.tried }.sum(),
                        verified = rs.count { it.outcome in ok })
                }
                // Results come back revived-first; take the fastest config that was brought back to life.
                val revived = report?.results
                    ?.filter { it.outcome == com.example.vpn.lab.ConfigRevival.Outcome.REVIVED }
                    ?.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
                val owner = revived?.let { r -> saved.firstOrNull { it.id == r.profileId } }
                val recovery = owner?.let {
                    runCatching { com.example.RayApplication.instance.bpbRecovery.active(it, network, base = it,
                        context = com.example.RayApplication.instance.recoveryContext(network)) }.getOrNull()
                }
                if (owner != null && recovery != null) {
                    // The revived copy still has to carry a real request here before we start the tunnel on
                    // it (same no-blind-connection rule as every other tier); a bad copy just falls through.
                    val chosen = runCatching {
                        var c = recovery.profile
                        if (c.profileType != ProfileType.XRAY_JSON && !com.example.vpn.sidecar.Sidecars.isEngineProfile(c) &&
                            !isLiteralIp(c.address)) c = resolveEndpoint(c)
                        com.example.vless.VlessValidator.validate(c)
                        com.example.vpn.engine.RuntimeCapabilities.requireSupported(c)
                        c
                    }.getOrNull()
                    val verified = chosen != null &&
                        // Not counted again: revival's own tests above already count this config.
                        com.example.vpn.Abandonable.run {
                            probeRecovered(chosen, timeouts.firstSec) { com.example.xray.RealDelayProbe.measure(it, timeouts.firstSec) }
                        } is com.example.xray.RealDelayProbe.Outcome.Delay
                    if (verified && chosen != null) {
                        requestedProfile = owner
                        activeProfile = owner
                        profile = chosen
                        raced = true
                        activeRecovery = recovery
                        com.example.RayApplication.instance.bpbRecovery.recordOutcome(recovery, success = true)
                        ladder.advance(com.example.vpn.connectivity.RecoveryStage.FIRST_VERIFIED_PATH)
                        mutateState { it.copy(activeProfile = owner, attemptedProfileId = owner.id) }
                        XrayLogManager.i("SMART", "Config revival brought back ${com.example.core.SecretRedactor.redact(owner.name)} " +
                            "(${revived.recipe ?: "recipe"}); its recovered settings carried traffic.")
                    } else {
                        runCatching { com.example.RayApplication.instance.bpbRecovery.recordOutcome(recovery, success = false) }
                        XrayLogManager.w("SMART", "Config revival produced a candidate that carried no traffic; going on.")
                    }
                } else if (report != null) {
                    XrayLogManager.w("SMART", "Config revival brought nothing back (${report.results.size} eligible).")
                }
                tracker.finish(com.example.vpn.smart.SearchStage.REVIVAL, verified = raced)
                mutateState { if (it.attemptId == attemptId) it.copy(reviving = false) else it }
            }
            tracker.end()
            com.example.vpn.diagnostics.events.EventLog.event("connect.search", attributes = tracker.progress().stages.associate { r ->
                "stage.${r.stage.letter}" to "${r.outcome.name.lowercase()} ${r.tested}/${r.verified}"
            })
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun buildTunnel(): Boolean {

            // No blind connections: a server whose real request just failed here, with nothing verified in
            // its place, is not started (PathGate). The user can still choose "Connect anyway".
            gate = com.example.vpn.smart.PathGate.decide(verified = raced, provenDead = provenDead,
                engineAdopted = false, forced = force || exact)
            if (!com.example.vpn.smart.PathGate.mayStart(gate)) {
                // cf=0: nothing else carried traffic, so the Aether lead held back at the start runs now, last.
                val lastAether = deferredAether
                if (lastAether != null) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    XrayLogManager.w("SMART", "No saved server or recovery engine carried traffic; trying Aether (WARP) last, " +
                        "as Cloudflare is blocked on this network.")
                    showForegroundNotification("Trying Aether (WARP) last...")
                    tracker.end()
                    disconnectResources()
                    connectLocked(lastAether, smart = true, exclude = exclude + AETHER_LAST_MARKER)
                    return true
                }
                val name = com.example.core.SecretRedactor.redact(requestedProfile.name)
                XrayLogManager.w("SMART", "No verified path: '$name' carried no real traffic on this network and no alternative did. " +
                    "The tunnel was not started with it.")
                // Same rule as an unusable profile: a user's DAILY connect releases the block; an automatic
                // connect or GOD MODE keeps traffic blocked until the user disconnects.
                val release = com.example.vpn.safety.FailClosedPolicy.mayReleaseBlock(
                    com.example.vpn.safety.FailClosedPolicy.Failure.INVALID_PROFILE, startedByUser, settingsRepository.getSettings().operationalMode, settingsRepository.getSettings().killSwitchEnabled)
                if (release) supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.INVALID_PROFILE_BY_USER)
                disconnectResources()
                ladder.advance(com.example.vpn.connectivity.RecoveryStage.NO_VERIFIED_EGRESS_AFTER_RECOVERY)
                updateState(fresh(
                    ConnectionStatus.FAILED,
                    (if (recoveryExhausted) "No verified egress after recovery: $name and every available method were tested on this network and none carried traffic. Other servers or methods may still work."
                    else "No verified path: $name carried no traffic on this network, and no other server or method did.") +
                        // B20: which block stays, and why (Kill Switch, or the mode / an automatic start).
                        if (release) "" else " " + failureNotice(afterFailedConnect()),
                    com.example.vpn.diagnostics.FailureStage.HTTP_REQUEST_FAILED
                ).copy(canConnectAnyway = true, recoveryStage = ladder.stage.title, recoveryExhausted = recoveryExhausted))
                if (release) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    showForegroundNotification("Traffic blocked: no server carried traffic")
                }
                return true
            }
            if (gate == com.example.vpn.smart.PathGate.Decision.FORCED) {
                XrayLogManager.w("SMART", "Connect anyway: starting '${com.example.core.SecretRedactor.redact(requestedProfile.name)}' although it failed its real test.")
            }

            // A WireGuard MTU the LAB committed for exactly this network, engine, transport and address family.
            if (profile.protocolType == com.example.data.model.ProtocolType.WIREGUARD && !com.example.vpn.sidecar.Sidecars.isEngineProfile(profile)) {
                val key = book.session()?.networkKey?.let { net ->
                    com.example.vpn.lab.MtuIntelligence.Key(net, "xray", "wireguard", if (profile.address.contains(':')) "ipv6" else "ipv4")
                }
                key?.let { com.example.vpn.lab.MtuIntelligence.cache.working(it, System.currentTimeMillis()) }
                    ?.takeIf { it != com.example.vpn.lab.MtuIntelligence.wireGuardMtu(profile) }
                    ?.let { mtu ->
                        XrayLogManager.i("SMART", "WireGuard MTU $mtu (verified on this network) is used instead of ${com.example.vpn.lab.MtuIntelligence.wireGuardMtu(profile)}.")
                        profile = com.example.vpn.lab.MtuIntelligence.withWireGuardMtu(profile, mtu).copy(id = profile.id)
                        activeMtuKey = key
                    }
            }

            // 4. Diagnostic step 4 & 5: Configure and establish Android VpnService TUN interface
            // The default on mobile data is 1400 (1280 for WireGuard/MASQUE-carried paths), see TunMtuDefaults;
            // Wi-Fi and Ethernet keep the setting. The MTU trial below works from this base.
            val carriesWireGuard = profile.protocolType == com.example.data.model.ProtocolType.WIREGUARD ||
                com.example.vpn.sidecar.Sidecars.forProfile(profile)?.id in setOf(
                    com.example.vpn.sidecar.AetherSidecar.ID, com.example.vpn.sidecar.MasqueSidecar.ID)
            val configuredMtu = com.example.vpn.smart.TunMtuDefaults.base(settings.mtu, routeNetwork, carriesWireGuard)
            if (configuredMtu != settings.mtu.coerceIn(1280, 1500)) XrayLogManager.i("VPN", "Tunnel MTU $configuredMtu on mobile data " +
                "instead of ${settings.mtu}" + if (carriesWireGuard) " (WireGuard/MASQUE path)." else ".")
            // A bulk transfer stalled on this network last time while small requests passed: this connect
            // tests the lower MTU (TunMtuTrial); its own bulk check decides whether it stays.
            safeMtu = networkMemory.mtu.mtuFor(routeNetwork, configuredMtu)
            if (safeMtu != configuredMtu) XrayLogManager.i("VPN", "Tunnel MTU $safeMtu on this network instead of $configuredMtu: " +
                "a bulk transfer stalled here before (testing whether MTU is the cause).")
            tunMtu = Triple(routeNetwork, safeMtu, configuredMtu)
            amnezia = com.example.vpn.engine.AmneziaNativeEngine.takeIf { it.handles(profile) }
            val nativeConfig = amnezia?.config(profile)
            val primaryDns = nativeConfig?.dns?.first() ?: com.example.vpn.safety.VpnRoutePolicy.DNS_SERVER
            interfaceIp = nativeConfig?.addresses?.first()?.ip ?: "172.19.0.1"
            val builder = Builder()
                .setSession("Maximus - ${profile.name}")
                .setMtu(safeMtu)
                .setBlocking(true)
            if (nativeConfig == null) {
                builder.addDnsServer(primaryDns)
                com.example.vpn.safety.VpnRoutePolicy.ADDRESSES.forEach { builder.addAddress(it.address, it.prefix) }
            } else {
                nativeConfig.dns.forEach { builder.addDnsServer(it) }
                nativeConfig.addresses.forEach { builder.addAddress(it.ip, it.prefix) }
            }
            // Capture both families; the native engine only accepts traffic allowed by its peer.
            com.example.vpn.safety.VpnRoutePolicy.ROUTES.forEach { builder.addRoute(it.address, it.prefix) }
            sidecarEngine = if (amnezia == null) com.example.vpn.sidecar.Sidecars.forProfile(profile) else null
            engineChain = com.example.vpn.sidecar.ChainRunner.readChain(profile)
            // A saved server whose link carries patterniha-fork-only fields runs on the fork (the Serverless program) as a
            // local SOCKS sidecar; without that program it runs on stock Xray with those fields dropped (ForkXraySidecar).
            com.example.vpn.engine.ProfileExtras.read(profile).optString(com.example.vpn.engine.ProfileExtras.PATT_DIAL_MODE)
                .takeIf { it.isNotBlank() && com.example.vpn.engine.PatternihaFields.dialMode(profile) == null }
                ?.let { XrayLogManager.w("VPN", "fork-xray · dialMode \"${it.take(64)}\" is not valid for the fork (oob./oob4./oob6. byte lists, ttl./ttl4./ttl6. TTL lists); ignored.") }
            if (amnezia == null && sidecarEngine == null && engineChain == null && reuseSidecar == null &&
                com.example.vpn.sidecar.ForkXraySidecar.applies(profile)) {
                val fields = com.example.vpn.sidecar.ForkXraySidecar.forkFields(profile).joinToString(",")
                if (com.example.vpn.sidecar.Sidecars.isBundled(com.example.vpn.sidecar.ForkXraySidecar)) {
                    sidecarEngine = com.example.vpn.sidecar.ForkXraySidecar
                    XrayLogManager.i("VPN", "fork-xray · link fields [$fields] need the patterniha Xray fork; running it as a local sidecar.")
                } else {
                    profile = com.example.vpn.sidecar.ForkXraySidecar.stockProfile(profile)
                    XrayLogManager.w("VPN", "fork-xray · fork program not in this build; stock Xray runs without [$fields].")
                }
            }
            antiSanctionRun = com.example.vpn.antisanction.AntiSanctionChain.handles(requestedProfile)
            // "رفع تحریم سریع" may start engine programs (MASQUE, Psiphon) and checks its exit from the app itself.
            appOutsideVpn = sidecarEngine != null || engineChain != null || antiSanctionRun
            // A separate engine program cannot ask Android to keep its own sockets out of the VPN, so the app's
            // own traffic is left out then. The user's per-app routing (Settings › Routing & DNS) is applied too.
            com.example.vpn.routing.SplitTunnelStore.apply(this@RayVpnService, builder, excludeSelf = appOutsideVpn, interfaceName = "tunnel")

            XrayLogManager.i("VPN", "[DIAGNOSTICS] 4. Builder.establish() invoked (MTU=$safeMtu, Address=$interfaceIp, DNS=$primaryDns).")
            val pfd = try {
                builder.establish()
            } catch (e: Exception) {
                XrayLogManager.e("VPN", "builder.establish() threw exception: ${e.javaClass.simpleName}: ${e.message}", e)
                null
            }

            if (pfd == null) {
                val err = "VpnService.Builder.establish() returned null. Android VPN permission may be revoked or another VPN is active."
                XrayLogManager.e("VPN", "[DIAGNOSTICS] 5. Builder.establish() returned null.")
                XrayLogManager.e("VPN", err)
                updateState(_vpnState.value.copy(
                    status = ConnectionStatus.FAILED,
                    errorMessage = "VPN interface establishment failed (permission revoked or another VPN active).",
                    failureStage = com.example.vpn.diagnostics.FailureStage.TUN_ESTABLISH_FAILED
                ))
                disconnectResources()
                if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                if (!protectionRequested) stopSelf()
                return true
            }
            this.pfd = pfd

            val previousInterface = vpnInterface
            vpnInterface = pfd
            previousInterface?.close()
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                // Keep the newly established capture interface during cancelled connects.
                disconnectResources()
                return true
            }

            XrayLogManager.i("VPN", "[DIAGNOSTICS] 5. Builder.establish() returned non-null ParcelFileDescriptor.")
            XrayLogManager.i("VPN", "[DIAGNOSTICS] 6. TUN file descriptor number: #${pfd.fd}.")

            Socket().use { probe ->
                check(safeProtectSocket(probe)) {
                    "Android rejected VPN socket protection; VPN forwarding cannot start. Check VPN permission."
                }
            }
            XrayLogManager.i("VPN", "[DIAGNOSTICS] Upstream TCP socket protection probe succeeded.")

            // 6. Update Connection State to VPN_INTERFACE_ESTABLISHED
            serviceTxBytes.set(0)
            serviceRxBytes.set(0)
            updateState(_vpnState.value.copy(
                status = ConnectionStatus.VPN_INTERFACE_ESTABLISHED,
                activeProfile = requestedProfile,
                vpnIp = interfaceIp,
                errorMessage = null,
                uploadBytes = 0,
                downloadBytes = 0,
                uploadSpeedBps = 0,
                downloadSpeedBps = 0
            ))
            showForegroundNotification("Android VPN Active (Establishing Proxy...)")
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun startEngine(): Boolean {

            // 7. Diagnostic step 7: Select and start active engine
            // Plain VLESS is unsupported by current native Xray on public endpoints; Kotlin carries it
            // (and HTTP/SOCKS) with selected DoH using verified TLS. Everything else runs on Xray.
            if (settings.preferredEngine == EngineType.MIHOMO) {
                XrayLogManager.w("VPN", "The Mihomo engine has no native core in this build; using Xray instead.")
            }
            if (antiSanctionRun) profile = startAntiSanction(settings).also { antiSanction = it }.profile
            else if (reuseSidecar != null) {
                check(sidecar?.isAlive == true && sidecarNetwork == ledgerNetwork()) {
                    "Preserved engine stopped or network changed during mode switch"
                }
                profile = reuseSidecar
            } else if (engineChain != null) profile = startChain(engineChain!!, settings)
            else if (sidecarEngine === com.example.vpn.sidecar.ForkXraySidecar) {
                profile = try {
                    startSidecar(com.example.vpn.sidecar.ForkXraySidecar, profile, settings)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException || e is InterruptedException) throw e
                    // The fork did not start: stock Xray carries the server without the fork-only fields.
                    XrayLogManager.w("VPN", "fork-xray · sidecar did not start (${e.javaClass.simpleName}); stock Xray without fork fields.")
                    com.example.vpn.diagnostics.events.EventLog.event("fork_xray.fallback", attributes = mapOf("reason" to e.javaClass.simpleName))
                    sidecar?.stop()
                    sidecar = null
                    sidecarEngine = null
                    com.example.vpn.sidecar.ForkXraySidecar.stockProfile(profile)
                }
            }
            else if (sidecarEngine === com.example.vpn.sidecar.ByedpiSidecar && com.example.vpn.sidecar.FakeTtlSpoof.isOptIn(profile)) {
                // A pick that skipped step 3's lookup (Smart Connect's own choice) still has the server name: resolve it
                // the same way here. A literal address is only re-checked.
                profile = com.example.vpn.sidecar.FakeTtlSpoof.forConnect(profile, { resolveEndpoint(it) }) { XrayLogManager.w("VPN", it) }
                profile = if (!com.example.vpn.sidecar.FakeTtlSpoof.isOptIn(profile)) {
                    sidecarEngine = null
                    profile
                } else try {
                    startSidecar(com.example.vpn.sidecar.ByedpiSidecar, profile, settings)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException || e is InterruptedException) throw e
                    // The user's fake-TTL SNI spoof never makes a working profile fail: ByeDPI did not start or bind, so
                    // Xray dials the same (already resolved) server itself, without the spoof.
                    XrayLogManager.w("VPN", "Fake-TTL SNI spoof: ByeDPI did not start (${e.javaClass.simpleName}); connecting without the spoof.")
                    com.example.vpn.diagnostics.events.EventLog.event("fake_ttl_spoof.fallback", attributes = mapOf("reason" to e.javaClass.simpleName))
                    sidecar?.stop()
                    sidecar = null
                    sidecarEngine = null
                    com.example.vpn.sidecar.FakeTtlSpoof.disable(profile)
                }
            }
            else if (sidecarEngine != null) {
                // Automatic Aether that may hand over (same rule as the NoVerifiedPath recovery below): the path verified
                // on this network that it would fall back to. With Cloudflare filtered, Aether then skips its gateway
                // scans and fails within seconds instead of ~3 minutes (ConnectionEngineRunner.start).
                val aetherFallback = if (com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile) &&
                    com.example.vpn.connections.ConnectionEngineRunner.mayRecoverAether(aether = true, smart = smart,
                        autoFailover = settings.autoFailoverEnabled, exact = exactSession, exitLocked = policy.lockExit,
                        force = force, alreadyEscalated = exclude.isNotEmpty(), fallback = settings.powerButtonFallback))
                    verifiedFallback(routeNetwork, exclude + requestedProfile.id)?.second else null
                profile = startSidecar(sidecarEngine!!, profile, settings, aetherFallback)
            }
            // A chain is named by all its hops; the entry hop's own label alone read "Psiphon" for Psiphon over Lantern.
            routeLabel = antiSanction?.let { antiSanctionLabel(it) } ?: engineChain?.let { chain ->
                com.example.data.model.ConnectionRoute.chainLabel(chain.hops.map { com.example.vpn.sidecar.EngineChain.titleOf(it.engineId) })
            } ?: com.example.data.model.ConnectionRoute.label(profile)
            mutateState { it.copy(activeRoute = routeLabel) }
            routeEngines = engineChain?.hops?.map { it.engineId } ?: listOfNotNull(sidecarEngine?.id)
            engineEndpoint = if (sidecarEngine?.id == com.example.vpn.sidecar.ByedpiSidecar.ID)
                com.example.vpn.sidecar.ByedpiSidecar.healthEndpoint(profile)
                else if (engineChain != null || sidecarEngine != null) com.example.vpn.verify.Socks5.endpointOf(profile)
                // The overlay's loopback port: the traffic check measures the AI exit itself.
                else antiSanction?.verify
            sidecarForwardProfile = profile.takeIf { sidecar != null }
            sidecarNetwork = ledgerNetwork().takeIf { sidecar != null }
            sidecarOwnerFingerprint = requestedProfile.effectiveFingerprint.takeIf { sidecar != null }
            // The app is left out of its own VPN here, so the device (TUN) path cannot be dialed from the app
            // (TunCheckPlan). A byte meter on the TUN → engine hop measures what the TUN forwards for other apps.
            // Build 181 Phase 5 (B): Smart ECH for a Cloudflare-fronted config carried by Xray itself (no engine program).
            // Build 181 Phase 6: the user's own server with ECH (Panels → My Servers) wins over Smart ECH for its configs;
            // after an ECH failure on this network it connects with plain TLS (PersonalEch cooldown).
            personalEch = if (amnezia == null && sidecarEngine == null && engineChain == null && !antiSanctionRun)
                runCatching { personalEchFor(profile) }.getOrNull() else null
            echDecision = if (personalEch == null && amnezia == null && sidecarEngine == null && engineChain == null && !antiSanctionRun)
                runCatching { smartEchFor(profile, smart) }.getOrNull() else null
            val xrayProfile = withTunForwardMeter(when {
                personalEch != null -> com.example.vpn.smartsni.PersonalEch.applyTo(profile, personalEch!!)
                echDecision != null -> com.example.vpn.smartsni.SmartEch.applyTo(profile, echDecision!!)
                else -> profile
            })
            val runtime = EngineSelectionPolicy.select(profile)
            engineId = if (amnezia != null) com.example.vpn.engine.AmneziaNativeEngine.ID
                else com.example.vpn.engine.registry.EngineRegistry.descriptorFor(runtime).id
            if (!engineBreaker.allows(engineId)) {
                // Each profile has one engine today, so this only reports; with a second engine for
                // the same protocol the selection will skip an open breaker.
                XrayLogManager.w("VPN", "Engine $engineId failed to start several times in a row; trying it again.")
            }
            activeEngine = amnezia ?: when (runtime) {
                EngineSelectionPolicy.Runtime.KOTLIN_TUNNEL -> com.example.vpn.engine.KotlinTunnelEngine.instance
                EngineSelectionPolicy.Runtime.XRAY -> XrayEngineImpl.instance
            }

            updateState(_vpnState.value.copy(activeEngineName = activeEngine.engineVersion))
            notificationCore = amnezia?.engineVersion ?: ConnectedNotification.coreLabel(
                kotlinTunnel = runtime == EngineSelectionPolicy.Runtime.KOTLIN_TUNNEL,
                sidecarId = sidecarEngine?.id, chain = engineChain != null)

            updateState(_vpnState.value.copy(status = ConnectionStatus.PROXY_CONNECTING))
            showForegroundNotification("Connecting Proxy via ${activeEngine.engineType.displayName}...")

            // Post-connect speed pick: the race's other verified servers ride along in this core as loopback
            // probes, measured once the transfer check passed (PostConnectSpeedPick, startSpeedPick).
            com.example.vpn.smart.PostConnectSpeedPick.clear()
            if (raced && raceFirst && !force && !exact && activeRecovery == null && amnezia == null &&
                sidecarEngine == null && engineChain == null && runtime == EngineSelectionPolicy.Runtime.XRAY) {
                runCatching { stageSpeedProbes(settings) }
                    .onFailure { XrayLogManager.w("SMART", "speed-pick · probes not staged: ${it.javaClass.simpleName}") }
            }
            // Build 183: sites hosted on Cloudflare through the relay go to a second verified engine (CloudflareSplit);
            // set before the core starts, and cleared for every other connection.
            runCatching { prepareCloudflareSplit(requestedProfile, smart || !exactSession, settings) }.onFailure {
                com.example.vpn.connections.CloudflareSplit.stop()
                // V1.0.5: the relay-over-Lantern pick cannot reach its relay without the hop: that is the pick's failure.
                if (it is CancellationException || it is com.example.vpn.connections.CloudflareSplit.RelayHopUnavailable) throw it
                XrayLogManager.w("VPN", "Cloudflare sites: split not prepared (${it.javaClass.simpleName})")
            }
            val startResult = if (activeEngine is NativeTunVpnEngine) {
                (activeEngine as NativeTunVpnEngine).startWithTun(xrayProfile, settings.copy(mtu = safeMtu), pfd.fd) { fd -> safeProtectFd(fd) }
            } else {
                activeEngine.start(
                    profile = xrayProfile,
                    settings = settings,
                    protectSocket = { socket: Socket -> safeProtectSocket(socket) },
                    protectDatagram = { dSocket: DatagramSocket -> safeProtectDatagram(dSocket) }
                )
            }
            XrayLogManager.i("VPN", "[DIAGNOSTICS] 7. Proxy engine start result: $startResult.")
            if (startResult is com.example.core.AppResult.Error) {
                engineBreaker.recordFailure(engineId)
                throw EngineStartException(startResult.exception)
            }
            engineBreaker.recordSuccess(engineId)
            mutateState { if (it.attemptId == attemptId) it.copy(status = ConnectionStatus.ENGINE_STARTED) else it }

            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                disconnectResources()
                return true
            }

            // Native Xray owns the TUN fd directly; the Kotlin packet loop must not read it concurrently.
            if (activeEngine !is NativeTunVpnEngine) tunnelManager = TunnelManager(
                vpnInterface = pfd,
                profile = xrayProfile,
                settings = settings.copy(mtu = safeMtu),
                protectSocket = { socket -> safeProtectSocket(socket) },
                protectDatagram = { datagramSocket -> safeProtectDatagram(datagramSocket) },
                onTraffic = { sent, received ->
                    if (sent > 0) serviceTxBytes.addAndGet(sent)
                    if (received > 0) serviceRxBytes.addAndGet(received)
                    activeEngine.recordTraffic(sent, received)
                },
                onFatalTunnelFailure = { cause ->
                    XrayLogManager.e("VPN", "Fatal TUN failure: ${cause.message}", cause)
                    serviceScope.launch {
                        connectionMutex.withLock {
                            updateState(_vpnState.value.copy(
                                status = ConnectionStatus.FAILED,
                                errorMessage = "TUN packet loop terminated: ${cause.message}"
                            ))
                            disconnectResources()
                            if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                            if (!protectionRequested) stopSelf()
                        }
                    }
                },
                onTunnelError = { reason ->
                    if (reason.contains("socket protection failed", ignoreCase = true)) {
                        if (protectionFailureHandled.compareAndSet(false, true)) {
                            serviceScope.launch {
                                connectionMutex.withLock {
                                    XrayLogManager.e("VPN", "Android rejected upstream socket protection. Closing VPN instead of switching servers.")
                                    updateState(_vpnState.value.copy(
                                        status = ConnectionStatus.FAILED,
                                        errorMessage = "Android rejected upstream socket protection. Re-enable VPN permission and reconnect."
                                    ))
                                    disconnectResources()
                                    if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
                                    if (!protectionRequested) stopSelf()
                                }
                            }
                        }
                    } else {
                        failoverManager?.reportTunnelError(reason)
                    }
                }
            )
            tunnelManager?.start()
            XrayLogManager.i("VPN", "[DIAGNOSTICS] 8. ${if (activeEngine is NativeTunVpnEngine) "Native TUN loop started" else "TUN packet loop started"}.")

            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                disconnectResources()
                return true
            }

            XrayLogManager.i("VPN", "[DIAGNOSTICS] 9. Upstream socket protection probe passed.")
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun verifyConnection(): Boolean {

            // 10. Only real traffic through the tunnel makes the connection CONNECTED. Until a request
            // goes through, the state says the tunnel is up but unverified.
            startTime = System.currentTimeMillis()
            mutateState {
                if (it.attemptId == attemptId) it.copy(status = ConnectionStatus.VERIFYING, vpnIp = interfaceIp, errorMessage = null,
                    revived = activeRecovery != null) else it
            }
            showForegroundNotification("Verifying traffic through ${profile.name}...")
            val verificationGeneration = _vpnState.value.networkGeneration
            // 2026-12-07 Iranian-link test: WebTunnel and Aether over Lantern showed "Finding a path…" for ~10 s while
            // other apps' traffic already flowed through the TUN. The engine-port check and the TUN meter now race:
            // traffic both ways through the TUN (TunForwarded VERIFIED, settled) proves the path at once.
            val meterAtStart = com.example.vpn.verify.TunPathStatus.meter?.takeIf { !it.isClosed }?.snapshot()
            var provedByDeviceTraffic = false
            var result = kotlinx.coroutines.coroutineScope {
                val probe = async { verifyTraffic() }
                var early: Pair<Long?, com.example.vpn.diagnostics.FailureStage?>? = null
                while (meterAtStart != null && probe.isActive) {
                    delay(TUN_EARLY_POLL_MS)
                    if (!probe.isActive) break
                    val window = com.example.vpn.verify.TunPathStatus.meter?.takeIf { !it.isClosed }?.snapshot()?.minus(meterAtStart) ?: break
                    if (com.example.vpn.verify.TunForwarded.verdict(window) == com.example.vpn.verify.TunForwarded.State.VERIFIED &&
                        com.example.vpn.verify.TunForwarded.verifiedSettled(window)) {
                        XrayLogManager.i("VPN", "Other apps' traffic already flows both ways through the engine " +
                            "(${com.example.vpn.verify.TunForwarded.describe(window)}): verified on device traffic before the engine-port check finished.")
                        early = (System.currentTimeMillis() - startTime) to null
                        provedByDeviceTraffic = true
                        probe.cancel()
                        break
                    }
                }
                early ?: probe.await()
            }
            // "رفع تحریم سریع": the exit must also be clean for ChatGPT / Claude (not Iran, not WARP, not a refused country).
            antiSanction?.let { started -> if (result.first != null) result = antiSanctionCheck(started, result) }
            // An engine chain whose small request passed through its port must also carry a short download there
            // (Shir o Khorshid over Lantern was CONNECTED on one request, then carried nothing: ChainBulkCheck).
            val endpointNow = engineEndpoint
            if (endpointNow != null && com.example.vpn.verify.ChainBulkCheck.applies(
                    chain = com.example.vpn.sidecar.ChainRunner.readChain(requestedProfile) != null, enginePort = true,
                    passed = result.first != null, provedByDeviceTraffic = provedByDeviceTraffic)) {
                showForegroundNotification("Checking a download through ${profile.name}...")
                val reads = withTimeoutOrNull(com.example.vpn.verify.ChainBulkCheck.BUDGET_MS) {
                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                        com.example.vpn.verify.ChainBulkCheck.run(com.example.vpn.verify.RouteDialers.engine(endpointNow))
                    }
                } ?: listOf(com.example.vpn.smart.BulkGate.Read.Cut(0, com.example.vpn.verify.ChainBulkCheck.BUDGET_MS, true,
                    com.example.vpn.verify.ChainBulkCheck.BUDGET_MS))
                if (!com.example.vpn.verify.ChainBulkCheck.carried(reads)) {
                    XrayLogManager.w("VPN", "The chain answered one small request but carried no download " +
                        "(${com.example.vpn.verify.ChainBulkCheck.describe(reads)}): not CONNECTED until traffic moves.")
                    result = null to com.example.vpn.diagnostics.FailureStage.TIMEOUT
                }
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (_vpnState.value.attemptId != attemptId) {
                // Build 175: this return was silent, so a verified session that never became CONNECTED left no trace.
                XrayLogManager.w("VPN", "[DIAGNOSTICS] 10. Verification result (${if (result.first != null) "passed" else "failed"}) " +
                    "not applied: another attempt owns the connection state now.")
                return true
            }
            currentNetwork = _vpnState.value.networkGeneration == verificationGeneration &&
                result.second != com.example.vpn.diagnostics.FailureStage.NETWORK_CHANGED
            check = if (currentNetwork) result else null to com.example.vpn.diagnostics.FailureStage.NETWORK_CHANGED
            if (currentNetwork && personalEch != null) runCatching {
                com.example.vpn.smartsni.PersonalEch.onResult(com.example.vpn.connections.BuiltinMethodMemory.network(), personalEch!!,
                    verified = check.first != null) { XrayLogManager.i("SMART", it) }
            }
            // Build 181 Phase 7: the user's Cloudflare relay: count the connection (quota estimate) and drop a clean edge
            // that did not carry traffic here, so the next connect rescans.
            if (currentNetwork && com.example.vpn.connections.CloudflareRelayRuntime.handles(profile)) runCatching {
                com.example.vpn.connections.CloudflareRelayRuntime.onResult(com.example.vpn.connections.BuiltinMethodMemory.network(),
                    profile, verified = check.first != null) { XrayLogManager.i("SMART", it) }
            }
            if (currentNetwork && check.first == null) runCatching { onDnsTunnelFailed(profile) }
            if (currentNetwork && echDecision != null) runCatching {
                // A failure with ECH may be a rejected (rotated) key: refreshed and retried once by the next attempt, else plain TLS here.
                com.example.vpn.smartsni.SmartEch.onResult(com.example.vpn.connections.BuiltinMethodMemory.network(), echDecision!!,
                    verified = check.first != null) { XrayLogManager.i("SMART", it) }
            }
            val measurement = if (engineEndpoint == null) com.example.vpn.connectivity.MeasurementType.TUNNEL_TRAFFIC
                else com.example.vpn.connectivity.MeasurementType.ENGINE_REQUEST
            if (currentNetwork) {
                val measuredProfile = if (engineEndpoint != null && check.first != null) requestedProfile else profile
                book.recordPath(com.example.vpn.connectivity.EvidenceSource.SMART_CONNECT, measurement,
                    com.example.vpn.connectivity.PathRef.of(measuredProfile),
                    com.example.vpn.stealth.ConnectionKind.of(measuredProfile), check.first != null,
                    check.first, check.second?.name)
            }
            // Bulk gate (build 151): on a metered network or one with a ~16 KB freeze on record, a Smart pick must also
            // carry a short bulk download before it counts as verified. One that stops inside the freeze window is marked
            // frozen here and the search goes on without it (at most BulkGate.MAX_CANDIDATES per Connect, ≤ 6 s each).
            if (check.first != null && currentNetwork && engineEndpoint == null && raced && raceFirst && !force && !exact &&
                activeRecovery == null && !com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile)) {
                val freezes = networkMemory.freezes
                val gated = com.example.vpn.smart.BulkGate.gatedSoFar(exclude)
                val gateNow = System.currentTimeMillis()
                val meteredHere = _environment.value?.signals?.contains(com.example.vpn.smart.NetworkEnvironment.Signal.METERED) == true ||
                    com.example.vpn.connections.AetherBackgroundRelay.metered(measuredMetered = runCatching {
                        com.example.vpn.connections.ConnectionEngineRunner.linkHints(com.example.vpn.smart.NetworkEnvironment.freshEvidence(
                            com.example.vpn.smart.NetworkCapabilityDetector.last, routeNetwork, gateNow)).metered
                    }.getOrDefault(false), activeMetered = false, networkKey = network)
                val recentlyGood = freezes.good(network, requestedProfile.id)
                    ?.let { gateNow - it.at in 0 until com.example.vpn.smart.BulkGate.RECENT_GOOD_MS } == true
                if (com.example.vpn.smart.BulkGate.applies(smartPick = true, tunPath = !appOutsideVpn, metered = meteredHere,
                        freezeHistory = freezes.frozen(network).isNotEmpty(), recentlyGood = recentlyGood, gatedSoFar = gated)) {
                    showForegroundNotification("Checking a bulk download through ${profile.name}...")
                    // Issue #463: an unreachable reference moves the gate to the next one (httpbin.org, then Cloudflare)
                    // instead of leaving the server ungated; 0 B through a reached reference fails the gate.
                    val read = withTimeoutOrNull(com.example.vpn.smart.BulkGate.BUDGET_MS * 2 + 500L) {
                        kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                            com.example.vpn.smart.BulkGate.decisive(
                                com.example.vpn.verify.TrafficCheck(com.example.vpn.verify.RouteDialers.vpn(this@RayVpnService),
                                    stepTimeoutMs = com.example.vpn.smart.BulkGate.STEP_MS).gateDownloads())
                        }
                    } ?: com.example.vpn.smart.BulkGate.Read.NotTested("gate time limit")
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (_vpnState.value.attemptId != attemptId) return true
                    val verdict = com.example.vpn.smart.BulkGate.verdict(read)
                    val safe = com.example.core.SecretRedactor.redact(requestedProfile.name)
                    com.example.vpn.diagnostics.events.EventLog.event("smart.bulk_gate", attributes = mapOf(
                        "result" to verdict.name.lowercase(), "detail" to com.example.vpn.smart.BulkGate.describe(read),
                        "candidate" to (gated + 1).toString(),
                        "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(requestedProfile.id) ?: "none")))
                    XrayLogManager.i("SMART", "Bulk gate ${verdict.name.lowercase()} for $safe: ${com.example.vpn.smart.BulkGate.describe(read)}.")
                    if (verdict == com.example.vpn.smart.BulkGate.Verdict.FROZEN) {
                        freezes.recordFrozen(network, requestedProfile.id)
                        networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(profile))
                        XrayLogManager.w("SMART", "$safe passed one small request but its download stopped at about 16 KB: " +
                            "marked frozen on this network; searching again without it (and its /16).")
                        showForegroundNotification("Server froze at 16 KB; trying another...")
                        disconnectResources()
                        connectLocked(userProfile, smart = smart, exclude = exclude + com.example.vpn.smart.BulkGate.marker(gated + 1))
                        return true
                    }
                    if (verdict == com.example.vpn.smart.BulkGate.Verdict.FAILED) {
                        networkMemory.recordFailure(network, com.example.vpn.stealth.ConnectionKind.of(profile))
                        com.example.vpn.autopilot.ChurnGuard.shared.recordFailure(requestedProfile.id)
                        XrayLogManager.w("SMART", "$safe passed one small request but moved 0 B of a bulk download: not verified; " +
                            "searching again without it.")
                        showForegroundNotification("Server carried no download; trying another...")
                        disconnectResources()
                        connectLocked(userProfile, smart = smart, exclude = exclude + requestedProfile.id +
                            com.example.vpn.smart.BulkGate.marker(gated + 1))
                        return true
                    }
                }
            }
            // 2026-11-25: Smart Connect called Serverless Direct working because www.gstatic.com answered, while
            // YouTube and Instagram failed TLS and Telegram timed out for 8 minutes. An automatic pick, and any path that
            // exits at the ISP's own address, must also reach a filtered site before it counts (FilteredSiteProbe).
            filteredBlocked = false
            if (check.first != null && currentNetwork && com.example.vpn.verify.FilteredSiteProbe.required(smart = raceFirst,
                    exact = exact, ispExit = com.example.vpn.sidecar.ServerlessSidecar.handles(requestedProfile))) {
                val stageEngine = com.example.vpn.diagnostics.EngineStages.engineOf(requestedProfile)
                val probeDialer = engineEndpoint?.let { com.example.vpn.verify.RouteDialers.engine(it) }
                    ?: com.example.vpn.verify.RouteDialers.vpn(this@RayVpnService)
                showForegroundNotification("Checking filtered sites through ${profile.name}...")
                com.example.vpn.diagnostics.EngineStages.record(stageEngine, "checking filtered sites")
                val filtered = withTimeoutOrNull(FILTERED_PROBE_LIMIT_MS) {
                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) { com.example.vpn.verify.FilteredSiteProbe.probe(probeDialer) }
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (_vpnState.value.attemptId != attemptId) return true
                runCatching {
                    com.example.vpn.diagnostics.events.EventLog.event("smart.filtered_probe", attributes = mapOf(
                        "result" to (filtered?.verdict?.name?.lowercase() ?: "blocked"),
                        "detail" to (filtered?.detail ?: "time limit"),
                        "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(requestedProfile.id) ?: "none")))
                }
                if (filtered?.passed == true) {
                    com.example.vpn.diagnostics.EngineStages.record(stageEngine, "filtered sites reachable", filtered.detail)
                } else if (filtered?.anyReachable == true) {
                    // Some filtered sites answer, others do not (build 176: YouTube yes, Telegram Web no through Serverless
                    // Direct): reported as partial, never as reachable. The path stays: it does carry filtered traffic.
                    com.example.vpn.diagnostics.EngineStages.record(stageEngine, "filtered sites partly reachable",
                        filtered.detail, error = true)
                    mutateState { if (it.attemptId == attemptId) it.copy(filteredPartialAttempt = attemptId) else it }
                    XrayLogManager.w("SMART", "Filtered sites partly reachable through " +
                        "${com.example.core.SecretRedactor.redact(requestedProfile.name)}: ${filtered.detail}.")
                } else {
                    filteredBlocked = true
                    com.example.vpn.diagnostics.EngineStages.record(stageEngine, "filtered sites blocked",
                        filtered?.detail ?: "no answer within ${FILTERED_PROBE_LIMIT_MS / 1000}s", error = true)
                    // Never the remembered "verified here" path again while filtered sites fail through it.
                    runCatching { networkMemory.winners.forget(routeNetwork, requestedProfile.id) }
                    if (raceFirst && !exact) {
                        val next = filteredFallback(routeNetwork, exclude + requestedProfile.id + userProfile.id)
                        if (next != null) {
                            val safe = com.example.core.SecretRedactor.redact(requestedProfile.name)
                            XrayLogManager.w("SMART", "$safe carries plain sites but not filtered ones " +
                                "(${filtered?.detail ?: "time limit"}); trying ${com.example.core.SecretRedactor.redact(next.name)}.")
                            showForegroundNotification("Filtered sites fail through ${profile.name}; trying ${next.name}...")
                            disconnectResources()
                            connectLocked(next, smart = true, exclude = exclude + requestedProfile.id + userProfile.id)
                            return true
                        }
                        XrayLogManager.w("SMART", "Filtered sites fail through this path and no other path is left to try; keeping it.")
                    }
                }
            }
            if (check.first != null) ladder.advance(com.example.vpn.connectivity.RecoveryStage.CONNECTED_VERIFIED)
            else if (currentNetwork) activeMtuKey?.let { com.example.vpn.lab.MtuIntelligence.cache.failed(it); activeMtuKey = null }
            // Local proxy checks only exercise the sidecar chain. TUN checks exercise the forwarding core.
            val sidecarIds = engineChain?.hops?.map { it.engineId } ?: listOfNotNull(sidecarEngine?.id)
            val pathEngines = if (engineEndpoint == null) listOf(engineId) + sidecarIds else sidecarIds
            if (currentNetwork) runCatching {
                val path = com.example.vpn.diagnostics.EngineStages.engineOf(requestedProfile)
                if (check.first != null) com.example.vpn.engine.registry.EngineLedger.shared.pathVerified(path, routeNetwork)
            }
            if (currentNetwork) pathEngines.forEach { id ->
                val ledger = com.example.vpn.engine.registry.EngineLedger.shared
                if (check.first != null) ledger.verified(id, routeNetwork)
                // A chain failure does not identify which engine failed.
                else if (pathEngines.size == 1) ledger.failed(id, routeNetwork, check.second?.name)
            }
            mutateState {
                com.example.data.model.ConnectionVerification.afterCheck(it, attemptId, check.first != null, check.first, System.currentTimeMillis(), check.second, path =
                    if (engineEndpoint == null) com.example.vpn.verify.ProbePath.TUN else com.example.vpn.verify.ProbePath.ENGINE_PROXY)
            }
            return false
        }

        /** A step of the run; true when the run ends here (it already set the state). */
        private suspend fun finishConnected(): Boolean {
            if (_vpnState.value.isConnected) {
                showConnectedNotification()
                val checkedPath = if (engineEndpoint != null) "engine local proxy" else "Android VPN interface"
                XrayLogManager.i("VPN", "[DIAGNOSTICS] 10. Traffic verified through $checkedPath (${check.first} ms). Final state: CONNECTED.")
                val verifiedAt = System.currentTimeMillis()
                val connectMs = ConnectTiming.elapsed(userConnectAt, connectStartedAt, verifiedAt)
                userConnectAt = 0L
                com.example.vpn.diagnostics.ConnectionMetrics.recordConnectTime(connectMs)
                XrayLogManager.i("VPN", ConnectTiming.describe(connectMs, verifiedAt - connectStartedAt))
                onTrafficVerified(requestedProfile, check.first)
                recordNetworkAwareSuccess(verifiedAt - connectStartedAt, check.first)
                // A pinned restart that brings traffic back ends its notice (PinnedRecovery).
                if (pinnedRestartNote != null) {
                    pinnedRestartNote = null
                    mutateState { if (it.attemptId == attemptId) it.copy(pinnedRestartOf = null, suggestedProfileId = null,
                        suggestedProfileName = null) else it }
                }
                // Psiphon over Lantern carried traffic here: it goes first on this network next time; direct Psiphon
                // carrying traffic clears that (PsiphonChainMemory). Only verified traffic counts, not a started engine.
                if (currentNetwork) runCatching {
                    if (requestedProfile.id == com.example.vpn.connections.PsiphonChainMemory.chainProfile().id)
                        com.example.vpn.connections.PsiphonChainMemory.recordChainVerified(routeNetwork)
                    else if (com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile))
                        com.example.vpn.connections.PsiphonChainMemory.clear(routeNetwork)
                }
                // A fallback for automatic Aether on this network when Cloudflare is filtered (VerifiedWinnerBook).
                if (!com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile) && !filteredBlocked &&
                    !com.example.vpn.antisanction.AntiSanctionChain.handles(requestedProfile)) runCatching {
                    networkMemory.winners.recordVerified(routeNetwork, requestedProfile.id,
                        com.example.core.SecretRedactor.redact(requestedProfile.name))
                }
                activeRoute = recordRoute(routeNetwork, requestedProfile, profile, chosenVariant, check.first ?: 0L)
                // "Connected via": the variant that carried the verified traffic (#357 keeps the same key per network).
                runCatching {
                    val hops = engineChain?.hops?.map { com.example.vpn.sidecar.EngineChain.titleOf(it.engineId) }.orEmpty()
                    val key = chosenVariant
                    val via = com.example.vpn.smart.ConnectedVia.describe(com.example.vpn.smart.ConnectedVia.Input(
                        variantKey = key,
                        variantLabel = key?.let { k -> runCatching { com.example.vpn.stealth.StealthVariants.find(requestedProfile, k)?.label }.getOrNull() },
                        chainHops = hops, recovered = activeRecovery != null,
                        engineRoute = routeLabel, engine = com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile),
                        engineTitle = sidecarEngine?.let { com.example.vpn.sidecar.EngineChain.titleOf(it.id) }))
                    val kind = when {
                        hops.size > 1 -> "chain"
                        key == null && activeRecovery != null -> "revived"
                        else -> com.example.vpn.smart.ConnectedVia.kindOf(key)
                    }
                    mutateState { if (it.attemptId == attemptId) it.copy(connectedVia = via, connectedViaKind = kind) else it }
                    XrayLogManager.i("VPN", "Connected via: $via ($kind).")
                }
                retryAetherRelayInBackground(requestedProfile, routeNetwork, attemptId)
                if (com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile) &&
                    com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) == routeNetwork) {
                    com.example.vpn.smart.EngineRouteHints.record(this@RayVpnService, routeNetwork, requestedProfile)
                }
                launchTrafficCheck(check.first)
                launchVideoPathProbe(requestedProfile)
            } else {
                val stage = check.second ?: com.example.vpn.diagnostics.FailureStage.UNKNOWN
                showForegroundNotification("Tunnel up, no traffic yet (${stage.name})")
                com.example.vpn.diagnostics.EngineStages.record(com.example.vpn.diagnostics.EngineStages.engineOf(requestedProfile),
                    "traffic check failed", stage.name, error = true)
                XrayLogManager.w("VPN", "[DIAGNOSTICS] 10. Tunnel started but no request went through it (${stage.name}). " +
                    "State: TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED; checks continue and failover may switch servers.")
                if (currentNetwork) recordFreeOutcome(requestedProfile, success = false, rttMs = null, stage = stage)
                // Build 173: direct Psiphon "started" yet carried nothing (SOCKS reply 1 for minutes) while the chain over
                // Lantern worked: remembered like a failed start, so the next automatic connect here uses the chain.
                if (currentNetwork && com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile))
                    com.example.vpn.connections.PsiphonChainMemory.recordDirectFailure(routeNetwork)
                // Build 179 device test (N1): the user's own pick never sits in "tunnel up, no traffic" holding the phone's
                // traffic behind a failover watchdog. One restart of the same engine within the pick's own deadline, or
                // the pick fails now (and, Daily with the Kill Switch off, releases the block).
                val pickStartedAt = userConnectAt
                val manualBudget = runCatching { ConnectDeadline.budgetMs(requestedProfile, manual = true) }.getOrDefault(ConnectDeadline.ENGINE_MS)
                val decision = ManualCheckFailure.decide(manual = exactSession,
                    // Build 183: the Cloudflare relay pick also fails within its deadline instead of "tunnel up, no traffic yet".
                    engineProfile = com.example.vpn.sidecar.Sidecars.isEngineProfile(requestedProfile) ||
                        com.example.vpn.connections.CloudflareRelayRuntime.handles(requestedProfile),
                    neverVerified = pickStartedAt != 0L, retriesSoFar = manualSameEngineRetries,
                    elapsedMs = System.currentTimeMillis() - pickStartedAt, budgetMs = manualBudget)
                val pickName = com.example.core.SecretRedactor.redact(requestedProfile.name)
                val stageEngine = com.example.vpn.diagnostics.EngineStages.engineOf(requestedProfile)
                if (decision == ManualCheckFailure.Decision.RETRY_SAME_ENGINE) {
                    manualSameEngineRetries++
                    val left = (manualBudget - (System.currentTimeMillis() - pickStartedAt)) / 1000
                    XrayLogManager.w("VPN", "$pickName: the traffic check failed (${stage.name}); restarting the same engine " +
                        "once within the ${left}s left of your pick's deadline. No other connection is started.")
                    com.example.vpn.diagnostics.EngineStages.record(stageEngine, "restarting same engine",
                        "traffic check failed (${stage.name}); ${left}s left")
                    psiphonRegionInUse?.takeIf { it.third == requestedProfile.id && it.first == routeNetwork }?.let { (net, region, _) ->
                        runCatching { networkMemory.psiphonRegions.recordFailure(net, region) }
                        psiphonAvoid = net to setOf(region)
                    }
                    showForegroundNotification("$pickName carried no traffic; restarting it…")
                    disconnectResources()
                    connectLocked(userProfile, smart = false, exclude = exclude)
                    return true
                }
                if (decision == ManualCheckFailure.Decision.FAIL_NOW) {
                    val seconds = (System.currentTimeMillis() - pickStartedAt) / 1000
                    val message = (if (com.example.vpn.connections.CloudflareRelayRuntime.handles(requestedProfile))
                        com.example.vpn.connections.CloudflareRelayRuntime.failureMessage(stage.name, seconds,
                            lanternPick = com.example.vpn.connections.CloudflareSplit.isSplitPick(requestedProfile.id))
                        else ManualCheckFailure.message(pickName, stage.name, seconds, retried = manualSameEngineRetries > 0)) +
                        failureNotice(afterFailedConnect()).let { if (it.isBlank()) "" else " $it" }
                    XrayLogManager.e("VPN", "$pickName: no traffic after the check; your pick ends now (${seconds}s).")
                    disconnectResources()
                    updateState(_vpnState.value.copy(status = ConnectionStatus.FAILED, errorMessage = message, failureStage = stage))
                    endFailedSession("Traffic blocked: connection failed")
                    return true
                }
                // Build 200 Iran rig: Tor WebTunnel passed the recovery throughput test, then the app's own traffic check
                // timed out ("No traffic yet") and the session waited ~80 s for the failover watchdog's three checks. A path
                // the recovery search just found that fails this check counts as failed at once: the search goes on
                // without it (the saved servers already failed in this run, so they are not searched again).
                if (com.example.vpn.smart.IranFastPath.dropRecoveryPathNow(exact = exactSession, foundByRecovery = foundByRecovery,
                        retriesSoFar = recoveryCheckRetries)) {
                    recoveryCheckRetries++
                    XrayLogManager.w("SMART", "$pickName came from the recovery search but carried no traffic in the app's own " +
                        "check (${stage.name}); it counts as failed now and Smart Connect goes on without it.")
                    com.example.vpn.diagnostics.EngineStages.record(stageEngine, "dropped after failed check",
                        "recovery path carried no traffic (${stage.name}); search continues")
                    showForegroundNotification("$pickName carried no traffic; trying the next method...")
                    disconnectResources()
                    connectLocked(userProfile, smart = true, exclude = exclude + requestedProfile.id + XRAY_EXHAUSTED_MARKER)
                    return true
                }
            }

            // Refresh due subscriptions through the new tunnel: their addresses may be blocked outside it.
            serviceScope.launch {
                kotlinx.coroutines.delay(SUBSCRIPTION_REFRESH_DELAY_MS)
                if (_vpnState.value.status != ConnectionStatus.CONNECTED || _vpnState.value.attemptId != attemptId) return@launch
                runCatching { com.example.RayApplication.instance.subscriptionManager.refreshDue() }
                    .onSuccess { results ->
                        val restored = results.filter { it.isSuccess }.sumOf { it.addedCount }
                        if (results.isNotEmpty()) XrayLogManager.i("SUBSCRIPTION", "Refreshed ${results.count { it.isSuccess }} of ${results.size} due subscriptions through the tunnel; $restored new servers.")
                    }
                    .onFailure { XrayLogManager.w("SUBSCRIPTION", "Refresh after connect failed: ${it.message}") }
            }

            if (policy.mode == com.example.data.model.OperationalMode.GOD_MODE) {
                XrayLogManager.i("GOD_MODE", "Everything through the proxy, IPv6 blocked, server names over DNS-over-HTTPS only, " +
                    "every server tested, failover on; traffic stays blocked when nothing works.")
            }

            // Start Failover Manager & Watchdogs
            failoverManager?.stopMonitoring()
            failoverManager = com.example.vpn.smart.FailoverManager(
                serverRepository = serverRepository,
                protectSocket = { socket -> safeProtectSocket(socket) },
                tunnelProbe = { routeLatency() },
                // Only the native core's own sockets carry the tunnel's data; other engines are always checked.
                passive = if (activeEngine is NativeTunVpnEngine) com.example.vpn.smart.PassiveHealth() else null,
                staysOnSelected = { exactSession },
                pinnedBy = { ConnectOrigin.pinnedBy(powerButtonSession) },
                savedProfile = { requestedProfile },
                frozenOn = { net -> networkMemory.freezes.frozen(net) },
                onRestartPinned = { _, reason, restartNo -> restartPinned(requestedProfile, reason, restartNo) },
                engineFallback = engineFallback@{ degraded ->
                    if (exactSession || !com.example.vpn.connections.PsiphonChainMemory.isDirect(degraded)) return@engineFallback null
                    val net = ledgerNetwork()
                    // Direct Psiphon carried nothing at runtime here: remembered, and Shir o Khorshid (unless the chain is
                    // the path verified here) or the chain over Lantern goes next (PsiphonFallbackLadder).
                    com.example.vpn.connections.PsiphonChainMemory.recordDirectFailure(net)
                    val chain = com.example.vpn.connections.PsiphonChainMemory.chainProfile()
                    val sok = shirokhorshidFallbackProfile()
                    when (com.example.vpn.connections.PsiphonFallbackLadder.next(failedDirect = true, failedShirokhorshidFallback = false,
                        allowed = com.example.vpn.connections.PsiphonChainMemory.mayUseChain(direct = true, smart = smart,
                            autoFailover = settings.autoFailoverEnabled, fallback = settings.powerButtonFallback,
                            exact = false, exitLocked = policy.lockExit, force = false, chainAlreadyTried = false, chainAvailable = true),
                        shirokhorshidAvailable = sok != null, shirokhorshidTried = false,
                        chainAvailable = com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(chain) == null, chainTried = false,
                        chainVerifiedHere = com.example.vpn.connections.PsiphonChainMemory.chainVerifiedAt(net) != null)) {
                        com.example.vpn.connections.PsiphonFallbackLadder.Step.SHIROKHORSHID -> sok
                        com.example.vpn.connections.PsiphonFallbackLadder.Step.CHAIN ->
                            com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService, chain.id) ?: chain
                        null -> null
                    }
                },
                // Issue #463: single-hop watchdog requests are capped so a dead path is left in under 15 s.
                probeCapMs = { com.example.vpn.smart.WatchPolicy.probeCapMs(probeStepMs()) },
                udpFiltered = { com.example.vpn.netaware.NetworkAware.udpFiltered(com.example.vpn.netaware.NetworkAware.key(this@RayVpnService)) },
                onDeclaredDead = { dead -> recordMidSessionDeath(dead) },
                // Issue #463: strikes per attempt, the grace after the verified connect, and the adaptive cap's link rate.
                attemptId = { _vpnState.value.attemptId },
                verifiedAt = { _vpnState.value.verifiedAt },
                linkBytesPerSecond = { linkRate?.takeIf { it.first == _vpnState.value.attemptId }?.second },
                onTriggerSwitch = onTriggerSwitch@{ newProfile, reason, excluded ->
                    if (exactSession) {
                        // Failover checks staysOnSelected first; this only catches a switch already under way.
                        return@onTriggerSwitch
                    }
                    // A recovered path that stopped carrying traffic counts towards its rollback.
                    activeRecovery?.let { com.example.RayApplication.instance.bpbRecovery.recordOutcome(it, success = false) }
                    activeRoute?.let { (net, id) -> networkMemory.routes.recordFailure(net, id) }
                    activeRoute = null
                    activeRecovery = null
                    // Scanner v2 automatic mode: a CDN-fronted config that stalled asks for a clean-IP recheck on this
                    // network (the upkeep's own freshness and budget rules decide whether it runs now).
                    if (com.example.vpn.smartsni.SmartSniSettings.autoCleanIp &&
                        runCatching { com.example.vpn.cleanip.CdnEdgeScanner.fronted(requestedProfile) }.getOrDefault(false)) runCatching {
                        com.example.vpn.automation.AutomationScheduler.trigger(this@RayVpnService,
                            com.example.vpn.automation.AutomationTrigger.CONNECT_FAILED, setOf(com.example.vpn.automation.AutomationTask.CLEAN_IP_SCAN))
                    }
                    val degraded = requestedProfile.id
                    // The kind that just stopped carrying traffic goes last in the race.
                    networkMemory.recordFailure(
                        com.example.vpn.smart.NetworkKey.current(this@RayVpnService),
                        com.example.vpn.stealth.ConnectionKind.of(profile)
                    )
                    val ticket = lifecycle.current()
                    if (!lifecycle.tryBeginSwitch()) {
                        XrayLogManager.i("FAILOVER", "A switch is already pending; this one is ignored ($reason).")
                    } else {
                        mutateState { com.example.data.model.ConnectionVerification.onSwitching(it) }
                        failoverStarted = true
                        com.example.vpn.diagnostics.ConnectionMetrics.failoverSwitches.incrementAndGet()
                        // Through connectJob, so a Connect or Disconnect cancels it, and with the intent it began in,
                        // so it never brings the tunnel back after the user disconnected.
                        connectJob = serviceScope.launch(AttemptTicket(ticket)) {
                            try {
                                XrayLogManager.w("FAILOVER", "Executing auto-failover, " +
                                    "'${com.example.core.SecretRedactor.redact(newProfile.name)}' first: $reason")
                                // Issue #463, make-before-break: the replacement is verified while the old tunnel still
                                // stands; only then is the tunnel rebuilt on it. Without a verified one, the saved servers are
                                // raced after the teardown as before.
                                failoverMakeBeforeBreak(newProfile, excluded + degraded, ticket)
                            } finally {
                                lifecycle.endSwitch()
                            }
                        }
                    }
                }
            ).apply {
                startMonitoring(profile, settings)
            }
            startAutopilot()

            startDurationAndPingWatchers(profile, startTime)

            return false
        }

        /** The run threw: decide what follows (a recovery, a fallback, or the failed state). */
        private suspend fun onRunFailed(e: Exception) {
            // An engine stopped by Stop/Disconnect fails its start; that is the cancel, not a connection failure.
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                disconnectResources()
                throw CancellationException("Connect attempt stopped")
            }
            // Issue #463 (build 222): a DNS tunnel is one rescue rung; its failure continues the ladder, never ends the Connect.
            val dnsttEngines = listOfNotNull(com.example.vpn.sidecar.Sidecars.forProfile(requestedProfile)?.id)
            val dnsttConfigured = runCatching { settingsRepository.getSettings() }.getOrNull()
            if (com.example.vpn.autopilot.RescueLadder.continuesAfterFailure(dnsttEngines, exact = exactSession,
                    autoFailover = dnsttConfigured?.autoFailoverEnabled == true,
                    alreadyContinued = com.example.vpn.autopilot.RescueLadder.DNSTT_FAILED_MARKER in exclude)) {
                XrayLogManager.w("VPN", "DNS tunnel ${com.example.core.SecretRedactor.redact(requestedProfile.name)} failed " +
                    "(${com.example.core.SecretRedactor.redact(e.message.orEmpty()).take(160)}); it is one rescue candidate, the " +
                    "rescue ladder continues.")
                com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "DNS tunnel failed; continuing the rescue ladder")
                runCatching { onDnsTunnelFailed(requestedProfile) }
                showForegroundNotification("DNS tunnel failed; trying the next rescue method...")
                disconnectResources()
                connectLocked(userProfile, smart = true, exclude = exclude + requestedProfile.id +
                    com.example.vpn.autopilot.RescueLadder.DNSTT_FAILED_MARKER)
                return
            }
            XrayLogManager.e("VPN", "Fatal error establishing VPN connection: ${e.message}", e)
            val failedNetwork = runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }.getOrNull()
            // The user's own Aether pick failed (no silent switch for it): offer the path verified on this network
            // with one tap instead (FAILED card, "Connect with ...").
            val suggestion = if (e is com.example.vpn.connections.ConnectionEngineRunner.NoVerifiedPath && failedNetwork != null &&
                com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile)) verifiedFallback(failedNetwork, exclude + requestedProfile.id)
                else null
            // The user's own direct Psiphon or Shir o Khorshid pick failed (build 173: silent after AvailableEgressRegions
            // while the chain over Lantern connected in 18 s; 2026-12-03: both direct picks failed on a filtered mobile
            // network while both chains connected): never switched silently, the same engine over Lantern is offered with
            // one tap instead (LanternChainOffer), also when the tunnel came up and then carried no traffic.
            val chainSuggestion = run {
                val sokOptions = if ((com.example.vpn.engine.ProfileExtras.read(requestedProfile).optString(com.example.vpn.sidecar.PsiphonSidecar.KEY_ENGINE) == com.example.vpn.sidecar.ShirokhorshidSidecar.ID))
                    runCatching { com.example.vpn.sidecar.ShirokhorshidSidecar.Options.read(requestedProfile) }.getOrNull() else null
                val chains = runCatching { mapOf(
                    com.example.vpn.connections.LanternChainOffer.Chain.PSIPHON_OVER_LANTERN to
                        com.example.vpn.connections.PsiphonChainMemory.chainProfile(),
                    com.example.vpn.connections.LanternChainOffer.Chain.SHIROKHORSHID_OVER_LANTERN to
                        com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod.SHIROKHORSHID_RADIANCE.profile())
                }.getOrDefault(emptyMap())
                com.example.vpn.connections.LanternChainOffer.offer(
                    exact = exactSession,
                    directPsiphon = com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile),
                    plainShirokhorshid = sokOptions != null,
                    personalPairing = sokOptions?.personalPairing?.isNotEmpty() == true,
                    otherOffer = suggestion != null,
                    chainAvailable = { c -> chains[c]?.let { com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null } == true },
                    chainTried = { c -> chains[c]?.id?.let { it in exclude } == true }
                )?.let { chains[it] }
            }
            // Build 174: the user's own Aether pick failed with nothing verified on this network to offer: Lantern, which
            // does not depend on Cloudflare's TLS, gets the one-tap "Connect with …" (never started by itself).
            val lanternOffer = if (suggestion == null && chainSuggestion == null && exactSession &&
                e is com.example.vpn.connections.ConnectionEngineRunner.NoVerifiedPath &&
                com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile)) runCatching {
                com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod.RADIANCE.let { m ->
                    m.profile().takeIf { com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null && it.id !in exclude }
                }
            }.getOrNull() else null
            pinnedRestartNote = null
            // V1.0.5: the one-tap offer is logged, so a device test can tell "not offered" from "offered but not seen".
            val offered = suggestion?.second?.label() ?: chainSuggestion?.name ?: lanternOffer?.name
            if (offered != null) {
                XrayLogManager.i("VPN", "Your pick failed; offering \"${com.example.core.SecretRedactor.redact(offered)}\" " +
                    "with one tap on Home (it starts only if you tap it).")
            } else if (exactSession && (com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile) ||
                    (com.example.vpn.engine.ProfileExtras.read(requestedProfile).optString(com.example.vpn.sidecar.PsiphonSidecar.KEY_ENGINE) == com.example.vpn.sidecar.ShirokhorshidSidecar.ID))) {
                XrayLogManager.i("VPN", "Direct Psiphon / Shir o Khorshid pick failed; its over-Lantern chain is not offered " +
                    "(unavailable in this build, a personal pairing, or already tried in this Connect).")
            }
            updateState(_vpnState.value.copy(
                status = ConnectionStatus.FAILED,
                // The hint in the text names the connection the one-tap button offers (2026-12-03: text said Aether over
                // Lantern, the button offered Psiphon over Lantern).
                errorMessage = com.example.vpn.connections.AetherOfferText.matchOffer(e.localizedMessage, offered)
                    ?: "Unknown connection failure",
                failureStage = if (e is EngineStartException) com.example.vpn.diagnostics.FailureStage.ENGINE_START_FAILED
                    else com.example.vpn.diagnostics.FailureStage.of(e),
                suggestedProfileId = suggestion?.first?.id ?: chainSuggestion?.id ?: lanternOffer?.id,
                suggestedProfileName = suggestion?.second?.label() ?: chainSuggestion?.name ?: lanternOffer?.name,
                pinnedRestartOf = null
            ))
            disconnectResources()
            // Aether's selected engine is only verified *after* startup. If every built-in
            // carrier failed, the earlier Smart Connect preflight may have had nothing to
            // probe. Continue once with saved-server discovery, subject to user policy.
            val configured = runCatching { settingsRepository.getSettings() }.getOrNull()
            if (e is com.example.vpn.connections.ConnectionEngineRunner.NoVerifiedPath && configured != null &&
                com.example.vpn.connections.ConnectionEngineRunner.mayRecoverAether(
                    aether = com.example.vpn.sidecar.AetherSidecar.handles(requestedProfile),
                    smart = smart, autoFailover = configured.autoFailoverEnabled,
                    exact = exactSession,
                    exitLocked = com.example.vpn.safety.OperatingModePolicy.of(configured.operationalMode).lockExit,
                    force = force, alreadyEscalated = exclude.isNotEmpty(),
                    fallback = configured.powerButtonFallback)) {
                // Build 171: a path verified on this same network minutes ago (best measured rate, then the most
                // recent) goes first, instead of a saved server that was never tested here or the recovery engines.
                if (suggestion != null) {
                    val (winnerProfile, winner) = suggestion
                    aetherRelayPending = if (e.relayDeferred) runCatching {
                        AetherRelayPending(requestedProfile, smart, failedNetwork!!, System.currentTimeMillis())
                    }.getOrNull() else null
                    com.example.vpn.diagnostics.events.EventLog.event("smart.verified_fallback", attributes = mapOf(
                        "from" to "aether", "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(winner.profileId) ?: "none"),
                        "rate.kbps" to (winner.bytesPerSecond?.div(1024)?.toString() ?: "unmeasured"),
                        "age.min" to ((System.currentTimeMillis() - winner.at) / 60_000).toString()))
                    XrayLogManager.w("SMART", "Aether carries no verified traffic here; using ${winner.label()}, verified on this " +
                        "network ${(System.currentTimeMillis() - winner.at) / 60_000} min ago.")
                    showForegroundNotification("Aether failed; using the connection verified on this network...")
                    mutateState { it.copy(suggestedProfileId = null, suggestedProfileName = null) }
                    connectLocked(winnerProfile, smart = true, exclude = exclude + requestedProfile.id)
                    return
                }
                val alternate = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                    .firstOrNull { it.id != requestedProfile.id && it.id !in exclude &&
                        !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) &&
                        com.example.vpn.subscription.SubscriptionPreset.autoSelectable(it) }
                if (alternate != null) {
                    // WARP data is blocked here and no saved server was verified on this network to carry it: once a
                    // saved server is verified and connected, WARP through it is retried in the background.
                    aetherRelayPending = if (e.relayDeferred) runCatching {
                        AetherRelayPending(requestedProfile, smart,
                            com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService), System.currentTimeMillis())
                    }.getOrNull() else null
                    XrayLogManager.w("SMART", "Aether carries no verified traffic; continuing Smart Connect on saved servers.")
                    showForegroundNotification("Aether failed; trying verified saved-server paths...")
                    connectLocked(alternate, smart = true, exclude = exclude + requestedProfile.id)
                    return
                }
                // No saved server to move to (a fresh install, or only WARP configured): run the recovery
                // engines (MASQUE, Psiphon, Tor bridges, chains) instead of stopping at Aether's failure.
                // The search starts from this same Aether profile already marked as failed, so PathGate never
                // restarts it blindly and the attempt ends cleanly if nothing carries a real request.
                XrayLogManager.w("SMART", "Aether carries no verified traffic and no saved server is available; trying recovery engines.")
                showForegroundNotification("Aether failed; trying recovery engines...")
                connectLocked(requestedProfile, smart = smart,
                    exclude = exclude + requestedProfile.id + ENGINE_FAILED_MARKER)
                return
            }
            // Direct Psiphon never brought a tunnel up here: try Shir o Khorshid (Conduit, CDN fronting), then Psiphon
            // chained over Lantern, before giving up (build 170: direct timed out twice while the chain
            // connected at once). PsiphonFallbackLadder decides; the chain goes straight next where it is verified.
            val shirokhorshidFallbackFailed = shirokhorshidStartFailed && PSIPHON_LADDER_MARKER in exclude
            if ((psiphonDirectStartFailed || shirokhorshidFallbackFailed) && configured != null) {
                val failedDirect = psiphonDirectStartFailed && com.example.vpn.connections.PsiphonChainMemory.isDirect(requestedProfile)
                psiphonDirectStartFailed = false
                shirokhorshidStartFailed = false
                val chain = com.example.vpn.connections.PsiphonChainMemory.chainProfile()
                val sok = shirokhorshidFallbackProfile()
                val step = com.example.vpn.connections.PsiphonFallbackLadder.next(
                    failedDirect = failedDirect, failedShirokhorshidFallback = shirokhorshidFallbackFailed,
                    allowed = com.example.vpn.connections.PsiphonChainMemory.mayUseChain(direct = true,
                        smart = smart, autoFailover = configured.autoFailoverEnabled,
                        fallback = configured.powerButtonFallback, exact = exactSession,
                        exitLocked = com.example.vpn.safety.OperatingModePolicy.of(configured.operationalMode).lockExit,
                        force = force, chainAlreadyTried = false, chainAvailable = true),
                    shirokhorshidAvailable = sok != null, shirokhorshidTried = sok == null || sok.id in exclude,
                    chainAvailable = com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(chain) == null,
                    chainTried = chain.id in exclude,
                    chainVerifiedHere = com.example.vpn.connections.PsiphonChainMemory.chainVerifiedAt(failedNetwork) != null)
                when (step) {
                    com.example.vpn.connections.PsiphonFallbackLadder.Step.SHIROKHORSHID -> {
                        com.example.vpn.diagnostics.events.EventLog.event("psiphon.chain_fallback", attributes = mapOf(
                            "reason" to "direct Psiphon start failed", "next" to "shir o khorshid"))
                        XrayLogManager.w("SMART", "Direct Psiphon did not start on this network; trying Shir o Khorshid (Conduit, CDN fronting).")
                        showForegroundNotification("Psiphon failed; trying Shir o Khorshid...")
                        connectLocked(requireNotNull(sok), smart = smart, exclude = exclude + requestedProfile.id + PSIPHON_LADDER_MARKER)
                        return
                    }
                    com.example.vpn.connections.PsiphonFallbackLadder.Step.CHAIN -> {
                        val what = if (failedDirect) "Direct Psiphon" else "Shir o Khorshid"
                        com.example.vpn.diagnostics.events.EventLog.event("psiphon.chain_fallback", attributes = mapOf(
                            "reason" to (if (failedDirect) "direct Psiphon start failed" else "shir o khorshid start failed"),
                            "next" to "psiphon over lantern"))
                        XrayLogManager.w("SMART", "$what did not start on this network; trying Psiphon over Lantern.")
                        showForegroundNotification("Psiphon failed; trying Psiphon over Lantern...")
                        connectLocked(chain, smart = smart, exclude = exclude + requestedProfile.id)
                        return
                    }
                    null -> Unit
                }
            }
            if (fallbackFromDirect(requestedProfile)) return
            endFailedSession("Traffic blocked: connection failed")
        }
    }


    /**
     * A Connect ended FAILED with nothing more to try. The user's own Connect in DAILY mode with the Kill Switch off
     * releases the traffic block so the phone is not left without internet (FailClosedPolicy.mayReleaseAfterFailedConnect);
     * otherwise the block stays and [blockedNotice] says so.
     */
    /**
     * What a Connect that fails now leaves behind (released, kept by the Kill Switch, kept by the mode or an automatic
     * start), the same rule [endFailedSession] applies. The failure text says which one happens (build 177, B2/B20).
     */
    private fun afterFailedConnect(): com.example.vpn.safety.FailClosedPolicy.AfterFailure {
        val settings = runCatching { settingsRepository.getSettings() }.getOrNull()
            ?: return if (protectionRequested) com.example.vpn.safety.FailClosedPolicy.AfterFailure.MODE_OR_AUTOMATIC
                else com.example.vpn.safety.FailClosedPolicy.AfterFailure.NO_BLOCK
        // Issue #463: a failover-started attempt, or a Connect verified earlier, is never released silently.
        if (unprotectedDecision(settings) == com.example.vpn.safety.UnprotectedWarning.Decision.WARN_AND_HOLD)
            return com.example.vpn.safety.FailClosedPolicy.AfterFailure.MODE_OR_AUTOMATIC
        return com.example.vpn.safety.FailClosedPolicy.afterFailedConnect(protectionRequested = protectionRequested,
            startedByUser = com.example.vpn.safety.UnprotectedWarning.startedByUser(userSession, failoverStarted),
            mode = settings.operationalMode, killSwitchEnabled = settings.killSwitchEnabled || antiSanctionSession)
    }

    private fun unprotectedDecision(settings: AppSettings): com.example.vpn.safety.UnprotectedWarning.Decision =
        com.example.vpn.safety.UnprotectedWarning.decide(protectionRequested = protectionRequested, userSession = userSession,
            failoverStarted = failoverStarted, verifiedThisConnect = verifiedThisConnect, mode = settings.operationalMode,
            killSwitchEnabled = settings.killSwitchEnabled || antiSanctionSession)

    /** Automatic rescue was stopped from the warning ("Block traffic"); a new Connect clears it. */
    @Volatile private var rescueBlockedByUser = false

    /**
     * Issue #463: the high-priority "protection lost" warning with "Keep rescuing" and "Block traffic". The traffic block
     * stays while it shows; the user decides.
     */
    private fun showUnprotectedWarning() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL_ID, "VPN protection alerts",
                    NotificationManager.IMPORTANCE_HIGH).apply { description = "When the VPN stops protecting traffic" })
            }
            fun action(a: String, code: Int): PendingIntent = PendingIntent.getService(this, code,
                Intent(this, RayVpnService::class.java).apply { action = a },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_maximus)
                .setColor(NOTIFICATION_ACCENT)
                .setContentTitle(com.example.vpn.safety.UnprotectedWarning.TITLE)
                .setContentText(com.example.vpn.safety.UnprotectedWarning.TEXT)
                .setStyle(NotificationCompat.BigTextStyle().bigText(com.example.vpn.safety.UnprotectedWarning.TEXT))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setContentIntent(openAppPendingIntent())
                .setAutoCancel(true)
                .addAction(android.R.drawable.ic_menu_rotate, "Keep rescuing", action(ACTION_KEEP_RESCUING, 11))
                .addAction(android.R.drawable.ic_lock_lock, "Block traffic", action(ACTION_BLOCK_TRAFFIC, 12))
                .build()
            manager.notify(ALERT_NOTIFICATION_ID, n)
        }.onFailure { XrayLogManager.w("VPN", "Could not show the protection-lost warning: ${it.javaClass.simpleName}") }
    }

    private fun cancelUnprotectedWarning() {
        rescueBlockedByUser = false
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID) }
    }

    /** The user's answer on the protection-lost warning. */
    private fun onUnprotectedChoice(choice: com.example.vpn.safety.UnprotectedWarning.Choice) {
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID) }
        when (choice) {
            com.example.vpn.safety.UnprotectedWarning.Choice.BLOCK_TRAFFIC -> {
                rescueBlockedByUser = true
                cancelSmartRetry()
                XrayLogManager.i("VPN", "Protection lost: you chose to block traffic. No automatic rescue runs; apps stay " +
                    "blocked until you connect or disconnect.")
                if (protectionRequested) showForegroundNotification("Traffic blocked: no VPN path. Connect or disconnect.")
            }
            com.example.vpn.safety.UnprotectedWarning.Choice.KEEP_RESCUING -> {
                rescueBlockedByUser = false
                val profile = activeProfile
                if (profile == null || _vpnState.value.isTunnelUp && _vpnState.value.isConnected) return
                XrayLogManager.i("VPN", "Protection lost: you chose to keep rescuing; searching again (traffic stays blocked meanwhile).")
                if (!showForegroundNotification("Rescuing the connection; traffic stays blocked meanwhile...")) return
                lifecycle.newIntent()
                connectJob?.cancel()
                val ticket = lifecycle.current()
                connectJob = serviceScope.launch(AttemptTicket(ticket)) { settleConnect(ticket) {
                    // The session's own kind: Smart Connect searches again; the user's own pick restarts the same config.
                    connect(profile, smart = smartStarted && !exactSession)
                } }
                armConnectDeadline(ticket)
            }
        }
    }

    /** The sentence about the traffic block that ends a failure message; empty when no block was requested. */
    private fun failureNotice(outcome: com.example.vpn.safety.FailClosedPolicy.AfterFailure): String = when (outcome) {
        com.example.vpn.safety.FailClosedPolicy.AfterFailure.NO_BLOCK -> ""
        com.example.vpn.safety.FailClosedPolicy.AfterFailure.RELEASED -> getString(com.example.R.string.connect_failed_block_released)
        com.example.vpn.safety.FailClosedPolicy.AfterFailure.KILL_SWITCH -> getString(com.example.R.string.connect_failed_block_kill_switch)
        com.example.vpn.safety.FailClosedPolicy.AfterFailure.MODE_OR_AUTOMATIC -> getString(com.example.R.string.connect_failed_block_kept)
    }

    private fun allFailureNotices(): List<String> = com.example.vpn.safety.FailClosedPolicy.AfterFailure.entries.map { failureNotice(it) } +
        LEGACY_BLOCK_NOTICES

    /** The FAILED state's message ends with the sentence for [outcome] (one sentence, replacing an older one). */
    private fun noteBlockInFailure(outcome: com.example.vpn.safety.FailClosedPolicy.AfterFailure) {
        val notice = runCatching { failureNotice(outcome) }.getOrDefault("")
        val known = runCatching { allFailureNotices() }.getOrDefault(LEGACY_BLOCK_NOTICES)
        mutateState { state ->
            if (state.status != ConnectionStatus.FAILED) state
            else state.copy(errorMessage = com.example.vpn.safety.FailClosedPolicy.withNotice(state.errorMessage, notice, known))
        }
    }

    /**
     * Build 177 (B21): the Kill Switch turned off while a failed Connect held the traffic block. Daily mode and the
     * user's own Connect release it, as if the Kill Switch had been off when it failed; other modes keep it.
     */
    private suspend fun onKillSwitchTurnedOff() {
        connectionMutex.withLock {
            val settings = runCatching { settingsRepository.getSettings() }.getOrNull() ?: return@withLock
            val holding = _vpnState.value.status == ConnectionStatus.FAILED && protectionRequested && connectJob?.isActive != true
            if (!com.example.vpn.safety.FailClosedPolicy.releaseOnKillSwitchOff(holdingFailedBlock = holding,
                    startedByUser = userSession, mode = settings.operationalMode, killSwitchWas = true,
                    killSwitchNow = settings.killSwitchEnabled)) {
                if (holding) XrayLogManager.i("VPN", "Kill Switch turned off; the traffic block stays (" +
                    "${settings.operationalMode.name} mode or an automatic start keeps it until you connect or disconnect).")
                return@withLock
            }
            supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.KILL_SWITCH_OFF_AFTER_FAILURE)
            XrayLogManager.i("VPN", "Kill Switch turned off after a failed Connect: the traffic block is released (Daily mode); " +
                "apps use the network directly until you connect again.")
            disconnectResources()
            noteBlockInFailure(com.example.vpn.safety.FailClosedPolicy.AfterFailure.RELEASED)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun endFailedSession(blockedNotice: String) {
        val settings = runCatching { settingsRepository.getSettings() }.getOrNull()
        noteBlockInFailure(afterFailedConnect())
        val decision = settings?.let { unprotectedDecision(it) }
        if (decision == com.example.vpn.safety.UnprotectedWarning.Decision.WARN_AND_HOLD) {
            // Issue #463 (build 222): this used to release the block silently after a failover's attempt failed.
            XrayLogManager.w("VPN", "Connection failed after ${if (failoverStarted) "a failover" else "a verified session"} in this " +
                "Connect: the traffic block is kept (never released silently); asking you to keep rescuing or block traffic.")
            com.example.vpn.netaware.NetworkDecisionLog.record("safety", "no silent release: block held, warning shown")
            showUnprotectedWarning()
        }
        if (protectionRequested && decision != null && com.example.vpn.safety.UnprotectedWarning.releases(decision)) {
            supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.CONNECT_FAILED_BY_USER)
            XrayLogManager.i("VPN", "Connection failed: the traffic block is released (Daily mode, Kill Switch off); " +
                "apps use the network directly until you connect again.")
            // Without the protection request this closes the blocking interface as well.
            disconnectResources()
        }
        if (protectionRequested) showForegroundNotification(blockedNotice)
        else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Build 184: a failed Smart Connect search tries Psiphon / Shir o Khorshid again later (SmartLongSearch).
        // Issue #463: "Block traffic" on the protection-lost warning stops the automatic rescue until the next Connect.
        if (!rescueBlockedByUser) scheduleSmartRetry(lifecycle.current(), manual = exactSession,
            exitLocked = settings != null && com.example.vpn.safety.OperatingModePolicy.of(settings.operationalMode).lockExit)
    }

    /**
     * Build 184: before a direct Shir o Khorshid start with CDN fronting, the multi-CDN scan of this network
     * ([com.example.vpn.connections.ShirokhorshidCdnRoutes]): Fastly, Akamai, CloudFront, Bunny and Cloudflare fronts,
     * full certificate verification, at most [com.example.vpn.connections.ShirokhorshidCdnRoutes.SCAN_BUDGET_MS]. Skipped
     * while this network's routes are fresh, and for Cloudflare where this network proxies Cloudflare TLS by name. The
     * engine reads the result when it builds its config. Cancelled with the connect (the user's Stop, a newer attempt).
     */
    private suspend fun scanShirokhorshidRoutes(profile: VlessProfile) {
        val routes = com.example.vpn.connections.ShirokhorshidCdnRoutes
        val options = runCatching { com.example.vpn.sidecar.ShirokhorshidSidecar.Options.read(profile) }.getOrNull() ?: return
        if (!routes.applies(options, chained = false)) return
        val network = runCatching { com.example.vpn.connections.BuiltinMethodMemory.network() }.getOrNull()
        if (!routes.needsScan(network) || !kotlinx.coroutines.currentCoroutineContext().isActive) return
        val skip = if (runCatching { com.example.RayApplication.instance.cleanIpCache.sniProxied(ledgerNetwork()) }.getOrNull() == true)
            setOf(com.example.vpn.cleanip.Cdn.CLOUDFLARE) else emptySet()
        com.example.vpn.diagnostics.EngineStages.record(com.example.vpn.sidecar.ShirokhorshidSidecar.ID, "cdn scan",
            "verified handshakes to ${routes.FRONTS.filter { it.cdn !in skip }.joinToString { it.cdn.label }} · " +
                "at most ${routes.SCAN_BUDGET_MS / 1000}s")
        val startedAt = System.currentTimeMillis()
        val found = withTimeoutOrNull(routes.SCAN_BUDGET_MS) {
            routes.scan(skip = skip, preferred = routes.rememberedEdges(network))
        }
        val seconds = (System.currentTimeMillis() - startedAt) / 1000
        if (found == null) {
            // Nothing is recorded, so the next start here scans again.
            XrayLogManager.w("VPN", "Shir o Khorshid: the multi-CDN scan did not finish within ${routes.SCAN_BUDGET_MS / 1000}s; " +
                "the core's own CDN scan runs as before.")
            return
        }
        routes.record(network, found)
        XrayLogManager.i("VPN", "Shir o Khorshid: multi-CDN scan (${seconds}s, certificates verified): ${routes.describe(found)}.")
        runCatching {
            com.example.vpn.diagnostics.events.EventLog.event("shirokhorshid.cdn_scan", attributes = mapOf(
                "routes" to found.joinToString(",") { it.cdn.name.lowercase() }, "seconds" to seconds.toString()),
                result = if (found.isEmpty()) "NONE" else "OK")
        }
    }

    /**
     * Shir o Khorshid with the user's saved choices, as the fallback of a failed direct Psiphon; null when this build
     * cannot run it here (no engine program, or no Psiphon network settings).
     */
    private fun shirokhorshidFallbackProfile(): VlessProfile? = runCatching {
        com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService,
            com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod.SHIROKHORSHID.id)
            ?.takeIf { com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null }
    }.getOrNull()

    /**
     * The best other path verified on [network] ([com.example.vpn.smart.VerifiedWinnerBook]), resolved to its profile;
     * null when none is remembered, it no longer exists, or this build cannot run it.
     */
    private suspend fun verifiedFallback(network: String, exclude: Set<String>):
        Pair<VlessProfile, com.example.vpn.smart.VerifiedWinnerBook.Winner>? = runCatching {
        val winner = networkMemory.winners.best(network, exclude) ?: return@runCatching null
        val profile = com.example.vpn.connections.BuiltinConnections.resolve(this@RayVpnService, winner.profileId)
            ?: serverRepository.getProfileById(winner.profileId)
        if (profile == null) {
            networkMemory.winners.forget(network, winner.profileId)
            return@runCatching null
        }
        if (com.example.vpn.sidecar.AetherSidecar.handles(profile) ||
            com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(profile) != null) return@runCatching null
        profile to winner
    }.getOrNull()

    /**
     * The next path for Smart Connect after one that reached plain sites but not filtered ones: the path verified on
     * this network, else the next built-in ([ConnectDeadline.CANDIDATES]); never one that exits at the ISP's address.
     */
    private suspend fun filteredFallback(network: String, exclude: Set<String>): VlessProfile? {
        verifiedFallback(network, exclude)?.first?.takeIf {
            !ConnectDeadline.ispExit(it.id) && !com.example.vpn.sidecar.ServerlessSidecar.handles(it)
        }?.let { return it }
        for (id in com.example.vpn.smart.SmartTiers.candidates(smartTierSignals(network), ConnectDeadline.CANDIDATES,
                relay = com.example.vpn.connections.CloudflareRelayRuntime.smartReady())) {
            if (id in exclude) continue
            val p = fallbackProfile(id) ?: continue
            if (p.id in exclude || com.example.vpn.sidecar.ServerlessSidecar.handles(p)) continue
            return p
        }
        return null
    }

    /** Network, Psiphon egress region and profile of the running direct Psiphon tunnel (PsiphonRegionBook). */
    @Volatile private var psiphonRegionInUse: Triple<String, String, String>? = null
    /** Psiphon's last AvailableEgressRegions list per network, for a pinned restart's next region (PsiphonRegionPlan). */
    @Volatile private var psiphonLastAvailable: Pair<String, List<String>>? = null
    /** Regions a pinned restart leaves on its network (their tunnel stopped carrying traffic); used by the next start. */
    @Volatile private var psiphonAvoid: Pair<String, Set<String>>? = null

    /**
     * A pinned config is being restarted because its tunnel stopped carrying traffic (PinnedRecovery): its display name
     * and the one-tap suggestion shown meanwhile. Every attempt of the restart carries it in its state until traffic
     * is verified, the restart fails, or the user connects or stops.
     */
    private data class PinnedRestartNote(val name: String, val suggestedId: String?, val suggestedName: String?)
    @Volatile private var pinnedRestartNote: PinnedRestartNote? = null

    @Volatile private var directFallbackAttempt: String? = null
    /** Direct Psiphon failed its start in the current connect attempt (set in [startSidecar], read by its catch). */
    @Volatile private var psiphonDirectStartFailed = false
    /** Shir o Khorshid failed its start in the current connect attempt (set in [startSidecar], read by its catch). */
    @Volatile private var shirokhorshidStartFailed = false
    /** The current connect may hand a failed direct Psiphon start over to Psiphon over Lantern (set in connectLocked). */
    @Volatile private var psiphonChainAllowed = false

    /** Aether that stopped because WARP data is blocked here, waiting for a verified saved server to relay through. */
    private data class AetherRelayPending(val aether: VlessProfile, val smart: Boolean, val network: String, val at: Long)
    @Volatile private var aetherRelayPending: AetherRelayPending? = null
    @Volatile private var aetherRelayJob: kotlinx.coroutines.Job? = null
    /** The background relay already switched this user Connect to Aether: at most one such switch per Connect. */
    @Volatile private var aetherRelaySwitched = false
    /** The saved server (and how it was reached) the background relay verified, for the Aether start it switches to. */
    private data class AetherRelayExit(val network: String, val profileId: String, val route: com.example.vpn.sidecar.BuiltinExitNode.Route)
    @Volatile private var aetherRelayExit: AetherRelayExit? = null

    /**
     * The saved server [connected] just carried verified traffic after Aether stopped on blocked WARP data: try WARP
     * through it (wireguard-relay, then h2-relay) on its own port in the background. The working connection is left
     * alone unless the relay carries verified HTTPS and this same connection is still up on the same network; only
     * then does the session switch to Aether, which goes straight to the verified relay exit. The switch is an
     * automatic one (under [ConnectionLifecycle.tryBeginSwitch] with the ticket of the intent it began in), not a
     * user Connect: freeze/stall counters and runners-up are kept, and it happens at most once per user Connect.
     * Never through a server frozen on this network; on a metered link the whole run has its own cap.
     */
    private fun retryAetherRelayInBackground(connected: VlessProfile, network: String, attemptId: String) {
        val pending = aetherRelayPending ?: return
        val now = System.currentTimeMillis()
        // WARP's data plane is held on this network (gateway scan failed with Cloudflare filtered): no relay run.
        if (com.example.vpn.connections.WarpDataPlaneHold.blocked(network, now)) {
            aetherRelayPending = null
            XrayLogManager.i("BUILTIN", "aether/relay · background · SKIP · " +
                com.example.vpn.connections.WarpDataPlaneHold.describe(network, now))
            return
        }
        // WARP registration failed on this network recently: the relay would repeat it (WarpRegistrationMemory).
        if (com.example.vpn.connections.WarpRegistrationMemory.blocked(network, now)) {
            aetherRelayPending = null
            XrayLogManager.i("BUILTIN", "aether/relay · background · SKIP · " +
                com.example.vpn.connections.WarpRegistrationMemory.describe(network, now))
            return
        }
        fun frozenHere() = runCatching {
            connected.id in networkMemory.freezes.frozen(com.example.vpn.smart.NetworkKey.current(this@RayVpnService))
        }.getOrDefault(false)
        val frozen = frozenHere()
        if (!com.example.vpn.connections.AetherBackgroundRelay.shouldStart(pending.network, pending.at, network,
                com.example.vpn.sidecar.BuiltinExitNode.eligible(connected), _vpnState.value.isConnected, now,
                connectedFrozen = frozen, alreadySwitched = aetherRelaySwitched)) {
            if (now - pending.at > com.example.vpn.connections.AetherBackgroundRelay.MAX_AGE_MS || pending.network != network ||
                aetherRelaySwitched) aetherRelayPending = null
            if (frozen) XrayLogManager.i("BUILTIN", "aether/relay · background · SKIP · ${connected.name.ifBlank { "saved server" }} froze on this network")
            return
        }
        aetherRelayPending = null
        aetherRelayJob?.cancel()
        // The intent this relay began in: a newer Connect or Disconnect drops its switch.
        val ticket = lifecycle.current()
        val generation = _vpnState.value.networkGeneration
        aetherRelayJob = serviceScope.launch(Dispatchers.IO) {
            fun current() = lifecycle.isCurrent(ticket) &&
                com.example.vpn.connections.AetherBackgroundRelay.isSameRunningAttempt(_vpnState.value, attemptId, generation)
            delay(com.example.vpn.connections.AetherBackgroundRelay.SETTLE_MS)
            if (!current()) return@launch
            val via = connected.name.ifBlank { "saved server" }
            val measured = com.example.vpn.smart.NetworkEnvironment.freshEvidence(
                com.example.vpn.smart.NetworkCapabilityDetector.last, network, System.currentTimeMillis())
            val metered = com.example.vpn.connections.AetherBackgroundRelay.metered(
                measuredMetered = com.example.vpn.connections.ConnectionEngineRunner.linkHints(measured).metered,
                activeMetered = runCatching { connectivityManager?.isActiveNetworkMetered }.getOrNull() == true,
                networkKey = runCatching { com.example.vpn.smart.NetworkKey.current(this@RayVpnService) }.getOrNull())
            // Not before the main tunnel passed a real watchdog check after connect plus a grace period, and on a
            // metered link not while it has failover strikes (AetherBackgroundRelay.gate).
            val gateStartedAt = System.currentTimeMillis()
            var waitLogged = false
            while (true) {
                val t = System.currentTimeMillis()
                val watchdog = failoverManager
                val gate = com.example.vpn.connections.AetherBackgroundRelay.gate(
                    firstRealPassAt = watchdog?.firstRealPassAt() ?: 0L, now = t, metered = metered,
                    strikes = watchdog?.strikeCount() ?: 0,
                    registrationBlocked = com.example.vpn.connections.WarpRegistrationMemory.blocked(network, t),
                    waitedMs = t - gateStartedAt,
                    // The main tunnel's bulk.tun check is still running: the relay waits for its verdict.
                    bulkRunning = trafficCheckJob?.isActive == true,
                    warpDataHeld = com.example.vpn.connections.WarpDataPlaneHold.blocked(network, t))
                when (gate) {
                    com.example.vpn.connections.AetherBackgroundRelay.Gate.START -> break
                    com.example.vpn.connections.AetherBackgroundRelay.Gate.SKIP_WARP_DATA -> {
                        XrayLogManager.i("BUILTIN", "aether/relay · background · SKIP · " +
                            com.example.vpn.connections.WarpDataPlaneHold.describe(network, t))
                        return@launch
                    }
                    com.example.vpn.connections.AetherBackgroundRelay.Gate.SKIP_REGISTRATION -> {
                        XrayLogManager.i("BUILTIN", "aether/relay · background · SKIP · " +
                            com.example.vpn.connections.WarpRegistrationMemory.describe(network, t))
                        return@launch
                    }
                    com.example.vpn.connections.AetherBackgroundRelay.Gate.SKIP_TIMEOUT -> {
                        XrayLogManager.i("BUILTIN", "aether/relay · background · SKIP · $via did not pass a real traffic check " +
                            "without failover strikes within ${com.example.vpn.connections.AetherBackgroundRelay.MAX_GATE_WAIT_MS / 60_000} min")
                        return@launch
                    }
                    com.example.vpn.connections.AetherBackgroundRelay.Gate.WAIT -> if (!waitLogged) {
                        waitLogged = true
                        XrayLogManager.i("BUILTIN", "aether/relay · background · WAIT · until $via passes a real traffic check " +
                            "and its upload/download check has finished " +
                            "(+${com.example.vpn.connections.AetherBackgroundRelay.GRACE_AFTER_REAL_CHECK_MS / 1000}s)" +
                            if (metered) " with no failover strike" else "")
                    }
                }
                delay(com.example.vpn.connections.AetherBackgroundRelay.GATE_POLL_MS)
                if (!current()) return@launch
            }
            // On a metered link the relay stops once the main tunnel gets a failover strike.
            var strikeStop = false
            fun strikesNow(): Boolean = com.example.vpn.connections.AetherBackgroundRelay.mustStop(metered,
                failoverManager?.strikeCount() ?: 0).also { if (it) strikeStop = true }
            val budget = com.example.vpn.connections.AetherBackgroundRelay.budgetMs(metered)
            val deadlineAt = budget?.let { System.currentTimeMillis() + it }
            XrayLogManager.i("BUILTIN", "aether/relay · background · START via $via" +
                (budget?.let { " · metered link, ${it / 1000}s cap" }.orEmpty()))
            val engine = com.example.vpn.sidecar.AetherSidecar
            val executable = com.example.vpn.sidecar.Sidecars.executable(engine) ?: run {
                XrayLogManager.w("BUILTIN", "aether/relay · background · FAIL · the Aether engine is not included in this build; staying on $via")
                return@launch
            }
            val workDir = java.io.File(noBackupFilesDir, "engines/aether-relay-background").apply { deleteRecursively(); mkdirs() }
            var started: com.example.vpn.connections.ConnectionEngineRunner.Started? = null
            try {
                val settings = settingsRepository.getSettings()
                val route = runCatching {
                    networkMemory.routes.forNetwork(network).firstOrNull { it.profileId == connected.id && it.recoveryKey == null }
                }.getOrNull()
                val context = com.example.vpn.sidecar.SidecarContext(workDir, executable,
                    com.example.vpn.sidecar.Sidecars.freeLoopbackPort(), com.example.vpn.sidecar.Sidecars.randomToken(9),
                    com.example.vpn.sidecar.Sidecars.randomToken(), settings.operationalMode)
                val exitRoute = com.example.vpn.sidecar.BuiltinExitNode.Route(route?.endpoint, route?.variantKey)
                val relayRun: suspend () -> com.example.vpn.connections.ConnectionEngineRunner.Started = {
                    kotlinx.coroutines.runInterruptible {
                        com.example.vpn.connections.ConnectionEngineRunner.start(engine, pending.aether, settings, context,
                            relayExitNode = connected.id, relayExitRoute = exitRoute, metered = metered,
                            relayOnly = true, cancelled = { !current() || strikesNow() ||
                                deadlineAt != null && System.currentTimeMillis() > deadlineAt })
                    }
                }
                val result = if (budget != null) kotlinx.coroutines.withTimeout(budget) { relayRun() } else relayRun()
                started = result
                val method = com.example.vpn.engine.ProfileExtras.read(result.profile).optString("carrier") + "-relay"
                val sameNetwork = runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }.getOrNull() == network
                if (com.example.vpn.connections.AetherBackgroundRelay.shouldSwitch(relayVerified = result.check.traffic,
                        stillConnected = current(), sameNetwork = sameNetwork, connectedFrozen = frozenHere(),
                        alreadySwitched = aetherRelaySwitched)) {
                    // An automatic switch inside the service, never a user Connect: one switch at a time, with the
                    // intent it began in, counters and runners-up kept.
                    if (!lifecycle.tryBeginSwitch()) {
                        XrayLogManager.i("BUILTIN", "aether/relay · background · PASS · $method via $via verified, but another switch is under way; staying")
                        return@launch
                    }
                    if (!current()) {
                        lifecycle.endSwitch()
                        XrayLogManager.i("BUILTIN", "aether/relay · background · PASS · $method via $via verified, but the connection changed; staying")
                        return@launch
                    }
                    XrayLogManager.i("BUILTIN", "aether/relay · background · PASS · $method via $via carried verified HTTPS; switching to Aether")
                    result.running.stop()
                    started = null
                    aetherRelaySwitched = true
                    aetherRelayExit = AetherRelayExit(network, connected.id, exitRoute)
                    mutateState { com.example.data.model.ConnectionVerification.onSwitching(it) }
                    connectJob = serviceScope.launch(AttemptTicket(ticket)) {
                        try {
                            connect(pending.aether, smart = pending.smart, ticket = ticket)
                        } finally {
                            aetherRelayExit = null
                            lifecycle.endSwitch()
                        }
                    }
                } else {
                    XrayLogManager.i("BUILTIN", "aether/relay · background · PASS · $method via $via verified, but the connection changed; staying")
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.TimeoutCancellationException || deadlineAt != null &&
                    System.currentTimeMillis() >= deadlineAt && (e is kotlinx.coroutines.CancellationException || e is InterruptedException)) {
                    XrayLogManager.w("BUILTIN", "aether/relay · background · FAIL · ${(budget ?: 0) / 1000}s cap on this metered link used; staying on $via")
                    return@launch
                }
                val reason = when (e) {
                    is kotlinx.coroutines.CancellationException, is InterruptedException ->
                        if (strikeStop) "the main tunnel failed a traffic check on this metered link" else "the connection changed"
                    is com.example.vpn.connections.ConnectionEngineRunner.NoVerifiedPath -> e.message ?: "no verified relay"
                    else -> e.javaClass.simpleName
                }
                XrayLogManager.w("BUILTIN", "aether/relay · background · FAIL · $reason; staying on $via")
                if (e is kotlinx.coroutines.CancellationException) throw e
            } finally {
                started?.running?.stop()
                workDir.deleteRecursively()
            }
        }
    }

    /**
     * Aether carried a real request on [network] before: in this session's engine ledger, as a remembered route,
     * or as an automatic method verified here within the last hours ([com.example.vpn.connections.BuiltinMethodMemory]).
     */
    private fun aetherVerifiedOn(network: String, aether: VlessProfile, settings: AppSettings): Boolean =
        com.example.vpn.engine.registry.EngineLedger.shared.verifiedHere(com.example.vpn.sidecar.AetherSidecar.ID, network) ||
            runCatching { networkMemory.routes.forNetwork(network).any { it.profileId == aether.id } }.getOrDefault(false) ||
            runCatching { com.example.vpn.connections.ConnectionEngineRunner.aetherVerifiedHere(network, aether, settings.dnsServer) }
                .getOrDefault(false)

    /** Explicit session consent only; stays in the service when the Connections page is closed. */
    private fun fallbackFromDirect(profile: VlessProfile): Boolean {
        // Never a new Connect for an attempt the user already stopped.
        if (!StopFence.admits()) return false
        val state = _vpnState.value
        val attempt = state.attemptId ?: return false
        if (state.status !in setOf(ConnectionStatus.FAILED, ConnectionStatus.DEGRADED) ||
            state.activeProfile?.id != profile.id || directFallbackAttempt == attempt ||
            !com.example.vpn.sidecar.ServerlessSidecar.handles(profile) ||
            !com.example.vpn.engine.ProfileExtras.read(profile).optBoolean("vpnFallback")) return false
        val warp = com.example.vpn.connections.BuiltinConnections.resolve(this, "maximus-aether") ?: return false
        directFallbackAttempt = attempt
        showForegroundNotification("Direct access failed; switching to the enabled WARP fallback")
        VpnController.startVpn(this, warp, exact = true)
        return true
    }

    private fun isLiteralIp(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]")
        return a.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) ||
            (a.contains(':') && a.matches(Regex("[0-9a-fA-F:.]+")))
    }

    /**
     * The address each server name last resolved to in this service (resolveEndpoint), lower-case name to IP. Only
     * what connects already looked up: no extra DNS query is made for the network comparison ([serverNetworkKeys]).
     */
    private val resolvedHosts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** [com.example.vpn.smart.HostPrefix.keys] of [p]: its IP prefix, or its name plus the prefix it last resolved to. */
    private fun serverNetworkKeys(p: VlessProfile): Set<String> {
        val host = p.address.trim().removePrefix("[").removeSuffix("]").lowercase()
        return com.example.vpn.smart.HostPrefix.keys(host, resolvedHosts[host])
    }

    /**
     * Resolves a hostname endpoint (for example a workers.dev BPB address) on a physical network,
     * bypassing this VPN, and returns a copy that connects to the IP while keeping the hostname for
     * TLS SNI and the HTTP Host header.
     */
    @Suppress("DEPRECATION")
    private fun resolveEndpoint(profile: VlessProfile): VlessProfile {
        val hostName = profile.address.trim().removePrefix("[").removeSuffix("]")
        // MAXIMUS Autopilot (P0 item 1): the ladder's first rung is the cache. An answer this network gave for the host in
        // the last minutes (the parallel prefetch at connect, or an earlier lookup) is used at once, with no DNS wait; on a
        // network whose DNS is broken, the address verified by real traffic here comes next, before any query.
        autopilotCachedEndpoint(profile, hostName)?.let { return it }
        val cm = connectivityManager ?: (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
        val networks = cm?.allNetworks.orEmpty().filter { network ->
            val caps = cm?.getNetworkCapabilities(network)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        var lastError: Exception? = null
        // What earlier real queries on this network showed: resolver order, names its DNS blocks.
        val dns = runCatching { com.example.RayApplication.instance.dnsResilience }.getOrNull()
        val networkKey = runCatching { com.example.vpn.smart.NetworkKey.current(this) }.getOrNull()
        val dnsProfile = dns?.profile(networkKey, EndpointResolver.DOH_ENDPOINTS)
        for (network in networks) {
            try {
                val resolved = EndpointResolver.resolve(
                    hostName,
                    system = { network.getAllByName(it).toList() },
                    open = { url -> network.openConnection(url) as java.net.HttpURLConnection },
                    private = privateServerLookup,
                    doh = dnsProfile?.resolverOrder ?: EndpointResolver.DOH_ENDPOINTS,
                    skipSystem = dnsProfile?.skipSystemFor(hostName) == true,
                    onOutcome = { resolver, outcome, ms -> dns?.record(networkKey, resolver, hostName, outcome, ms) }
                )
                // A private lookup (GOD MODE, Ghost Rider) never asks the network's DNS, so an answer over DoH says
                // nothing about it; what earlier lookups on this network learned still does.
                val systemAsked = !privateServerLookup
                dnsPoisoned = (systemAsked && resolved.viaDoh) || dnsProfile?.tamperedNames?.isNotEmpty() == true ||
                    EndpointResolver.isBlockedAnswer(java.net.InetAddress.getByName(resolved.address))
                if (resolved.viaDoh && systemAsked) {
                    XrayLogManager.w("VPN", "[DIAGNOSTICS] The network's DNS gave a blocked answer for the server; " +
                        "resolved it over DNS-over-HTTPS instead")
                } else if (resolved.viaDoh) {
                    XrayLogManager.i("VPN", "[DIAGNOSTICS] Server name looked up privately over DNS-over-HTTPS (the network's DNS was not asked)")
                }
                val usesTls = profile.security.equals("tls", true) || profile.security.equals("reality", true)
                if (!resolved.viaDoh && EndpointResolver.isBlockedAnswer(java.net.InetAddress.getByName(resolved.address))) {
                    XrayLogManager.w("VPN", "[DIAGNOSTICS] The server name resolves to a private address, " +
                        "which filtering networks use for blocked sites; DNS-over-HTTPS was unreachable")
                    // Without TLS the login (UUID, password) would go to whoever holds that address.
                    check(usesTls) { "the network's DNS points the server at a filtering address" }
                }
                resolvedHosts[hostName.lowercase()] = resolved.address
                runCatching {
                    com.example.vpn.autopilot.HostPrefetch.shared.put(com.example.vpn.netaware.NetworkAware.key(this), hostName, resolved.address,
                        if (resolved.viaDoh) com.example.vpn.netaware.ResolveLadder.Step.DOH else com.example.vpn.netaware.ResolveLadder.Step.SYSTEM)
                }
                val pinned = com.example.vpn.smart.RouteRecipe.pinEndpoint(profile, resolved.address)
                // XHTTP split download (downloadSettings): its own host is looked up the same way, outside the tunnel.
                val downloadHost = com.example.xray.XhttpSplit.downloadHostName(profile) ?: return pinned
                val downloadIp = if (downloadHost.equals(hostName, ignoreCase = true)) resolved.address else runCatching {
                    EndpointResolver.resolve(
                        downloadHost,
                        system = { network.getAllByName(it).toList() },
                        open = { url -> network.openConnection(url) as java.net.HttpURLConnection },
                        private = privateServerLookup,
                        doh = dnsProfile?.resolverOrder ?: EndpointResolver.DOH_ENDPOINTS,
                        skipSystem = dnsProfile?.skipSystemFor(downloadHost) == true,
                        onOutcome = { resolver, outcome, ms -> dns?.record(networkKey, resolver, downloadHost, outcome, ms) }
                    ).address
                }.getOrNull()
                if (downloadIp == null) {
                    XrayLogManager.w("VPN", "XHTTP split download: its host could not be looked up outside the tunnel; Xray resolves it.")
                    return pinned
                }
                resolvedHosts[downloadHost.lowercase()] = downloadIp
                return com.example.xray.XhttpSplit.pinDownload(pinned, downloadIp)
            } catch (e: Exception) {
                lastError = e
            }
        }
        // Issue #463: DNS failure never eliminates a candidate on its own. System DNS and DoH failed: the address this
        // host had when traffic was last verified on this network, then a verified clean CDN edge (SNI / Host kept).
        ladderFallback(profile, hostName)?.let { return it }
        throw IllegalStateException(
            "cannot resolve the server address '$hostName'" +
                ((lastError?.cause ?: lastError)?.message?.let { " ($it)" } ?: if (networks.isEmpty()) " (no internet connection)" else "")
        )
    }

    /**
     * Steps 3 and 4 of the DNS ladder ([com.example.vpn.netaware.ResolveLadder]) for [profile] whose [hostName] did not
     * resolve over system DNS nor DoH: the verified address cache of this network, then a clean CDN edge for the same
     * SNI from [com.example.vpn.cleanip.CleanIpCache]. Only for TLS / REALITY configs, so the server's name (or REALITY
     * key) is still checked on the new address. Logs the step, never the address. Null when neither has an answer.
     */
    private fun ladderFallback(profile: VlessProfile, hostName: String): VlessProfile? = runCatching {
        if (hostName.isBlank() || isLiteralIp(hostName)) return@runCatching null
        val usesTls = profile.security.equals("tls", true) || profile.security.equals("reality", true)
        if (!usesTls) return@runCatching null
        val network = com.example.vpn.netaware.NetworkAware.key(this)
        val app = com.example.RayApplication.instance
        val answer = com.example.vpn.netaware.ResolveLadder.fallback(hostName,
            cache = { host -> networkMemory.addresses.lookup(network, host) },
            cleanIp = { _ ->
                if (!com.example.vpn.cleanip.CdnEdgeScanner.fronted(profile)) null else {
                    val sni = com.example.vpn.autopilot.CleanIpPairing.sniOf(profile.sni, profile.host, hostName)
                    // IP + SNI are paired on the CDN edges: only an edge verified for this config's own name, and only when
                    // its Host header names the same site (MAXIMUS Autopilot, P0 item 1).
                    if (!com.example.vpn.autopilot.CleanIpPairing.allowed(profile.sni, profile.host, hostName, sni)) null
                    else com.example.vpn.cleanip.Cdn.entries.firstNotNullOfOrNull { cdn -> app.cleanIpCache.best(network, cdn, sni).firstOrNull() }
                }
            }) ?: return@runCatching null
        runCatching { networkMemory.profiles.recordDns(network, com.example.vpn.netaware.NetworkProfileBook.DnsStatus.FAILING) }
        lastLadderStep = answer.step
        val safe = com.example.core.SecretRedactor.redact(profile.name)
        XrayLogManager.w("VPN", "[DIAGNOSTICS] '$safe': system DNS and DNS-over-HTTPS failed; ${answer.step.label}.")
        com.example.vpn.netaware.NetworkDecisionLog.record("dns", "$safe: system DNS and DoH failed; ${answer.step.label}")
        resolvedHosts[hostName.lowercase()] = answer.address
        com.example.vpn.smart.RouteRecipe.pinEndpoint(profile, answer.address)
    }.getOrNull()

    /** The DNS ladder step that last answered past DoH ([ladderFallback]), for the decision reason; null otherwise. */
    @Volatile private var lastLadderStep: com.example.vpn.netaware.ResolveLadder.Step? = null

    /**
     * Issue #463, section 3.6: make-before-break failover. The replacement candidates ([first], the failover's pick, then
     * the best scored saved TCP paths of this network, from the same pool and visibility rules as Smart Connect's first
     * wave) are resolved and carry a real request through a separate test core on its own port while the old core and
     * its TUN keep running ([com.example.vpn.netaware.MakeBeforeBreak]). A verified one is switched to directly; with
     * none the failover search runs as before. A Disconnect or a newer Connect (the [ticket] stops being current, or the
     * job is cancelled) ends the preparation at once and nothing is switched.
     */
    private suspend fun failoverMakeBeforeBreak(first: VlessProfile, exclude: Set<String>, ticket: Long) {
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val stop = { job?.isActive == false || !lifecycle.isCurrent(ticket) }
        // MAXIMUS Autopilot (P0 item 2): a warm standby proven in the last seconds (the Autopilot proves it at the first
        // failed check) is switched to at once behind the same TUN: detection plus this switch stay under 15 s.
        val routeKey = com.example.vpn.netaware.NetworkAware.key(this)
        val direct = warmStandby.direct(routeKey, _vpnState.value.activeProfile?.effectiveFingerprint)
            ?.takeIf { it.owner.id !in exclude && lifecycle.isCurrent(ticket) }
        if (direct != null) {
            val began = System.currentTimeMillis()
            if (hotSwapCore(direct.owner, direct.path, "failover to the warm standby") == HotSwap.SWAPPED) {
                warmStandby.clear()
                com.example.vpn.netaware.NetworkDecisionLog.record("failover", "warm standby " +
                    "${com.example.core.SecretRedactor.redact(direct.owner.name)} (proven ${began - direct.verifiedAt} ms earlier) " +
                    "took over in ${System.currentTimeMillis() - began} ms; TUN kept")
                return
            }
            warmStandby.recheck(direct.id, null)
        }
        val candidates = runCatching { failoverCandidates(first, exclude) }
            .onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
        if (candidates.isEmpty()) {
            connect(first, smart = true, exclude = exclude, ticket = ticket)
            return
        }
        showForegroundNotification("Connection lost; checking a replacement before switching...")
        val label: (VlessProfile) -> String = { com.example.core.SecretRedactor.redact(it.name) }
        com.example.vpn.netaware.MakeBeforeBreak<VlessProfile>().run(
            candidates, label,
            resolve = { p ->
                if (p.profileType == ProfileType.XRAY_JSON || isLiteralIp(p.address)) p
                else bounded(com.example.vpn.netaware.ConnectBudget.RESOLVE_MS) { resolveEndpoint(p) }
            },
            verify = { paths ->
                replacementLatencies(paths)
            },
            stop = stop
        ) switched@{ prepared ->
            com.example.vpn.netaware.NetworkDecisionLog.record("failover", prepared.describe(label))
            val win = prepared.winner
            prepared.runnersUp.firstOrNull()?.let {
                warmStandby.offer(it.owner, it.path, com.example.vpn.netaware.NetworkAware.key(this), it.owner.effectiveFingerprint, it.latencyMs)
            }
            if (win != null) {
                // Issue #463: up to CoreSwap.HOT_SWAP_TRIES verified, diverse replacements are tried behind the same TUN
                // within CoreSwap.HOT_SWAP_WINDOW_MS; each must carry a bulk download (hotSwapCore), and a failed one puts the old path back.
                val began = System.currentTimeMillis()
                val tries = (listOf(win) + prepared.runnersUp).distinctBy { it.owner.id }.take(com.example.vpn.autopilot.CoreSwap.HOT_SWAP_TRIES)
                var failedIds = emptySet<String>()
                for ((i, next) in tries.withIndex()) {
                    if (i > 0 && System.currentTimeMillis() - began >= com.example.vpn.autopilot.CoreSwap.HOT_SWAP_WINDOW_MS) break
                    if (!lifecycle.isCurrent(ticket)) return@switched
                    XrayLogManager.i("FAILOVER", "Replacement ${label(next.owner)} carried a real request in ${next.latencyMs} ms while the " +
                        "old tunnel was still up; switching to it now (${i + 1} of ${tries.size}).")
                    showForegroundNotification("Switching to ${label(next.owner)} (verified)...")
                    // MAXIMUS Autopilot (P0 item 2): behind the same TUN when only the core has to change; otherwise the TUN
                    // is rebuilt on the verified path (no search).
                    when (hotSwapCore(next.owner, next.path, "failover")) {
                        HotSwap.SWAPPED -> return@switched
                        HotSwap.NOT_ELIGIBLE -> {
                            connect(next.owner, smart = true, exclude = exclude + failedIds, ticket = ticket,
                                preverified = com.example.vpn.smart.ServerRace.Winner(next.path, next.owner, next.latencyMs))
                            return@switched
                        }
                        HotSwap.FAILED -> {
                            failedIds = failedIds + next.owner.id
                            runCatching { com.example.vpn.autopilot.ChurnGuard.shared.recordFailure(next.owner.id) }
                        }
                    }
                }
                XrayLogManager.w("FAILOVER", "${failedIds.size} verified replacement(s) did not carry a bulk download behind the " +
                    "kept TUN in ${System.currentTimeMillis() - began} ms; racing the saved servers.")
                connect(first, smart = true, exclude = exclude + failedIds, ticket = ticket, skipFirstWave = true)
            } else if (prepared.notRun != null) {
                // Never logged as a check: nothing was tried.
                XrayLogManager.w("FAILOVER", "The replacement check did not run before the switch (${prepared.notRun}); " +
                    "racing the saved servers after the teardown.")
                connect(first, smart = true, exclude = exclude, ticket = ticket, skipFirstWave = false)
            } else {
                XrayLogManager.w("FAILOVER", "No replacement carried traffic before the switch (${prepared.tried} checked in " +
                    "${prepared.elapsedMs} ms); racing the saved servers after the teardown.")
                connect(first, smart = true, exclude = exclude, ticket = ticket, skipFirstWave = prepared.tried > 0)
            }
        }.also { prepared ->
            if (prepared.switch == com.example.vpn.netaware.MakeBeforeBreak.Switch.STOPPED) {
                com.example.vpn.netaware.NetworkDecisionLog.record("failover", prepared.describe(label))
                XrayLogManager.i("FAILOVER", "Failover preparation stopped (Disconnect or a newer Connect); nothing was switched.")
            }
        }
    }

    /**
     * The make-before-break candidates: [first] and the best scored saved configs of this network (same pool, group and
     * freeze rules as the first wave; engine programs and UDP on a UDP-filtered network left out), without [exclude].
     */
    private suspend fun failoverCandidates(first: VlessProfile, exclude: Set<String>): List<VlessProfile> {
        val now = System.currentTimeMillis()
        val routeKey = com.example.vpn.netaware.NetworkAware.key(this)
        val prof = networkMemory.profiles.profile(routeKey)
        val saved = serverRepository.getAllProfilesOnce().filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
        val pool = com.example.vpn.smart.SubscriptionGroup.limit(saved, smartGroup)
        val frozen = com.example.vpn.smart.FrozenGuard.widen(networkMemory.freezes.frozen(com.example.vpn.smart.NetworkKey.current(this)), pool)
        val eligible = com.example.vpn.smart.ServerRace.rank(pool, exclude = exclude + frozen, limit = com.example.vpn.smart.ServerRace.FULL_LIMIT)
        val wave = com.example.vpn.netaware.NetworkAware.firstWave(eligible, prof, now, exclude = exclude,
            width = com.example.vpn.netaware.ConnectBudget.MAX_RACE_WIDTH, bonus = autopilotBonus(routeKey))
        val udpFiltered = prof.udpFiltered(now)
        // MAXIMUS Autopilot: the warm standby (proven seconds ago) first; paths resting on this network after a death or a
        // rotation left out while others exist; diverse from the dead path (not the same host + SNI + protocol + carrier);
        // never a plain or insecure path.
        val standby = warmStandby.usable(routeKey, _vpnState.value.activeProfile?.effectiveFingerprint)?.owner
            ?.takeIf { it.id !in exclude && it.id !in frozen }
        val dead = _vpnState.value.activeProfile
        val ranked = com.example.vpn.autopilot.BurnedRoutes.shared.usable(routeKey,
            com.example.vpn.autopilot.PathSafety.forBackup(wave.ranking.eligible.map { it.candidate.item }).first) { it.effectiveFingerprint }
        val diverse = com.example.vpn.autopilot.DiversityGuard.order(ranked,
            dead?.let { com.example.vpn.autopilot.DiversityGuard.signatureOf(it) }, null, com.example.vpn.autopilot.DiversityGuard::signatureOf)
        val firstSafe = first.takeIf { com.example.vpn.autopilot.PathSafety.backupEligible(it) { p -> com.example.vpn.sidecar.Sidecars.isEngineProfile(p) } }
        return com.example.vpn.netaware.MakeBeforeBreak.candidates(standby ?: firstSafe, listOfNotNull(firstSafe.takeIf { standby != null }) + diverse,
            exclude + frozen, id = { it.id },
            skip = { p ->
                com.example.vpn.sidecar.Sidecars.isEngineProfile(p) ||
                    (udpFiltered && com.example.vpn.netaware.PathFamily.of(p) == com.example.vpn.netaware.PathFamily.Family.UDP)
            })
    }

    // ---- MAXIMUS Autopilot (issue #463 follow-up) -------------------------------------------------------------------

    /** Least time between two throughput readings written to the network profile (each write persists it). */
    private val THROUGHPUT_RECORD_MS = 60_000L

    /** The connected loop (rotation, warm standby, throughput samples) of the running Smart session; null otherwise. */
    @Volatile private var autopilotJob: Job? = null

    /** A path proven seconds ago on a hard network, ready for a failover or a rotation ([com.example.vpn.autopilot.WarmStandby]). */
    private val warmStandby = com.example.vpn.autopilot.WarmStandby<VlessProfile>()

    /** What a hot swap needs from the connected session: its paths and how it adopts a new one. Null when none is connected. */
    private class SwapHost(
        val running: () -> VlessProfile,
        val owner: () -> VlessProfile,
        val settings: AppSettings,
        val adopt: (owner: VlessProfile, path: VlessProfile, deadMs: Long) -> Unit
    )
    @Volatile private var swapHost: SwapHost? = null

    /** Candidates no DNS rung answered during the last race: kept for the clean-IP / DNS-tunnel rungs (never silently dropped). */
    @Volatile private var unresolvedForRescue: List<VlessProfile> = emptyList()

    private fun stopAutopilot() {
        autopilotJob?.cancel()
        autopilotJob = null
        swapHost = null
        com.example.vpn.autopilot.AutopilotStatus.update {
            it.copy(phase = if (it.phase == com.example.vpn.autopilot.AutopilotStatus.Phase.OFF) it.phase
                else com.example.vpn.autopilot.AutopilotStatus.Phase.IDLE, standbyReady = false)
        }
    }

    // ---- Autopilot v2 -----------------------------------------------------------------------------------------------

    /** What the connect-time check measured, and on which network ([com.example.vpn.autopilot.NetworkConditions]). */
    @Volatile private var autopilotConditions: Pair<String, com.example.vpn.autopilot.NetworkConditions>? = null

    /** The Autopilot setting (on unless the user turned it off). */
    private fun autopilotOn(): Boolean = runCatching { settingsRepository.getSettings().autopilotEnabled }.getOrDefault(true)

    /**
     * Build 229: per-network precision ranker (quarantine ladder, lossy paths behind clean ones) and, when the
     * international link is cut (NIN), the user's relay / reverse, XDRIVE (direct mode only) and DNS carriers first
     * ([com.example.vpn.autopilot.NinCarrierOrder]). Off with the Autopilot setting; never drops a config.
     */
    private fun carrierOrder(list: List<VlessProfile>, routeNetwork: String): List<VlessProfile> {
        if (!autopilotOn()) return list
        return runCatching {
            val conditions = autopilotConditions?.takeIf { it.first == routeNetwork }?.second
            val re = com.example.vpn.autopilot.NinCarrierOrder.apply(list, routeNetwork, conditions,
                carrierOf = { p -> com.example.vpn.tunnels.CarrierType.ofLocal(pathKindOf(p),
                    xdrive = com.example.vpn.engine.XDriveImport.isXDrive(p)) },
                key = { p -> p.id }, xdriveDirect = com.example.vpn.tunnels.XDriveDirect.enabled())
            if (re != list) com.example.vpn.netaware.NetworkDecisionLog.record("autopilot",
                (if (com.example.vpn.autopilot.NinCarrierOrder.ninActive(conditions)) "NIN carrier order: " else "ranker order: ") +
                    re.take(5).joinToString("; ") { com.example.core.SecretRedactor.redact(it.name) })
            re
        }.getOrDefault(list)
    }

    /** The [com.example.vpn.autopilot.PathKind] of [p]; the engine and DNS-tunnel checks never throw. */
    private fun pathKindOf(p: VlessProfile): com.example.vpn.autopilot.PathKind = com.example.vpn.autopilot.PathKind.of(p,
        engineProfile = runCatching { com.example.vpn.sidecar.Sidecars.isEngineProfile(p) }.getOrDefault(false),
        dnsTunnel = runCatching { com.example.vpn.ServerTester.isDnsTunnel(p) }.getOrDefault(false))

    /**
     * The Autopilot's score points for each config on [network] ([com.example.vpn.autopilot.AutopilotScore]): zero when the
     * setting is off. Conditions count only when measured on this network in the last
     * [com.example.vpn.autopilot.EchDoh.FRESH_MS].
     */
    private fun autopilotBonus(network: String): (VlessProfile) -> Double {
        if (!autopilotOn()) return { 0.0 }
        val now = System.currentTimeMillis()
        val prof = runCatching { networkMemory.profiles.profile(network) }.getOrNull() ?: return { 0.0 }
        val conditions = autopilotConditions?.takeIf { it.first == network && now - it.second.measuredAt in 0 until
            com.example.vpn.autopilot.EchDoh.FRESH_MS }?.second
        return { p ->
            val kind = pathKindOf(p)
            val parts = com.example.vpn.autopilot.AutopilotScore.parts(kind, prof.configs[p.effectiveFingerprint], prof, conditions, now)
            // On-device agent: what it learned for this path's arm in this network's context (±15 points, inside the clamp).
            parts.copy(agent = com.example.vpn.agent.AiAgent.advice(network, p, kind, parts.conditions)).total
        }
    }

    /** Autopilot v2: files the connect-time check of [network] for the ranking, the ECH resolver and the status line. */
    private fun observeConditions(network: String, measured: com.example.vpn.smart.NetworkCapabilityProfile?,
                                  timing: com.example.vpn.autopilot.NetworkConditions.LinkTiming?, tookMs: Long) {
        runCatching {
            val reading = measured?.let { m ->
                val summary = com.example.vpn.smart.NetworkClassifier.summarize(m)
                com.example.vpn.autopilot.NetworkConditions.Reading(
                    transport = m.transport, udpBlocked = summary.udpBlocked,
                    udpOpen = summary.udp == com.example.vpn.smart.NetworkClassifier.Udp.OPEN,
                    cloudflareReachable = m.cloudflareReachable, sniFiltered = m.sniFiltered, dnsManipulated = m.dnsManipulated,
                    internationalOk = m.internationalOk, internationalTried = m.internationalTried, domesticReachable = m.domesticReachable)
            }
            val conditions = com.example.vpn.autopilot.NetworkConditions.from(reading, timing, System.currentTimeMillis())
            autopilotConditions = network to conditions
            com.example.vpn.agent.AiAgent.onConditions(network, conditions)
            com.example.vpn.autopilot.EchDoh.record(network, conditions)
            com.example.vpn.autopilot.AutopilotStatus.conditions(conditions)
            com.example.vpn.autopilot.AutopilotStatus.phase(com.example.vpn.autopilot.AutopilotStatus.Phase.TESTING)
            if (conditions.whitelist) {
                // A whitelist is the heaviest filtering there is: the network profile learns it (UDP / DNS verdicts unchanged).
                networkMemory.profiles.recordHeavy(network, true)
            }
            val line = "${com.example.vpn.netaware.NetworkAware.label(network)}: ${conditions.line()} (${tookMs} ms)"
            XrayLogManager.i("AUTOPILOT", "Network check: $line")
            com.example.vpn.netaware.NetworkDecisionLog.record("autopilot", "network check: $line")
        }
    }

    /**
     * Step 1 of the ladder for [hostName]: a fresh answer this network gave ([com.example.vpn.autopilot.HostPrefetch]), then,
     * where this network's DNS is broken, the address verified by real traffic here ([com.example.vpn.netaware.ResolvedAddressBook]).
     * Not for XHTTP split configs (their download host has its own lookup) nor literal addresses. Null: go on down the ladder.
     */
    private fun autopilotCachedEndpoint(profile: VlessProfile, hostName: String): VlessProfile? = runCatching {
        if (hostName.isBlank() || isLiteralIp(hostName) || com.example.xray.XhttpSplit.downloadHostName(profile) != null) return@runCatching null
        val network = com.example.vpn.netaware.NetworkAware.key(this)
        val hit = com.example.vpn.autopilot.HostPrefetch.shared.fresh(network, hostName)
        val usesTls = profile.security.equals("tls", true) || profile.security.equals("reality", true)
        val address = hit?.address ?: if (usesTls && networkMemory.profiles.profile(network).dnsBroken(System.currentTimeMillis()))
            networkMemory.addresses.lookup(network, hostName)?.also { lastLadderStep = com.example.vpn.netaware.ResolveLadder.Step.CACHE }
            else null
        address ?: return@runCatching null
        resolvedHosts[hostName.lowercase()] = address
        com.example.vpn.smart.RouteRecipe.pinEndpoint(profile, address)
    }.getOrNull()

    /**
     * Resolves every distinct host of [profiles] (and WARP's account API names) at once through the DNS ladder, bounded
     * by [com.example.vpn.netaware.ConnectBudget.RESOLVE_MS] per host and in all, so the race, a failover and a rotation
     * find their answers ready ([com.example.vpn.autopilot.HostPrefetch]). Stop ends it at once. Returns how many hosts answered.
     */
    private suspend fun prefetchHosts(profiles: List<VlessProfile>, withWarpApi: Boolean = true): Int {
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val network = com.example.vpn.netaware.NetworkAware.key(this)
        val byHost = profiles.filter { it.profileType != ProfileType.XRAY_JSON && !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
            .groupBy { com.example.vpn.autopilot.HostPrefetch.normalize(it.address) }
            .filterKeys { it.isNotEmpty() && !isLiteralIp(it) }
            .filterKeys { com.example.vpn.autopilot.HostPrefetch.shared.fresh(network, it) == null }
        val probes = byHost.values.map { it.first() } + if (!withWarpApi) emptyList() else
            com.example.vpn.autopilot.HostPrefetch.WARP_API_HOSTS
                .filter { com.example.vpn.autopilot.HostPrefetch.shared.fresh(network, it) == null }
                .map { VlessProfile(id = "warp-api-$it", name = "WARP API", address = it, port = 443, uuid = "", security = "tls", sni = it) }
        if (probes.isEmpty()) return 0
        val race = com.example.vpn.netaware.BudgetedRace<VlessProfile>(perRacerMs = com.example.vpn.netaware.ConnectBudget.RESOLVE_MS,
            totalMs = com.example.vpn.netaware.ConnectBudget.RESOLVE_MS + 1_000L)
        val answers = race.settle(probes.map { p ->
            com.example.vpn.netaware.BudgetedRace.Racer<VlessProfile>(com.example.core.SecretRedactor.redact(p.name)) {
                kotlinx.coroutines.runInterruptible(Dispatchers.IO) { runCatching { resolveEndpoint(p) }.getOrNull() }
            }
        }) { job?.isActive == false }
        val ok = answers.count { it != null }
        com.example.vpn.netaware.NetworkDecisionLog.record("dns", "prefetch: $ok of ${probes.size} host(s) answered in parallel")
        return ok
    }

    /**
     * The pool the Autopilot picks the next path from on [network]: the saved configs of this session's group, scored for
     * this network (last good first, UDP last or left out where filtered), without engine programs, plain or insecure paths
     * and frozen servers.
     */
    private suspend fun autopilotPool(network: String): List<VlessProfile> {
        val now = System.currentTimeMillis()
        val prof = networkMemory.profiles.profile(network)
        val saved = serverRepository.getAllProfilesOnce().filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
        val pool = com.example.vpn.smart.SubscriptionGroup.limit(saved, smartGroup)
        val frozen = com.example.vpn.smart.FrozenGuard.widen(networkMemory.freezes.frozen(com.example.vpn.smart.NetworkKey.current(this)), pool)
        val eligible = com.example.vpn.smart.ServerRace.rank(pool, exclude = frozen, limit = com.example.vpn.smart.ServerRace.FULL_LIMIT)
        val wave = com.example.vpn.netaware.NetworkAware.firstWave(eligible, prof, now, bonus = autopilotBonus(network))
        return com.example.vpn.autopilot.PathSafety.forBackup(wave.ranking.eligible.map { it.candidate.item }).first
    }

    /**
     * Switches the running session to a verified replacement. Behind the same TUN when [com.example.vpn.autopilot.CoreSwap]
     * allows it (only the core restarts); otherwise it is handed to the connect path, which rebuilds the TUN on the
     * verified path (no search) the way the failover does.
     */
    private suspend fun autopilotSwitch(owner: VlessProfile, path: VlessProfile, latencyMs: Long, ticket: Long,
                                        why: String): com.example.vpn.autopilot.AutopilotLoop.SwitchResult {
        val leaving = swapHost?.owner?.invoke()?.id
        com.example.vpn.autopilot.AutopilotStatus.phase(com.example.vpn.autopilot.AutopilotStatus.Phase.SWITCHING)
        val swapped = try { hotSwapCore(owner, path, why) } finally {
            com.example.vpn.autopilot.AutopilotStatus.phase(com.example.vpn.autopilot.AutopilotStatus.Phase.PROTECTING)
        }
        if (swapped == HotSwap.SWAPPED) runCatching { com.example.vpn.autopilot.AutopilotStatus.update { it.copy(kind = pathKindOf(owner).code) } }
        runCatching { com.example.vpn.agent.AiAgent.onSwitch(com.example.vpn.netaware.NetworkAware.key(this), leaving,
            owner.effectiveFingerprint, swapped.name.lowercase(), why) }
        when (swapped) {
            HotSwap.SWAPPED -> return com.example.vpn.autopilot.AutopilotLoop.SwitchResult.SWAPPED
            HotSwap.FAILED -> {
                if (leaving != null) runCatching { com.example.vpn.autopilot.ChurnGuard.shared.record(leaving, owner.id,
                    com.example.vpn.autopilot.ChurnGuard.Outcome.FAILED, fromFailed = false) }
                return com.example.vpn.autopilot.AutopilotLoop.SwitchResult.FAILED
            }
            HotSwap.NOT_ELIGIBLE -> Unit
        }
        if (!lifecycle.isCurrent(ticket) || !lifecycle.tryBeginSwitch()) return com.example.vpn.autopilot.AutopilotLoop.SwitchResult.FAILED
        failoverStarted = true
        connectJob = serviceScope.launch(AttemptTicket(ticket)) {
            try {
                connect(owner, smart = true, ticket = ticket,
                    preverified = com.example.vpn.smart.ServerRace.Winner(path, owner, latencyMs))
            } finally {
                lifecycle.endSwitch()
            }
        }
        return com.example.vpn.autopilot.AutopilotLoop.SwitchResult.HANDED_OFF
    }

    private enum class HotSwap { SWAPPED, FAILED, NOT_ELIGIBLE }

    /**
     * One real request through each of [paths] on a separate test core, for make-before-break and the warm standby.
     * Issue #463 (build 222): libXray refuses that probe while the VPN's own core runs and answered at once, which the
     * preparation then logged as "1 checked in 5-8 ms". When nothing could run, [com.example.vpn.netaware.MakeBeforeBreak.NotRun]
     * is thrown so the non-run is reported as one. Allowing the probe beside the running core is left for a separate change
     * (the core's single-instance guard is not proven safe to lift).
     */
    private suspend fun replacementLatencies(paths: List<VlessProfile>): List<Long?> {
        val outcomes = com.example.vpn.Abandonable.run {
            com.example.xray.RealDelayProbe.measure(paths, com.example.vpn.netaware.ConnectBudget.PER_RACER_SEC)
        }
        com.example.vpn.netaware.ReplacementCheck.notRunReason(outcomes.map {
            (it as? com.example.xray.RealDelayProbe.Outcome.NotRun)?.reason
        })?.let { throw com.example.vpn.netaware.MakeBeforeBreak.NotRun(it) }
        return outcomes.map { (it as? com.example.xray.RealDelayProbe.Outcome.Delay)?.latencyMs }
    }

    /**
     * MAXIMUS Autopilot (P0 item 2): the core swap behind the same TUN. The native Xray core reads the TUN through a
     * duplicate of the app's descriptor and closes only its duplicate when it stops, so the old core is stopped and the new
     * one started on the same descriptor: the interface, routes, DNS and per-app rules never change. The new path must
     * carry a real request through the TUN within [com.example.vpn.autopilot.CoreSwap.HOT_SWAP_BUDGET_MS]; otherwise the old
     * path is started again. Never while a Connect or Disconnect holds the connection lock.
     */
    private suspend fun hotSwapCore(owner: VlessProfile, path: VlessProfile, why: String): HotSwap {
        val host = swapHost ?: return HotSwap.NOT_ELIGIBLE
        if (!connectionMutex.tryLock()) return HotSwap.FAILED
        try {
            val tun = vpnInterface ?: return HotSwap.NOT_ELIGIBLE
            val mtu = tunMtu?.second ?: return HotSwap.NOT_ELIGIBLE
            val engine = activeEngine as? NativeTunVpnEngine ?: return HotSwap.NOT_ELIGIBLE
            val nextMtu = if (path.protocolType == com.example.data.model.ProtocolType.WIREGUARD) -1 else mtu
            val decision = com.example.vpn.autopilot.CoreSwap.decide(
                com.example.vpn.autopilot.CoreSwap.Running(tunOpen = true, nativeXray = activeEngine === XrayEngineImpl.instance,
                    engineProgram = sidecar != null, chain = routeEngines.isNotEmpty(), overlay = antiSanctionSession,
                    amnezia = false, mtu = mtu),
                com.example.vpn.autopilot.CoreSwap.Next(
                    runsOnNativeXray = path.profileType != ProfileType.XRAY_JSON &&
                        EngineSelectionPolicy.select(path) == EngineSelectionPolicy.Runtime.XRAY &&
                        !com.example.vpn.engine.AmneziaNativeEngine.handles(path),
                    needsEngineProgram = com.example.vpn.sidecar.Sidecars.isEngineProfile(owner) ||
                        com.example.vpn.sidecar.Sidecars.forProfile(path) != null || com.example.vpn.sidecar.ForkXraySidecar.applies(path),
                    needsChain = com.example.vpn.sidecar.ChainRunner.readChain(path) != null,
                    needsOverlay = com.example.vpn.antisanction.AntiSanctionChain.handles(owner),
                    mtu = nextMtu))
            if (decision.mode != com.example.vpn.autopilot.CoreSwap.Mode.HOT_SWAP) {
                XrayLogManager.i("AUTOPILOT", "Switch rebuilds the tunnel: ${decision.why}.")
                return HotSwap.NOT_ELIGIBLE
            }
            val old = host.running()
            val settings = host.settings.copy(mtu = mtu)
            val began = System.currentTimeMillis()
            val label = com.example.core.SecretRedactor.redact(owner.name)
            val started = withContext(Dispatchers.IO) {
                activeEngine.stop()
                // An older core that closed the app's own descriptor leaves nothing to restart on: the TUN is rebuilt instead.
                val alive = runCatching { android.system.Os.fstat(tun.fileDescriptor); true }.getOrDefault(false)
                if (!alive) null else engine.startWithTun(path, settings, tun.fd) { fd -> safeProtectFd(fd) }
            }
            if (started == null) {
                XrayLogManager.w("AUTOPILOT", "The TUN descriptor did not survive the core stop; rebuilding the tunnel on $label.")
                return HotSwap.NOT_ELIGIBLE
            }
            val small = started is com.example.core.AppResult.Success &&
                withTimeoutOrNull(com.example.vpn.autopilot.CoreSwap.HOT_SWAP_BUDGET_MS) { runCatching { routeLatency() }.getOrNull() } != null
            // Issue #463 (build 222): one small request proves too little on a throttled line. Each swap must also carry a
            // bulk download through the kept TUN (the bulk gate's references, the next one when one is unreachable);
            // 0 B or a ~16 KB freeze fails the swap and the previous path comes back.
            val bulk = if (!small) null else withTimeoutOrNull(com.example.vpn.autopilot.CoreSwap.BULK_VERIFY_BUDGET_MS) {
                kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                    com.example.vpn.smart.BulkGate.decisive(com.example.vpn.verify.TrafficCheck(
                        com.example.vpn.verify.RouteDialers.vpn(this@RayVpnService),
                        stepTimeoutMs = com.example.vpn.smart.BulkGate.STEP_MS).gateDownloads())
                }
            } ?: if (small) com.example.vpn.smart.BulkGate.Read.Cut(0, com.example.vpn.autopilot.CoreSwap.BULK_VERIFY_BUDGET_MS, true,
                com.example.vpn.autopilot.CoreSwap.BULK_VERIFY_BUDGET_MS) else null
            val carried = small && com.example.vpn.autopilot.CoreSwap.bulkAccepts(bulk?.let { com.example.vpn.smart.BulkGate.verdict(it) })
            val deadMs = System.currentTimeMillis() - began
            bulk?.let { XrayLogManager.i("AUTOPILOT", "Swap to $label, bulk check: ${com.example.vpn.smart.BulkGate.describe(it)}.") }
            if (!carried) {
                XrayLogManager.w("AUTOPILOT", "$label did not carry ${if (small) "a bulk download" else "traffic"} behind the kept TUN " +
                    "($deadMs ms); restarting the previous path.")
                withContext(Dispatchers.IO) {
                    activeEngine.stop()
                    engine.startWithTun(old, settings, tun.fd) { fd -> safeProtectFd(fd) }
                }
                return HotSwap.FAILED
            }
            host.adopt(owner, path, deadMs)
            XrayLogManager.i("AUTOPILOT", "Switched to $label behind the same TUN ($why): traffic again after $deadMs ms; the tunnel " +
                "interface was never closed.")
            com.example.vpn.netaware.NetworkDecisionLog.record("autopilot", "hot swap to $label ($why): dead window $deadMs ms, TUN kept")
            return HotSwap.SWAPPED
        } finally {
            connectionMutex.unlock()
        }
    }

    /** The watchdog declared [running] dead after it had carried traffic: the network profile penalises it (issue #463). */
    private fun recordMidSessionDeath(running: VlessProfile) {
        runCatching {
            val network = com.example.vpn.netaware.NetworkAware.key(this)
            val owner = _vpnState.value.activeProfile ?: running
            val sessionMs = _vpnState.value.verifiedAt?.let { System.currentTimeMillis() - it }
            val family = com.example.vpn.netaware.PathFamily.of(running)
            // MAXIMUS Autopilot: the time and volume this path carried before it died teach the rotation timer this
            // network's kill window; the route rests here for at least 10 minutes (longer after a death).
            val bytes = _vpnState.value.let { it.downloadBytes + it.uploadBytes }.takeIf { it > 0 }
            networkMemory.profiles.recordMidSessionDeath(network, owner.effectiveFingerprint, family, sessionMs, bytes,
                kind = pathKindOf(owner).code)
            com.example.vpn.autopilot.BurnedRoutes.shared.burn(network, owner.effectiveFingerprint, com.example.vpn.autopilot.BurnedRoutes.Why.DIED)
            warmStandby.recheck(owner.effectiveFingerprint, null)
            com.example.vpn.netaware.NetworkDecisionLog.record("learn", "${com.example.core.SecretRedactor.redact(owner.name)} " +
                "(${family.name.lowercase()}) died mid-session after ${(sessionMs ?: 0L) / 1000} s on " +
                "${com.example.vpn.netaware.NetworkAware.label(network)}; penalised there" +
                if (family == com.example.vpn.netaware.PathFamily.Family.UDP) "; UDP marked filtered" else "")
        }
    }

    /**
     * Starts the engine program for [profile] and returns the profile Xray runs instead: a SOCKS5
     * outbound to that program. If the program dies later, Xray's proxy stops answering and traffic
     * stays blocked until failover picks another path.
     */
    private suspend fun startSidecar(engine: com.example.vpn.sidecar.SidecarEngine, profile: VlessProfile, settings: AppSettings,
                                     /** Automatic Aether's verified fallback on this network, when it may hand over to it. */
                                     aetherFallback: com.example.vpn.smart.VerifiedWinnerBook.Winner? = null): VlessProfile =
        // Build 184: Shir o Khorshid's multi-CDN scan (verified TLS only) runs first, in this coroutine, so the user's Stop
        // or a newer attempt cancels it; at most once per network per ShirokhorshidCdnRoutes.TTL_MS.
        (if (engine.id == com.example.vpn.sidecar.ShirokhorshidSidecar.ID) scanShirokhorshidRoutes(profile) else Unit).let {
        kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
            // Cancellation interrupts native readiness waits as well as the HTTPS test.
            // A plain withContext(IO) does not interrupt these blocking operations.
            sidecar?.stop()
            sidecar = null
            // The recovery test just ran this engine and it carried real requests: take it over as it is.
            com.example.vpn.sidecar.EngineHandoff.take(profile.id, engine.id, settings.operationalMode)?.let { kept ->
                sidecar = kept.engine
                XrayLogManager.i("VPN", "Engine ${engine.id} kept running from the recovery test; no second start-up")
                watchSidecar(engine, kept.engine)
                registerWarpThroughCarrier(engine.id, kept.engine, kept.context, kept.launch, settings)
                relayedCarrier = isRelayedCarrier(profile)
                return@runInterruptible com.example.vpn.sidecar.SidecarChain.xrayProfile(profile, kept.context, kept.launch)
            }
            val executable = com.example.vpn.sidecar.Sidecars.executable(engine)
                ?: error("The ${engine.id} engine is not included in this build for this phone")
            val workDir = java.io.File(noBackupFilesDir, "engines/${engine.id}").apply { mkdirs() }
            val context = com.example.vpn.sidecar.SidecarContext(
                workDir = workDir,
                executable = executable,
                socksPort = com.example.vpn.sidecar.Sidecars.freeLoopbackPort(),
                socksUser = com.example.vpn.sidecar.Sidecars.randomToken(9),
                socksPass = com.example.vpn.sidecar.Sidecars.randomToken(),
                mode = settings.operationalMode
            )
            val managed = engine.id in setOf(com.example.vpn.sidecar.AetherSidecar.ID, com.example.vpn.sidecar.ServerlessSidecar.ID)
            if (managed) showForegroundNotification("Testing the ${engine.id} connection...")
            val connectionOwner = connectJob
            // Network measurements are admissible only for the current physical link
            // and for a short freshness window. Never apply them to a different SIM/Wi-Fi.
            val measured = if (engine.id == com.example.vpn.sidecar.AetherSidecar.ID)
                com.example.vpn.smart.NetworkEnvironment.freshEvidence(
                    com.example.vpn.smart.NetworkCapabilityDetector.last,
                    com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService),
                    System.currentTimeMillis())
            else null
            // Same reading for Connect, the Connections page test and the LAB probe (ConnectionEngineRunner.linkHints).
            val hints = com.example.vpn.connections.ConnectionEngineRunner.linkHints(measured)
            // Build 181 (A2): a phone with no global IPv6 address on its link never tries Aether's IPv6 lanes.
            val linkGlobalIpv6 = runCatching { com.example.RayApplication.instance.recoveryContext(
                com.example.vpn.connections.BuiltinMethodMemory.network()).ipv6 }.getOrNull()
            val ipv4Only = com.example.vpn.connections.ConnectionEngineRunner.noIpv6(hints.ipv4Only, linkGlobalIpv6)
            // Build 167: automatic Aether on a network with no fresh reading. One cheap Cloudflare TLS handshake on the
            // physical link first (≤ ~6 s); a filtered result gets the fixed filtered-link budgets and WireGuard first.
            // Build 171: also for a carrier the user picked (MASQUE HTTP/2) while WARP's data plane is held here, so its
            // run can stop at once on a still-filtered link instead of a 180 s scan.
            val holdHere = engine.id == com.example.vpn.sidecar.AetherSidecar.ID && runCatching {
                com.example.vpn.connections.WarpDataPlaneHold.blocked(com.example.vpn.connections.BuiltinMethodMemory.network())
            }.getOrDefault(false)
            val quickCloudflare = if (engine.id == com.example.vpn.sidecar.AetherSidecar.ID && measured == null &&
                (holdHere || com.example.vpn.engine.ProfileExtras.read(profile).optString("carrier", "auto") == "auto")) runCatching {
                com.example.vpn.smart.NetworkCapabilityDetector.quickCloudflareTls(this@RayVpnService)
            }.getOrNull().also { cf ->
                com.example.vpn.diagnostics.events.EventLog.event("aether.cf_quick", attributes = mapOf(
                    "result" to when (cf) { true -> "reachable"; false -> "filtered"; null -> "not_measured" }))
            } else null
            val preferWireGuard = hints.cloudflareFiltered || quickCloudflare == false
            // A saved server that carried verified traffic on this same network: Aether can carry WARP through it
            // when the carrier drops WARP's own data (ConnectionEngineRunner.relayed).
            // The exit hop dials it the way it verified: the recipe's pinned address (e.g. a clean CDN address) and
            // its stealth alternate, never a fresh lookup of the name that may land on a filtered address.
            val relayNetwork = if (engine.id == com.example.vpn.sidecar.AetherSidecar.ID)
                runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }.getOrNull() else null
            // The background relay switch hands over the exit it just verified; Aether uses exactly that one here.
            val verifiedExit = aetherRelayExit?.takeIf { relayNetwork != null && it.network == relayNetwork }
            val relayRoute = if (verifiedExit == null && relayNetwork != null) runCatching {
                networkMemory.routes.forNetwork(relayNetwork)
                    .firstOrNull { r -> r.recoveryKey == null &&
                        com.example.vpn.sidecar.BuiltinExitNode.loadProfile?.invoke(r.profileId)
                            ?.takeIf { it.effectiveFingerprint == r.profileFingerprint }
                            ?.let(com.example.vpn.sidecar.BuiltinExitNode::eligible) == true }
            }.getOrNull() else null
            // The user's own Aether pick runs Aether alone: WARP through a saved server is another path (ManualEnginePick).
            val relayExitNode = ManualEnginePick.savedServerRelay(manual = exactSession, exitNode = verifiedExit?.profileId ?: relayRoute?.profileId)
            val relayExitRoute = verifiedExit?.route
                ?: com.example.vpn.sidecar.BuiltinExitNode.Route(relayRoute?.endpoint, relayRoute?.variantKey)
            val metered = hints.metered || runCatching { connectivityManager?.isActiveNetworkMetered }.getOrNull() == true
            // cf=0 as Smart Connect reads it (SmartConnectPlan.cloudflareBlocked): a gateway-scan failure then holds WARP's
            // data plane on this network (WarpDataPlaneHold). The power button's own Aether run is manual: never refused.
            // Build 179 (N11): also a cf=0 remembered on this network (CloudflareFilterMemory): an explicit carrier pick
            // (MASQUE-in-MASQUE, Aether → Tor) measures nothing itself and ran 182-201 s without the promised short check.
            val cfBlocked = relayNetwork != null && runCatching {
                val now = System.currentTimeMillis()
                val last = com.example.vpn.smart.NetworkCapabilityDetector.last
                val fresh = com.example.vpn.smart.SmartConnectPlan.freshReading(last, relayNetwork, now) != null
                com.example.vpn.connections.CloudflareFilterMemory.knownNow(relayNetwork,
                    freshFiltered = preferWireGuard || com.example.vpn.smart.SmartConnectPlan.cloudflareBlocked(last, relayNetwork, now),
                    freshReachable = !preferWireGuard && (quickCloudflare == true || fresh && last?.cloudflareReachable == true), now = now)
            }.getOrDefault(false) || preferWireGuard
            // Build 177: Aether sat on "tunnel created" for 93 s and Serverless tested carriers silently for 33.6 s. The
            // carrier test is a stage of its own, with the limit the connect deadline really applies.
            val carrierTestStartedAt = System.currentTimeMillis()
            // Build 178: the user's own Aether pick with cf=0 known here gets one short check; the stage says so up front.
            val cfManualBudget = com.example.vpn.connections.ConnectionEngineRunner.cfFilteredManualBudgetMs(engine.id,
                manual = exactSession, cloudflareBlocked = cfBlocked, relayOnly = false,
                carrier = com.example.vpn.engine.ProfileExtras.read(profile).optString("carrier", "auto"),
                network = com.example.vpn.smart.NetworkClassifier.summarize(measured))
            // Build 179: "ready within 80s" here, then "ready within 60s" from the ladder (its real window). With the cf=0
            // short check the ladder's own line gives the one number (it includes the IPv6-first step when that runs).
            if (managed) com.example.vpn.diagnostics.EngineStages.record(engine.id, "engine starting",
                if (cfManualBudget != null && !com.example.vpn.sidecar.LanternRelayHop.requested(
                        com.example.vpn.engine.ProfileExtras.read(profile))) ConnectDeadline.carrierTestShortCheckText(engine.id)
                else ConnectDeadline.carrierTestText(engine.id,
                    runCatching { ConnectDeadline.budgetMs(profile, manual = exactSession) }.getOrDefault(ConnectDeadline.ENGINE_MS)))
            val started = if (managed) com.example.vpn.connections.ConnectionEngineRunner.start(engine, profile, settings, context,
                ipv4Only = ipv4Only, preferWireGuard = preferWireGuard, relayExitNode = relayExitNode,
                relayExitRoute = relayExitRoute, metered = metered, manual = exactSession, cloudflareBlocked = cfBlocked,
                // WARP through Lantern starts a second engine (Radiance): never for the user's own pick (ManualEnginePick).
                lanternAvailable = ManualEnginePick.lanternHop(manual = exactSession,
                    lanternAvailable = engine.id == com.example.vpn.sidecar.AetherSidecar.ID &&
                        runCatching { com.example.vpn.sidecar.LanternRelayHop.available() }.getOrDefault(false)),
                // Automatic: the path it hands over to. The user's own pick: named in its fast-fail message only.
                verifiedAlternative = aetherFallback?.label() ?: if (engine.id == com.example.vpn.sidecar.AetherSidecar.ID &&
                    exactSession && relayNetwork != null) runCatching {
                    networkMemory.winners.best(relayNetwork, setOf(profile.id))?.label()
                }.getOrNull() else null,
                handOver = aetherFallback != null,
                networkProfile = measured,
                linkGlobalIpv6 = linkGlobalIpv6,
                cancelled = { connectionOwner?.isActive == false }) else null
            var runningProfile = started?.profile ?: profile
            var engineContext = started?.context ?: context
            if (engine.id in com.example.vpn.dns.DnsTunnelResolverOrder.ENGINES) {
                runningProfile = preferVerifiedResolvers(engine, runningProfile)
            }
            if (engine.id == com.example.vpn.sidecar.CottenDnsSidecar.ID) {
                runningProfile = prioritizeDnsTunnelResolvers(engine, runningProfile)
            }
            // Build 178 field report: Shir o Khorshid brought no tunnel up in 120 s on a filtered mobile network. After a failed start on this
            // network the next one runs its CDN-fronted protocols only (same engine; allowed in a manual pick), and back.
            if (engine.id == com.example.vpn.sidecar.ShirokhorshidSidecar.ID && started == null && context.upstreamSocks == null) {
                val shirNet = runCatching { com.example.vpn.connections.BuiltinMethodMemory.network() }.getOrNull()
                val lastFailed = runCatching { com.example.vpn.engine.registry.EngineLedger.shared.lastOutcome(engine.id,
                    ledgerNetwork(), com.example.vpn.sidecar.ShirokhorshidSidecar.FRONTED_MEMORY_MS)?.not() }.getOrNull()
                val fronted = com.example.vpn.sidecar.ShirokhorshidSidecar.nextFronted(lastFailed,
                    com.example.vpn.sidecar.ShirokhorshidSidecar.lastFronted(shirNet))
                com.example.vpn.sidecar.ShirokhorshidSidecar.recordFronted(shirNet, fronted)
                if (fronted) {
                    runningProfile = com.example.vpn.sidecar.PsiphonSidecar.frontedOnly(runningProfile)
                    val why = "CDN-fronted protocols only" + if (lastFailed == true) " (the last start on this network failed)" else ""
                    XrayLogManager.i("VPN", "Shir o Khorshid: $why.")
                    com.example.vpn.diagnostics.EngineStages.record(engine.id, "protocols", why)
                    com.example.vpn.diagnostics.events.EventLog.event("shirokhorshid.fronted", attributes = mapOf("why" to why))
                }
            }
            // 2027-01-01: on a network where UDP abroad is disrupted (measured, or a UDP carrier carried nothing here), direct
            // Psiphon starts with its TCP protocols only (OSSH, TLS-OSSH, meek / CDN-fronted) instead of spending its first
            // window on QUIC first (SmartTiers.Tier.UDP_DISRUPTED).
            val psiphonTcpFirst = started == null && context.upstreamSocks == null &&
                engine.id == com.example.vpn.sidecar.PsiphonSidecar.ID && runCatching {
                    smartTierSignals(com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService)).udpDisrupted
                }.getOrDefault(false)
            val psiphonBase = if (psiphonTcpFirst) com.example.vpn.sidecar.PsiphonSidecar.tcpStartupRetry(profile) ?: profile else profile
            if (psiphonTcpFirst && psiphonBase !== profile) {
                runningProfile = psiphonBase
                XrayLogManager.i("VPN", "Psiphon: UDP abroad is disrupted on this network; starting with its TCP protocols only.")
            }
            var launch = started?.launch ?: engine.prepare(runningProfile, settings, engineContext)
            // Build 184: under Smart Connect a direct Psiphon or Shir o Khorshid start searches up to 3 minutes
            // (SmartLongSearch); the user's own pick and chain hops keep their windows.
            val smartLong = started == null && com.example.vpn.smart.SmartLongSearch.applies(listOf(engine.id),
                smart = smartStarted, manual = exactSession) && context.upstreamSocks == null
            if (smartLong) launch = launch.copy(readyTimeoutMs = com.example.vpn.smart.SmartLongSearch.engineWindowMs(
                launch.readyTimeoutMs, engine.id, smart = true, manual = false))
            showForegroundNotification("Starting the ${engine.id} engine...")
            // One number for the stage text and the connect deadline (build 176: "ready within 120s" while the deadline
            // cut the attempt at 40-60 s). A manual pick gets the engine's own window, announced to the deadline
            // (EngineBudgetHint); Smart Connect shows its own, shorter limit.
            fun recordStarting(readyMs: Long) {
                if (started != null) {
                    // The carrier test already started the engine (build 177: "ready within 15s" after a silent 33.6 s test).
                    com.example.vpn.diagnostics.EngineStages.record(engine.id, "engine starting",
                        ConnectDeadline.carrierChosenText(System.currentTimeMillis() - carrierTestStartedAt))
                    // V1.0.5 (Build 184 device test): Serverless + Lantern's carrier test ended at 45 s and the deadline fired
                    // 0.6 s later, before the traffic check ran. The user's own pick keeps the traffic check's time after
                    // its engine is ready ([ConnectDeadline.readyAfterCarrierTest]).
                    if (exactSession) EngineBudgetHint.announceUntil(ConnectDeadline.readyAfterCarrierTest(System.currentTimeMillis()))
                    return
                }
                if (exactSession) EngineBudgetHint.announce(readyMs)
                com.example.vpn.diagnostics.EngineStages.record(engine.id, "engine starting",
                    ConnectDeadline.startingText(engine.id, readyMs, manual = exactSession,
                        smartBudgetMs = runCatching { ConnectDeadline.budgetMs(profile, manual = false, smart = smartStarted) }.getOrDefault(ConnectDeadline.ENGINE_MS),
                        manualBudgetMs = runCatching { ConnectDeadline.budgetMs(profile, manual = true) }.getOrDefault(ConnectDeadline.ENGINE_MS)))
            }

            fun launchProcess() = com.example.vpn.sidecar.EngineReaper.track(
                engine.startPrepared(runningProfile, settings, launch, engineContext)
                    ?: com.example.vpn.sidecar.SidecarProcess.start(engine.id, launch, workDir, engineContext.socksPort)
            )
            psiphonRegionInUse = null
            // Direct Psiphon on public servers: the egress region by measured quality, inside a bounded budget
            // (PsiphonRegionRun); a region the user fixed is kept and stops at once when Psiphon lists it unavailable.
            val psiphonRegional = started == null && engine.id == com.example.vpn.sidecar.PsiphonSidecar.ID &&
                com.example.vpn.sidecar.PsiphonSidecar.privateId(profile).isEmpty()
            val regionNetwork = if (psiphonRegional) runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }.getOrNull() else null
            val userRegion = if (psiphonRegional) com.example.vpn.sidecar.PsiphonSidecar.region(profile) else ""
            class RegionStart(val running: com.example.vpn.sidecar.RunningEngine) : com.example.vpn.sidecar.PsiphonRegionRun.Start {
                private val notices get() = com.example.vpn.sidecar.EngineReaper.underlying(running) as? com.example.vpn.sidecar.SidecarProcess
                override fun await(timeoutMs: Long, giveUp: () -> Boolean) = running.awaitReadyUnless(timeoutMs, giveUp)
                override fun available() = notices?.psiphonAvailableRegions()
                override fun stage() = notices?.psiphonStage() ?: 0
                override fun connectedRegion() = notices?.psiphonConnectedRegion()
                override fun stop() {
                    running.stop()
                    if (sidecar === running) sidecar = null
                }
            }
            var regionOutcome: com.example.vpn.sidecar.PsiphonRegionRun.Outcome<RegionStart>? = null
            var process: com.example.vpn.sidecar.RunningEngine
            var ready: Boolean
            // Shir o Khorshid's all-protocols phase, when the pick switched to CDN-fronted (ShirokhorshidFrontedRetry).
            var sokFirstPhase: String? = null
            if (psiphonRegional) {
                val remembered = regionNetwork?.let { net -> runCatching { networkMemory.psiphonRegions.ranked(net) }.getOrNull() }.orEmpty()
                // The user's own direct pick on a network where the chain over Lantern is the remembered path: one bounded
                // try, then a fast failure offering the chain (build 173: 240 s before failing).
                val knownBlocked = exactSession && com.example.vpn.connections.PsiphonChainMemory.isDirect(profile) &&
                    com.example.vpn.connections.PsiphonChainMemory.preferChain(regionNetwork)
                val total = com.example.vpn.sidecar.PsiphonRegionPlan.totalBudget(userRegion, launch.readyTimeoutMs,
                    manual = exactSession, knownBlocked = knownBlocked).let { planned ->
                        if (smartLong) com.example.vpn.smart.SmartLongSearch.engineWindowMs(planned, engine.id, smart = true, manual = false)
                        else planned
                    }
                if (knownBlocked) XrayLogManager.i("VPN", "Psiphon: " + com.example.vpn.connections.PsiphonChainMemory.describe(regionNetwork) +
                    "; your direct Psiphon pick still gets its full ${total / 1000}s; Psiphon over Lantern is offered only if it fails.")
                recordStarting(total)
                // A pinned restart leaves the region whose tunnel stopped carrying traffic (PinnedRecovery).
                val avoid = psiphonAvoid?.takeIf { it.first == regionNetwork }?.second.orEmpty()
                psiphonAvoid = null
                val knownAvailable = psiphonLastAvailable?.takeIf { it.first == regionNetwork }?.second.orEmpty()
                var firstStep = true
                // Build 178: where direct Psiphon failed here recently, its CDN-fronted meek protocols lead (same engine).
                val frontedFirst = runCatching { com.example.vpn.connections.PsiphonChainMemory.failedAt(regionNetwork) != null }.getOrDefault(false)
                val outcome = com.example.vpn.sidecar.PsiphonRegionRun().run(userRegion, remembered, total, avoid = avoid,
                    knownAvailable = knownAvailable, frontedFirst = frontedFirst, launch = { step ->
                    val regional = if (step.region == userRegion) psiphonBase
                        else com.example.vpn.engine.ProfileExtras.with(psiphonBase, com.example.vpn.sidecar.PsiphonSidecar.KEY_REGION, step.region)
                    // The TCP-only step of the rotation: the old 120 s TCP retry, now inside the run's budget.
                    val tcpStep = if (step.tcpOnly) com.example.vpn.sidecar.PsiphonSidecar.tcpStartupRetry(regional) ?: regional else regional
                    // Build 178: the CDN-fronted step (same engine: Psiphon's own fronted meek protocols, no region pin).
                    val stepProfile = if (step.fronted) com.example.vpn.sidecar.PsiphonSidecar.frontedOnly(tcpStep) else tcpStep
                    if (!firstStep || stepProfile !== profile) {
                        runningProfile = stepProfile
                        // A stopped process can still be releasing its listener. Never reuse its port.
                        if (!firstStep) engineContext = context.copy(socksPort = com.example.vpn.sidecar.Sidecars.freeLoopbackPort())
                        launch = engine.prepare(runningProfile, settings, engineContext)
                    }
                    firstStep = false
                    val label = step.region.ifEmpty { "any" } + (if (step.tcpOnly) " (TCP only)" else "") +
                        (if (step.fronted) " (CDN-fronted meek)" else "")
                    // Build 177: "region any · up to 70s" moved on at 40 s (anyStalled). Say both numbers.
                    val window = com.example.vpn.sidecar.PsiphonRegionPlan.stepWindowText(step, userRegion)
                    XrayLogManager.i("VPN", "Psiphon: region $label for $window (${step.why}).")
                    com.example.vpn.diagnostics.EngineStages.record(engine.id, "region $label", "$window (${step.why})")
                    com.example.vpn.diagnostics.events.EventLog.event("psiphon.region", attributes = mapOf(
                        "region" to label, "budget.s" to (step.budgetMs / 1000).toString(), "why" to step.why), result = "START")
                    if (!step.any || step.fronted) showForegroundNotification("Psiphon: trying region $label…")
                    RegionStart(launchProcess()).also { sidecar = it.running }
                }, cancelled = { connectionOwner?.isActive == false || !StopFence.admits() })
                regionOutcome = outcome
                if (regionNetwork != null) outcome.attempts.lastOrNull { !it.available.isNullOrEmpty() }?.available?.let {
                    psiphonLastAvailable = regionNetwork to it
                }
                process = requireNotNull(outcome.ready ?: outcome.last).running
                ready = outcome.ready != null
                // What each concrete region did here steers the next start (PsiphonRegionBook).
                if (regionNetwork != null) outcome.attempts.filter { !it.ready && it.step.region.isNotEmpty() }.forEach {
                    runCatching { networkMemory.psiphonRegions.recordFailure(regionNetwork, it.step.region) }
                }
                outcome.winner?.let { w ->
                    val notices = com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess
                    // ConnectedServerRegion can trail the Tunnels notice by a moment.
                    var region = w.connectedRegion ?: notices?.psiphonConnectedRegion()
                    var waited = 0
                    while (region == null && notices != null && waited < 600) { Thread.sleep(50); waited += 50; region = notices.psiphonConnectedRegion() }
                    val code = region ?: w.step.region
                    com.example.vpn.diagnostics.events.EventLog.event("psiphon.region", attributes = mapOf(
                        "region" to code.ifEmpty { "unknown" }, "step" to w.step.region.ifEmpty { "any" },
                        "ready.ms" to w.elapsedMs.toString(), "starts" to outcome.attempts.size.toString()), result = "PASS")
                    if (code.isNotEmpty() && regionNetwork != null) {
                        runCatching { networkMemory.psiphonRegions.recordReady(regionNetwork, code, w.elapsedMs) }
                        psiphonRegionInUse = Triple(regionNetwork, code, profile.id)
                    }
                }
            } else if (com.example.vpn.sidecar.ShirokhorshidFrontedRetry.applies(engine.id, carrierStarted = started != null,
                    chained = context.upstreamSocks != null,
                    alreadyFronted = com.example.vpn.sidecar.PsiphonSidecar.isFrontedOnly(runningProfile))) {
                // Build 179 device test: a server connected, then no tunnel for the whole 120 s. The same pick switches to
                // the CDN-fronted protocols once, inside its own window (ShirokhorshidFrontedRetry).
                val window = launch.readyTimeoutMs
                recordStarting(window)
                val began = System.currentTimeMillis()
                process = launchProcess()
                sidecar = process
                val notices = { (com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess) }
                var stage3Since: Long? = null
                var gaveUp = false
                ready = process.awaitReadyUnless(window) {
                    val now = System.currentTimeMillis()
                    val stage = notices()?.psiphonStage() ?: 0
                    if (stage >= 3 && stage3Since == null) stage3Since = now
                    gaveUp = connectionOwner?.isActive != false && com.example.vpn.sidecar.ShirokhorshidFrontedRetry.giveUp(
                        stage, stage3Since, began, now, window)
                    gaveUp
                }
                if (!ready && gaveUp) {
                    val elapsed = System.currentTimeMillis() - began
                    sokFirstPhase = com.example.vpn.sidecar.ShirokhorshidFrontedRetry.firstPhaseText(elapsed,
                        stage3Since?.let { it - began }, runCatching { notices()?.psiphonDials() }.getOrNull())
                    XrayLogManager.w("VPN", "Shir o Khorshid: ${com.example.vpn.sidecar.ShirokhorshidFrontedRetry.TEXT} (after ${elapsed / 1000}s; $sokFirstPhase).")
                    com.example.vpn.diagnostics.EngineStages.record(engine.id, "protocols",
                        "CDN-fronted only after ${elapsed / 1000}s: a server connected but no tunnel followed")
                    com.example.vpn.diagnostics.events.EventLog.event("shirokhorshid.fronted", attributes = mapOf(
                        "why" to "server connected, no tunnel", "after.s" to (elapsed / 1000).toString()))
                    showForegroundNotification("Shir o Khorshid: trying its CDN-fronted protocols…")
                    process.stop()
                    sidecar = null
                    runningProfile = com.example.vpn.sidecar.PsiphonSidecar.frontedOnly(runningProfile)
                    runCatching { com.example.vpn.sidecar.ShirokhorshidSidecar.recordFronted(
                        com.example.vpn.connections.BuiltinMethodMemory.network(), true) }
                    // A stopped process can still be releasing its listener. Never reuse its port.
                    engineContext = context.copy(socksPort = com.example.vpn.sidecar.Sidecars.freeLoopbackPort())
                    launch = engine.prepare(runningProfile, settings, engineContext)
                    process = launchProcess()
                    sidecar = process
                    ready = process.awaitReady(com.example.vpn.sidecar.ShirokhorshidFrontedRetry.frontedWindowMs(window, elapsed))
                }
            } else {
                recordStarting(launch.readyTimeoutMs)
                process = started?.running ?: launchProcess()
                sidecar = process
                ready = started != null || process.awaitReady(launch.readyTimeoutMs)
            }
            // The automatic-region run already used its whole budget (and the chain over Lantern may follow); a region
            // Psiphon lists as unavailable will not appear over TCP either. A fixed, available region keeps its retry.
            val regionRun = regionOutcome
            val regionAllowsRetry = com.example.vpn.sidecar.PsiphonRegionPlan.tcpRetryAllowed(regionRun != null, userRegion, regionRun?.failure)
            val tcpRetry = if (!ready && engine.id == com.example.vpn.sidecar.PsiphonSidecar.ID && regionAllowsRetry &&
                connectionOwner?.isActive != false) com.example.vpn.sidecar.PsiphonSidecar.tcpStartupRetry(profile) else null
            // What the first (UDP+TCP) start dialed. When it already dialed enough TCP servers with none connecting and
            // the chain over Lantern may take over, the TCP-only retry would repeat those protocols for another 120 s.
            val firstDials = if (tcpRetry != null) (com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess)?.psiphonDials() else null
            val retry = tcpRetry?.takeUnless {
                firstDials != null && com.example.vpn.sidecar.PsiphonSidecar.skipTcpRetry(firstDials,
                    chainAllowed = psiphonChainAllowed && com.example.vpn.connections.PsiphonChainMemory.isDirect(profile))
            }
            if (tcpRetry != null && retry == null) {
                XrayLogManager.w("VPN", "Psiphon: the first start already dialed ${firstDials?.tcp} TCP servers without a " +
                    "connection; skipping the TCP-only retry for Psiphon over Lantern.")
                com.example.vpn.diagnostics.events.EventLog.event("psiphon.tcp_retry_skipped", attributes = mapOf(
                    "dials" to firstDials?.summary().orEmpty(), "next" to "psiphon over lantern"))
            }
            // What the first (UDP+TCP) Psiphon start saw, before the TCP-only retry replaces the process.
            val firstNotices = if (retry != null) (com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess)?.psiphonNotices() else null
            if (retry != null) {
                process.stop()
                sidecar = null
                XrayLogManager.w("VPN", "Psiphon did not establish a tunnel. Retrying once with TCP transports.")
                showForegroundNotification("Retrying Psiphon over TCP…")
                runningProfile = retry
                // A stopped process can still be releasing its listener. Never reuse its port.
                engineContext = context.copy(socksPort = com.example.vpn.sidecar.Sidecars.freeLoopbackPort())
                launch = engine.prepare(runningProfile, settings, engineContext)
                process = launchProcess()
                sidecar = process
                ready = process.awaitReady(launch.readyTimeoutMs)
            }
            if (!ready) {
                process.stop()
                sidecar = null
                val baseHint = regionRun?.failure ?: regionRun?.takeIf { userRegion.isEmpty() }?.let { o ->
                    "Psiphon brought no tunnel up in ${o.attempts.size} start(s) (regions: " +
                        o.attempts.joinToString(", ") { it.step.region.ifEmpty { "any" } } + ") within " +
                        "${o.attempts.sumOf { it.elapsedMs } / 1000}s: " +
                        (process.startupFailure ?: "no readiness signal") }
                    ?: process.startupFailure ?: "No readiness signal; inspect redacted engine logs"
                // Build 180 (A3): the fronted phase's text alone hid what the first (all-protocols) phase dialed.
                val hint = sokFirstPhase?.let { "$baseHint; $it" } ?: baseHint
                com.example.vpn.engine.registry.EngineLedger.shared.failed(engine.id, ledgerNetwork(), "startup failed: $hint")
                val psiphonDirect = engine.id == com.example.vpn.sidecar.PsiphonSidecar.ID &&
                    com.example.vpn.connections.PsiphonChainMemory.isDirect(profile)
                // Next automatic connect on this network starts with Psiphon over Lantern (PsiphonChainMemory).
                if (psiphonDirect) {
                    com.example.vpn.connections.PsiphonChainMemory.recordDirectFailure(ledgerNetwork())
                    psiphonDirectStartFailed = true
                }
                if (engine.id == com.example.vpn.sidecar.ShirokhorshidSidecar.ID) shirokhorshidStartFailed = true
                val notices = (com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess)?.psiphonNotices()
                com.example.vpn.diagnostics.events.EventLog.event("engine.startup.failure",
                    com.example.vpn.diagnostics.events.Severity.ERROR,
                    attributes = buildMap {
                        put("engine.name", engine.id)
                        put("reason", hint)
                        // The last ~20 Psiphon notices (type + whitelisted fields), so a report shows why.
                        notices?.let { put("psiphon.notices", it) }
                        firstNotices?.let { put("psiphon.notices.first_try", it) }
                        // Counts and protocol names only: what was dialed and how far it got (StartupDials.verdict).
                        regionRun?.let { o ->
                            put("psiphon.regions.tried", o.attempts.joinToString(",") { it.step.region.ifEmpty { "any" } })
                            o.attempts.lastOrNull { it.available != null }?.available?.let { put("psiphon.regions.available", it.sorted().joinToString(",")) }
                        }
                        // Shir o Khorshid prints Psiphon's notices too (build 174: its 120 s failures carried none).
                        if (com.example.vpn.sidecar.SidecarProcess.psiphonFamily(engine.id)) {
                            (com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess)?.psiphonDials()?.let {
                                put("psiphon.dials", it.summary())
                                put("psiphon.verdict", it.verdict)
                            }
                            if (retry != null) firstDials?.let { put("psiphon.dials.first_try", it.summary()) }
                            if (regionRun == null) (com.example.vpn.sidecar.EngineReaper.underlying(process) as? com.example.vpn.sidecar.SidecarProcess)
                                ?.psiphonAvailableRegions()?.let { put("psiphon.regions.available.count", it.size.toString()) }
                        }
                    },
                    stage = com.example.vpn.diagnostics.FailureStage.ENGINE_START_FAILED, result = "FAIL")
                com.example.vpn.diagnostics.EngineStages.record(engine.id, "engine start failed", hint, error = true)
                error("The ${engine.id} engine did not start: $hint")
            }
            com.example.vpn.engine.registry.EngineLedger.shared.started(engine.id, ledgerNetwork())
            // Direct Psiphon clears PsiphonChainMemory only once traffic is verified through it (build 173: a direct
            // start came up and then carried nothing for five minutes).
            XrayLogManager.i("VPN", "Engine ${engine.id} is running on a local port")
            com.example.vpn.diagnostics.EngineStages.record(engine.id, "engine ready")
            watchSidecar(engine, process)
            registerWarpThroughCarrier(engine.id, process, engineContext, launch, settings)
            relayedCarrier = isRelayedCarrier(runningProfile)
            return@runInterruptible com.example.vpn.sidecar.SidecarChain.xrayProfile(runningProfile, engineContext, launch)
    } }

    /**
     * Psiphon or Tor carries this connection: once it is verified, register the WireGuard WARP identities
     * through it when none is saved, so a later session on a Cloudflare-filtered network (cf=0) can start
     * WireGuard straight away (AetherIdentityRegistrar). Background, once per 6 h at most, abandoned as soon as
     * this engine stops being the connection's engine.
     */
    private fun registerWarpThroughCarrier(engineId: String, watched: com.example.vpn.sidecar.RunningEngine,
                                           context: com.example.vpn.sidecar.SidecarContext,
                                           launch: com.example.vpn.sidecar.SidecarLaunch, settings: AppSettings) {
        if (engineId !in com.example.vpn.sidecar.AetherIdentityRegistrar.CARRIER_ENGINES) return
        val upstream = runCatching {
            com.example.vpn.sidecar.AetherIdentityRegistrar.upstream(context.socksPort,
                launch.resolvedSocksUser(context.socksUser), launch.resolvedSocksPass(context.socksPass))
        }.getOrNull() ?: return
        serviceScope.launch(Dispatchers.IO) {
            fun current() = sidecar === watched && watched.isAlive
            var waited = 0L
            while (isActive && current() && _vpnState.value.status != ConnectionStatus.CONNECTED && waited < 300_000L) {
                delay(2_000); waited += 2_000
            }
            if (!isActive || !current() || _vpnState.value.status != ConnectionStatus.CONNECTED) return@launch
            delay(com.example.vpn.sidecar.AetherIdentityRegistrar.SETTLE_MS)
            if (!current() || _vpnState.value.status != ConnectionStatus.CONNECTED) return@launch
            try {
                com.example.vpn.sidecar.AetherIdentityRegistrar.lock.withLock {
                    kotlinx.coroutines.runInterruptible {
                        com.example.vpn.sidecar.AetherIdentityRegistrar.registerThroughCarrier(engineId, upstream, settings,
                            stillValid = { current() && _vpnState.value.status == ConnectionStatus.CONNECTED })
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                XrayLogManager.w("BUILTIN", "aether/keys · registration through $engineId could not run: ${e.javaClass.simpleName}")
            }
        }
    }
    /**
     * Before CottenDNS starts: sample up to four configured resolvers in parallel on the underlying link,
     * from this app, which like the engine is outside the VPN. The log then says which resolvers this phone
     * reaches; the engine itself reports an unreachable one only as "UPLOAD_MTU value=0". When none can even
     * be sent to, the connect stops here instead of after the engine's 45 s start-up limit.
     */
    private fun prioritizeDnsTunnelResolvers(engine: com.example.vpn.sidecar.SidecarEngine, profile: VlessProfile): VlessProfile {
        val s = runCatching { com.example.vpn.sidecar.CottenDnsSidecar.settings(profile) }.getOrNull() ?: return profile
        // The question goes over UDP/53: it says nothing about a TCP, DoT or DoH resolver.
        if (s.transport !in setOf("auto", "udp")) return profile
        val resolvers = s.resolvers.take(4)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(resolvers.size)
        val outcomes = try {
            pool.invokeAll(resolvers.map { r ->
                java.util.concurrent.Callable {
                    List(3) { com.example.vpn.sidecar.ResolverReach.check(r, s.domain, timeoutMs = 850) }
                }
            }).map { it.get() }
        } finally {
            pool.shutdownNow()
        }
        resolvers.zip(outcomes).forEach { (r, samples) ->
            val replies = samples.count { it is com.example.vpn.sidecar.ResolverReach.Outcome.Answered }
            XrayLogManager.i("DNS", "Resolver $r replied to $replies/${samples.size} matching DNS queries; tunnel traffic not tested yet.")
        }
        if (s.transport == "udp" && s.resolvers.size == resolvers.size &&
            outcomes.flatten().all { it is com.example.vpn.sidecar.ResolverReach.Outcome.Blocked }) {
            com.example.vpn.engine.registry.EngineLedger.shared.failed(engine.id, ledgerNetwork(), "resolvers unreachable")
            error("None of this config's DNS resolvers can be reached from this phone " +
                "(${(outcomes.first().first() as com.example.vpn.sidecar.ResolverReach.Outcome.Blocked).reason}), so the ${engine.id} engine cannot start")
        }
        val ordered = com.example.vpn.sidecar.ResolverReach.prioritize(s.resolvers, resolvers.zip(outcomes))
        return if (ordered == s.resolvers) profile
            else com.example.vpn.sidecar.CottenDnsSidecar.withSettings(profile, s.copy(resolvers = ordered))
    }

    private val resolverScanRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Puts the resolvers the scanner verified on this network first (config-based profiles: reorder only;
     * profiles left on the engine's default resolver: verified ones are added in front), and starts a
     * background rescan when this network has no fresh scan. The saved profile is never changed.
     */
    private fun preferVerifiedResolvers(engine: com.example.vpn.sidecar.SidecarEngine, profile: VlessProfile): VlessProfile {
        val network = ledgerNetwork()
        val pool = com.example.RayApplication.instance.resolverPool
        val applied = com.example.vpn.dns.DnsTunnelResolverOrder.apply(engine.id, profile, pool.verified(network))
        if (applied.changed) XrayLogManager.i("DNS", "Resolvers verified on this network go first" +
            if (applied.configFree) " (added to the default resolver)" else " (config order otherwise kept)")
        if (pool.needsScan(network) && resolverScanRunning.compareAndSet(false, true)) {
            val configured = dnsTunnelResolverHosts(engine.id, profile)
            serviceScope.launch(Dispatchers.IO) {
                try {
                    val bundled = (0 until 4).flatMap { day ->
                        com.example.vpn.BundledResolvers.labSample(network, System.currentTimeMillis() + day * 86_400_000L)
                    }
                    val ranked = com.example.vpn.dns.ResolverScanner.scan(
                        com.example.vpn.dns.ResolverScanner.candidates(configured, bundled))
                    // A scan that outlived a network change describes the old network: drop it.
                    if (ledgerNetwork() == network) {
                        pool.record(network, ranked)
                        XrayLogManager.i("DNS", "Resolver scan: ${ranked.size} honest resolvers answered on this network" +
                            if (ranked.isEmpty()) "" else ranked.take(3).joinToString(prefix = " (best: ", postfix = ")") { "${it.ip} ${it.score}" })
                    }
                } catch (t: Throwable) {
                    XrayLogManager.w("DNS", "Resolver scan stopped: ${t.message ?: t.javaClass.simpleName}")
                } finally {
                    resolverScanRunning.set(false)
                }
            }
        }
        return applied.profile
    }

    /** The plain-DNS resolver IPs a DNS tunnel profile sends its queries to (DoH endpoints left out). */
    private fun dnsTunnelResolverHosts(engineId: String, profile: VlessProfile): List<String> = runCatching {
        when (engineId) {
            com.example.vpn.sidecar.CottenDnsSidecar.ID -> com.example.vpn.sidecar.CottenDnsSidecar.settings(profile).resolvers
            com.example.vpn.sidecar.SlipstreamSidecar.ID -> com.example.vpn.sidecar.SlipstreamSidecar.settings(profile).resolvers
            else -> com.example.vpn.sidecar.DnsttSidecar.settings(profile).resolvers
                .filter { it.kind != com.example.vpn.sidecar.DnsttSidecar.ResolverKind.DOH }.map { it.address }
        }.map({ com.example.vpn.dns.VerifiedResolverPool.hostOf(it) })
    }.getOrDefault(emptyList())

    /**
     * A DNS tunnel that did not carry traffic: its resolvers leave this network's verified pool and the pool asks for
     * a rescan now ([com.example.vpn.dns.VerifiedResolverPool.reportFailure]), so the next connect, the ladder and
     * failover use resolvers that answer at this hour instead of the morning's list.
     */
    private fun onDnsTunnelFailed(profile: VlessProfile) {
        val engineId = com.example.vpn.sidecar.Sidecars.forProfile(profile)?.id ?: return
        if (engineId !in com.example.vpn.dns.DnsTunnelResolverOrder.ENGINES) return
        val hosts = dnsTunnelResolverHosts(engineId, profile)
        com.example.RayApplication.instance.resolverPool.reportFailure(ledgerNetwork(), hosts)
        XrayLogManager.i("DNS", "DNS tunnel carried no traffic: ${hosts.size} resolver(s) set aside here; resolvers are rescanned on the next connect")
    }

    /** The network key the engine ledger files evidence under (the same one route memory uses). */
    private fun ledgerNetwork(): String = runCatching { com.example.vpn.smart.NetworkIdentity.current(this) }
        .getOrElse { com.example.vpn.smart.NetworkKey.current(this) }

    /** Reports [watched] stopping while it is still the connection's engine. */
    private fun watchSidecar(engine: com.example.vpn.sidecar.SidecarEngine, watched: com.example.vpn.sidecar.RunningEngine) {
        serviceScope.launch(Dispatchers.IO) {
            while (isActive && sidecar === watched && watched.isAlive) delay(1_000)
            if (sidecar === watched) {
                XrayLogManager.w("VPN", "Engine ${engine.id} stopped; traffic stays blocked until another path works")
                failoverManager?.reportTunnelError("engine ${engine.id} stopped")
            }
        }
    }

    /**
     * "رفع تحریم سریع": races the user's FreeSocks nodes directly, through MASQUE HTTP/2 and (later) through Psiphon over
     * Lantern ([com.example.vpn.antisanction.AntiSanctionRace]). The winning entry engine becomes this session's sidecar,
     * so Stop, the engine reaper and network changes treat it like any other engine.
     */
    private suspend fun startAntiSanction(settings: AppSettings): com.example.vpn.antisanction.AntiSanctionSession.Started {
        sidecar?.stop()
        sidecar = null
        val store = com.example.vpn.antisanction.AntiSanctionStore(this)
        val network = com.example.vpn.connections.BuiltinMethodMemory.network()
        val url = store.subscriptionUrl
        val nodes = if (url == null) emptyList() else serverRepository.getAllProfilesOnce().filter { it.sourceSubscription == url }
        val linkIpv6 = runCatching { com.example.RayApplication.instance.recoveryContext(network).ipv6 }.getOrNull() == true
        com.example.vpn.antisanction.AntiSanctionChain.beginSession()
        com.example.vpn.antisanction.AntiSanctionChain.update {
            com.example.vpn.antisanction.AntiSanctionChain.Status(com.example.vpn.antisanction.AntiSanctionChain.Phase.CONNECTING,
                at = System.currentTimeMillis())
        }
        val session = com.example.vpn.antisanction.AntiSanctionSession(settings, java.io.File(noBackupFilesDir, "engines/antisanction"),
            network, linkIpv6, store.restDirect, store.lastGood(network),
            log = { XrayLogManager.i("VPN", it) }, notify = { showForegroundNotification(it) })
        val started = try {
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) { session.start(nodes) }
        } catch (e: Exception) {
            com.example.vpn.antisanction.AntiSanctionChain.update {
                it.copy(phase = com.example.vpn.antisanction.AntiSanctionChain.Phase.FAILED, reason = e.message?.take(200),
                    at = System.currentTimeMillis())
            }
            throw e
        }
        started.carrier?.let { carrier ->
            sidecar = carrier.engine
            val watched = carrier.engine
            serviceScope.launch(Dispatchers.IO) {
                while (isActive && sidecar === watched && watched.isAlive) delay(1_000)
                if (sidecar === watched) {
                    XrayLogManager.w("VPN", "anti-sanction · the ${carrier.label} entry stopped; AI traffic stays blocked until a path works")
                    failoverManager?.reportTunnelError("the anti-sanction entry stopped")
                }
            }
        }
        return started
    }

    /** "رفع تحریم سریع · MASQUE → FreeSocks" etc., for the route line. */
    private fun antiSanctionLabel(started: com.example.vpn.antisanction.AntiSanctionSession.Started): String =
        com.example.vpn.antisanction.AntiSanctionChain.NAME + " · " + when (started.path) {
            com.example.vpn.antisanction.AntiSanctionRace.Path.DIRECT -> "FreeSocks"
            com.example.vpn.antisanction.AntiSanctionRace.Path.CHAIN -> "MASQUE → FreeSocks"
            com.example.vpn.antisanction.AntiSanctionRace.Path.PSIPHON -> "Psiphon → FreeSocks"
            com.example.vpn.antisanction.AntiSanctionRace.Path.PSIPHON_EXIT -> "Psiphon"
        }

    /**
     * The AI check after the traffic check passed: ChatGPT's and Claude's trace through the exit. A failed check (Iran,
     * WARP, a refused country, no answer) fails the connect; the traffic block then stays (the AI kill switch).
     */
    private suspend fun antiSanctionCheck(started: com.example.vpn.antisanction.AntiSanctionSession.Started,
                                          passed: Pair<Long?, com.example.vpn.diagnostics.FailureStage?>):
        Pair<Long?, com.example.vpn.diagnostics.FailureStage?> {
        showForegroundNotification("Checking ChatGPT and Claude through the clean exit...")
        val check = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
            com.example.vpn.antisanction.AntiSanctionSession.aiCheck(started.verify)
        }
        // Gemini has no trace page: one HTTPS answer through the exit says whether it is reached (shown, never fatal).
        val gemini = if (!check.passed) null else kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
            com.example.vpn.antisanction.AntiSanctionSession.geminiCheck(started.verify)
        }
        XrayLogManager.i("VPN", "anti-sanction · AI check: ChatGPT ${check.chatgpt}, Claude ${check.claude}" +
            (gemini?.let { ", Gemini ${if (it == com.example.vpn.antisanction.AiTrace.Verdict.OK) "reached" else "no answer"}" } ?: "") +
            ", exit ${check.country ?: "?"}")
        val network = com.example.vpn.connections.BuiltinMethodMemory.network()
        val store = com.example.vpn.antisanction.AntiSanctionStore(this)
        if (check.passed) started.node?.let {
            store.recordGood(network, com.example.vpn.antisanction.AntiSanctionStore.LastGood(it.id, started.path, System.currentTimeMillis()))
        } else store.forget(network)
        com.example.vpn.antisanction.AntiSanctionChain.update {
            com.example.vpn.antisanction.AntiSanctionChain.Status(
                phase = if (check.passed) com.example.vpn.antisanction.AntiSanctionChain.Phase.CONNECTED
                    else com.example.vpn.antisanction.AntiSanctionChain.Phase.FAILED,
                path = started.path, country = check.country, chatgpt = check.chatgpt, claude = check.claude,
                nodeName = started.node?.name, reason = if (check.passed) null else check.reason.name, at = System.currentTimeMillis(),
                gemini = gemini)
        }
        return if (check.passed) passed else null to com.example.vpn.diagnostics.FailureStage.HTTP_STATUS_INVALID
    }

    /**
     * Starts every hop of a chain and wires each to dial the next (exit hop first). Xray then proxies
     * to the entry hop's SOCKS port exactly as it would a lone engine.
     */
    private fun startChain(chain: com.example.vpn.sidecar.EngineChain.Chain, settings: AppSettings): VlessProfile {
        sidecar?.stop()
        sidecar = null
        val running = com.example.vpn.sidecar.ChainRunner.start(
            chain = chain,
            engineFor = { id -> com.example.vpn.sidecar.Sidecars.ENGINES.firstOrNull { it.id == id } },
            freePort = { com.example.vpn.sidecar.Sidecars.freeLoopbackPort() },
            context = com.example.vpn.sidecar.ChainRunner.ContextFactory { engineId, socksPort, upstream ->
                val engine = com.example.vpn.sidecar.Sidecars.ENGINES.first { it.id == engineId }
                val executable = com.example.vpn.sidecar.Sidecars.executable(engine)
                    ?: error("The $engineId engine is not included in this build for this phone")
                com.example.vpn.sidecar.SidecarContext(
                    workDir = java.io.File(noBackupFilesDir, "engines/chain/$engineId").apply { mkdirs() },
                    executable = executable,
                    socksPort = socksPort,
                    socksUser = com.example.vpn.sidecar.Sidecars.randomToken(9),
                    socksPass = com.example.vpn.sidecar.Sidecars.randomToken(),
                    mode = settings.operationalMode,
                    upstreamSocks = upstream
                )
            },
            start = com.example.vpn.sidecar.ChainRunner.HopStarter { engine, hopProfile, context ->
                showForegroundNotification("Starting the ${engine.id} engine...")
                com.example.vpn.diagnostics.EngineStages.record(engine.id, "chain hop starting")
                val launch = engine.prepare(hopProfile, settings, context)
                // Build 196 Iran retest: a hop no longer stretches the chain's deadline with its own window. Psiphon over
                // Lantern ran 137 s (Psiphon hop: 120 s from its start, + the traffic-check margin) though the pick says
                // 90 s. The chain's own budget (ConnectDeadline: 90 s, Shir o Khorshid chains 140 s, Tor 180 s) holds, and
                // when it runs out the give-up stops every engine (EngineReaper), which ends this hop's wait at once.
                val process = com.example.vpn.sidecar.EngineReaper.track(engine.startPrepared(hopProfile, settings, launch, context)
                    ?: com.example.vpn.sidecar.SidecarProcess.start(engine.id, launch, context.workDir, context.socksPort))
                try {
                    val hopReady = process.awaitReady(launch.readyTimeoutMs)
                    val failure = process.startupFailure
                    // An Aether hop whose fingerprint was left at Auto: its outcome moves this network's pick on, or keeps it.
                    launch.environment[com.example.vpn.sidecar.AetherSidecar.AUTO_FINGERPRINT_ENV]?.let { picked ->
                        if (hopReady || !com.example.vpn.sidecar.SidecarProcess.stoppedByApp(failure)) {
                            val network = com.example.vpn.connections.BuiltinMethodMemory.network()
                            if (hopReady) com.example.vpn.connections.AetherFingerprintBook.win(network, picked)
                            else com.example.vpn.connections.AetherFingerprintBook.fail(network, picked)
                        }
                    }
                    // Stopped by the app (a deadline, a Stop, a newer Connect): not a crash of the hop. Build 176 reported
                    // "exit 141" here: the stop closes the program's output pipe and its shutdown notice then gets SIGPIPE.
                    if (!hopReady && com.example.vpn.sidecar.SidecarProcess.stoppedByApp(failure))
                        com.example.vpn.diagnostics.EngineStages.record(engine.id, "chain hop stopped", failure.orEmpty())
                    else if (!hopReady) com.example.vpn.diagnostics.EngineStages.record(engine.id, "chain hop failed",
                        failure ?: "no readiness signal", error = true)
                    check(hopReady) {
                        process.startupFailure ?: "The ${engine.id} engine did not start"
                    }
                    com.example.vpn.diagnostics.EngineStages.record(engine.id, "chain hop ready")
                    process to launch
                } catch (t: Throwable) {
                    process.stop()
                    throw t
                }
            }
        )
        sidecar = running
        XrayLogManager.i("VPN", "Engine chain is running on a local port")
        val watched = running
        serviceScope.launch(Dispatchers.IO) {
            while (isActive && sidecar === watched && watched.isAlive) delay(1_000)
            if (sidecar === watched) {
                XrayLogManager.w("VPN", "A chain engine stopped; traffic stays blocked until another path works")
                failoverManager?.reportTunnelError("a chain engine stopped")
            }
        }
        return com.example.vpn.sidecar.SidecarChain.xrayProfile(
            running.entryProfile,
            running.entryContext, running.entryLaunch
        )
    }

    /** The WireGuard MTU key this connection uses from the LAB's cache; forgotten when traffic fails with it. */
    @Volatile private var activeMtuKey: com.example.vpn.lab.MtuIntelligence.Key? = null

    /**
     * Runs an engine test (Psiphon, Tor, DNS tunnel, Mihomo) while the blocking interface leaves the app's own
     * sockets out: an engine program cannot protect its sockets, so without this window they would be caught by
     * the blocking interface and every engine would look dead. Other apps stay blocked throughout; the ordinary
     * blocking interface is restored afterwards.
     */
    private suspend fun <T> engineWindow(test: () -> T): T = withContext(Dispatchers.IO) {
        // A failed exemption leaves engine sockets inside the blocking interface.
        // Do not turn that local setup failure into a failed network measurement.
        val open = createBlockingInterface(excludeApp = true)
        val previous = vpnInterface
        vpnInterface = open
        runCatching { previous?.close() }
        try {
            kotlinx.coroutines.runInterruptible { test() }
        } finally {
            if (vpnInterface === open) {
                runCatching { createBlockingInterface() }.getOrNull()?.let { closed ->
                    vpnInterface = closed
                    runCatching { open.close() }
                }
            }
        }
    }

    /**
     * Upkeep beside the traffic block (build 174): after a failed connect this service keeps its blocking interface
     * (fail-closed) until Disconnect, and the background upkeep skipped every measurement because "a VPN" was up. Here
     * the blocking interface is swapped for one that leaves this app's own sockets out while [block] runs, exactly as
     * [engineWindow] does for engine tests; other apps stay blocked throughout. Only when nothing else holds the
     * connection lock (no connect, switch or stop under way) and only a blocking interface is up; a connect or stop
     * that starts meanwhile replaces the interface itself, which ends the window ([block]'s `intact` turns false).
     */
    private val upkeepWindowHost = object : com.example.vpn.automation.OwnVpnWindow.Host {
        override fun blockOnly(): Boolean = holdsBlockOnly()

        override suspend fun <T : Any> outside(block: suspend (intact: () -> Boolean) -> T): T? {
            val open = withContext(Dispatchers.IO) {
                if (!connectionMutex.tryLock()) return@withContext null
                try {
                    if (!holdsBlockOnly()) return@withContext null
                    val opened = runCatching { createBlockingInterface(excludeApp = true) }.getOrNull() ?: return@withContext null
                    val previous = vpnInterface
                    vpnInterface = opened
                    runCatching { previous?.close() }
                    opened
                } finally {
                    connectionMutex.unlock()
                }
            } ?: return null
            try {
                return block { vpnInterface === open }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    // A connect holding the lock replaces the interface itself; nothing to restore then.
                    if (connectionMutex.tryLock()) try {
                        if (vpnInterface === open) {
                            runCatching { createBlockingInterface() }.getOrNull()?.let { closed ->
                                vpnInterface = closed
                                runCatching { open.close() }
                            }
                        }
                    } finally {
                        connectionMutex.unlock()
                    }
                }
            }
        }
    }

    /** Only the traffic-blocking interface is up: a failed (or stopped, still protected) connect, no engine, no Unlock. */
    private fun holdsBlockOnly(): Boolean = vpnInterface != null && protectionRequested && sidecar == null &&
        unlockSession == null && _vpnState.value.status in setOf(ConnectionStatus.FAILED, ConnectionStatus.DISCONNECTED)

    private fun ensureBlockingInterface() {
        if (vpnInterface == null) vpnInterface = createBlockingInterface()
    }

    private fun createBlockingInterface(excludeApp: Boolean = false): ParcelFileDescriptor = Builder().setSession("Maximus traffic protection")
            .setMtu(1280).setBlocking(true)
            .apply {
                appOutsideVpn = excludeApp
                // Same per-app rules as the tunnel, so apps left outside keep working while it reconnects.
                com.example.vpn.routing.SplitTunnelStore.apply(this@RayVpnService, this, excludeSelf = excludeApp, interfaceName = "guard")
                com.example.vpn.safety.VpnRoutePolicy.ADDRESSES.forEach { addAddress(it.address, it.prefix) }
                com.example.vpn.safety.VpnRoutePolicy.ROUTES.forEach { addRoute(it.address, it.prefix) }
            }
            .addDnsServer(com.example.vpn.safety.VpnRoutePolicy.DNS_SERVER).establish()
            ?: error("Android refused the blocking VPN interface")

    private fun safeProtectSocket(socket: Socket): Boolean {
        try {
            return protectTcpSocket(socket) { protect(it) }
        } catch (e: Exception) {
            XrayLogManager.w("SOCKET", "Unable to prepare or protect TCP socket: ${e.message}")
        }
        return false
    }

    /** The server address for the record-slicing bridge, looked up outside this VPN (as for the core itself). */
    private fun bridgeResolve(host: String): List<java.net.InetAddress> {
        val name = host.trim().removePrefix("[").removeSuffix("]")
        if (isLiteralIp(name)) return listOf(java.net.InetAddress.getByName(name))
        resolvedHosts[name.lowercase()]?.let { return listOf(java.net.InetAddress.getByName(it)) }
        val pinned = resolveEndpoint(VlessProfile(name = name, address = name, port = 443, uuid = ""))
        return listOf(java.net.InetAddress.getByName(pinned.address))
    }

    /**
     * TCP_MAXSEG on a not yet connected socket (Uplink Shield in the record-slicing bridge). Android 8+ only
     * (Os.setsockoptInt); older phones keep the bridge's paced first 16 KB, and Xray's own sockopt still applies
     * when no bridge is used.
     */
    private fun setSocketMss(socket: Socket, mss: Int): Boolean = if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) false else try {
        if (!socket.isBound) socket.bind(java.net.InetSocketAddress(0))
        android.os.ParcelFileDescriptor.fromSocket(socket).use { pfd ->
            android.system.Os.setsockoptInt(pfd.fileDescriptor, android.system.OsConstants.IPPROTO_TCP, TCP_MAXSEG, mss)
        }
        true
    } catch (e: Exception) {
        XrayLogManager.w("STEALTH", "Uplink Shield: TCP_MAXSEG $mss not applied (${e.javaClass.simpleName})")
        false
    }

    private fun safeProtectFd(fd: Int): Boolean = try {
        protect(fd)
    } catch (e: Exception) {
        XrayLogManager.e("VPN", "Failed to protect native Xray socket fd $fd", e)
        false
    }

    private fun safeProtectDatagram(datagramSocket: DatagramSocket): Boolean {
        try {
            return protect(datagramSocket)
        } catch (e: Exception) {
            XrayLogManager.d("SOCKET", "protect(DatagramSocket) exception: ${e.message}")
        }
        return false
    }

    /**
     * The stall watchdog asked for a check ([com.example.vpn.smart.StallWatch]): nothing came back for a while although
     * apps kept sending. A [com.example.vpn.smart.ThroughputVerdict] download goes through the live route (the engine's
     * port, else the tunnel); a dead verdict moves a Smart Connect session on like a stall (runner-up, race, later stages),
     * and is reported to failover for any other session. Anything else re-arms the watch.
     */
    private fun launchStallCheck(watch: com.example.vpn.smart.StallWatch, attemptId: String) {
        serviceScope.launch(Dispatchers.IO) {
            val state = _vpnState.value
            if (state.attemptId != attemptId) return@launch
            val endpoint = engineEndpoint
            val dialer = endpoint?.let { com.example.vpn.verify.RouteDialers.engine(it) } ?: com.example.vpn.verify.RouteDialers.vpn(this@RayVpnService)
            val workerExit = state.activeProfile?.let { com.example.vpn.verify.cloudflareWorkerExit(it.address, it.host, it.sni) } == true
            val (verdict, read) = try {
                com.example.vpn.verify.EngineThroughput.check(dialer, cloudflareWorkerExit = workerExit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                com.example.vpn.smart.ThroughputVerdict.Verdict.NOT_TESTED to null
            }
            val moveOn = synchronized(watch) { watch.checked(System.currentTimeMillis(), verdict) }
            if (_vpnState.value.attemptId != attemptId || !_vpnState.value.isTunnelUp) return@launch
            val line = com.example.vpn.smart.ThroughputVerdict.describe(verdict, read)
            XrayLogManager.i("VPN", "stall watchdog: nothing received for ${watch.quietMs / 1000}s while apps sent; data check ${verdict.key} · $line")
            if (!moveOn) return@launch
            val running = _vpnState.value.activeProfile ?: return@launch
            val network = com.example.vpn.smart.NetworkKey.current(this@RayVpnService)
            runCatching { com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService) }.getOrNull()?.let {
                com.example.vpn.smart.ThroughputBook.shared.record(it, verdict, com.example.vpn.smart.BlockAware.traits(running).udpHeavy)
            }
            runCatching {
                com.example.vpn.smart.BlockAware.log(com.example.vpn.smart.BlockAware.classify(this@RayVpnService,
                    com.example.vpn.smart.NetworkCapabilityDetector.last,
                    iranLike = com.example.vpn.connectivity.NetworkFirewalls.detect(network) != com.example.vpn.connectivity.NetworkFirewalls.Firewall.OTHER),
                    "stall watchdog")
            }
            if (smartStarted && !exitPinned()) {
                XrayLogManager.w("FAILOVER", "failover · stall watchdog · ${com.example.core.SecretRedactor.redact(running.name)} " +
                    "${verdict.title} mid-session; trying the next path")
                switchAfterStall(attemptId, network, running, stallBytes = read?.bytes?.toInt()?.takeIf { it > 0 })
            } else {
                failoverManager?.reportTunnelError("stall watchdog: ${verdict.title}")
            }
        }
    }

    private fun startDurationAndPingWatchers(profile: VlessProfile, startTime: Long) {
        durationJob?.cancel()
        notificationSince = startTime
        var lastTx = 0L
        var lastRx = 0L
        // The session's stall watchdog (StallWatch): received bytes that stop moving while apps keep sending.
        val stallWatch = com.example.vpn.smart.StallWatch()
        val watchAttempt = _vpnState.value.attemptId
        durationJob = serviceScope.launch {
            while (isActive && _vpnState.value.isTunnelUp) {
                delay(1000)
                val durationSec = (System.currentTimeMillis() - startTime) / 1000
                if (!activeEngine.isRunning()) {
                    com.example.vpn.diagnostics.events.RuntimeHealth.engineTerminated(
                        _vpnState.value.activeEngineName ?: "engine", exitCode = null, expected = false)
                    connectionMutex.withLock {
                        updateState(_vpnState.value.copy(status = ConnectionStatus.FAILED,
                            errorMessage = "Proxy engine stopped. Traffic remains blocked; reconnect to resume."))
                        disconnectResources()
                        showForegroundNotification("Traffic blocked: proxy engine stopped")
                    }
                    break
                }
                val stats = activeEngine.getStats()
                // An engine program behind Xray: what the TUN forwarded to it is counted on the meter between them
                // (2026-11-25: Serverless Direct showed 0 B/s for 8 minutes while apps loaded pages).
                val metered = com.example.vpn.verify.TunPathStatus.meter?.takeIf { !it.isClosed }?.snapshot()

                val currentTx = maxOf(stats.txBytes, serviceTxBytes.get(), metered?.upBytes ?: 0L)
                val currentRx = maxOf(stats.rxBytes, serviceRxBytes.get(), metered?.downBytes ?: 0L)

                val calcTxSpeed = (currentTx - lastTx).coerceAtLeast(0L)
                val calcRxSpeed = (currentRx - lastRx).coerceAtLeast(0L)
                lastTx = currentTx
                lastRx = currentRx

                val speedTx = if (stats.txSpeedBps > 0 && metered == null) stats.txSpeedBps else calcTxSpeed
                val speedRx = if (stats.rxSpeedBps > 0 && metered == null) stats.rxSpeedBps else calcRxSpeed

                updateState(_vpnState.value.copy(
                    connectedDurationSeconds = durationSec,
                    uploadBytes = currentTx,
                    downloadBytes = currentRx,
                    uploadSpeedBps = speedTx,
                    downloadSpeedBps = speedRx
                ))
                if (com.example.vpn.verify.EngineThroughput.enabled && _vpnState.value.isConnected &&
                    _vpnState.value.attemptId == watchAttempt && watchAttempt != null &&
                    synchronized(stallWatch) { stallWatch.observe(System.currentTimeMillis(), currentRx, currentTx) } == com.example.vpn.smart.StallWatch.Signal.CHECK) {
                    launchStallCheck(stallWatch, watchAttempt)
                }
                // Degraded and failed states keep their own message; only a working tunnel shows live speeds.
                if (_vpnState.value.isConnected) refreshConnectedNotification()
            }
        }

        pingJob?.cancel()
        val attemptId = _vpnState.value.attemptId
        val passive = if (activeEngine is NativeTunVpnEngine) com.example.vpn.smart.PassiveHealth() else null
        pingJob = serviceScope.launch {
            var okStreak = 0
            // The early-degrade strike is counted once per connection.
            var earlyStrikeCounted = false
            // What the TUN → engine meter had counted when this attempt's checks began (device traffic since then).
            val meterBaseline = com.example.vpn.verify.TunPathStatus.meter?.takeIf { !it.isClosed }?.snapshot()
            var exitTries = 0
            // Trace reads so far: they alternate between two Cloudflare names, so an engine that spreads connections over
            // several exits (Lantern) shows each of them (ExitTrace.target).
            var exitReads = 0
            while (isActive && _vpnState.value.isTunnelUp && _vpnState.value.attemptId == attemptId) {
                val wasConnected = _vpnState.value.isConnected
                // 2026-11-25: a manual engine pick stayed "Finding a path" while other apps' traffic flowed. When the
                // engine-port check keeps failing but the TUN → engine hop carried traffic both ways for other apps
                // (tun.forwarded VERIFIED), the device path is the proof: the attempt counts as verified through the TUN.
                if (!wasConnected && meterBaseline != null) {
                    val meter = com.example.vpn.verify.TunPathStatus.meter
                    val window = meter?.takeIf { !it.isClosed }?.snapshot()?.minus(meterBaseline)
                    if (window != null && com.example.vpn.verify.TunForwarded.verdict(window) ==
                        com.example.vpn.verify.TunForwarded.State.VERIFIED && com.example.vpn.verify.TunForwarded.verifiedSettled(window)) {
                        mutateState {
                            com.example.data.model.ConnectionVerification.afterCheck(it, attemptId, true, null, System.currentTimeMillis(),
                                path = com.example.vpn.verify.ProbePath.TUN, watchdogFailing = failoverManager?.watchdogFailing() == true)
                                .let { st -> if (st.attemptId == attemptId) st.copy(deviceTrafficSeen = true) else st }
                        }
                        if (_vpnState.value.isConnected && _vpnState.value.attemptId == attemptId) {
                            XrayLogManager.i("VPN", "Other apps' traffic flows both ways through the engine " +
                                "(${com.example.vpn.verify.TunForwarded.describe(window)}): CONNECTED on device traffic.")
                            showConnectedNotification()
                            _vpnState.value.activeProfile?.let { onTrafficVerified(it, null) }
                        }
                    }
                }
                // A verified connection that is busy carrying data needs no extra request to prove it.
                if (wasConnected && passive?.maySkipActiveCheck() == true) {
                    com.example.vpn.diagnostics.ConnectionMetrics.passiveSkips.incrementAndGet()
                    delay(PING_HEALTHY_MS)
                    continue
                }
                try {
                    com.example.vpn.diagnostics.ConnectionMetrics.activeTunnelChecks.incrementAndGet()
                    val endpoint = engineEndpoint
                    val sample = if (endpoint != null) {
                        val latency = routeLatency()
                        // The exit through the engine's own port (the VPN network is not the app's to use here):
                        // until it is known, then on every tenth check. Three misses in a row stop asking.
                        val known = _vpnState.value.exitIp
                        // Read until known, again right after connect, then every tenth check (ExitTrace, build 177).
                        val exit = if (com.example.vpn.diagnostics.ExitTrace.due(known, exitTries, okStreak)) runCatching {
                            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                                com.example.vpn.diagnostics.LiveTunnelProbe.traceVia(com.example.vpn.verify.RouteDialers.engine(endpoint), probeStepMs(),
                                    com.example.vpn.diagnostics.ExitTrace.target(exitReads++))
                            }
                        }.onFailure { if (it is CancellationException) throw it; exitTries++ }.getOrNull() else null
                        if (exit != null) exitTries = 0
                        com.example.vpn.diagnostics.ExitTrace.changed(_vpnState.value.exitCountryCode, known, exit)?.let {
                            XrayLogManager.i("VPN", it)
                        }
                        // Country and address from the same trace, never one read's country beside another's address.
                        val (country, ip) = com.example.vpn.diagnostics.ExitTrace.next(_vpnState.value.exitCountryCode, known, exit)
                        com.example.vpn.diagnostics.LiveTunnelProbe.Sample(latency, country, ip)
                    } else com.example.vpn.diagnostics.LiveTunnelProbe.measure(this@RayVpnService, probeStepMs())
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (_vpnState.value.attemptId == attemptId) passEvent("tunnel.recheck", sample.latencyMs)
                    passive?.recordActiveSuccess()
                    okStreak++
                    mutateState {
                        com.example.data.model.ConnectionVerification.afterCheck(it, attemptId, true, sample.latencyMs, System.currentTimeMillis(), path =
                            if (engineEndpoint == null) com.example.vpn.verify.ProbePath.TUN else com.example.vpn.verify.ProbePath.ENGINE_PROXY,
                            // Issue #463: one passing probe never lifts DEGRADED while the watchdog's own checks fail.
                            watchdogFailing = failoverManager?.watchdogFailing() == true)
                            .let { s -> if (s.attemptId == attemptId) s.copy(exitCountryCode = sample.country,
                                exitIp = if (engineEndpoint != null) sample.ip else sample.ip ?: s.exitIp,
                                exitCountriesSeen = com.example.vpn.diagnostics.ExitTrace.seen(s.exitCountriesSeen, sample.country)) else s }
                    }
                    if (!wasConnected && _vpnState.value.isConnected && _vpnState.value.attemptId == attemptId) {
                        failoverManager?.onVerifiedConnection(attemptId)
                        XrayLogManager.i("VPN", "Traffic now goes through the tunnel (${sample.latencyMs} ms): CONNECTED.")
                        showConnectedNotification()
                        _vpnState.value.activeProfile?.let { onTrafficVerified(it, sample.latencyMs) }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val stage = com.example.vpn.diagnostics.FailureStage.of(e)
                    okStreak = 0
                    mutateState {
                        com.example.data.model.ConnectionVerification.afterCheck(it, attemptId, false, null, System.currentTimeMillis(), stage)
                            .let { s -> if (s.attemptId == attemptId) s.copy(exitCountryCode = null, exitIp = null) else s }
                    }
                    if (wasConnected && _vpnState.value.status == ConnectionStatus.DEGRADED) {
                        XrayLogManager.w("VPN", "Checks through the tunnel failed ${_vpnState.value.probeFailures} times in a row (${stage.name}): DEGRADED.")
                        // DEGRADED on timeouts within a minute of connect: a failover strike (StrikeWindow.earlyDegradeStrike).
                        if (!earlyStrikeCounted && com.example.vpn.smart.StrikeWindow.earlyDegradeStrike(stage,
                                _vpnState.value.lastConnectedTime, System.currentTimeMillis())) {
                            earlyStrikeCounted = true
                            failoverManager?.reportEarlyDegrade("${stage.name} after ${(System.currentTimeMillis() -
                                (_vpnState.value.lastConnectedTime ?: 0L)) / 1000}s")
                        }
                        showForegroundNotification("Connection degraded (${stage.name})")
                        if (fallbackFromDirect(profile)) return@launch
                    }
                }
                // An unverified tunnel is checked again soon; a steadily working one less often (the failover
                // watchdog keeps its own faster cadence), so an idle phone is not woken every few seconds.
                delay(when {
                    !_vpnState.value.isConnected -> 4_000L
                    okStreak >= 3 -> PING_HEALTHY_MS
                    else -> 10_000L
                })
            }
        }
    }

    /**
     * Up to three real requests through the tunnel; returns (latency, null) on the first success or
     * (null, the last failure's stage). Bound to the VPN network, so it never falls back to the ISP.
     */
    private suspend fun verifyTraffic(): Pair<Long?, com.example.vpn.diagnostics.FailureStage?> {
        val state = _vpnState.value
        val attemptId = state.attemptId
        val generation = state.networkGeneration
        val engine = com.example.vpn.connectivity.MultiProbeHealthEngine(
            com.example.vpn.connectivity.ProbeBudget(
                maxRetries = VERIFY_ATTEMPTS - 1, retryBackoffMs = VERIFY_RETRY_MS, maxBackoffMs = VERIFY_RETRY_MS,
                perStepTimeoutMs = when {
                    state.activeProfile?.id == com.example.vpn.connections.BuiltinConnections.AETHER ||
                        state.activeProfile?.id == com.example.vpn.connections.BuiltinConnections.DIRECT -> 28_000L
                    slowTunnel() -> SLOW_VERIFY_STEP_MS
                    else -> 11_000L
                },
                perConfigTimeoutMs = if (slowTunnel()) SLOW_VERIFY_CONFIG_MS else 40_000L
            )
        )
        val step = if (engineEndpoint == null) com.example.vpn.connectivity.ProbeStep.HTTP_THROUGH_TUNNEL
            else com.example.vpn.connectivity.ProbeStep.HTTP_THROUGH_ENGINE_PROXY
        val report = engine.run(
            com.example.vpn.connectivity.MultiProbeHealthEngine.Subject(
                sessionId = state.sessionId ?: attemptId ?: "none",
                configFingerprint = state.activeProfile?.effectiveFingerprint,
                engine = state.activeEngineName,
                networkProfileId = com.example.vpn.smart.NetworkCapabilityDetector.last?.key()
            ),
            listOf(com.example.vpn.connectivity.MultiProbeHealthEngine.step(step) {
                routeLatency()
            }),
            // A result for an older attempt or an earlier network never verifies this one.
            freshness = { _vpnState.value.attemptId == attemptId && _vpnState.value.networkGeneration == generation }
        )
        com.example.vpn.connectivity.ProbeEvents.record(report, state.activeProfile?.id)
        val result = report.results.lastOrNull()
        if (report.passed && result?.valueMs != null) {
            passEvent("tunnel.verify", result.valueMs)
            return result.valueMs to null
        }
        XrayLogManager.w("VPN", "Traffic check through the tunnel failed: ${report.observation()}. ${report.assessment()}")
        return null to (report.failureStage ?: com.example.vpn.diagnostics.FailureStage.UNKNOWN)
    }

    /**
     * One real request along the current route: through the VPN network, or through the engine program's
     * local port when the app is left out of its own tunnel (see [engineEndpoint]).
     */
    private suspend fun routeLatency(): Long {
        val endpoint = engineEndpoint
        if (endpoint == null) {
            check(!appOutsideVpn) { "Engine proxy unavailable for traffic verification" }
            return com.example.vpn.diagnostics.LiveTunnelProbe.latency(this, probeStepMs())
        }
        val managed = _vpnState.value.activeProfile?.id in setOf(
            com.example.vpn.connections.BuiltinConnections.AETHER, com.example.vpn.connections.BuiltinConnections.DIRECT
        )
        if (managed) return kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
            // Build 174: Aether through the Lantern hop needed 10.5 s and a retry for its first check, and its pinned
            // restart came 84 s after a verified connect while the bulk and video checks passed: two relays get longer steps.
            val check = com.example.vpn.connections.AccessProbe.check(endpoint, checkDns = false, stepTimeoutMs =
                if (relayedCarrier) com.example.vpn.connections.AccessProbe.RELAYED_STEP_TIMEOUT_MS else com.example.vpn.connections.AccessProbe.STEP_TIMEOUT_MS)
            check.latencyMs ?: throw java.io.IOException(check.failure ?: "HTTPS response was not verified")
        }
        return withContext(Dispatchers.IO) {
            com.example.vpn.verify.TrafficCheck(com.example.vpn.verify.RouteDialers.engine(endpoint), stepTimeoutMs = probeStepMs()).smallRequest()
        }
    }

    /**
     * Every round trip of a DNS tunnel is a DNS query through a public resolver, so one HTTPS request
     * takes several seconds (about 10 s on a filtered mobile network). A 4 s request limit would call a
     * working DNS tunnel dead; other servers keep the short limit.
     */
    private fun slowTunnel(): Boolean =
        _vpnState.value.activeProfile?.let { com.example.vpn.ServerTester.isDnsTunnel(it) } == true

    private fun probeStepMs(): Int = com.example.vpn.verify.RouteProbeSteps.stepMs(routeEngines, slowTunnel())

    /** The session's engine programs (one sidecar, or each hop of a chain); empty for Xray alone. */
    @Volatile private var routeEngines: List<String> = emptyList()

    /**
     * Psiphon and Aether sessions: once traffic is verified, check through the engine's local port that YouTube's
     * front end and its video CDN answer (www.youtube.com/generate_204, redirector.googlevideo.com/report_mapping,
     * capped reads), and record what UDP and DNS do on this path (QUIC ended locally, who resolves names).
     * Background, once, never changes the connection; its result only counts for the attempt it ran in.
     */
    private fun launchVideoPathProbe(requested: VlessProfile) {
        val engineId = com.example.vpn.sidecar.EngineUdp.engineId(requested)
        if (!com.example.vpn.sidecar.EngineUdp.videoProbed(engineId)) return
        val endpoint = engineEndpoint ?: return
        val state = _vpnState.value
        val attemptId = state.attemptId ?: return
        val registry = com.example.vpn.diagnostics.events.Tests.registry
        // The carrier Aether actually runs (the session runner's pick), not the saved "auto".
        val running = state.activeProfile?.takeIf { com.example.vpn.sidecar.EngineUdp.engineId(it) == engineId } ?: requested
        val udp = com.example.vpn.sidecar.EngineUdp.describe(running)
        val dns = com.example.vpn.sidecar.EngineUdp.dnsPath(running)
        videoProbeJob?.cancel()
        videoProbeJob = serviceScope.launch(Dispatchers.IO) {
            val testId = registry.queue("video.engine_proxy", state.sessionId,
                com.example.vpn.diagnostics.events.DiagEvent.profileRef(state.activeProfile?.id))
            registry.start(testId)
            val result = try {
                kotlinx.coroutines.runInterruptible {
                    com.example.vpn.verify.VideoPathProbe(com.example.vpn.verify.RouteDialers.engine(endpoint)).run(udp, dns)
                }
            } catch (e: CancellationException) {
                registry.cancel(testId, "connection check cancelled")
                throw e
            }
            if (_vpnState.value.attemptId != attemptId) {
                registry.cancel(testId, "stale connection attempt")
                return@launch
            }
            registry.finish(testId, result.passed, "ENGINE_PROXY: ${result.describe()}",
                if (result.passed) null else com.example.vpn.diagnostics.FailureStage.HTTP_REQUEST_FAILED)
            com.example.vpn.diagnostics.events.EventLog.event("probe.video_path",
                attributes = result.attributes(engineId), result = if (result.passed) "PASS" else "FAIL")
            XrayLogManager.i("VPN", "YouTube path check through $engineId: ${result.describe()}")
        }
    }

    /**
     * After the first verified request: a download counted byte for byte and an upload the far side echoes,
     * along the same route. Runs in the background so it never delays the connection, and its result only
     * counts for the attempt and network it was measured on. A stalled bulk transfer is reported, not acted on.
     */
    private fun launchTrafficCheck(requestMs: Long?) {
        val state = _vpnState.value
        val attemptId = state.attemptId ?: return
        val generation = state.networkGeneration
        val endpoint = engineEndpoint
        val dialer = endpoint?.let { com.example.vpn.verify.RouteDialers.engine(it) } ?: com.example.vpn.verify.RouteDialers.vpn(this)
        val path = if (endpoint != null) com.example.vpn.verify.ProbePath.ENGINE_PROXY else com.example.vpn.verify.ProbePath.TUN
        val measuredOn = tunMtu?.first
        // The server under test, as the diagnostics report may show it (host or address prefix only).
        val serverLabel = com.example.vpn.verify.serverPrefix(state.activeProfile?.address)
        // A Cloudflare Worker exit cannot reach speed.cloudflare.com: the graded upload skips it there.
        val workerExit = state.activeProfile?.let { com.example.vpn.verify.cloudflareWorkerExit(it.address, it.host, it.sni) } == true
        // FreezeBook is keyed like the rest of Smart Connect's memory: the carrier ("cell:43235") or Wi-Fi.
        val freezeNetwork = com.example.vpn.smart.NetworkKey.current(this)
        val registry = com.example.vpn.diagnostics.events.Tests.registry
        registry.beginSession(state.sessionId)
        // This check is the Uplink Shield retry's verdict: when it never finishes (the session ends, the network or
        // attempt changes), the shield's run is recorded inconclusive, never as help (build 151).
        val shieldRun = freezeRescue?.takeIf {
            it.rescue == com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD && it.variantId == state.activeProfile?.id
        }
        fun shieldInconclusive(why: String) {
            if (shieldRun != null && path == com.example.vpn.verify.ProbePath.TUN) shieldNoVerdict(freezeNetwork, shieldRun.serverId, why,
                shieldRun.mss ?: com.example.vpn.stealth.recordslice.UplinkShield.MSS)
        }
        trafficCheckJob?.cancel()
        trafficCheckJob = serviceScope.launch(Dispatchers.IO) {
            val testId = registry.queue("bulk.${path.name.lowercase()}", state.sessionId,
                com.example.vpn.diagnostics.events.DiagEvent.profileRef(state.activeProfile?.id))
            registry.start(testId)
            val step = if (slowTunnel()) SLOW_VERIFY_STEP_MS.toInt()
                else com.example.vpn.verify.TrafficCheck.stepTimeoutFor(requestMs)
            val evidence = runCatching {
                com.example.vpn.verify.TrafficCheck(dialer, stepTimeoutMs = step, cloudflareWorkerExit = workerExit)
                    .both(attemptId, generation, path)
            }
                .onFailure {
                    if (it is CancellationException) {
                        registry.cancel(testId, "connection check cancelled")
                        shieldInconclusive("check cancelled")
                        throw it
                    }
                    if (path == com.example.vpn.verify.ProbePath.TUN && com.example.vpn.verify.TunCheckPlan.isBindRefusal(it)) {
                        // Android refused the app's socket on the VPN network: not testable, never a route failure.
                        registry.notTestable(testId, com.example.vpn.verify.TunCheckPlan.bindRefusedResult(
                            com.example.vpn.verify.TunCheckPlan.reasonOf(it)))
                        shieldInconclusive("TUN check not testable")
                        XrayLogManager.i("VPN", "Upload/download check not testable: ${com.example.vpn.verify.TunCheckPlan.reasonOf(it)}")
                    } else {
                        registry.finish(testId, false, it.javaClass.simpleName,
                            com.example.vpn.diagnostics.FailureStage.of(it))
                        XrayLogManager.w("VPN", "Upload/download check could not run: ${it.javaClass.simpleName}")
                    }
                }
                .getOrNull() ?: return@launch
            if (!isActive || !evidence.appliesTo(_vpnState.value)) {
                registry.cancel(testId, "stale connection attempt or network")
                shieldInconclusive("session ended before the verdict")
                return@launch
            }
            if (path == com.example.vpn.verify.ProbePath.TUN && evidence.bindRefused) {
                // Nothing was measured: the app may not use its own VPN network. No evidence, no failover, no strike.
                registry.notTestable(testId, com.example.vpn.verify.TunCheckPlan.bindRefusedResult(evidence.describe()))
                shieldInconclusive("TUN check not testable")
                XrayLogManager.i("VPN", "Upload/download check not testable: Android refused the app's socket on the VPN network.")
                return@launch
            }
            registry.finish(testId, evidence.bidirectional, "${path.name}: ${evidence.diagLine(serverLabel)}",
                if (evidence.bidirectional) null else com.example.vpn.diagnostics.FailureStage.HTTP_REQUEST_FAILED)
            mutateState { if (evidence.appliesTo(it)) it.copy(trafficEvidence = evidence) else it }
            if (path == com.example.vpn.verify.ProbePath.TUN &&
                evidence.bidirectional && _vpnState.value.attemptId == attemptId) {
                activeRoute?.let { (net, id) -> networkMemory.routes.markBidirectional(net, id) }
            }
            XrayLogManager.i("VPN", "Upload/download check: ${evidence.diagLine(serverLabel)}.")
            if (evidence.uploadFreezeDeadDownload) {
                XrayLogManager.w("VPN", "The upload stopped at 16 KB and the download carried nothing: this is the censor's " +
                    "fixed-size freeze on this server's address, not an MTU problem.")
            } else if (evidence.fixedSizeFreeze) {
                XrayLogManager.w("VPN", "The download froze after about 16 KB: this is the censor's fixed-size freeze on this " +
                    "server's address, not an MTU problem. Another server, XHTTP or TLS fragmentation avoids it.")
            } else if (evidence.bulkStalled) {
                XrayLogManager.w("VPN", "Small requests pass but a bulk transfer stalled: a path MTU black hole or throttling is suspected.")
            }
            // What the download measured through this server here steers the next Smart Connect (RouteSpeedBook).
            val downloadStalled = (evidence.download as? com.example.vpn.verify.LegResult.Failed)?.stalled == true
            val measured = _vpnState.value.takeIf { it.attemptId == attemptId }?.activeProfile
            if (measured != null && measuredOn != null) {
                val measuredRate = (evidence.download as? com.example.vpn.verify.LegResult.Passed)?.bytesPerSecond
                networkMemory.speeds.record(measuredOn, measured.id, measuredRate, downloadStalled)
                // The verified fallback ranks by this rate; a stalled download drops it there.
                runCatching { networkMemory.winners.recordRate(measuredOn, measured.id, measuredRate, downloadStalled) }
                // The Psiphon region this session's tunnel connected to: its verified rate ranks it next time.
                if (measuredRate != null) psiphonRegionInUse?.takeIf { it.first == measuredOn && it.third == measured.id }?.let { (net, region, _) ->
                    runCatching { networkMemory.psiphonRegions.recordRate(net, region, measuredRate) }
                }
                // A route whose download stalls is not the one to replay first next time.
                if (downloadStalled) activeRoute?.let { (net, id) -> networkMemory.routes.drop(net, id) }
            }
            // Do not auto-switch a sidecar on a local SOCKS-only stall before the TUN
            // path has been measured. A verified local port is not device-level proof.
            if (measured != null && path == com.example.vpn.verify.ProbePath.TUN)
                onTransferChecked(attemptId, freezeNetwork, evidence)
            // A download that moved nothing at all through the engine's own port is different: the engine itself carries
            // no data, so the device path cannot either ("connected but no data", ThroughputVerdict.SILENT).
            else if (measured != null && silentTransfer(evidence)) onSilentTransfer(attemptId, freezeNetwork, measured, evidence)
            // Smart Connect only: a verified session that stays slow is not kept as it is (QualityMonitor).
            if (measured != null) checkQuality(attemptId, freezeNetwork, measured, evidence, dialer, step, workerExit)
            // Only a check through the tunnel itself says anything about the tunnel's MTU.
            val mtuTest = tunMtu
            if (path == com.example.vpn.verify.ProbePath.TUN && mtuTest != null && _vpnState.value.attemptId == attemptId) {
                val (net, used, configured) = mtuTest
                networkMemory.mtu.onBulkCheck(net, used, configured,
                    // A ~16 KB freeze stops at the same byte whatever the MTU; it never starts an MTU trial.
                    stalled = evidence.bulkStalled && !evidence.fixedSizeFreeze, passed = evidence.bidirectional,
                    // Only a stall within the first ~1.5 KB looks like an MTU black hole; a later one is a per-connection cap.
                    mayStart = com.example.vpn.smart.StallFailover.mtuTrialFor(evidence.stallBytes),
                    // A cap-class stall (16050 B and the like) ends a running low-MTU trial: MTU is not the cause.
                    capStall = com.example.vpn.smart.StallFailover.capStall(evidence.bulkStalled, evidence.fixedSizeFreeze, evidence.stallBytes)
                )?.let { st ->
                    XrayLogManager.i("VPN", when (st) {
                        com.example.vpn.smart.TunMtuTrial.State.TRYING_LOW -> "The next connect on this network tests MTU ${com.example.vpn.smart.TunMtuTrial.LOW_MTU}."
                        com.example.vpn.smart.TunMtuTrial.State.LOW_HELPED -> "MTU $used fixed the bulk stall on this network; it is kept here."
                        com.example.vpn.smart.TunMtuTrial.State.LOW_DID_NOT_HELP -> "The bulk transfer stalled at MTU $used too: lowering MTU did not resolve this test; the cause remains unconfirmed. Returning to $configured."
                    })
                    // "mtu" stays for older readers; it is the MTU this check ran at, not the one the trial tests next.
                    com.example.vpn.diagnostics.events.EventLog.event("tunnel.mtu.trial",
                        attributes = com.example.vpn.smart.TunMtuTrial.eventAttributes(st, used, configured))
                }
                if (networkMemory.mtu.lastClearedByCap) XrayLogManager.i("VPN", "The stall at ${evidence.stallBytes} B is a " +
                    "per-connection cap, not MTU: the low-MTU trial on this network is cleared; MTU $configured comes back.")
            }
            com.example.vpn.diagnostics.events.EventLog.event("tunnel.bidirectional", attributes = mapOf(
                "result" to if (evidence.bidirectional) "verified" else if (evidence.bulkStalled) "stalled" else "partial",
                "path" to path.name,
                "server" to (serverLabel ?: "unknown"),
                "stall.bytes" to (evidence.stallBytes?.toString() ?: "none"),
                "detail" to evidence.describe()
            ))

            // The engine's loopback SOCKS port proves only that the engine works. For sidecars the device (TUN)
            // path that other apps use is judged separately (TunCheckPlan).
            if (endpoint != null && isActive && _vpnState.value.attemptId == attemptId) {
                when (com.example.vpn.verify.TunCheckPlan.mode(appOutsideVpn)) {
                    com.example.vpn.verify.TunCheckPlan.Mode.SELF_EXCLUDED ->
                        recordTunNotTestable(state, serverLabel)
                    com.example.vpn.verify.TunCheckPlan.Mode.BIND_PROBE ->
                        runBoundTunCheck(state, attemptId, generation, requestMs, workerExit, serverLabel, freezeNetwork)
                }
            }
        }
    }

    /**
     * The app is excluded from its own VPN, so Android refuses its sockets on the VPN network and a bind-based
     * bulk.tun cannot run (build 165: every sidecar failed in ~200-430 ms with a SocketException and 0 bytes).
     * Recorded as not testable, never as a failure: no evidence is replaced, nothing switches or is marked. The
     * device path is then judged by what the TUN forwards for other apps ([watchTunForwarded]).
     */
    private fun recordTunNotTestable(state: ConnectionState, serverLabel: String?) {
        val registry = com.example.vpn.diagnostics.events.Tests.registry
        val tunId = registry.queue("bulk.tun", state.sessionId,
            com.example.vpn.diagnostics.events.DiagEvent.profileRef(state.activeProfile?.id))
        registry.start(tunId)
        registry.notTestable(tunId, com.example.vpn.verify.TunCheckPlan.selfExcludedResult(serverLabel))
        XrayLogManager.i("VPN", "${com.example.vpn.verify.TunCheckPlan.SELF_EXCLUDED_LINE}: the engine program runs " +
            "outside the TUN; the device path is measured from the traffic it forwards for other apps.")
        com.example.vpn.diagnostics.events.EventLog.event("tunnel.bidirectional", attributes = mapOf(
            "result" to com.example.vpn.verify.TunCheckPlan.NOT_TESTABLE_SELF_EXCLUDED, "path" to "TUN",
            "server" to (serverLabel ?: "unknown"),
            "detail" to com.example.vpn.verify.TunCheckPlan.SELF_EXCLUDED_LINE
        ))
        watchTunForwarded(state)
    }

    /**
     * tun.forwarded: watches the meter on the TUN → engine hop for up to [TUN_FORWARD_WINDOW_MS] and records
     * whether other apps' traffic flowed both ways (≥ 32 KB down, some upstream, no engine errors). When the TUN handed
     * the engine flows that carried nothing ([com.example.vpn.verify.TunForwarded.deviceRouteDead]) and no device traffic
     * was seen, the session is not left "verified" on its engine-port check alone: it becomes DEGRADED with the reason
     * and the failover gets a strike (2026-12-03: Serverless Direct and MASQUE HTTP/2 verified, nothing through the VPN).
     */
    private fun watchTunForwarded(state: ConnectionState) {
        val attemptId = state.attemptId ?: return
        val meter = com.example.vpn.verify.TunPathStatus.meter
        val registry = com.example.vpn.diagnostics.events.Tests.registry
        val id = registry.queue(com.example.vpn.verify.TunForwarded.EVENT, state.sessionId,
            com.example.vpn.diagnostics.events.DiagEvent.profileRef(state.activeProfile?.id))
        registry.start(id)
        if (meter == null || meter.isClosed) {
            registry.notTestable(id, "not measured: no meter on the TUN → engine hop for this session")
            return
        }
        tunForwardJob?.cancel()
        tunForwardJob = serviceScope.launch(Dispatchers.IO) {
            val since = meter.snapshot()
            var window = since
            var verdict = com.example.vpn.verify.TunForwarded.State.WAITING
            var seenByPlainFlow = false
            val deadline = System.currentTimeMillis() + TUN_FORWARD_WINDOW_MS
            try {
                while (isActive && _vpnState.value.attemptId == attemptId && !meter.isClosed) {
                    delay(TUN_FORWARD_POLL_MS)
                    window = meter.snapshot() - since
                    verdict = com.example.vpn.verify.TunForwarded.verdict(window)
                    // Plain HTTP can bring 32 KB back while every HTTPS request fails: VERIFIED ends the watch only once
                    // an HTTPS flow answered or the HTTPS check had its window (TunForwarded.verifiedSettled).
                    if (verdict == com.example.vpn.verify.TunForwarded.State.VERIFIED &&
                        com.example.vpn.verify.TunForwarded.verifiedSettled(window)) break
                    if (com.example.vpn.verify.TunForwarded.deviceRouteDead(verdict)) break
                    // Build 196: an HTTPS flow from another app answered through the TUN: Home stops saying "Android VPN
                    // traffic not seen yet" now, while the window keeps measuring for its verdict.
                    // Build 197: an answered plain flow (no HTTPS failure so far) also counts; undone below if the verdict is dead.
                    if (!_vpnState.value.deviceTrafficSeen && com.example.vpn.verify.TunForwarded.httpsSeen(window)) {
                        mutateState { if (it.attemptId == attemptId) it.copy(deviceTrafficSeen = true) else it }
                    } else if (!_vpnState.value.deviceTrafficSeen && com.example.vpn.verify.TunForwarded.answeredSeen(window)) {
                        seenByPlainFlow = true
                        mutateState { if (it.attemptId == attemptId) it.copy(deviceTrafficSeen = true) else it }
                    }
                    if (System.currentTimeMillis() >= deadline) break
                }
            } catch (e: CancellationException) {
                registry.cancel(id, "connection check cancelled")
                throw e
            }
            if (_vpnState.value.attemptId != attemptId || meter.isClosed) {
                registry.cancel(id, "stale connection attempt")
                return@launch
            }
            com.example.vpn.verify.TunPathStatus.lastWindow = window
            val line = "TUN: ${verdict.word} · ${com.example.vpn.verify.TunForwarded.describe(window)}"
            if (verdict == com.example.vpn.verify.TunForwarded.State.VERIFIED) {
                mutateState { if (it.attemptId == attemptId) it.copy(deviceTrafficSeen = true) else it }
                com.example.vpn.diagnostics.EngineStages.record(com.example.vpn.diagnostics.EngineStages.engineOf(state.activeProfile),
                    "device traffic verified", com.example.vpn.verify.TunForwarded.describe(window))
            }
            if (seenByPlainFlow && com.example.vpn.verify.TunForwarded.deviceRouteDead(verdict))
                mutateState { if (it.attemptId == attemptId) it.copy(deviceTrafficSeen = false) else it }
            if (com.example.vpn.verify.TunForwarded.deviceRouteDead(verdict) && !_vpnState.value.deviceTrafficSeen) {
                val detail = com.example.vpn.verify.TunForwarded.describe(window)
                mutateState { com.example.data.model.ConnectionVerification.onDevicePathDead(it, attemptId, detail) }
                com.example.vpn.diagnostics.EngineStages.record(com.example.vpn.diagnostics.EngineStages.engineOf(state.activeProfile),
                    "device traffic failed", detail)
                val tlsFailing = verdict == com.example.vpn.verify.TunForwarded.State.TLS_FAILING
                XrayLogManager.w("VPN", "The engine answers its own check, but other apps' " +
                    (if (tlsFailing) "HTTPS through the VPN keeps failing" else "traffic through the VPN carries nothing") +
                    " ($detail): not verified; reported to failover.")
                failoverManager?.reportTunnelError(if (tlsFailing) "HTTPS through the VPN interface fails"
                    else "device path carried no data through the VPN interface")
                if (_vpnState.value.attemptId == attemptId) showForegroundNotification("Connected, but no traffic passes the VPN — checking…")
            }
            when (verdict) {
                com.example.vpn.verify.TunForwarded.State.VERIFIED -> registry.finish(id, true, line)
                com.example.vpn.verify.TunForwarded.State.NO_DATA -> registry.finish(id, false, line,
                    com.example.vpn.diagnostics.FailureStage.TIMEOUT)
                com.example.vpn.verify.TunForwarded.State.TLS_FAILING -> registry.finish(id, false, line,
                    com.example.vpn.diagnostics.FailureStage.TLS_HANDSHAKE_FAILED)
                // The engine refused flows the TUN handed it: a real device-path problem, reported (not acted on).
                com.example.vpn.verify.TunForwarded.State.FAILED -> registry.finish(id, false, line,
                    com.example.vpn.diagnostics.FailureStage.TCP_CONNECT_FAILED)
                else -> registry.notTestable(id, line)
            }
            XrayLogManager.i("VPN", "Android TUN forwarding (other apps' traffic): $line")
            com.example.vpn.diagnostics.events.EventLog.event(com.example.vpn.verify.TunForwarded.EVENT,
                attributes = com.example.vpn.verify.TunForwarded.attributes(window, verdict))
            // 2026-12-07 (V1.0.7): the window often ends before other apps send enough (32 KB down, 1 KB up), and Home then
            // kept "Android VPN traffic not seen yet" for the whole session while traffic flowed. Keep a slow watch on the
            // same meter: the first time the traffic since the session began makes VERIFIED, the device path is marked seen.
            // It never marks the path dead (that verdict belongs to the first window).
            if (com.example.vpn.verify.TunForwarded.keepWatching(verdict, _vpnState.value.deviceTrafficSeen)) {
                // Build 196: the first check runs at once (the window may already hold answered flows), then every poll.
                var firstLate = true
                while (isActive && _vpnState.value.attemptId == attemptId && !meter.isClosed && !_vpnState.value.deviceTrafficSeen) {
                    if (!firstLate) delay(TUN_FORWARD_LATE_POLL_MS)
                    firstLate = false
                    if (meter.isClosed) break
                    val late = meter.snapshot() - since
                    if (com.example.vpn.verify.TunForwarded.lateSeen(late)) {
                        mutateState { if (it.attemptId == attemptId) it.copy(deviceTrafficSeen = true) else it }
                        com.example.vpn.verify.TunPathStatus.lastWindow = late
                        XrayLogManager.i("VPN", "Android TUN forwarding (other apps' traffic), later: seen · " +
                            com.example.vpn.verify.TunForwarded.describe(late))
                        break
                    }
                }
            }
        }
    }

    /**
     * The app is inside its own VPN (no engine program left out): the bind-based bulk check through the VPN
     * network. A refused bind is recorded as not testable, never as a route failure.
     */
    private suspend fun runBoundTunCheck(state: ConnectionState, attemptId: String, generation: Int, requestMs: Long?,
                                         workerExit: Boolean, serverLabel: String?, freezeNetwork: String) {
        val registry = com.example.vpn.diagnostics.events.Tests.registry
        val tunId = registry.queue("bulk.tun", state.sessionId,
            com.example.vpn.diagnostics.events.DiagEvent.profileRef(state.activeProfile?.id))
        registry.start(tunId)
        try {
            com.example.vpn.verify.RouteDialers.vpnBindPreflight(this@RayVpnService)?.let { reason ->
                registry.notTestable(tunId, com.example.vpn.verify.TunCheckPlan.bindRefusedResult(reason))
                XrayLogManager.i("VPN", "Android TUN check not testable: $reason")
                return
            }
            val step = if (slowTunnel()) SLOW_VERIFY_STEP_MS.toInt()
                else com.example.vpn.verify.TrafficCheck.stepTimeoutFor(requestMs)
            val tunEvidence = com.example.vpn.verify.TrafficCheck(
                com.example.vpn.verify.RouteDialers.vpn(this@RayVpnService), stepTimeoutMs = step,
                cloudflareWorkerExit = workerExit
            ).both(attemptId, generation, com.example.vpn.verify.ProbePath.TUN)
            if (!kotlinx.coroutines.currentCoroutineContext().isActive || !tunEvidence.appliesTo(_vpnState.value)) {
                registry.cancel(tunId, "stale connection attempt or network")
                return
            }
            if (tunEvidence.bindRefused) {
                registry.notTestable(tunId, com.example.vpn.verify.TunCheckPlan.bindRefusedResult(tunEvidence.describe()))
                XrayLogManager.i("VPN", "Android TUN check not testable: Android refused the app's socket on the VPN network.")
                return
            }
            registry.finish(tunId, tunEvidence.bidirectional, "TUN: ${tunEvidence.diagLine(serverLabel)}",
                if (tunEvidence.bidirectional) null else com.example.vpn.diagnostics.FailureStage.HTTP_REQUEST_FAILED)
            XrayLogManager.i("VPN", "Android TUN upload/download check: ${tunEvidence.diagLine(serverLabel)}")
            // Prefer device-level evidence over a PASS only at the engine port.
            mutateState { if (tunEvidence.appliesTo(it)) it.copy(trafficEvidence = tunEvidence) else it }
            if (tunEvidence.bidirectional) activeRoute?.let { (net, id) ->
                networkMemory.routes.markBidirectional(net, id)
            }
            onTransferChecked(attemptId, freezeNetwork, tunEvidence)
            com.example.vpn.diagnostics.events.EventLog.event("tunnel.bidirectional", attributes = mapOf(
                "result" to if (tunEvidence.bidirectional) "verified" else if (tunEvidence.bulkStalled) "stalled" else "partial",
                "path" to "TUN", "server" to (serverLabel ?: "unknown"),
                "stall.bytes" to (tunEvidence.stallBytes?.toString() ?: "none"), "detail" to tunEvidence.describe()
            ))
        } catch (e: CancellationException) {
            registry.cancel(tunId, "connection check cancelled")
            throw e
        } catch (e: Exception) {
            if (com.example.vpn.verify.TunCheckPlan.isBindRefusal(e)) {
                registry.notTestable(tunId, com.example.vpn.verify.TunCheckPlan.bindRefusedResult(com.example.vpn.verify.TunCheckPlan.reasonOf(e)))
                return
            }
            // Untested, never evidence that the physical ISP path worked.
            XrayLogManager.w("VPN", "Android TUN check unavailable: ${e.javaClass.simpleName}; local proxy success is not device-level proof")
            registry.finish(tunId, false, "TUN check unavailable: ${e.javaClass.simpleName}",
                com.example.vpn.diagnostics.FailureStage.of(e))
            com.example.vpn.diagnostics.events.EventLog.event("tunnel.bidirectional", attributes = mapOf(
                "result" to "not_tested", "path" to "TUN",
                "detail" to "TUN probe could not run (${e.javaClass.simpleName})"
            ))
        }
    }

    /**
     * The profile Xray runs with: for an app left out of its own VPN with a loopback engine port, the SOCKS outbound
     * goes through a [com.example.vpn.verify.TunForwardMeter] first. Any problem starting it leaves the profile as it
     * was (the session runs without the meter).
     */
    private fun withTunForwardMeter(profile: VlessProfile): VlessProfile {
        com.example.vpn.verify.TunPathStatus.reset()
        com.example.vpn.verify.TunPathStatus.selfExcluded = appOutsideVpn
        com.example.vpn.verify.TunPathStatus.engineProxy = engineEndpoint?.takeIf { appOutsideVpn }
        val endpoint = engineEndpoint ?: return profile
        if (!appOutsideVpn || com.example.vpn.verify.Socks5.endpointOf(profile)?.port != endpoint.port) return profile
        val meter = runCatching { com.example.vpn.verify.TunForwardMeter.start(endpoint.port) }.getOrNull() ?: run {
            XrayLogManager.w("VPN", "TUN forwarding meter unavailable; the device path is not measured this session.")
            return profile
        }
        val rewired = com.example.vpn.verify.TunForwardMeter.rewire(profile, meter.port)
        if (rewired == null) {
            meter.close()
            return profile
        }
        com.example.vpn.verify.TunPathStatus.meter = meter
        XrayLogManager.i("VPN", "TUN → engine traffic is counted on a local meter (tun.forwarded).")
        return rewired
    }

    /**
     * The download through [stalled] stalled on [network] while small requests passed (outside the ~16 KB freeze
     * window): it is kept with the servers frozen here (FreezeBook) and the session moves on, the way failover
     * moves (through connectJob, with the intent it began in): to the next path that also carried traffic in
     * this Smart Connect, or with none a race that leaves the stalled and frozen servers out, at most
     * [MAX_STALL_SWITCHES] times per Connect (see [com.example.vpn.smart.StallFailover]). Never in a pinned
     * session (power button, Trade mode). [userAsked]: the user pressed "Try another server", which is not
     * held back by the automatic switch cap.
     */
    private fun switchAfterStall(attemptId: String, network: String, stalled: VlessProfile, userAsked: Boolean = false,
                                 stallBytes: Int? = null,
                                 /** The quality monitor moves on from a slow session: nothing stalled, so nothing is marked stalled. */
                                 slow: Boolean = false) {
        if (_vpnState.value.attemptId != attemptId) return
        if (!slow) networkMemory.freezes.recordStalled(network, stalled.id)
        // Build 181 Phase 5 (A): an Aether session that stalled mid-session rotates its MASQUE name (6 h cooldown).
        if (!slow && com.example.vpn.sidecar.AetherSidecar.handles(stalled)) runCatching {
            com.example.vpn.connections.AetherSniProbe.sessionLost(com.example.vpn.connections.BuiltinMethodMemory.network())
        }.getOrNull()?.let { XrayLogManager.i("SMART", "Smart SNI: MASQUE name $it stopped working mid-session; the next start uses the next name") }
        serviceScope.launch(Dispatchers.IO) {
            val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
            val usable = saved.filter {
                !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) && com.example.vpn.subscription.SubscriptionPreset.autoSelectable(it)
            }
            val stalledKeys = serverNetworkKeys(stalled) + (saved.firstOrNull { it.id == stalled.id }?.let { serverNetworkKeys(it) }.orEmpty())
            val networks = (usable + smartRunnersUp.map { it.owner }).associate { it.id to serverNetworkKeys(it) }
            val decision = com.example.vpn.smart.StallFailover.decide(com.example.vpn.smart.StallFailover.Input(
                stalledId = stalled.id, pinned = exitPinned(), userAsked = userAsked, lockedExit = exitLockedByMode(),
                switchesSoFar = stallSwitches,
                runnersUp = smartRunnersUp.map { it.owner.id },
                frozen = networkMemory.freezes.frozen(network),
                candidates = usable.map { it.id },
                // The user's "Try another server" may run the later stages again; automatic failover runs them once.
                escalated = stallEscalated && !userAsked,
                maxSwitches = if (userAsked) Int.MAX_VALUE else MAX_STALL_SWITCHES,
                stallBytes = stallBytes, stalledKeys = stalledKeys, networks = networks
            ))
            val byId = saved.associateBy { it.id }
            val name = { id: String -> com.example.core.SecretRedactor.redact(byId[id]?.name ?: if (id == stalled.id) stalled.name else id) }
            if (stallBytes != null) {
                val sameNet = if (com.example.vpn.smart.StallFailover.classify(stallBytes) == com.example.vpn.smart.StallFailover.StallClass.CAP)
                    com.example.vpn.smart.StallFailover.sameNetwork(stalled.id, stalledKeys, networks).size else 0
                XrayLogManager.w("FAILOVER", com.example.vpn.smart.StallFailover.stallLine(stallBytes, stalledKeys, sameNet))
            }
            XrayLogManager.w("FAILOVER", com.example.vpn.smart.StallFailover.describe(decision, name))
            stallEvent(decision, stalled.id, userAsked)
            if (_vpnState.value.attemptId != attemptId) return@launch
            // Build 167: "Try another server" on a power-button session is the user's choice to leave the pinned
            // config. The session continues as Smart Connect from here, leaving the stalled server out.
            if (com.example.vpn.smart.StallFailover.unpinsSession(decision, userAsked, exactSession)) {
                exactSession = false
                smartStarted = true
                XrayLogManager.i("FAILOVER", "Try another server on a pinned session: the user chose to leave it; continuing as Smart Connect.")
            }
            when (decision) {
                is com.example.vpn.smart.StallFailover.Decision.RunnerUp -> {
                    val next = smartRunnersUp.firstOrNull { it.owner.id == decision.toId } ?: return@launch
                    val exclude = networkMemory.freezes.frozen(network) + stalled.id
                    launchSwitch("stall") { ticket ->
                        stallSwitches++
                        smartRunnersUp = smartRunnersUp.filter { it.owner.id != next.owner.id && it.owner.id !in exclude }
                        connect(next.owner, smart = true, exclude = exclude, ticket = ticket)
                    }
                }
                is com.example.vpn.smart.StallFailover.Decision.Race -> {
                    val lead = com.example.vpn.smart.ServerRace.rank(usable, networkMemory.workingKinds(network),
                        networkMemory.recentFailures(network), exclude = decision.exclude, limit = 1).firstOrNull()
                    if (lead == null) {
                        XrayLogManager.w("FAILOVER", "failover · stall · STAY (no saved server to race)")
                        return@launch
                    }
                    launchSwitch("stall") { ticket ->
                        stallSwitches++
                        smartRunnersUp = smartRunnersUp.filter { it.owner.id !in decision.exclude && it.owner.id != lead.id }
                        com.example.vpn.diagnostics.ConnectionMetrics.failoverSwitches.incrementAndGet()
                        connect(lead, smart = true, exclude = decision.exclude, ticket = ticket)
                    }
                }
                // A slow session is not a broken one: the later stages (Tor, DNS tunnels...) are not started for speed.
                is com.example.vpn.smart.StallFailover.Decision.Escalate -> if (slow) {
                    XrayLogManager.i("SMART", "quality · no other saved path to try; staying on the slow one")
                } else {
                    val reason = decision.reason
                    launchSwitch("stall") { ticket -> escalateBeyondSavedServers(network, stalled, reason, ticket) }
                }
                is com.example.vpn.smart.StallFailover.Decision.Stay -> Unit
            }
        }
    }

    /**
     * A stall or freeze failover used up the saved servers in this session ([reason]): the Smart Connect search
     * goes on with its later stages (E emergency transports, F recovery engines such as Tor, serverless, DNS
     * tunnels and slipstream, G config revival), bounded by their own time limits, leaving every saved server
     * out. When none of them carries traffic, the session comes back to [from], which at least carried small
     * requests, instead of ending with no tunnel. Runs once per Connect ([stallEscalated]); the caller holds
     * the switch.
     */
    private suspend fun escalateBeyondSavedServers(network: String, from: VlessProfile, reason: String, ticket: Long) {
        stallEscalated = true
        if (!lifecycle.isCurrent(ticket)) return
        val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
        val savedServers = saved.filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }.map { it.id }.toSet()
        val exclude = savedServers + networkMemory.freezes.frozen(network) + from.id + XRAY_EXHAUSTED_MARKER
        XrayLogManager.w("SMART", "Bulk downloads stalled on every saved server tried ($reason); continuing Smart Connect " +
            "with emergency transports, recovery engines and config revival (stages E-G).")
        escalationEvent("start", reason, from.id)
        showForegroundNotification("Downloads stalling; trying other methods...")
        connect(from, smart = true, exclude = exclude, ticket = ticket)
        if (!lifecycle.isCurrent(ticket)) return
        if (_vpnState.value.status != ConnectionStatus.FAILED) {
            escalationEvent("found", reason, _vpnState.value.activeProfile?.id ?: from.id)
            return
        }
        XrayLogManager.w("SMART", "The later stages found no path that carries traffic; back on " +
            "${com.example.core.SecretRedactor.redact(from.name)}, which carries small requests but stalls on large downloads.")
        escalationEvent("restore", reason, from.id)
        connect(from, pinned = true, ticket = ticket)
    }

    private fun escalationEvent(action: String, reason: String, profileId: String) {
        com.example.vpn.diagnostics.events.EventLog.event("failover.escalate", attributes = mapOf(
            "action" to action, "reason" to reason, "stages" to "E-G",
            "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(profileId) ?: "none")
        ))
    }

    /**
     * The freeze failover gave up on [server] ([reason]): continue with the later stages unless the session is
     * pinned or they already ran. Returns whether it did; the caller holds the switch.
     */
    private suspend fun escalateAfterFreeze(network: String, server: VlessProfile, reason: String, ticket: Long): Boolean {
        if (!com.example.vpn.smart.StallFailover.escalatesAfterFreeze(exitPinned(), stallEscalated)) return false
        escalateBeyondSavedServers(network, server, "freeze16k: $reason", ticket)
        return true
    }

    /**
     * Smart Connect's quality monitor ([com.example.vpn.smart.QualityMonitor]) after the transfer check of [attemptId]:
     * a verified session below the floor is measured once more [com.example.vpn.smart.QualityMonitor.RECHECK_DELAY_MS]
     * later and, when it is still slow, Lantern on its own is restarted once for a new exit, otherwise the next Smart
     * candidate is taken. A stall or freeze has its own failover and is left to it. Never for the user's own pick, the
     * power button's exact config or a locked exit: manual single-engine mode never switches engine or chain.
     */
    private fun checkQuality(attemptId: String, network: String, running: VlessProfile,
                             evidence: com.example.vpn.verify.TrafficEvidence, dialer: com.example.vpn.verify.Dialer,
                             stepMs: Int, workerExit: Boolean) {
        // Issue #463: the measured rate feeds the watchdog's adaptive cap and the churn guard's backend choice; a
        // download at or above the floor makes this path the last good one (for every session kind; nothing is switched).
        val firstRate = com.example.vpn.smart.QualityMonitor.rate(evidence.download, stepMs.toLong())
        if (firstRate != null) linkRate = attemptId to firstRate
        // Autopilot v2: whether the 64 KB upload went through is learned per config and network (AutopilotScore).
        com.example.vpn.smart.QualityMonitor.uploadFailed(evidence.upload)?.let { failed ->
            runCatching { networkMemory.profiles.recordUpload(com.example.vpn.netaware.NetworkAware.key(this), (_vpnState.value.activeProfile ?: running).effectiveFingerprint, ok = !failed) }
        }
        if (firstRate != null && firstRate >= com.example.vpn.autopilot.QualityFloor.FLOOR_BYTES_PER_SECOND &&
            com.example.vpn.smart.QualityMonitor.uploadFailed(evidence.upload) != true)
            runCatching { com.example.vpn.autopilot.ChurnGuard.shared.recordGood(running.id) }
        if (!smartStarted || exactSession) return
        val download = evidence.download
        if (evidence.fixedSizeFreeze || (download as? com.example.vpn.verify.LegResult.Failed)?.stalled == true) return
        val monitor = com.example.vpn.smart.QualityMonitor
        val readings = mutableListOf(monitor.rate(download, stepMs.toLong()))
        // Issue #463: a failed 64 KB upload in the same transfer check counts against the session (QualityFloor).
        val uploadFailed = monitor.uploadFailed(evidence.upload)
        qualityJob?.cancel()
        qualityJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive && _vpnState.value.attemptId == attemptId) {
                val action = monitor.decide(com.example.vpn.smart.QualityMonitor.Input(
                    smart = smartStarted && !exactSession, exitLocked = exitPinned(),
                    lantern = com.example.vpn.sidecar.RadianceSidecar.handles(running), readings = readings.toList(),
                    lanternRotated = qualityLanternRotated, actionsSoFar = qualityActions,
                    msSinceLastAction = qualityLastActionAt.takeIf { it > 0L }?.let { System.currentTimeMillis() - it },
                    uploadFailed = uploadFailed))
                if (action != com.example.vpn.smart.QualityMonitor.Action.STAY || readings.size > 1)
                    XrayLogManager.i("SMART", monitor.describe(action, readings, uploadFailed))
                when (action) {
                    com.example.vpn.smart.QualityMonitor.Action.STAY -> return@launch
                    com.example.vpn.smart.QualityMonitor.Action.RECHECK -> {
                        delay(monitor.RECHECK_DELAY_MS)
                        if (_vpnState.value.attemptId != attemptId) return@launch
                        // The deciding reading is a 1 MiB download (the 64 KB check's rate includes the TLS setup and
                        // reads low on a high-latency chain); on a metered network without the user's permission for
                        // the speed pick, the ordinary 64 KB download again.
                        val meteredOnly = speedPickMetered() &&
                            !runCatching { settingsRepository.getSettings().speedPickOnMetered }.getOrDefault(false)
                        val recheckStep = maxOf(stepMs, monitor.RECHECK_STEP_MS)
                        readings += runCatching {
                            val check = com.example.vpn.verify.TrafficCheck(dialer, stepTimeoutMs = recheckStep,
                                cloudflareWorkerExit = workerExit)
                            val result = if (meteredOnly) check.download() else
                                monitor.recheckTargets().asSequence().map { check.timedDownload(it) }
                                    .firstOrNull { monitor.measured(it) }
                            result?.takeIf { monitor.measured(it) }?.let { monitor.rate(it, recheckStep.toLong()) }
                        }.getOrNull()
                        readings.last()?.let { linkRate = attemptId to it }
                    }
                    com.example.vpn.smart.QualityMonitor.Action.ROTATE_LANTERN_EXIT -> {
                        if (launchSwitch("quality") { ticket ->
                                qualityActions++
                                qualityLastActionAt = System.currentTimeMillis()
                                qualityLanternRotated = true
                                // The same Lantern config, restarted: a fresh start picks a new exit.
                                connect(running, pinned = true, ticket = ticket)
                            }) qualityEvent("rotate-lantern", running.id, readings)
                        return@launch
                    }
                    com.example.vpn.smart.QualityMonitor.Action.NEXT_CANDIDATE -> {
                        qualityActions++
                        qualityLastActionAt = System.currentTimeMillis()
                        qualityEvent("next-candidate", running.id, readings)
                        switchAfterStall(attemptId, network, running, slow = true)
                        return@launch
                    }
                }
            }
        }
    }

    private fun qualityEvent(action: String, profileId: String, readings: List<Long?>) {
        com.example.vpn.diagnostics.events.EventLog.event("smart.quality", attributes = mapOf(
            "action" to action,
            "readings" to readings.joinToString(",") { it?.toString() ?: "none" },
            "floor" to com.example.vpn.smart.QualityMonitor.MIN_BYTES_PER_SECOND.toString(),
            "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(profileId) ?: "none")
        ))
    }

    /** The power button or Trade mode pinned this session's config: failover never changes it. */
    private suspend fun exitPinned(): Boolean = exactSession || exitLockedByMode()

    /** Trade mode: the exit address must never change, not even when the user asks for another server. */
    private suspend fun exitLockedByMode(): Boolean = runCatching {
        com.example.vpn.safety.OperatingModePolicy.of(settingsRepository.getSettings().operationalMode).lockExit
    }.getOrDefault(false)

    /**
     * A pinned session's tunnel ([running], the power button's own config) stopped carrying traffic for
     * [com.example.vpn.smart.PinnedRecovery.WINDOWS_BEFORE_RESTART] windows (build 173: Psiphon "connected", every check
     * "SOCKS reply 1" for five minutes, never recovered). The SAME config is restarted, never another one: Psiphon on
     * any region leaves the region that went dead. Meanwhile the state, the notification and the Home card say so and
     * offer Smart Connect and the path verified on this network (Psiphon over Lantern for direct Psiphon) with one tap.
     */
    private fun restartPinned(running: VlessProfile, reason: String, restartNo: Int) {
        if (!exactSession) return
        val network = ledgerNetwork()
        val name = com.example.core.SecretRedactor.redact(running.name)
        val direct = com.example.vpn.connections.PsiphonChainMemory.isDirect(running)
        psiphonRegionInUse?.takeIf { it.third == running.id && it.first == network }?.let { (net, region, _) ->
            runCatching { networkMemory.psiphonRegions.recordFailure(net, region) }
            psiphonAvoid = net to setOf(region)
        }
        if (direct) com.example.vpn.connections.PsiphonChainMemory.recordDirectFailure(network)
        val chain = com.example.vpn.connections.PsiphonChainMemory.chainProfile()
        val suggestion: Pair<String, String>? = if (direct && com.example.vpn.connections.PsiphonChainMemory.suggestChain(
                direct = true, exact = true,
                chainAvailable = com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(chain) == null,
                chainAlreadyTried = false)) chain.id to chain.name
            else runCatching { networkMemory.winners.best(network, setOf(running.id)) }.getOrNull()?.let { it.profileId to it.label() }
        pinnedRestartNote = PinnedRestartNote(name, suggestion?.first, suggestion?.second)
        mutateState { it.copy(pinnedRestartOf = name, suggestedProfileId = suggestion?.first, suggestedProfileName = suggestion?.second) }
        showForegroundNotification("$name stopped carrying traffic — reconnecting…")
        com.example.vpn.diagnostics.events.EventLog.event("pinned.restart", com.example.vpn.diagnostics.events.Severity.WARN,
            attributes = mapOf(
                "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(running.id) ?: "none"),
                "restart" to restartNo.toString(),
                "avoid.region" to (psiphonAvoid?.second?.joinToString(",") ?: "none"),
                "last.check" to (failoverManager?.lastCheckFailure ?: "unknown"),
                "since.verified.s" to (_vpnState.value.lastConnectedTime?.let { ((System.currentTimeMillis() - it) / 1000).toString() } ?: "unknown"),
                "suggested" to (suggestion?.first?.let { com.example.vpn.diagnostics.events.DiagEvent.profileRef(it) } ?: "none")))
        launchSwitch("pinned restart $restartNo · $name") { ticket ->
            XrayLogManager.w("FAILOVER", "Restarting $name (${ConnectOrigin.configOf(powerButtonSession)}): $reason")
            connect(running, smart = false, ticket = ticket)
        }
    }

    /**
     * Starts an automatic move of the running session ([block] gets the intent ticket), unless another switch
     * is already under way. Through connectJob, so a Connect or Disconnect cancels it.
     */
    private fun launchSwitch(what: String, block: suspend (Long) -> Unit): Boolean {
        val ticket = lifecycle.current()
        if (!lifecycle.tryBeginSwitch()) {
            XrayLogManager.w("FAILOVER", "failover · $what · another switch is already under way")
            return false
        }
        mutateState { com.example.data.model.ConnectionVerification.onSwitching(it) }
        connectJob = serviceScope.launch(AttemptTicket(ticket)) {
            try { block(ticket) } finally { lifecycle.endSwitch() }
        }
        return true
    }

    private fun stallEvent(d: com.example.vpn.smart.StallFailover.Decision, profileId: String, userAsked: Boolean) {
        com.example.vpn.diagnostics.events.EventLog.event("failover.stall", attributes = mapOf(
            "action" to com.example.vpn.smart.StallFailover.action(d),
            "reason" to com.example.vpn.smart.StallFailover.reason(d),
            "trigger" to if (userAsked) "user" else "transfer-check",
            "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(profileId) ?: "none")
        ))
    }

    /**
     * The upload/download check through the TUN finished for [attemptId]: what it says about the running server
     * on [network] goes into FreezeBook, and a ~16 KB freeze starts the freeze failover ([onFreeze]). Any other
     * download stall keeps the runner-up switch ([switchAfterStall]).
     */
    private fun onTransferChecked(attemptId: String, network: String, evidence: com.example.vpn.verify.TrafficEvidence) {
        val state = _vpnState.value
        if (state.attemptId != attemptId) return
        val running = state.activeProfile ?: return
        val freezes = networkMemory.freezes
        val rescue = freezeRescue?.takeIf { it.variantId == running.id }
        val label = rescue?.let { "failover · freeze16k · ${it.rescue.label} ${com.example.core.SecretRedactor.redact(running.name)}" }
        val download = evidence.download
        // "رفع تحریم سریع": Home's per-service ticks follow this data check too (AntiSanctionChain.marks).
        if (antiSanctionSession) {
            val dataOk = download is com.example.vpn.verify.LegResult.Passed
            com.example.vpn.antisanction.AntiSanctionChain.dataChecked(dataOk)
            if (!dataOk) XrayLogManager.w("VPN", "anti-sanction · the data check through the exit carried no data: " +
                "Home shows the AI services as not usable (⚠) instead of ✓")
        }
        val uplinkStall = com.example.vpn.stealth.recordslice.UplinkShield.signature(evidence)
        // The Uplink Shield's result on this network: it helped when the upload no longer stalls at 16 KB.
        // MSS ladder: a step that did not help, with downloads passing, steps down at once (1360 → 1220 → 1140).
        var shieldStep: Int? = null
        var shieldFrom = com.example.vpn.stealth.recordslice.UplinkShield.MSS
        if (rescue?.rescue == com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD) {
            val mss = rescue?.mss ?: com.example.vpn.stealth.recordslice.UplinkShield.mss(running) ?: com.example.vpn.stealth.recordslice.UplinkShield.MSS
            val helped = !uplinkStall && !evidence.fixedSizeFreeze
            shieldFrom = mss
            networkMemory.shield.record(network, helped = helped, mss = mss)
            shieldEvent(if (helped) "helped" else "no-help", running.id, mss)
            if (!helped && !evidence.fixedSizeFreeze && download is com.example.vpn.verify.LegResult.Passed &&
                networkMemory.shield.mayTry(network)) {
                shieldStep = networkMemory.shield.nextMss(network).takeIf { it < mss }
            }
        }
        when {
            shieldStep != null && rescue != null -> {
                val step: Int = shieldStep ?: com.example.vpn.stealth.recordslice.UplinkShield.MSS
                val from = shieldFrom
                val retry = com.example.vpn.smart.FreezeFailover.Decision.Retry(rescue.serverId,
                    com.example.vpn.stealth.recordslice.UplinkShield.enable(running, step),
                    com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD)
                val name = { _: String -> com.example.core.SecretRedactor.redact(running.name) }
                serviceScope.launch(Dispatchers.IO) {
                    if (exitPinned() || _vpnState.value.attemptId != attemptId) return@launch
                    XrayLogManager.w("FAILOVER", "failover · upload16k · uplink shield at $from B did not clear " +
                        "the stall; stepping the MSS down to $step B")
                    shieldEvent("retry", running.id, step)
                    startFreezeRescue(network, running, retry, name)
                }
            }
            evidence.fixedSizeFreeze -> {
                freezes.recordFrozen(network, running.id)
                if (label != null) XrayLogManager.w("FAILOVER", "$label: the download froze again after about 16 KB.")
                freezeRescue = null
                // Upload capped at 16 KB and a download that carried nothing (#218): the only same-server rescue still
                // worth one try is the Uplink Shield (#220), and only when it has not already failed on this network
                // (UplinkShieldBook.mayTry) and the config can take it; otherwise no same-server rescue, move on now.
                val shieldFirst = evidence.uploadFreezeDeadDownload && uplinkStall && rescue == null &&
                    running.id !in freezeRescued && networkMemory.shield.mayTry(network) &&
                    com.example.vpn.smart.FreezeFailover.canShield(running) &&
                    !com.example.vpn.sidecar.Sidecars.isEngineProfile(running)
                if (evidence.uploadFreezeDeadDownload) XrayLogManager.w("FAILOVER", "failover · freeze16k · upload stalled at " +
                    "${evidence.stallBytes ?: 16384} B and the download carried nothing: marked frozen on this network; " +
                    if (shieldFirst) "one same-server try with the Uplink Shield first" else "switching")
                onFreeze(attemptId, network, running, rescueTried = rescue != null || running.id in freezeRescued ||
                    (evidence.uploadFreezeDeadDownload && !shieldFirst), uplinkStall = uplinkStall)
            }
            download is com.example.vpn.verify.LegResult.Passed && uplinkStall && rescue == null &&
                running.id !in freezeRescued && networkMemory.shield.mayTry(network) &&
                com.example.vpn.smart.FreezeFailover.canShield(running) &&
                !com.example.vpn.sidecar.Sidecars.isEngineProfile(running) -> {
                // Downloads pass but every upload stops at the 16 KB grade: try the same server with the MSS clamp.
                freezes.recordGood(network, running.id)
                val shieldMss = networkMemory.shield.nextMss(network)
                val retry = com.example.vpn.smart.FreezeFailover.Decision.Retry(running.id,
                    com.example.vpn.stealth.recordslice.UplinkShield.enable(running, shieldMss),
                    com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD)
                val name = { _: String -> com.example.core.SecretRedactor.redact(running.name) }
                serviceScope.launch(Dispatchers.IO) {
                    // A pinned config (power button without fallback, Trade mode) is never changed.
                    if (exitPinned() || _vpnState.value.attemptId != attemptId) return@launch
                    XrayLogManager.w("FAILOVER", "failover · upload16k · the upload stalled at the 16 KB grade; " +
                        com.example.vpn.smart.FreezeFailover.describe(retry, name))
                    shieldEvent("retry", running.id, shieldMss)
                    startFreezeRescue(network, running, retry, name)
                }
            }
            download is com.example.vpn.verify.LegResult.Passed &&
                (evidence.upload as? com.example.vpn.verify.LegResult.Failed)?.stalled != true -> {
                // Passed the transfer check here: last-known-good on this network.
                freezes.recordGood(network, running.id, rescue?.rescue?.key)
                if (rescue == null) startSpeedPick(attemptId, network, running)
                if (label != null) {
                    XrayLogManager.i("FAILOVER", "$label: passed the transfer check (${download.bytes / 1024} KB)" +
                        if (uplinkStall) "; the upload still stalls at the 16 KB grade." else ".")
                    freezeEvent("rescued", rescue?.rescue?.key.orEmpty(), running.id)
                    freezeRescue = null
                }
            }
            (download as? com.example.vpn.verify.LegResult.Failed)?.stalled == true ->
                switchAfterStall(attemptId, network, running, stallBytes = (download as? com.example.vpn.verify.LegResult.Failed)?.bytes)
            silentTransfer(evidence) -> onSilentTransfer(attemptId, network, running, evidence)
        }
    }

    /**
     * The tunnel answered its first small request, but the download timed out on every reference with not one byte
     * and the upload was not confirmed either: "connected but no data" (HopFox: ~70 % of failures in Iran). Before
     * this, such a session stayed up with nothing switching, because no branch above matched a zero-byte timeout.
     */
    private fun silentTransfer(evidence: com.example.vpn.verify.TrafficEvidence): Boolean {
        if (!com.example.vpn.verify.EngineThroughput.enabled) return false
        val down = evidence.download as? com.example.vpn.verify.LegResult.Failed ?: return false
        return down.bytes == 0 && down.stage == com.example.vpn.diagnostics.FailureStage.TIMEOUT &&
            evidence.upload !is com.example.vpn.verify.LegResult.Passed
    }

    private fun onSilentTransfer(attemptId: String, network: String, running: VlessProfile, evidence: com.example.vpn.verify.TrafficEvidence) {
        if (_vpnState.value.attemptId != attemptId) return
        val identity = runCatching { com.example.vpn.smart.NetworkIdentity.current(this) }.getOrNull()
        val udp = runCatching { com.example.vpn.smart.BlockAware.traits(running).udpHeavy }.getOrDefault(false)
        identity?.let { com.example.vpn.smart.ThroughputBook.shared.record(it, com.example.vpn.smart.ThroughputVerdict.Verdict.SILENT, udp) }
        runCatching {
            val cap = com.example.vpn.smart.NetworkCapabilityDetector.last
            com.example.vpn.smart.BlockAware.log(com.example.vpn.smart.BlockAware.classify(this, cap,
                iranLike = com.example.vpn.connectivity.NetworkFirewalls.detect(network) != com.example.vpn.connectivity.NetworkFirewalls.Firewall.OTHER),
                "silent session")
        }
        XrayLogManager.w("FAILOVER", "failover · silent · ${com.example.core.SecretRedactor.redact(running.name)} answered small requests " +
            "but carried no data (${evidence.describe()}); trying the next path")
        switchAfterStall(attemptId, network, running, stallBytes = null)
    }

    private fun speedPickMetered(): Boolean =
        _environment.value?.signals?.contains(com.example.vpn.smart.NetworkEnvironment.Signal.METERED) == true ||
            runCatching {
                val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return@runCatching false
                val n = com.example.vpn.smart.NetworkCapabilityDetector.physical(cm) ?: return@runCatching cm.isActiveNetworkMetered
                cm.getNetworkCapabilities(n)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
            }.getOrDefault(false)

    /**
     * Before a Smart pick's Xray core starts: the race's other verified servers (up to
     * [com.example.vpn.smart.PostConnectSpeedPick.MAX_ALTERNATES]) become loopback probes in that core, unless the
     * speed pick already ran since the last Connect or the network is metered without the user's permission.
     */
    private fun stageSpeedProbes(settings: AppSettings) {
        val pick = com.example.vpn.smart.PostConnectSpeedPick
        val network = com.example.vpn.smart.NetworkKey.current(this)
        val frozen = networkMemory.freezes.frozen(network)
        val byOwner = smartRunnersUp.filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it.owner) &&
            it.profile.profileType != ProfileType.XRAY_JSON }.associateBy { it.owner.id }
        val ids = pick.pickAlternates(smartRunnersUp.map { it.owner.id }.filter { it in byOwner }, current = "", exclude = frozen)
        val metered = speedPickMetered()
        if (!pick.applies(smartPick = true, tunPath = !appOutsideVpn, metered = metered,
                allowMetered = settings.speedPickOnMetered, alternates = ids.size, alreadyRan = speedPickRan)) {
            if (metered && ids.isNotEmpty() && !speedPickRan && !settings.speedPickOnMetered)
                XrayLogManager.i("SMART", "speed-pick · skipped on a metered network (Settings → Failover to allow it).")
            return
        }
        val probes = ids.mapIndexedNotNull { i, id ->
            val w = byOwner[id] ?: return@mapIndexedNotNull null
            val tag = "${pick.TAG_PREFIX}$i"
            val out = runCatching {
                pick.standaloneOutbound(org.json.JSONObject(com.example.xray.XrayConfigBuilder.buildJson(w.profile, AppSettings())), tag)
            }.getOrNull() ?: return@mapIndexedNotNull null
            com.example.vpn.smart.PostConnectSpeedPick.Probe(id, tag, com.example.vpn.sidecar.Sidecars.freeLoopbackPort(),
                com.example.vpn.sidecar.Sidecars.randomToken(9), com.example.vpn.sidecar.Sidecars.randomToken(), out)
        }
        if (probes.isNotEmpty()) pick.stage(probes)
    }

    /**
     * The Smart pick passed its transfer check: time a ~2 MB download through it (the TUN) and through each probe
     * the core carries, one after another, and move to an alternate only when it was more than 10% faster
     * ([com.example.vpn.smart.PostConnectSpeedPick.decide]). Runs at most once per Connect; a pinned session never moves.
     */
    private fun startSpeedPick(attemptId: String, network: String, running: VlessProfile) {
        val pick = com.example.vpn.smart.PostConnectSpeedPick
        val probes = pick.active
        if (probes.isEmpty() || speedPickRan) return
        speedPickRan = true
        serviceScope.launch(Dispatchers.IO) {
            if (exitPinned() || _vpnState.value.attemptId != attemptId) return@launch
            fun measure(dialer: com.example.vpn.verify.Dialer, target: com.example.vpn.verify.TrafficCheck.Target): Long? = runCatching {
                (com.example.vpn.verify.TrafficCheck(dialer, downloads = listOf(target), stepTimeoutMs = pick.STEP_TIMEOUT_MS)
                    .timedDownload(target) as? com.example.vpn.verify.LegResult.Passed)?.bytesPerSecond
            }.getOrNull()
            // The first reference that works through the server in use times every route, so the rates compare.
            var measured: Pair<com.example.vpn.verify.TrafficCheck.Target, Long>? = null
            for (t in com.example.vpn.verify.TrafficCheck.SPEED_PICK_DOWNLOADS) {
                if (!isActive || _vpnState.value.attemptId != attemptId) return@launch
                val rate = kotlinx.coroutines.runInterruptible { measure(com.example.vpn.verify.RouteDialers.vpn(this@RayVpnService), t) }
                if (rate != null) { measured = t to rate; break }
            }
            val (target, current) = measured ?: run {
                XrayLogManager.i("SMART", "speed-pick · the download through the server in use could not be timed; staying.")
                return@launch
            }
            val rates = linkedMapOf<String, Long?>()
            for (p in probes) {
                if (!isActive || _vpnState.value.attemptId != attemptId) return@launch
                rates[p.ownerId] = kotlinx.coroutines.runInterruptible {
                    measure(com.example.vpn.verify.RouteDialers.engine(com.example.vpn.verify.Socks5.Endpoint("127.0.0.1", p.port, p.user, p.pass)), target)
                }
                rates[p.ownerId]?.let { networkMemory.speeds.record(network, p.ownerId, it, stalled = false) }
            }
            val kb = { r: Long? -> r?.let { "${it / 1024} KB/s" } ?: "not measured" }
            XrayLogManager.i("SMART", "speed-pick · in use ${kb(current)}; " +
                rates.entries.joinToString { "${com.example.vpn.diagnostics.events.DiagEvent.profileRef(it.key) ?: "alt"} ${kb(it.value)}" })
            val to = pick.decide(current, rates)
            com.example.vpn.diagnostics.events.EventLog.event("smart.speed_pick", attributes = mapOf(
                "result" to if (to == null) "stay" else "switch", "alternates" to rates.size.toString(),
                "current_bps" to current.toString(), "best_bps" to (rates.values.filterNotNull().maxOrNull()?.toString() ?: "none")))
            if (to == null || _vpnState.value.attemptId != attemptId || exitPinned()) return@launch
            val lead = smartRunnersUp.firstOrNull { it.owner.id == to } ?: return@launch
            XrayLogManager.i("SMART", "speed-pick · switching: ${com.example.core.SecretRedactor.redact(lead.owner.name)} was more " +
                "than ${(pick.SWITCH_MARGIN * 100).toInt()}% faster than ${com.example.core.SecretRedactor.redact(running.name)}.")
            launchSwitch("speed-pick") { ticket ->
                smartRunnersUp = smartRunnersUp.filter { it.owner.id != lead.owner.id }
                connect(lead.owner, smart = true, exclude = setOf(running.id), ticket = ticket)
            }
        }
    }

    /**
     * The running [server] shows the censor's ~16 KB freeze on [network]: small requests pass, so the failover
     * watchdog never switches, but bulk downloads stop. Retry the same server once with deep fragmentation (or
     * its saved XHTTP form), then move to a verified backup; see [com.example.vpn.smart.FreezeFailover]. The
     * traffic-blocking interface stays up during each move (connect keeps protection before tearing down).
     */
    private fun onFreeze(attemptId: String, network: String, server: VlessProfile, rescueTried: Boolean,
                         uplinkStall: Boolean = false) {
        serviceScope.launch(Dispatchers.IO) {
            val (decision, name) = freezeDecision(network, server, rescueTried, uplinkStall)
            XrayLogManager.w("FAILOVER", com.example.vpn.smart.FreezeFailover.describe(decision, name))
            if (_vpnState.value.attemptId != attemptId) return@launch
            when (decision) {
                is com.example.vpn.smart.FreezeFailover.Decision.Retry -> startFreezeRescue(network, server, decision, name)
                is com.example.vpn.smart.FreezeFailover.Decision.Switch -> {
                    val ticket = lifecycle.current()
                    if (!lifecycle.tryBeginSwitch()) {
                        XrayLogManager.w("FAILOVER", "failover · freeze16k · FAIL (another switch is already under way)")
                        return@launch
                    }
                    connectJob = serviceScope.launch(AttemptTicket(ticket)) {
                        try { runFreezeSwitch(network, decision, name, ticket) } finally { lifecycle.endSwitch() }
                    }
                }
                is com.example.vpn.smart.FreezeFailover.Decision.Fail -> {
                    freezeEvent("fail", decision.reason, server.id)
                    if (com.example.vpn.smart.StallFailover.escalatesAfterFreeze(exitPinned(), stallEscalated)) {
                        val reason = decision.reason
                        launchSwitch("freeze16k") { ticket -> escalateBeyondSavedServers(network, server, "freeze16k: $reason", ticket) }
                    }
                }
            }
        }
    }

    private suspend fun freezeDecision(network: String, server: VlessProfile, rescueTried: Boolean, uplinkStall: Boolean = false):
        Pair<com.example.vpn.smart.FreezeFailover.Decision, (String) -> String> {
        val saved = runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
        val byId = saved.associateBy { it.id }
        val usable = { p: VlessProfile ->
            !com.example.vpn.sidecar.Sidecars.isEngineProfile(p) && com.example.vpn.subscription.SubscriptionPreset.autoSelectable(p)
        }
        val freezes = networkMemory.freezes
        val pinned = exitPinned()
        val savedServer = byId[server.id] ?: server
        val decision = com.example.vpn.smart.FreezeFailover.decide(com.example.vpn.smart.FreezeFailover.Input(
            server = savedServer, running = savedServer, pinned = pinned, rescueTried = rescueTried,
            switchesSoFar = freezeSwitches,
            runnersUp = smartRunnersUp.map { it.owner }.filter(usable),
            lastGood = freezes.lastGood(network).mapNotNull { byId[it] }.filter(usable),
            frozen = freezes.frozen(network), saved = saved.filter(usable),
            engineProgram = com.example.vpn.sidecar.Sidecars.isEngineProfile(server),
            serverKeys = serverNetworkKeys(server) + serverNetworkKeys(savedServer),
            networks = (saved.filter(usable) + smartRunnersUp.map { it.owner }).associate { it.id to serverNetworkKeys(it) },
            uplinkStall = uplinkStall, shieldMayTry = networkMemory.shield.mayTry(network),
            shieldMss = networkMemory.shield.nextMss(network)
        ))
        val name = { id: String -> com.example.core.SecretRedactor.redact(byId[id]?.name ?: if (id == server.id) server.name else id) }
        return decision to name
    }

    /** Reconnects the same server as the rescue variant; when that carries no traffic at all, moves on at once. */
    private fun startFreezeRescue(network: String, server: VlessProfile, d: com.example.vpn.smart.FreezeFailover.Decision.Retry,
                                  name: (String) -> String) {
        val ticket = lifecycle.current()
        if (!lifecycle.tryBeginSwitch()) {
            XrayLogManager.w("FAILOVER", "failover · freeze16k · FAIL (another switch is already under way)")
            return
        }
        freezeRescued += d.serverId
        val shieldMss = if (d.rescue == com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD)
            com.example.vpn.stealth.recordslice.UplinkShield.mss(d.variant) else null
        freezeRescue = FreezeRescue(d.serverId, d.variant.id, d.rescue, shieldMss)
        freezeEvent("retry", d.rescue.key, d.serverId)
        mutateState { com.example.data.model.ConnectionVerification.onSwitching(it) }
        connectJob = serviceScope.launch(AttemptTicket(ticket)) {
            try {
                connect(d.variant, pinned = true, ticket = ticket)
                // The retry's transfer check decides when it carried traffic; with none at all, move on now.
                if (lifecycle.isCurrent(ticket) && freezeRescue?.variantId == d.variant.id && !_vpnState.value.isConnected) {
                    freezeRescue = null
                    // A shield retry that carried nothing at all did not help here.
                    if (d.rescue == com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD) {
                        val mss = shieldMss ?: com.example.vpn.stealth.recordslice.UplinkShield.MSS
                        networkMemory.shield.record(network, helped = false, mss = mss)
                        shieldEvent("no-help", d.serverId, mss)
                    }
                    XrayLogManager.w("FAILOVER", "failover · freeze16k · ${d.rescue.label} ${name(d.serverId)}: carried no traffic.")
                    val (next, nextName) = freezeDecision(network, server, rescueTried = true)
                    XrayLogManager.w("FAILOVER", com.example.vpn.smart.FreezeFailover.describe(next, nextName))
                    when (next) {
                        is com.example.vpn.smart.FreezeFailover.Decision.Switch -> runFreezeSwitch(network, next, nextName, ticket)
                        is com.example.vpn.smart.FreezeFailover.Decision.Fail -> {
                            freezeEvent("fail", next.reason, server.id)
                            escalateAfterFreeze(network, server, next.reason, ticket)
                        }
                        is com.example.vpn.smart.FreezeFailover.Decision.Retry -> Unit
                    }
                }
            } finally {
                lifecycle.endSwitch()
            }
        }
    }

    /**
     * Moves off the frozen server (the caller holds the switch): to the verified backup, or with none a Smart
     * Connect race that leaves every server frozen on this network out.
     */
    private suspend fun runFreezeSwitch(network: String, d: com.example.vpn.smart.FreezeFailover.Decision.Switch,
                                        name: (String) -> String, ticket: Long) {
        val frozen = networkMemory.freezes.frozen(network) + d.fromId + d.sameNetwork
        val lead = d.to ?: runCatching { serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
            .filter { !com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }
            .let { com.example.vpn.smart.ServerRace.rank(it, networkMemory.workingKinds(network), networkMemory.recentFailures(network),
                exclude = frozen, limit = 1) }.firstOrNull()
        if (lead == null) {
            XrayLogManager.w("FAILOVER", "failover · freeze16k · FAIL (no other saved server to move ${name(d.fromId)} to)")
            freezeEvent("fail", "no backup", d.fromId)
            val from = runCatching { serverRepository.getProfileById(d.fromId) }.getOrNull() ?: _vpnState.value.activeProfile
            if (from != null) escalateAfterFreeze(network, from, "no backup", ticket)
            return
        }
        if (!lifecycle.isCurrent(ticket)) return
        mutateState { com.example.data.model.ConnectionVerification.onSwitching(it) }
        freezeSwitches++
        smartRunnersUp = smartRunnersUp.filter { it.owner.id !in frozen && it.owner.id != lead.id }
        com.example.vpn.diagnostics.ConnectionMetrics.failoverSwitches.incrementAndGet()
        freezeEvent("switch", d.to?.let { "backup" } ?: "race", d.fromId)
        connect(lead, smart = true, exclude = frozen, ticket = ticket)
    }

    /**
     * The Uplink Shield's run on [network] ended with no transfer verdict: recorded inconclusive (never as help). After
     * [com.example.vpn.smart.UplinkShieldBook.MAX_INCONCLUSIVE] in a row the shield is skipped there for 12 h.
     */
    private fun shieldNoVerdict(network: String, serverId: String, why: String,
                                mss: Int = com.example.vpn.stealth.recordslice.UplinkShield.MSS) {
        val book = networkMemory.shield
        val n = book.recordInconclusive(network, mss)
        if (freezeRescue?.serverId == serverId && freezeRescue?.rescue == com.example.vpn.smart.FreezeFailover.Rescue.UPLINK_SHIELD) freezeRescue = null
        XrayLogManager.i("FAILOVER", "failover · uplink-shield · inconclusive ($why): $n in a row on this network" +
            if (!book.mayTry(network)) "; not tried here for ${com.example.vpn.smart.UplinkShieldBook.NO_HELP_COOLDOWN_MS / 3_600_000} h" else "")
        shieldEvent("inconclusive", serverId, mss)
    }

    private fun shieldEvent(action: String, profileId: String,
                            mss: Int = com.example.vpn.stealth.recordslice.UplinkShield.MSS) {
        com.example.vpn.diagnostics.events.EventLog.event("failover.uplink_shield", attributes = mapOf(
            "action" to action, "mss" to mss.toString(),
            "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(profileId) ?: "none")
        ))
    }

    private fun freezeEvent(action: String, detail: String, profileId: String) {
        com.example.vpn.diagnostics.events.EventLog.event("failover.freeze16k", attributes = mapOf(
            "action" to action, "detail" to detail,
            "profile" to (com.example.vpn.diagnostics.events.DiagEvent.profileRef(profileId) ?: "none")
        ))
    }

    /** A request that went through the tunnel, recorded so the PASS can be checked later. */
    private fun passEvent(testType: String, elapsedMs: Long) {
        val s = _vpnState.value
        com.example.vpn.diagnostics.events.EventLog.pass(
            testType = testType,
            destination = if (engineEndpoint == null) java.net.URI(com.example.xray.RealDelayProbe.PROBE_URL).host else "HTTPS probe target",
            profileRef = com.example.vpn.diagnostics.events.DiagEvent.profileRef(s.activeProfile?.id ?: s.attemptedProfileId),
            elapsedMs = elapsedMs,
            interfaceName = if (engineEndpoint == null) "tun (VPN network)" else "engine local proxy"
        )
    }

    /** Traffic went through [profile]: its evidence and, for a free config, the last-known-good pool. */
    private fun onTrafficVerified(profile: VlessProfile, rttMs: Long?) {
        if (rttMs != null) {
            val network = com.example.vpn.smart.NetworkKey.current(this)
            networkMemory.recordSuccess(network, com.example.vpn.stealth.ConnectionKind.of(profile), rttMs)
            _environment.value = com.example.vpn.smart.NetworkEnvironment.observe(this, networkMemory, dnsPoisoned || dnsTamperedOn(network))
        }
        recordFreeOutcome(profile, success = true, rttMs = rttMs, stage = null)
    }

    private fun recordFreeOutcome(profile: VlessProfile, success: Boolean, rttMs: Long?, stage: com.example.vpn.diagnostics.FailureStage?) {
        if (!isFreeConfig(profile)) return
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                val app = com.example.RayApplication.instance
                val network = com.example.vpn.smart.NetworkCapabilityDetector.last?.key()
                app.freeConfigEvidence.record(profile.effectiveFingerprint, com.example.vpn.hub.ConnectivityMeasurement(
                    timestamp = System.currentTimeMillis(),
                    kind = com.example.vpn.hub.ConnectivityMeasurement.Kind.CONNECTION,
                    success = success, networkKey = network, rttMs = rttMs, failureStage = stage
                ))
                if (success) {
                    app.lastKnownGood.recordVerified(profile, rttMs, System.currentTimeMillis())
                    app.lastKnownGood.dropDead({ fp ->
                        app.freeConfigEvidence.lifecycle(fp) == com.example.vpn.hub.FreeConfigLifecycle.DEAD
                    }, profile.effectiveFingerprint)
                }
            }.onFailure { XrayLogManager.w("FREE", "Could not record the free config result: ${it.message}") }
        }
    }

    private fun isFreeConfig(profile: VlessProfile): Boolean =
        com.example.vpn.hub.FreeConfigList.isList(profile.sourceSubscription.orEmpty()) ||
            com.example.vpn.hub.FreeConfigList.isList(profile.subscriptionUrl.orEmpty())

    /** The engine reported a failed start: the stage is ENGINE_START_FAILED whatever the message says. */
    private class EngineStartException(cause: Throwable) : RuntimeException(cause.message, cause)

    // ---- Unlock mode: DNS only ----

    private var unlockVerifyJob: Job? = null

    /**
     * Connect, Reconnect or an Always-on start while the mode is Unlock. No profile, no engine and no traffic
     * block: the service only swaps the resolver (see [connectUnlockLocked]).
     */
    private fun startUnlock(action: String?): Int {
        if (!showForegroundNotification(com.example.ui.language.LanguageStore.localized(this).getString(R.string.unlock_notification_starting))) {
            updateState(_vpnState.value.copy(status = ConnectionStatus.FAILED, errorMessage = "Foreground notification could not be started."))
            stopSelf()
            return START_NOT_STICKY
        }
        if (action != ACTION_RECONNECT || !_vpnState.value.isTunnelUp) {
            updateState(_vpnState.value.copy(status = ConnectionStatus.PREPARING, errorMessage = null))
        }
        lifecycle.newIntent()
        exactSession = false
        smartStarted = false
        cancelSmartRetry()
        pinnedRestartNote = null
        connectJob?.cancel()
        com.example.vpn.sidecar.EngineReaper.stopAll()
        com.example.vpn.sidecar.EngineHandoff.clear()
        connectJob = serviceScope.launch(AttemptTicket(lifecycle.current())) { connectionMutex.withLock { connectUnlockLocked() } }
        return START_STICKY
    }

    /**
     * Unlock mode: check the Unlock DNS servers from the phone's own network, pick one (fastest usable, or the
     * user's choice), and bring up the DNS-only TUN ([com.example.vpn.safety.UnlockDnsRoutePolicy]) whose only
     * route is the in-tunnel DNS address. Every other packet keeps using the phone's network directly.
     */
    private suspend fun connectUnlockLocked(): Unit = withContext(Dispatchers.IO) {
        val text = com.example.ui.language.LanguageStore.localized(this@RayVpnService)
        val previous = _vpnState.value
        val sessionId = newId()
        val attemptId = newId()
        fun failed(message: String) {
            XrayLogManager.w("UNLOCK", message)
            disconnectResources()
            updateState(ConnectionState(status = ConnectionStatus.FAILED, errorMessage = message,
                sessionId = sessionId, attemptId = attemptId, networkGeneration = previous.networkGeneration))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        updateState(ConnectionState(status = ConnectionStatus.CONNECTING, sessionId = sessionId, attemptId = attemptId,
            activeRoute = "Unlock DNS", networkGeneration = previous.networkGeneration))
        // Unlock never holds the traffic block: there is no tunnel to leak from, only a resolver to swap.
        supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.UNLOCK_MODE)
        checkLockdown()
        if (_lockdown.value == com.example.vpn.safety.MaximusVpnSupervisor.Lockdown.ON) {
            // With "Block connections without VPN", Android drops every packet outside the TUN, i.e. all of them.
            return@withContext failed(text.getString(R.string.unlock_error_lockdown))
        }
        // Stop whatever ran before (a tunnel and its engines) and release its interface.
        disconnectResources()
        com.example.vpn.unlock.UnlockDns.load(this@RayVpnService)
        var choice = com.example.vpn.unlock.UnlockDns.state.value
        var checks: List<com.example.vpn.unlock.ServerCheck> = emptyList()
        var found: String? = null
        // Build 178 field report: one failed check (0.27 s, right after a network change) ended the Connect; the user's
        // retry 16 s later worked. The servers are checked up to UnlockConnectRetry.ATTEMPTS times before failing.
        var attempt = 0
        while (found == null) {
            attempt++
            val pause = com.example.vpn.unlock.UnlockConnectRetry.delayBeforeMs(attempt)
            if (pause > 0) {
                XrayLogManager.i("UNLOCK", "No Unlock DNS server answered correctly (check ${attempt - 1}/" +
                    "${com.example.vpn.unlock.UnlockConnectRetry.ATTEMPTS}); checking again in ${pause / 1000}s.")
                runCatching { com.example.vpn.diagnostics.events.EventLog.event("unlock.retry", attributes = mapOf(
                    "check" to attempt.toString(), "of" to com.example.vpn.unlock.UnlockConnectRetry.ATTEMPTS.toString(),
                    "after.ms" to pause.toString())) }
                runCatching { showForegroundNotification(text.getString(R.string.unlock_notification_rechecking)) }
                delay(pause)
                choice = com.example.vpn.unlock.UnlockDns.state.value
            }
            checks = com.example.vpn.unlock.UnlockDns.checkServers(choice.servers)
            com.example.vpn.unlock.UnlockDns.publishChecks(checks)
            checks.forEach { c ->
                XrayLogManager.i("UNLOCK", "${c.ip}: ${c.health.name.lowercase()}" + (c.latencyMs?.let { " $it ms" } ?: "") +
                    (c.reason?.let { " (${it.name.lowercase().replace('_', ' ')})" } ?: "") +
                    (c.shape?.let { " [query shape ${it.key}]" } ?: "") + (if (c.tcp) " [over TCP]" else "") +
                    (c.detail?.let { ": $it" } ?: ""))
            }
            found = com.example.vpn.unlock.UnlockDnsHealth.pick(checks, choice.autoPick, choice.manual)
            if (found == null && !com.example.vpn.unlock.UnlockConnectRetry.again(attempt)) {
                // Build 179 device test: every server refused for an answer rewritten on the way is this network's DNS.
                if (com.example.vpn.unlock.UnlockDnsHealth.networkRewritesDns(checks))
                    return@withContext failed(text.getString(R.string.unlock_error_network_dns, attempt))
                return@withContext failed(if (attempt > 1) text.getString(R.string.unlock_error_no_server_retried, attempt)
                    else text.getString(R.string.unlock_error_no_server))
            }
        }
        if (attempt > 1) runCatching { com.example.vpn.diagnostics.events.EventLog.event("unlock.retry",
            attributes = mapOf("check" to attempt.toString(), "server" to "answered"), result = "PASS") }
        val server: String = found ?: return@withContext failed(text.getString(R.string.unlock_error_no_server))
        val latency = checks.firstOrNull { it.ip == server }?.latencyMs
        val tun = try {
            Builder().setSession("Maximus Unlock DNS")
                .setMtu(com.example.vpn.safety.UnlockDnsRoutePolicy.MTU)
                .apply {
                    com.example.vpn.routing.SplitTunnelStore.apply(this@RayVpnService, this, excludeSelf = false, interfaceName = "unlock-dns")
                    val a = com.example.vpn.safety.UnlockDnsRoutePolicy.ADDRESS
                    addAddress(a.address, a.prefix)
                    com.example.vpn.safety.UnlockDnsRoutePolicy.ROUTES.forEach { addRoute(it.address, it.prefix) }
                    addDnsServer(com.example.vpn.safety.UnlockDnsRoutePolicy.DNS_SERVER)
                    // No IPv6 address: without this Android would block IPv6 for every app on the VPN.
                    allowFamily(android.system.OsConstants.AF_INET6)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setMetered(false)
                }
                .establish()
        } catch (e: Exception) {
            XrayLogManager.e("UNLOCK", "Builder.establish() failed: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        } ?: return@withContext failed(text.getString(R.string.unlock_error_interface))
        vpnInterface = tun
        appOutsideVpn = false
        val session = com.example.vpn.unlock.UnlockDnsSession(
            tun = tun, initialServer = server, initialChecks = checks, autoPick = choice.autoPick,
            protector = com.example.vpn.unlock.UnlockDns.protector,
            log = { XrayLogManager.i("UNLOCK", it) },
            onSwitch = { ip, ms -> onUnlockServerChanged(ip, ms) }
        )
        unlockSession = session
        session.start()
        val now = System.currentTimeMillis()
        updateState(ConnectionState(status = ConnectionStatus.CONNECTED, sessionId = sessionId, attemptId = attemptId,
            activeRoute = "Unlock DNS • $server", pingMs = latency, pingCheckedAt = now, lastConnectedTime = now,
            networkGeneration = previous.networkGeneration))
        notificationSince = now
        com.example.vpn.unlock.UnlockDns.refreshPrivateDns(this@RayVpnService)
        onUnlockServerChanged(server, latency)
        XrayLogManager.i("UNLOCK", "Unlock mode on: DNS goes to $server" + (latency?.let { " ($it ms)" } ?: "") +
            "; all other traffic stays on the phone's network.")
    }

    /** The session uses [ip] now: Home, the notification and the service badges follow. */
    private fun onUnlockServerChanged(ip: String, latencyMs: Long?) {
        com.example.vpn.unlock.UnlockDns.setActive(ip, latencyMs)
        mutateState { if (it.isConnected && unlockSession != null) it.copy(activeRoute = "Unlock DNS • $ip", pingMs = latencyMs) else it }
        startForegroundWith(unlockNotification(ip, latencyMs))
        unlockVerifyJob?.cancel()
        unlockVerifyJob = serviceScope.launch { com.example.vpn.unlock.UnlockDns.verifyServices(ip) }
    }

    /** Auto-pick, the manual server or the list changed in the sheet. */
    private fun onUnlockChoiceChanged() {
        val session = unlockSession ?: return
        val choice = com.example.vpn.unlock.UnlockDns.state.value
        session.autoPick = choice.autoPick
        val checks = choice.checks.ifEmpty { session.checks }
        session.updateChecks(checks.filter { it.ip in choice.servers }, choice.manual)
    }

    /** Re-checks every Unlock server (network change); a dead current server is replaced when auto-picking. */
    private fun recheckUnlock(why: String) {
        val ticket = lifecycle.current()
        serviceScope.launch {
            val session = unlockSession ?: return@launch
            XrayLogManager.i("UNLOCK", "Re-checking Unlock DNS servers: $why.")
            com.example.vpn.unlock.UnlockDns.refreshPrivateDns(this@RayVpnService)
            val checks = runCatching { com.example.vpn.unlock.UnlockDns.recheck(this@RayVpnService) }.getOrNull() ?: return@launch
            if (!lifecycle.isCurrent(ticket) || unlockSession !== session) return@launch
            val choice = com.example.vpn.unlock.UnlockDns.state.value
            session.autoPick = choice.autoPick
            session.updateChecks(checks, choice.manual)
        }
    }

    private fun unlockNotification(server: String, latencyMs: Long?): Notification {
        val text = com.example.ui.language.LanguageStore.localized(this)
        val line = latencyMs?.let { text.getString(R.string.unlock_pill, server, it) } ?: text.getString(R.string.unlock_pill_no_ms, server)
        return baseNotification()
            .setContentTitle(text.getString(R.string.unlock_notification_title))
            .setContentText(line)
            .setStyle(NotificationCompat.BigTextStyle()
                .setBigContentTitle(text.getString(R.string.unlock_notification_title))
                .bigText(line + "\n" + text.getString(R.string.unlock_info_only_dns)))
            .setWhen(notificationSince.takeIf { it > 0 } ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setUsesChronometer(true)
            .addAction(0, text.getString(R.string.notification_disconnect), disconnectPendingIntent())
            .build()
    }

    /**
     * Records who stopped the session (build 178 field report: sessions ended 1-11 s after Connect with no reason):
     * one "session.stop" event with the origin, the state it left and the time since the Connect tap, the same line
     * in the app log and the engine's stage timeline. Returns the reason the state carries ([ConnectionState.stopReason]).
     */
    /** The reason of the Stop being carried out ([recordStop]); consumed by [disconnectLocked]. */
    @Volatile private var pendingStopReason: String? = null

    private fun recordStop(origin: StopOrigin, uiFrom: String? = null): String {
        val state = _vpnState.value
        val since = StopGuard.sinceConnectTap()
        val from = StopGuard.fromStatus(state.status.name, uiFrom)
        val reason = StopGuard.reason(origin, from, since)
        runCatching {
            val engine = com.example.vpn.diagnostics.EngineStages.engineOf(state.activeProfile)
            val antiSanction = engine == com.example.vpn.antisanction.AntiSanctionChain.ENGINE
            if (antiSanction) com.example.vpn.antisanction.AntiSanctionChain.stopRequested = true
            XrayLogManager.i("VPN", "$reason; engine ${if (antiSanction) com.example.vpn.antisanction.AntiSanctionChain.stopLabel() else engine}.")
            com.example.vpn.diagnostics.events.EventLog.event("session.stop", attributes = mapOf(
                "origin" to origin.key, "from" to from, "since.connect.ms" to (since ?: -1L).toString(),
                "engine" to engine, "reason" to reason))
            if (state.status != ConnectionStatus.DISCONNECTED && state.status != ConnectionStatus.FAILED)
                com.example.vpn.diagnostics.EngineStages.record(engine, "stopped", reason)
        }
        return reason
    }

    /**
     * The user's Stop. The cancelled attempt normally gives the connect lock back at once; when one of its blocking
     * steps does not answer the cancel (socket I/O ignores Thread.interrupt), the teardown does not wait out that
     * step's own time limit (28 s in the build 171 report) but goes ahead after [StopFence.LOCK_GRACE_MS]. The
     * stale attempt was fenced off by the Stop, so it can no longer bring the tunnel or its state back.
     */
    private suspend fun userDisconnect() {
        val locked = StopFence.acquireWithin(connectionMutex)
        try {
            if (!locked) XrayLogManager.w("VPN", "Stop: the cancelled connect attempt is still inside a blocking step; " +
                "tearing down without waiting for it.")
            disconnectLocked()
        } finally {
            if (locked) connectionMutex.unlock()
        }
    }

    private suspend fun disconnectLocked() = withContext(Dispatchers.IO) {
        XrayLogManager.appendLog("Initiating clean VPN disconnection...", "VPN")
        pinnedRestartNote = null
        psiphonAvoid = null
        // The Stop's reason (set by ACTION_DISCONNECT); a teardown without one (a mode switch) records its own.
        val stopReason = pendingStopReason.also { pendingStopReason = null } ?: recordStop(StopOrigin.MODE_SWITCH)
        updateState(_vpnState.value.copy(status = ConnectionStatus.DISCONNECTING, stopReason = stopReason))

        supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.USER_DISCONNECT)
        disconnectResources()

        updateState(ConnectionState(
            status = ConnectionStatus.DISCONNECTED,
            activeProfile = null,
            connectedDurationSeconds = 0,
            uploadBytes = 0,
            downloadBytes = 0,
            uploadSpeedBps = 0,
            downloadSpeedBps = 0,
            networkGeneration = _vpnState.value.networkGeneration,
            stopReason = stopReason
        ))
        // Free configs kept only because this session used them can go now.
        serviceScope.launch {
            runCatching { com.example.RayApplication.instance.subscriptionManager.releaseRetained() }
        }

        if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
        if (!protectionRequested) stopSelf()
        XrayLogManager.appendLog("VPN successfully disconnected and interface closed.", "VPN")
    }

    /**
     * Build 183: the Cloudflare split for [requested] ([CloudflareSplit.decide]): Lantern on fixed loopback credentials,
     * started in the background with its verified Cloudflare handshake, else the saved server verified on this network.
     */
    private fun prepareCloudflareSplit(requested: VlessProfile, smartChose: Boolean, settings: AppSettings) {
        val split = com.example.vpn.connections.CloudflareSplit
        if (!split.isRelay(requested.id)) { split.stop(); return }
        val ownServer = runCatching {
            val net = com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService)
            networkMemory.routes.forNetwork(net).firstNotNullOfOrNull { r ->
                if (r.recoveryKey != null) null else com.example.vpn.sidecar.BuiltinExitNode.loadProfile?.invoke(r.profileId)
                    ?.takeIf { it.effectiveFingerprint == r.profileFingerprint && com.example.vpn.sidecar.BuiltinExitNode.eligible(it) }
            }
        }.getOrNull()
        // V1.0.5: Cloudflare TLS filtered here (cf=0 known on this network, or the relay's own TLS already failed here):
        // the "Cloudflare relay + Lantern" pick reaches the relay through Lantern as well (CloudflareSplit.Plan.relayOverLantern).
        val cfFiltered = runCatching {
            val net = com.example.vpn.smart.NetworkIdentity.current(this@RayVpnService)
            val now = System.currentTimeMillis()
            val last = com.example.vpn.smart.NetworkCapabilityDetector.last
            val fresh = com.example.vpn.smart.SmartConnectPlan.freshReading(last, net, now) != null
            com.example.vpn.connections.CloudflareFilterMemory.knownNow(net,
                freshFiltered = com.example.vpn.smart.SmartConnectPlan.cloudflareBlocked(last, net, now),
                freshReachable = fresh && last?.cloudflareReachable == true, now = now) ||
                com.example.vpn.connections.CloudflareRelayRuntime.failedHere(com.example.vpn.connections.BuiltinMethodMemory.network())
        }.getOrDefault(false)
        val plan = split.decide(requested.id, smartChose,
            lanternAvailable = runCatching { com.example.vpn.sidecar.LanternRelayHop.available() }.getOrDefault(false),
            ownServerVerified = ownServer != null, cloudflareFiltered = cfFiltered)
        val workDir = java.io.File(noBackupFilesDir, "engines/cf-split").apply { mkdirs() }
        split.begin(plan,
            ownServer = { ownServer?.let { com.example.xray.XrayConfigBuilder.outboundFor(it) } },
            freePort = { com.example.vpn.sidecar.Sidecars.freeLoopbackPort() },
            token = { com.example.vpn.sidecar.Sidecars.randomToken(it) },
            startLantern = { port, user, pass ->
                val exe = com.example.vpn.sidecar.Sidecars.executable(com.example.vpn.sidecar.RadianceSidecar)
                    ?: throw com.example.vpn.sidecar.BuiltinExitNode.ExitNodeFailure(com.example.vpn.sidecar.LanternRelayHop.RUNTIME_MISSING)
                com.example.vpn.sidecar.LanternRelayHop.start(settings,
                    com.example.vpn.sidecar.SidecarContext(workDir, exe, port, user, pass, settings.operationalMode),
                    checkCloudflare = true, port = port, user = user, pass = pass)
            },
            log = { message, error ->
                if (error) XrayLogManager.w("VPN", message) else XrayLogManager.i("VPN", message)
                com.example.vpn.diagnostics.EngineStages.record(split.ENGINE_LABEL, split.STAGE, message, error = error)
            })
        split.routeLabel(plan)?.let {
            com.example.vpn.diagnostics.EngineStages.record(split.ENGINE_LABEL, split.STAGE, it,
                error = plan.mode == com.example.vpn.connections.CloudflareSplit.Mode.SPLIT &&
                    plan.second == com.example.vpn.connections.CloudflareSplit.Second.NONE)
        }
        if (!plan.relayOverLantern) return
        // V1.0.5: the relay carries nothing until its Lantern hop is ready: wait for it here (the traffic check would
        // otherwise fail at once and restart the hop), bounded, ended by the user's Stop or a newer attempt.
        val owner = connectJob
        showForegroundNotification("Cloudflare relay + Lantern: starting Lantern…")
        when (val wait = split.awaitLantern(split.LANTERN_WAIT_MS, cancelled = { owner?.isActive == false || !StopFence.admits() })) {
            com.example.vpn.connections.CloudflareSplit.Wait.Ready ->
                XrayLogManager.i("VPN", "Cloudflare relay + Lantern: Lantern is ready; the relay is reached through it.")
            com.example.vpn.connections.CloudflareSplit.Wait.Cancelled -> throw CancellationException("Connect attempt stopped")
            is com.example.vpn.connections.CloudflareSplit.Wait.Failed ->
                throw com.example.vpn.connections.CloudflareSplit.RelayHopUnavailable(wait.reason)
            com.example.vpn.connections.CloudflareSplit.Wait.TimedOut ->
                throw com.example.vpn.connections.CloudflareSplit.RelayHopUnavailable(com.example.vpn.sidecar.LanternRelayHop.NOT_READY)
        }
    }

    private fun disconnectResources(preserveSidecar: Boolean = false) {
        stopAutopilot()
        com.example.vpn.connections.CloudflareSplit.stop()
        // A background WARP-relay test belongs to the connection being torn down.
        aetherRelayJob?.cancel()
        aetherRelayJob = null
        // Unlock mode's DNS-only session ends with any teardown (Disconnect, a tunnel connect, revoke).
        unlockSession?.stop()
        unlockSession = null
        unlockVerifyJob?.cancel()
        unlockVerifyJob = null
        com.example.vpn.unlock.UnlockDns.setActive(null, null)
        // Establish the replacement blackhole before stopping either engine. Native
        // startup failures may close their fd, so retaining only that fd is insufficient.
        val previousInterface = vpnInterface
        if (protectionRequested) {
            try { vpnInterface = createBlockingInterface(excludeApp = preserveSidecar) }
            catch (e: Exception) { XrayLogManager.e("VPN", "Unable to replace traffic protection interface", e) }
        }
        durationJob?.cancel()
        durationJob = null
        pingJob?.cancel()
        pingJob = null
        trafficCheckJob?.cancel()
        trafficCheckJob = null
        qualityJob?.cancel()
        qualityJob = null
        tunForwardJob?.cancel()
        tunForwardJob = null
        videoProbeJob?.cancel()
        videoProbeJob = null
        engineEndpoint = null
        routeEngines = emptyList()
        tunMtu = null

        serviceTxBytes.set(0)
        serviceRxBytes.set(0)

        failoverManager?.stopMonitoring()
        failoverManager = null

        tunnelManager?.stop()
        tunnelManager = null

        // Stop Xray before closing the TUN descriptor it owns.
        activeEngine.stop()
        // The meter sits between Xray and the engine program: it goes with Xray.
        com.example.vpn.verify.TunPathStatus.reset()
        if (!preserveSidecar) {
            sidecar?.stop()
            sidecar = null
            sidecarForwardProfile = null
            sidecarNetwork = null
            sidecarOwnerFingerprint = null
            relayedCarrier = false
        }

        if (previousInterface !== vpnInterface) {
            try { previousInterface?.close() } catch (_: Exception) {}
        }
        if (!protectionRequested) {
            try { vpnInterface?.close() } catch (_: Exception) {}
            vpnInterface = null
            appOutsideVpn = false
        }

    }

    private fun registerNetworkCallback() {
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scheduleNetworkHandoff()
            }

            override fun onLost(network: Network) {
                scheduleNetworkHandoff()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                scheduleNetworkHandoff()
            }

            override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) {
                scheduleNetworkHandoff()
            }
        }

        try {
            connectivityManager?.registerNetworkCallback(request, networkCallback!!)
        } catch (e: Exception) {
            XrayLogManager.w("NETWORK", "Failed to register network callback: ${e.message}")
        }
    }

    /**
     * The physical network the tunnel rides on now, and its handoff identity ([com.example.vpn.connectivity.NetworkHandoffPolicy.identity]).
     * Build 196 Iran retest: picking by `activeNetwork` alone moved to another physical network once the app was inside
     * its own VPN, and a capability-only callback reordered the pick; the previous pick now stays while it is present.
     */
    private fun physicalNetworkNow(): Pair<Network?, String?> = physicalNetworksNow().let { it.first to it.second }

    /** [physicalNetworkNow] plus the handoff identities of every physical network present now. */
    private fun physicalNetworksNow(): Triple<Network?, String?, List<String>> {
        val cm = connectivityManager ?: return Triple(null, null, emptyList())
        val all = cm.allNetworks.mapNotNull { network ->
            cm.getNetworkCapabilities(network)?.takeIf {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }?.let { caps -> network to caps }
        }
        val candidates = all.map { (n, caps) ->
            com.example.vpn.connectivity.NetworkHandoffPolicy.Candidate(n.toString(),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                addresses = cm.getLinkProperties(n)?.linkAddresses.orEmpty().map { it.toString() })
        }
        // activeNetwork is the VPN's own network while the app is inside its tunnel: only a physical default counts.
        val defaultId = cm.activeNetwork?.toString()?.takeIf { id -> candidates.any { it.id == id } }
        val previousId = handoffPolicy.current()?.substringBefore(':')
        val pick = com.example.vpn.connectivity.NetworkHandoffPolicy.select(candidates, defaultId, previousId)
        return Triple(all.firstOrNull { it.first.toString() == pick?.id }?.first,
            com.example.vpn.connectivity.NetworkHandoffPolicy.identity(pick),
            candidates.mapNotNull { com.example.vpn.connectivity.NetworkHandoffPolicy.identity(it) })
    }

    /**
     * Debounce callback bursts, ignore VPN interfaces and rebuild sockets tied to a retired physical link. A change must
     * still hold [com.example.vpn.connectivity.NetworkHandoffPolicy.CONFIRM_MS] later; the rebuild then stops the engines
     * of the attempt it replaces first (as the user's Connect does), so a chain hop does not keep waiting on a dead
     * upstream (build 196: Psiphon over Lantern waited 120 s on the old Lantern hop).
     */
    @Synchronized private fun scheduleNetworkHandoff() {
        val ticket = lifecycle.current()
        handoffJob?.cancel()
        handoffJob = serviceScope.launch {
            delay(500)
            // A firewall-type result measured on another network no longer applies (no new probe here).
            runCatching { com.example.vpn.connectivity.FirewallProbe.onNetworkChanged(this@RayVpnService) }
            if (!lifecycle.isCurrent(ticket)) return@launch
            if (connectivityManager == null) return@launch
            val (_, first) = physicalNetworkNow()
            if (!handoffPolicy.differs(first)) {
                // The first callback after the service starts sets the baseline.
                handoffPolicy.observe(first)
                return@launch
            }
            delay(com.example.vpn.connectivity.NetworkHandoffPolicy.CONFIRM_MS)
            if (!lifecycle.isCurrent(ticket)) return@launch
            val (next, second, present) = physicalNetworksNow()
            val committed = handoffPolicy.current()
            if (!com.example.vpn.connectivity.NetworkHandoffPolicy.confirmed(committed, first, second)) {
                if (second == committed) XrayLogManager.i("NETWORK", "Network callback ignored: " +
                    com.example.vpn.connectivity.NetworkHandoffPolicy.describe(committed, first) + " lasted under " +
                    "${com.example.vpn.connectivity.NetworkHandoffPolicy.CONFIRM_MS} ms; the tunnel stays.")
                return@launch
            }
            if (com.example.vpn.connectivity.NetworkHandoffPolicy.committedStillUp(committed, second, present)) {
                // The default moved between two physical networks that are both still up (Wi-Fi re-validating beside
                // cellular): the tunnel's sockets on the committed network keep working, so it is not rebuilt. The new
                // pick is committed quietly, so the loss of the network the system now uses is still a change.
                handoffPolicy.observe(second)
                runCatching { setUnderlyingNetworks(next?.let { arrayOf(it) } ?: emptyArray()) }
                XrayLogManager.i("NETWORK", "No rebuild: " +
                    com.example.vpn.connectivity.NetworkHandoffPolicy.describe(committed, second) +
                    ", while net ${committed?.substringBefore(':')} is still up; the tunnel stays.")
                return@launch
            }
            if (!handoffPolicy.observe(second)) return@launch
            val what = com.example.vpn.connectivity.NetworkHandoffPolicy.describe(committed, second)
            if (unlockSession != null) {
                // Unlock mode: no tunnel to rebuild or re-verify; re-check the servers on the new network instead.
                mutateState { it.copy(networkGeneration = it.networkGeneration + 1) }
                runCatching { setUnderlyingNetworks(next?.let { arrayOf(it) } ?: emptyArray()) }
                if (next != null) recheckUnlock("network changed")
                return@launch
            }
            mutateState { com.example.data.model.ConnectionVerification.onNetworkChanged(it) }
            com.example.vpn.connectivity.ConnectivityBrain.refreshSession()
            runCatching { setUnderlyingNetworks(next?.let { arrayOf(it) } ?: emptyArray()) }
            val current = _vpnState.value
            if (!current.isTunnelUp && current.status != ConnectionStatus.RECONNECTING) return@launch
            if (!settingsRepository.getSettings().autoReconnect) return@launch
            updateState(current.copy(status = ConnectionStatus.RECONNECTING))
            // Keep the current capture interface in place while no physical network exists.
            if (next == null) {
                XrayLogManager.i("NETWORK", "Physical network changed ($what); waiting for a network before rebuilding.")
                return@launch
            }
            val profile = activeProfile ?: return@launch
            connectJob?.cancel()
            // Engines of the attempt this rebuild replaces stop now (as on the user's Connect): a chain hop started on the
            // old network must not hold the new attempt behind its own startup window.
            com.example.vpn.sidecar.EngineReaper.stopAll()
            com.example.vpn.sidecar.EngineHandoff.clear()
            connectJob = serviceScope.launch(AttemptTicket(ticket)) {
                if (lifecycle.isCurrent(ticket)) {
                    XrayLogManager.i("NETWORK", "Physical network changed ($what); rebuilding the tunnel and rechecking traffic.")
                    connect(profile, ticket = ticket)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun openAppPendingIntent(): PendingIntent {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun disconnectPendingIntent(): PendingIntent {
        val disconnectIntent = Intent(this, RayVpnService::class.java).apply {
            action = ACTION_DISCONNECT
            putExtra(EXTRA_STOP_ORIGIN, StopOrigin.NOTIFICATION.key)
        }
        return PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun showForegroundNotification(statusText: String): Boolean {
        // A fenced-off attempt (the user pressed Stop) must not put "Trying ..." back over "Stopping".
        if (!StopFence.admits()) return true
        val reconnectIntent = Intent(this, RayVpnService::class.java).apply {
            action = ACTION_RECONNECT
        }
        val reconnectPendingIntent = PendingIntent.getService(
            this,
            2,
            reconnectIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val text = com.example.ui.language.LanguageStore.localized(this)
        val profileName = activeProfile?.name ?: text.getString(R.string.notification_default_tunnel)

        val notification: Notification = baseNotification()
            .setContentTitle("Maximus — $profileName")
            .setContentText(statusText)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, text.getString(R.string.notification_disconnect), disconnectPendingIntent())
            .addAction(android.R.drawable.ic_menu_rotate, text.getString(R.string.notification_reconnect), reconnectPendingIntent)
            .build()
        return startForegroundWith(notification)
    }

    private fun baseNotification(): NotificationCompat.Builder =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_maximus)
            .setColor(NOTIFICATION_ACCENT)
            .setContentIntent(openAppPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)

    /**
     * Connected: the server name, the engine and a running timer in the header, live speeds below, and
     * expanded, the full server name with the session totals and one Disconnect button.
     */
    private fun connectedNotification(): Notification {
        val state = _vpnState.value
        val server = state.activeProfile?.name ?: activeProfile?.name ?: "Maximus VPN"
        val route = com.example.data.model.ConnectionRoute.withExitCountry(
            state.activeRoute ?: notificationCore, state.exitCountryCode, state.exitCountriesSeen,
            pending = state.exitIp == null && com.example.vpn.diagnostics.ExitTrace.pending(state.lastConnectedTime, System.currentTimeMillis())
        )
        val since = notificationSince.takeIf { it > 0 } ?: System.currentTimeMillis()
        return baseNotification()
            .setContentTitle(server)
            .setContentText(ConnectedNotification.contentLine(state.bulkLimited,
                ConnectedNotification.speedLine(state.downloadSpeedBps, state.uploadSpeedBps)))
            .setSubText(route)
            .setWhen(since)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setStyle(NotificationCompat.BigTextStyle()
                .setBigContentTitle(server)
                .bigText(route + "\n" + ConnectedNotification.expandedText(state.downloadSpeedBps, state.uploadSpeedBps,
                    state.downloadBytes, state.uploadBytes)))
            .addAction(0, com.example.ui.language.LanguageStore.localized(this).getString(R.string.notification_disconnect), disconnectPendingIntent())
            .build()
    }

    private fun showConnectedNotification(): Boolean = startForegroundWith(connectedNotification())

    /** Once a second while connected; the service is already in the foreground, so a plain update is enough. */
    private fun refreshConnectedNotification() {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, connectedNotification())
        } catch (e: Exception) {
            XrayLogManager.w("VPN", "Could not refresh the connected notification: ${e.javaClass.simpleName}")
        }
    }

    private fun startForegroundWith(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } catch (e: Exception) {
                    XrayLogManager.w("VPN", "Special use FGS startup failed: ${e.message}. Falling back to standard startForeground.")
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            XrayLogManager.e("VPN", "Fatal: startForeground() failed: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        }
    }

    override fun onRevoke() {
        XrayLogManager.appendLog("VPN service revoked by system or another VPN application.", "VPN")
        supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.REVOKED)
        disconnectResources()
        updateState(ConnectionState(status = ConnectionStatus.DISCONNECTED))
        if (!protectionRequested) stopForeground(STOP_FOREGROUND_REMOVE)
        if (!protectionRequested) stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (com.example.vpn.automation.OwnVpnWindow.host === upkeepWindowHost) com.example.vpn.automation.OwnVpnWindow.host = null
        com.example.xray.RealDelayProbe.socketProtector = null
        com.example.xray.RealDelayProbe.skipUselessRetry = false
        com.example.xray.RealDelayProbe.retryMemory.reset()
        com.example.panels.CleanIpOptimizer.socketProtector = null
        com.example.vpn.connections.AetherSniProbe.socketProtector = null
        com.example.vpn.sidecar.WebTunnelEndpoints.socketProtector = null
        com.example.vpn.ServerTester.tcpSocketProtector = null
        com.example.vpn.stealth.recordslice.RecordSliceBridges.protect = null
        com.example.vpn.stealth.recordslice.RecordSliceBridges.resolve = null
        com.example.vpn.stealth.recordslice.RecordSliceBridges.setMss = null
        com.example.vpn.stealth.recordslice.RecordSliceBridges.closeAll()
        com.example.vpn.stealth.recordslice.UplinkShield.networkMss = null
        com.example.xray.XhttpProfiles.networkKey = null
        com.example.vpn.unlock.UnlockDns.protector = com.example.vpn.unlock.UnlockDnsWire.Protector()
        com.example.vpn.unlock.UnlockDns.onChoiceChanged = null
        supervisor.release(com.example.vpn.safety.MaximusVpnSupervisor.Release.SERVICE_DESTROYED)
        connectJob?.cancel()
        serviceScope.coroutineContext[Job]?.cancel()
        settingsObserverJob?.cancel()
        settingsObserverJob = null
        disconnectResources()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        // The service is gone, so is any tunnel: a state left "up" would be stale (screens, tile and
        // the session's background tests would keep acting on a connection that no longer exists).
        val last = _vpnState.value
        if (last.isTunnelUp || last.isBusy) {
            updateState(ConnectionState(
                status = ConnectionStatus.DISCONNECTED,
                errorMessage = "The VPN service was stopped by the system.",
                networkGeneration = last.networkGeneration
            ))
        }
        super.onDestroy()
    }
}

