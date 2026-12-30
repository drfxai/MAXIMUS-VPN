package com.example.vpn.smart

import com.example.core.SecretRedactor
import com.example.data.model.AppSettings
import com.example.data.model.OperationalMode
import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.data.repository.ServerRepository
import com.example.panels.servers.ManagedNodeRecord
import com.example.panels.servers.SmartNodeStore
import com.example.RayApplication
import com.example.vpn.connectivity.SmartFailoverPolicy
import com.example.vpn.godmode.MaximusMeshManager
import com.example.vpn.godmode.PsiphonConduitBridge
import com.example.xray.XrayLogManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Watches the running connection with real requests through the tunnel and switches when it stops
 * carrying traffic (see WatchPolicy: under 15 seconds). GOD MODE then climbs the ladder of things that
 * actually exist, each step tried only when the one before it found nothing:
 *
 * 1. the server the user chose, on the path this network remembers;
 * 2. the other saved servers, raced with real requests, disguised forms included (ServerRace);
 * 3. the same server through a clean Cloudflare address (CleanIpOptimizer), when it is CDN-fronted;
 * 4. nodes from the signed free list that carried traffic (the hub), once one is published.
 *
 * Steps 2 to 4 are driven from the connect path in RayVpnService. When nothing works the connection is
 * reported as severed and traffic stays blocked; the watchdog keeps retrying the user's own server, so a
 * filter that lifts is picked up without the user doing anything.
 */
class FailoverManager(
    private val serverRepository: ServerRepository,
    private val protectSocket: ((Socket) -> Boolean)? = null,
    /** Latency of a real request through the running tunnel; throws when nothing gets through. */
    private val tunnelProbe: (suspend () -> Long)? = null,
    /** Passive evidence that lets a busy, recently verified connection skip a check (null: always check). */
    private val passive: PassiveHealth? = null,
    /** True while the session must stay on the config the user picked (the power button): nothing is switched. */
    private val staysOnSelected: () -> Boolean = { false },
    /** How the pinned session was started, for the log: "the power button" or "your own pick" (build 179, N2). */
    private val pinnedBy: () -> String = { "the power button" },
    /** Keystore-backed evidence, injected for JVM tests; corruption fails closed for private nodes. */
    private val managedRecordsProvider: () -> List<ManagedNodeRecord> = {
        runCatching { SmartNodeStore(RayApplication.instance).all() }.getOrDefault(emptyList())
    },
    private val savedProfile: (() -> VlessProfile)? = null,
    /** Servers FreezeBook marks frozen (~16 KB cap or bulk stall) on the given network key ("cell:43235"). */
    private val frozenOn: (String) -> Set<String> = { emptySet() },
    /** Strikes inside a sliding window (see [StrikeWindow]); injected for JVM tests. */
    private val strikes: StrikeWindow = StrikeWindow(),
    /**
     * A pinned session ([staysOnSelected]) stopped carrying traffic for [PinnedRecovery.WINDOWS_BEFORE_RESTART] windows:
     * restart the SAME config (never another one). Args: the config, the reason, the restart number. Null: only log.
     */
    private val onRestartPinned: ((VlessProfile, String, Int) -> Unit)? = null,
    /**
     * An automatic session's engine with a known better form of itself on this network (direct Psiphon → Psiphon over
     * Lantern, [com.example.vpn.connections.PsiphonChainMemory]): tried before the saved servers. Null: none.
     */
    private val engineFallback: ((VlessProfile) -> VlessProfile?)? = null,
    /**
     * Longest one watchdog request may take before it counts as failed ([WatchPolicy.probeCapMs]); the request itself
     * may run on, its late answer is ignored. Issue #463: detection-to-switch under 15 s.
     */
    private val probeCapMs: () -> Long = { WatchPolicy.PROBE_CAP_MS },
    /**
     * True when the network's profile says UDP is filtered here ([com.example.vpn.netaware.NetworkProfileBook]): UDP
     * configs are then left out of automatic failover and of the backup plan (issue #463, section 3.2).
     */
    private val udpFiltered: () -> Boolean = { false },
    /**
     * The watchdog declared [VlessProfile] dead after it had carried traffic (a mid-session death), once per
     * monitoring run, before any switch or restart: the network profile penalises it. Null: not recorded.
     */
    private val onDeclaredDead: ((VlessProfile) -> Unit)? = null,
    /**
     * Issue #463: the connection attempt the strikes belong to ([StrikeWindow.beginAttempt]); a new attempt starts from
     * zero (build 222: "8 -> 1 -> 8" across attempts). Null: not known.
     */
    private val attemptId: () -> String? = { null },
    /** When the running connection was verified (0 or null: unknown), for the grace after connect ([WatchPolicy.firstCheckDelayMs]). */
    private val verifiedAt: () -> Long? = { null },
    /** The running link's last measured download rate in bytes per second (null: not measured), for the adaptive cap. */
    private val linkBytesPerSecond: () -> Long? = { null },
    /** Switch-loop control shared across service attempts (issue #463, items D and E). */
    private val churn: com.example.vpn.autopilot.ChurnGuard = com.example.vpn.autopilot.ChurnGuard.shared,
    private val onTriggerSwitch: (VlessProfile, String, Set<String>) -> Unit
) {
    enum class CascadeTier(val stageNumber: Int, val title: String, val badge: String) {
        TIER_1_PRIMARY_REALITY(1, "Your server", "YOUR SERVER"),
        TIER_2_SECONDARY_NODES(2, "Your other servers", "OTHER SERVERS"),
        TIER_3_CLEAN_ADDRESS(3, "A clean Cloudflare address", "CLEAN ADDRESS"),
        TIER_4_FREE_LIST(4, "The signed free list", "FREE LIST"),
        DEGRADED_OFFLINE(5, "Nothing is carrying traffic", "BLOCKED")
    }

    private val scope = com.example.core.managerScope("FAILOVER")
    private fun currentNetworkKey(): String =
        runCatching { NetworkKey.current(RayApplication.instance) }.getOrDefault("")

    private fun vetted(profiles: List<VlessProfile>): List<VlessProfile> {
        val records = managedRecordsProvider()
        val network = currentNetworkKey()
        return profiles.filter { ManagedNodeEligibility.allowed(it, records, networkKey = network) }
    }
    private var monitorJob: Job? = null
    private var recoveryProbeJob: Job? = null
    private var failoverJob: Job? = null

    private val _currentTier = MutableStateFlow(CascadeTier.TIER_1_PRIMARY_REALITY)
    val currentTier: StateFlow<CascadeTier> = _currentTier.asStateFlow()

    /** The primary and its Backup A / Backup B on other failure domains (SmartFailoverPolicy.plan). */
    private val _backupPlan = MutableStateFlow<SmartFailoverPolicy.Plan?>(null)
    val backupPlan: StateFlow<SmartFailoverPolicy.Plan?> = _backupPlan.asStateFlow()

    private val _failoverEvents = MutableStateFlow<String?>(null)
    val failoverEvents: StateFlow<String?> = _failoverEvents.asStateFlow()

    /** Real checks through the tunnel that carried traffic since monitoring began, and when the first one did. */
    private val realPasses = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var firstRealPassAt = 0L

    /** Strikes inside the window now (failed real checks and tunnel errors); 0 while healthy. */
    fun strikeCount(): Int = strikes.count()

    /** The watchdog's own real checks that failed in a row (tunnel errors and early-degrade reports never count). */
    fun consecutiveFailures(): Int = strikes.consecutive()

    /** At least one real watchdog check failed and no real check passed since: never promoted to CONNECTED meanwhile. */
    fun watchdogFailing(): Boolean = monitorJob?.isActive == true && strikes.consecutive() > 0

    /** The running connection carried verified traffic in [attempt]: strikes counted against earlier paths are gone. */
    fun onVerifiedConnection(attempt: String?) = strikes.onVerifiedConnection(attempt)

    /** Round trip of the last real check that passed, for the adaptive cap; null before one. */
    @Volatile private var lastPassRttMs: Long? = null

    /** Why the last real traffic check failed (exception type and redacted message), for the report; null before one. */
    @Volatile var lastCheckFailure: String? = null
        private set

    /** When the first real traffic check after connect passed (0: none yet), for the background relay's gate. */
    fun firstRealPassAt(): Long = firstRealPassAt
    private val lastTunnelReportTime = java.util.concurrent.atomic.AtomicLong(0L)
    private var currentActiveProfile: VlessProfile? = null
    private var currentActiveSettings: AppSettings? = null

    fun startMonitoring(currentProfile: VlessProfile, settings: AppSettings) {
        stopMonitoring()
        if (!settings.autoFailoverEnabled) return

        currentActiveProfile = currentProfile
        currentActiveSettings = settings
        _currentTier.value = determineInitialTier(currentProfile)
        // Issue #463: strikes belong to one attempt; a new attempt (a switch, a reconnect) starts from zero.
        strikes.beginAttempt(runCatching { attemptId() }.getOrNull())
        strikes.reset()
        lastPassRttMs = null
        realPasses.set(0)
        firstRealPassAt = 0L

        monitorJob = scope.launch {
            val safeName = SecretRedactor.redact(currentProfile.name)
            // Build 190 diagnostic: right after a switch the line named another server than the one in use. It names
            // the config the session runs (the one Home shows), and the running copy only when that differs.
            val shownName = SecretRedactor.redact(watchdogLabel(savedProfile?.invoke(), currentProfile))
            XrayLogManager.i("FAILOVER", "Failover watchdog active for '$shownName' [Mode: ${settings.operationalMode.displayName}, Tier: ${_currentTier.value.badge}].")
            runCatching {
                // Backups with recent real-traffic evidence first; the label says what is actually known.
                // Never a server (or its /16 network) frozen on this network, nor a route failover itself would
                // leave out (the saved/running endpoints and their aliases, penalized configs; #217).
                val all = serverRepository.allProfiles.first()
                val owner = savedProfile?.invoke() ?: currentProfile
                val excluded = failedPathIds(all, currentProfile, owner, policy::isPenalized)
                val frozenIds = runCatching { frozenOn(currentNetworkKey()) }.getOrDefault(emptySet())
                val frozenFree = withoutFrozen(vetted(eligibleFallbacks(all.filterNot { it.id in excluded }, currentProfile)), frozenIds, all)
                // Issue #463: never a UDP path in the backup plan of a UDP-filtered network.
                val (udpSafe, udpLeftOut) = com.example.vpn.netaware.NetworkAware.withoutUdpWhereFiltered(frozenFree,
                    runCatching { udpFiltered() }.getOrDefault(false))
                // MAXIMUS Autopilot (P0 item 8): no plain path (no TLS / REALITY, credentials in the clear), no Trojan
                // without TLS and no insecure TLS in a backup plan; domain + TLS paths only.
                val (pool, plainLeftOut) = com.example.vpn.autopilot.PathSafety.forBackup(udpSafe) {
                    com.example.vpn.sidecar.Sidecars.isEngineProfile(it)
                }
                if (plainLeftOut.isNotEmpty()) XrayLogManager.i("FAILOVER", "Backup plan leaves out ${plainLeftOut.size} plain or " +
                    "insecure config(s): backups use TLS / REALITY paths only.")
                if (udpLeftOut.isNotEmpty()) XrayLogManager.i("FAILOVER", "Backup plan leaves out ${udpLeftOut.size} UDP config(s): " +
                    "UDP is filtered on this network.")
                val plan = SmartFailoverPolicy.plan(currentProfile,
                    byFreshEvidence(pool), { com.example.vpn.connectivity.BackupEvidence.rank(it) }, diverseKindFallback = true)
                _backupPlan.value = plan
                fun label(b: SmartFailoverPolicy.Backup?, none: String) =
                    b?.let { "${it.kind} on ${it.failureDomain} (${com.example.vpn.connectivity.BackupEvidence.describe(it.profile)})" } ?: none
                XrayLogManager.i("FAILOVER", "Backup plan: A ${label(plan.backupA, "none on another network")}, " +
                    "B ${label(plan.backupB, "none on a third network")}.")
                com.example.vpn.netaware.NetworkDecisionLog.record("backup", "A ${label(plan.backupA, "none")}, B ${label(plan.backupB, "none")}" +
                    if (udpLeftOut.isNotEmpty()) "; ${udpLeftOut.size} UDP config(s) left out (UDP filtered)" else "")
            }.onFailure { if (it is CancellationException) throw it }

            var declaredDead = false
            var firstLook = true
            var cooldownNoted = false
            while (isActive) {
                // Issue #463 (build 222): the first strike came ~9 s after connect while the post-connect transfer check
                // still filled the link; the first look waits out the grace after the verified connect. Then every 4 s
                // while healthy, 1 s after a failed check, at once after a failure with nothing received (WatchPolicy).
                delay(if (firstLook) WatchPolicy.firstCheckDelayMs(runCatching { verifiedAt() }.getOrNull(), System.currentTimeMillis())
                    else WatchPolicy.nextCheckDelayMs(strikes.consecutive(), strikes.nothingReceivedOnFailure()))
                firstLook = false
                // Whether anything came back through the tunnel since the last look (native core only; null elsewhere).
                val receivedNothing = passive?.receivedNothingSinceLastLook() == true

                // While any strike is inside the window every check is a real request; otherwise data flowing
                // through a recently verified tunnel stands in for one (PassiveHealth). A skipped check is no
                // evidence either way: it never resets a strike (StrikeWindow).
                if (strikes.maySkip() && passive?.maySkipActiveCheck() == true) {
                    com.example.vpn.diagnostics.ConnectionMetrics.passiveSkips.incrementAndGet()
                    continue
                }
                val isHealthy = checkActiveTunnel(currentProfile, settings.failoverThresholdMs)
                // A blocking probe can outlive a switch or disconnect; its result is stale then.
                if (!isActive) break
                if (!isHealthy) {
                    val n = strikes.fail(zeroThroughput = receivedNothing)
                    // The same line every few seconds for minutes says nothing new (build 173): rate-limited.
                    checkWarn.admit()?.let { note ->
                        XrayLogManager.w("FAILOVER", "Node $safeName failed a real traffic check (${strikes.describe(n)}).$note")
                        // Build 174: Aether's pinned restart 84 s after a verified connect left no trace of why the checks
                        // failed. The report now carries each admitted strike with its (redacted) reason.
                        com.example.vpn.diagnostics.events.EventLog.event("watchdog.strike",
                            com.example.vpn.diagnostics.events.Severity.WARN, attributes = mapOf(
                                "strikes" to n.toString(), "window" to strikes.describe(n),
                                "reason" to (lastCheckFailure ?: "unknown")), result = "FAIL")
                    }

                    // Two real failures in a row, or three inside a minute with two real ones (StrikeWindow); never one.
                    if (strikes.shouldSwitch()) {
                        if (!declaredDead) {
                            declaredDead = true
                            com.example.vpn.netaware.NetworkDecisionLog.record("watchdog", "$safeName stopped carrying traffic " +
                                "(${strikes.describe(n)}${if (receivedNothing) ", nothing received" else ""}); switching.")
                            runCatching { onDeclaredDead?.invoke(currentProfile) }
                            runCatching { churn.pathDied(currentProfile.id) }
                        }
                        // The cooldown must survive a service switch, which creates a new manager. Issue #463: a refused
                        // cooldown no longer swallows the switch silently; the strikes stay and the next check tries again.
                        if (acquireFailoverCooldown(maxOf(25000L, policy.cooldownMs()))) {
                            cooldownNoted = false
                            attemptFailover(currentProfile, settings)
                        } else if (!cooldownNoted) {
                            cooldownNoted = true
                            XrayLogManager.w("FAILOVER", "$safeName is dead but the last switch was moments ago; the switch is " +
                                "retried in about ${(cooldownRemainingMs(maxOf(25000L, policy.cooldownMs())) + 999) / 1000} s.")
                        }
                    }
                } else {
                    strikes.pass()
                    cooldownNoted = false
                    pinnedRecovery.onPass()
                    checkWarn.reset()
                    pinnedWarn.reset()
                    if (realPasses.incrementAndGet() == 1) firstRealPassAt = System.currentTimeMillis()
                    if (strikes.count() == 0) failedFamilies.clear()
                }
            }
        }

        // In GOD MODE: If running on emergency bridge or mesh (Tier 3/4), start background recovery probe
        if (settings.operationalMode == OperationalMode.GOD_MODE) {
            startRecoveryWatchdog(settings)
        }
    }

    /**
     * Reports runtime connection or handshake failures (e.g. WebSocket 301/404, TLS drop)
     * detected by active tunnel packet streaming.
     */
    fun reportTunnelError(reason: String) {
        val profile = currentActiveProfile ?: return
        val settings = currentActiveSettings ?: return
        if (monitorJob?.isActive != true) return

        // Resolver failures have their own retry/backoff path. A DNS-only failure is not
        // proof that the proxy endpoint is unhealthy and must not cause node flapping.
        if (reason.contains("DNS", ignoreCase = true)) {
            XrayLogManager.w("DNS", "Resolver path failed on active tunnel; keeping node until endpoint health also fails.")
            return
        }

        val now = System.currentTimeMillis()
        while (true) {
            val previous = lastTunnelReportTime.get()
            if (now - previous < 4000L) return
            if (lastTunnelReportTime.compareAndSet(previous, now)) break
        }

        // Issue #463: a reported error is a window strike, never a failed real check ("in a row" counts real checks only).
        val n = strikes.fail(realCheck = false)
        val safeName = SecretRedactor.redact(profile.name)
        XrayLogManager.w("FAILOVER", "Active tunnel error reported on '$safeName' (${strikes.describe(n)}): ${SecretRedactor.redact(reason)}")

        // When the cooldown refuses, the strikes stay in the window and the next failure tries again.
        if (strikes.shouldSwitch() && acquireFailoverCooldown(maxOf(20000L, policy.cooldownMs()))) {
            failoverJob?.cancel()
            failoverJob = scope.launch {
                attemptFailover(profile, settings)
            }
        }
    }

    /**
     * The connection went CONNECTED → DEGRADED on timeouts within a minute of being verified
     * ([StrikeWindow.earlyDegradeStrike]): one strike in the window, like a failed real check. Returns the strikes now
     * in the window (0 when not monitoring).
     */
    fun reportEarlyDegrade(detail: String): Int {
        val profile = currentActiveProfile ?: return 0
        val settings = currentActiveSettings ?: return 0
        if (monitorJob?.isActive != true) return 0
        // Issue #463 (build 222): the early degrade reports the same timeouts the watchdog checks; not a real-check strike.
        val n = strikes.fail(realCheck = false)
        XrayLogManager.w("FAILOVER", "${SecretRedactor.redact(profile.name)} degraded within a minute of connecting ($detail): " +
            "counted as a strike (${strikes.describe(n)}).")
        if (strikes.shouldSwitch() && acquireFailoverCooldown(maxOf(20000L, policy.cooldownMs()))) {
            failoverJob?.cancel()
            failoverJob = scope.launch { attemptFailover(profile, settings) }
        }
        return n
    }

    fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
        recoveryProbeJob?.cancel()
        recoveryProbeJob = null
        failoverJob?.cancel()
        failoverJob = null
        strikes.reset()
        currentActiveProfile = null
        currentActiveSettings = null
    }

    /** Which step of the ladder this profile is: a saved server, a clean address or the free list. */
    internal fun determineInitialTier(profile: VlessProfile): CascadeTier = when {
        profile.id.startsWith("hub-") -> CascadeTier.TIER_4_FREE_LIST
        profile.name.contains("[CF-Optimized]") -> CascadeTier.TIER_3_CLEAN_ADDRESS
        profile.overallScore >= 75.0 -> CascadeTier.TIER_1_PRIMARY_REALITY
        else -> CascadeTier.TIER_2_SECONDARY_NODES
    }

    /**
     * The active node is healthy when a real request gets through the tunnel. A handshake with the
     * server is not enough: a Cloudflare Worker (BPB) edge answers it even when the worker carries no
     * traffic. A real request takes several round trips, so the latency limit has a floor.
     */
    private suspend fun checkActiveTunnel(profile: VlessProfile, latencyThreshold: Long): Boolean {
        // Serverless / MITM-DF-type nodes are judged only by a verified HTTPS fetch through the TUN; without the tunnel
        // probe there is nothing honest to measure, so a latency test must not fail them over (LatencyExempt).
        val probe = tunnelProbe ?: return com.example.vpn.health.LatencyExempt.exempt(profile) || checkHealth(profile, latencyThreshold)
        return try {
            com.example.vpn.diagnostics.ConnectionMetrics.activeTunnelChecks.incrementAndGet()
            // Issue #463: the cap follows the measured link (4-10 s on a single hop); after a failure with nothing received
            // a dead path gets only the base cap (WatchPolicy.adaptiveCapFromBase).
            val base = runCatching { probeCapMs() }.getOrDefault(WatchPolicy.PROBE_CAP_MS)
            val cap = WatchPolicy.adaptiveCapFromBase(base, lastPassRttMs,
                runCatching { linkBytesPerSecond() }.getOrNull(), strikes.nothingReceivedOnFailure())
            // The request runs beside the watchdog: a blocking request that outlives the cap is left to finish on its own.
            val pending = scope.async { probe() }
            val latency = kotlinx.coroutines.withTimeoutOrNull(cap) { pending.await() } ?: run {
                pending.cancel()
                throw java.util.concurrent.TimeoutException("watchdog request took longer than $cap ms")
            }
            passive?.recordActiveSuccess()
            lastPassRttMs = latency.takeIf { it > 0 }
            if (latency >= maxOf(latencyThreshold, REAL_REQUEST_LATENCY_FLOOR_MS)) {
                XrayLogManager.d("FAILOVER", "Tunnel carried traffic in ${latency} ms; keeping the working connection.")
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastCheckFailure = SecretRedactor.redact("${e.javaClass.simpleName}: ${e.message.orEmpty()}").take(160)
            // After a switch or disconnect the request fails because the tunnel is gone; not worth a log.
            if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                XrayLogManager.d("FAILOVER", "Request through the tunnel failed: ${SecretRedactor.redact(e.message.orEmpty())}")
            }
            false
        }
    }

    private suspend fun checkHealth(profile: VlessProfile, latencyThreshold: Long): Boolean {
        val result = com.example.vpn.ServerTester.testServer(
            profile = profile,
            timeoutMs = 3000,
            protectSocket = protectSocket
        )
        return when (val status = result.status) {
            is ServerTestStatus.Available -> status.latencyMs < latencyThreshold
            is ServerTestStatus.Slow -> status.latencyMs < latencyThreshold
            else -> false
        }
    }

    /**
     * Periodically probes Tier 1 primary servers when running in emergency fallback mode,
     * enabling automatic de-escalation once upstream internet filtering ceases.
     */
    private fun startRecoveryWatchdog(settings: AppSettings) {
        recoveryProbeJob?.cancel()
        recoveryProbeJob = scope.launch {
            while (isActive) {
                delay(30000) // Check primary recovery every 30s
                // Any step past the user's own server: check whether that server works again.
                if (_currentTier.value.stageNumber > 1) {
                    try {
                        val profiles = serverRepository.allProfiles.first()
                        val topPrimary = vetted(profiles.filter { !it.id.startsWith("bridge-") && !it.id.startsWith("mesh-") && !it.id.startsWith("hub-") })
                            .maxByOrNull { it.overallScore }
                            ?.takeIf { it.effectiveFingerprint != currentActiveProfile?.effectiveFingerprint }

                        // While this connection is healthy the primary cannot get a real test (the running core
                        // refuses one), and a handshake proves nothing about traffic: a healthy tunnel is never
                        // dropped on that evidence. The watchdog switches only when this connection is failing
                        // or nothing works; then trying the primary costs nothing.
                        val currentFailing = _currentTier.value == CascadeTier.DEGRADED_OFFLINE || strikes.count() > 0
                        if (!currentFailing) continue

                        // Back to the primary only after it passed several checks over a minute and this
                        // config has run for a while (hysteresis), so the two never alternate.
                        if (topPrimary != null && policy.recordPrimaryCheck(checkHealth(topPrimary, maxOf(450L, settings.failoverThresholdMs)))) {
                            policy.recordSwitch(currentActiveProfile, failed = false)
                            val reason = "This connection is failing and your own server answers again; trying ${topPrimary.name}."
                            _currentTier.value = CascadeTier.TIER_1_PRIMARY_REALITY
                            _failoverEvents.value = reason
                            XrayLogManager.i("GOD_MODE", reason)
                            onTriggerSwitch(topPrimary, reason, emptySet())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private suspend fun attemptFailover(degradedProfile: VlessProfile, settings: AppSettings) {
        if (staysOnSelected()) {
            strikes.reset()
            val name = SecretRedactor.redact(degradedProfile.name)
            val restart = onRestartPinned
            if (restart == null) {
                pinnedWarn.admit()?.let { note ->
                    XrayLogManager.w("FAILOVER", "$name stopped carrying traffic. Staying on it: it was " +
                        "connected with ${pinnedBy()}. Use Smart Connect to search for another.$note")
                }
                return
            }
            // Never another config, but a dead tunnel is restarted (PinnedRecovery; build 173).
            when (val d = pinnedRecovery.onDeadWindow()) {
                is PinnedRecovery.Decision.Restart -> {
                    pinnedWarn.reset()
                    val reason = "$name stopped carrying traffic; restarting it (restart ${d.attempt}). It was connected " +
                        "with ${pinnedBy()}, so no other config is started."
                    XrayLogManager.w("FAILOVER", reason)
                    _failoverEvents.value = reason
                    restart(degradedProfile, reason, d.attempt)
                }
                is PinnedRecovery.Decision.Wait -> pinnedWarn.admit()?.let { note ->
                    val next = d.nextRestartInMs?.let { "it is restarted again in about ${(it + 999) / 1000} s" }
                        ?: "it is restarted if the next checks fail too"
                    XrayLogManager.w("FAILOVER", "$name stopped carrying traffic. Staying on it: it was connected with " +
                        "${pinnedBy()}; $next. Use Smart Connect to search for another.$note")
                }
            }
            return
        }
        val allProfiles = try {
            serverRepository.allProfiles.first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val safeDegraded = SecretRedactor.redact(degradedProfile.name)

        // Non-degraded candidates pool (excluding current failing node, bridges, mesh)
        val owner = savedProfile?.invoke() ?: degradedProfile
        val excluded = failedPathIds(allProfiles, degradedProfile, owner, policy::isPenalized)
        // An engine with a known better form of itself here (direct Psiphon → Psiphon over Lantern) goes first.
        engineFallback?.let { fallbackOf ->
            runCatching { fallbackOf(degradedProfile) }.getOrNull()?.takeIf { it.id != degradedProfile.id }?.let { next ->
                strikes.reset()
                val reason = "$safeDegraded stopped carrying traffic; trying ${SecretRedactor.redact(next.name)}, verified on " +
                    "this network as the working form of it; traffic verification is required."
                _failoverEvents.value = reason
                XrayLogManager.i("FAILOVER", reason)
                policy.recordSwitch(owner)
                runCatching { churn.beginSwap(degradedProfile.id, next.id) }
                onTriggerSwitch(next, reason, excluded)
                return
            }
        }
        // Servers frozen on this network (and their /16) go last: used only when nothing else is left (FrozenGuard).
        val frozenIds = runCatching { frozenOn(currentNetworkKey()) }.getOrDefault(emptySet())
        val nonDegraded = vetted(eligibleFallbacks(allProfiles.filterNot { it.id in excluded }, degradedProfile)).let { pool ->
            withoutFrozen(pool, frozenIds, allProfiles).ifEmpty { pool }
        }.let { pool ->
            // Issue #463: automatic failover never lands on a UDP path where the network profile says UDP is filtered.
            com.example.vpn.netaware.NetworkAware.withoutUdpWhereFiltered(pool, runCatching { udpFiltered() }.getOrDefault(false)).first
        }.let { pool ->
            // MAXIMUS Autopilot: never a plain / insecure path as the automatic pick (P0 item 8), and routes burned on this
            // network (rotated away from or died here in the last 10+ minutes) rest unless nothing else is left (item 3).
            val safe = com.example.vpn.autopilot.PathSafety.forBackup(pool) { com.example.vpn.sidecar.Sidecars.isEngineProfile(it) }.first
            val net = runCatching { com.example.vpn.netaware.NetworkAware.key(RayApplication.instance) }.getOrDefault("")
            com.example.vpn.autopilot.BurnedRoutes.shared.usable(net, safe) { it.effectiveFingerprint }
        }
        // A filter that stops one node usually stops its whole kind (QUIC, a TLS fingerprint, a CDN
        // path), so the next node is of a kind that has not failed during this outage.
        failedFamilies.add(protocolFamily(degradedProfile))
        val fresh = freshestTier(byFreshEvidence(nonDegraded))
        val hasRecentSuccess = fresh.firstOrNull()?.let {
            book.eligibility(ref(it)) in setOf(com.example.vpn.connectivity.PathEligibility.FRESH_VERIFIED,
                com.example.vpn.connectivity.PathEligibility.FRESH_CANDIDATE)
        } == true
        // A recently working path outranks diversity: do not discard it just because its family
        // matches the failed path and then select an untested REALITY endpoint instead.
        val otherFamilies = if (hasRecentSuccess) fresh else preferUntriedFamilies(nonDegraded, failedFamilies)
        if (otherFamilies.size < nonDegraded.size && otherFamilies.isNotEmpty()) {
            XrayLogManager.i("FAILOVER", "Trying a different kind of connection than ${failedFamilies.joinToString()}.")
        }
        // Off the failed config's CDN or network, and not one that was just left after failing.
        val otherDomains = SmartFailoverPolicy.preferOtherDomains(otherFamilies, degradedProfile)
        val scoredCandidates = otherDomains.filter { it.overallScore > 0 }
        // Fresh evidence of this network decides first: verified here just now, then passed once here, then
        // untested, then verified earlier. A config that failed a real request here moments ago is never chosen.
        val ranked = freshestTier(byFreshEvidence(if (scoredCandidates.isNotEmpty()) scoredCandidates else otherDomains)
            .ifEmpty { byFreshEvidence(otherDomains) })
        // Issue #463 (build 222): a path that failed in the last minutes is not the next target while others exist, the
        // last good path comes first, and on a slow backend other backends go ahead of the same one (ChurnGuard).
        val runningBps = runCatching { linkBytesPerSecond() }.getOrNull()
        val candidateProfiles = runCatching {
            churn.order(ranked, { it.id }, { it.address }, degradedProfile.address,
                runningSlow = runningBps != null && runningBps < com.example.vpn.autopilot.QualityFloor.FLOOR_BYTES_PER_SECOND)
        }.getOrDefault(ranked)
        // Three failed swaps inside five minutes: switching does not help on this network now. The current path is kept
        // (the best measured one) and the next swap waits the back-off; never a silent stop.
        if (!churn.mayLeave()) {
            strikes.reset()
            val wait = (churn.backoffRemainingMs() + 999) / 1000
            val note = "$safeDegraded failed, but ${churn.failedSwaps()} switches in a row did not hold on this network; " +
                "staying on it and searching again in about $wait s."
            XrayLogManager.w("FAILOVER", note)
            com.example.vpn.netaware.NetworkDecisionLog.record("churn", note)
            _failoverEvents.value = note
            return
        }
        if (candidateProfiles.isEmpty() && otherDomains.isNotEmpty()) {
            XrayLogManager.w("FAILOVER", "Every other saved server failed a real request on this network moments ago; none is started blindly.")
        }

        // --- GOD MODE CASCADE LADDER ---
        if (settings.operationalMode == OperationalMode.GOD_MODE) {
            XrayLogManager.w("GOD_MODE", "Nothing is getting through $safeDegraded; trying the other saved servers.")

            // Step 1: Secondary Reality / VLESS nodes
            val bestFallback = SmartConnect.selectBestNode(candidateProfiles, settings.scoringProfile,
                managedRecordsProvider(), networkKey = currentNetworkKey())

            if (bestFallback != null) {
                _currentTier.value = CascadeTier.TIER_2_SECONDARY_NODES
                val reason = "Trying ${bestFallback.profile.name}; traffic verification is required."
                _failoverEvents.value = reason
                XrayLogManager.i("GOD_MODE", reason)
                policy.recordSwitch(owner)
                runCatching { churn.beginSwap(degradedProfile.id, bestFallback.profile.id) }
                onTriggerSwitch(bestFallback.profile, reason, excluded)
                return
            }

            // Discovery and TCP reachability are not authenticated proxy credentials.
            // Never invent a VLESS UUID or send traffic to an unverified LAN beacon.
            _currentTier.value = CascadeTier.DEGRADED_OFFLINE
            XrayLogManager.e("GOD_MODE", "No other saved server is usable after $safeDegraded failed; the connect path will try a clean address and the free list. Traffic stays blocked meanwhile.")
        }

        // Standard Daily Mode fallback
        val fallback = SmartConnect.selectBestNode(candidateProfiles, settings.scoringProfile)
            ?: candidateProfiles.firstOrNull()?.let {
                SmartConnect.SmartSelection(
                    profile = it,
                    reasonPing = "Fallback",
                    reasonDownload = "Standard",
                    reasonStability = "Normal",
                    reasonPacketLoss = "0%",
                    overallScore = it.overallScore,
                    description = "Fallback to ${it.name}"
                )
            }

        if (fallback != null) {
            strikes.reset()
            val reason = "Failover: Repeated traffic checks failed on $safeDegraded. Trying ${fallback.profile.name}; traffic verification is required."
            _failoverEvents.value = reason
            XrayLogManager.i("FAILOVER", reason)
            policy.recordSwitch(owner)
            runCatching { churn.beginSwap(degradedProfile.id, fallback.profile.id) }
            onTriggerSwitch(fallback.profile, reason, excluded)
        } else {
            strikes.reset()
            XrayLogManager.w("FAILOVER", "No distinct supported fallback node is available for $safeDegraded; keeping the current connection.")
        }
    }

    companion object {
        internal const val REAL_REQUEST_LATENCY_FLOOR_MS = 3000L

        /**
         * The name the watchdog logs: the session's config ([owner], what Home shows), with the running copy's name
         * after it only when the engine runs a differently named copy (a same-server sibling, a derived variant). Pure.
         */
        fun watchdogLabel(owner: VlessProfile?, running: VlessProfile): String = when {
            owner == null || owner.name == running.name -> running.name
            else -> "${owner.name} (running ${running.name})"
        }

        private val lastFailoverAt = java.util.concurrent.atomic.AtomicLong(0L)

        /** Backoff, penalties and switch-back hysteresis; shared because a switch creates a new manager. */
        internal val policy = SmartFailoverPolicy()

        /** Restarts of a pinned config that stopped carrying traffic; shared because a restart creates a new manager. */
        val pinnedRecovery = PinnedRecovery()

        /** Repeated WARN lines while a tunnel stays dead (build 173: the same two lines every few seconds). */
        private val checkWarn = WarnThrottle(everyMs = 60_000L, burst = 3)
        private val pinnedWarn = WarnThrottle(everyMs = 120_000L, burst = 1)

        /** A new session the user started: nothing carried over from the previous one. */
        fun resetPinnedRecovery() {
            pinnedRecovery.reset()
            checkWarn.reset()
            pinnedWarn.reset()
        }

        /** How long the shared failover cooldown of [intervalMs] still lasts (0: free now). */
        private fun cooldownRemainingMs(intervalMs: Long): Long {
            val previous = lastFailoverAt.get()
            if (previous == 0L) return 0L
            return (intervalMs - (System.nanoTime() / 1_000_000 - previous)).coerceAtLeast(0L)
        }

        private fun acquireFailoverCooldown(intervalMs: Long): Boolean {
            val now = System.nanoTime() / 1_000_000
            while (true) {
                val previous = lastFailoverAt.get()
                if (previous != 0L && now - previous < intervalMs) return false
                if (lastFailoverAt.compareAndSet(previous, now)) return true
            }
        }

        /** Kinds of connection that failed during the current outage; cleared once a node works again. */
        private val failedFamilies: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** The kind of traffic a censor sees; see [com.example.vpn.stealth.ConnectionKind]. */
        internal fun protocolFamily(profile: VlessProfile): String = com.example.vpn.stealth.ConnectionKind.of(profile)

        /** Candidates of a kind not in [failed]; all candidates when every kind has failed. */
        internal fun preferUntriedFamilies(candidates: List<VlessProfile>, failed: Set<String>): List<VlessProfile> =
            candidates.filter { protocolFamily(it) !in failed }.ifEmpty { candidates }

        private val book get() = com.example.vpn.connectivity.ConnectivityBrain.book
        private fun ref(p: VlessProfile) = com.example.vpn.connectivity.PathRef.of(p)

        /** [profiles] in fresh-evidence order with RECENTLY_FAILED left out (ConnectivityBrain). */
        internal fun byFreshEvidence(profiles: List<VlessProfile>): List<VlessProfile> = book.eligibleInOrder(profiles) { ref(it) }

        /** Only the best fresh class when one exists (fresh verified or fresh candidate); otherwise all of [ordered]. */
        internal fun freshestTier(ordered: List<VlessProfile>): List<VlessProfile> {
            val top = ordered.firstOrNull()?.let { book.eligibility(ref(it)) } ?: return ordered
            return if (top == com.example.vpn.connectivity.PathEligibility.FRESH_VERIFIED || top == com.example.vpn.connectivity.PathEligibility.FRESH_CANDIDATE)
                ordered.filter { book.eligibility(ref(it)) == top } else ordered
        }

        private fun sameFallbackPath(a: VlessProfile, b: VlessProfile): Boolean =
            a.id == b.id || a.effectiveFingerprint == b.effectiveFingerprint ||
                (a.address.equals(b.address, ignoreCase = true) && a.port == b.port && protocolFamily(a) == protocolFamily(b))

        internal fun failedPathIds(
            profiles: List<VlessProfile>, running: VlessProfile, owner: VlessProfile,
            isPenalized: (VlessProfile) -> Boolean
        ): Set<String> = profiles.filter {
            sameFallbackPath(it, owner) || sameFallbackPath(it, running) || isPenalized(it)
        }.mapTo(mutableSetOf(owner.id, running.id)) { it.id }

        /**
         * [candidates] without the servers frozen on this network ([frozenIds], FreezeBook) and without any server on
         * the same address network (/16, [com.example.vpn.connectivity.DiversitySelector.traitsOf]) as a frozen one:
         * the ~16 KB cap is applied per flagged hosting range (build 150: the backup plan named a REALITY server on
         * the Scaleway /16 a frozen server sat in). CDN and name-based domains are not widened: one frozen
         * Cloudflare config says nothing about the others. [all] supplies the frozen servers' addresses.
         */
        internal fun withoutFrozen(candidates: List<VlessProfile>, frozenIds: Set<String>, all: List<VlessProfile>): List<VlessProfile> {
            if (frozenIds.isEmpty()) return candidates
            // Shared with Smart Connect's search (FrozenGuard.widen); frozen IPv6 /32s stay grouped here as before.
            val frozenNets = all.filter { it.id in frozenIds }
                .map { com.example.vpn.connectivity.DiversitySelector.traitsOf(it).failureDomain }
                .filter { it.startsWith("net:") }.toSet()
            val wide = FrozenGuard.widen(frozenIds, all + candidates)
            return candidates.filter { it.id !in wide &&
                com.example.vpn.connectivity.DiversitySelector.traitsOf(it).failureDomain !in frozenNets }
        }

        internal fun eligibleFallbacks(profiles: List<VlessProfile>, current: VlessProfile): List<VlessProfile> = profiles.filter {
            com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null &&
                !sameFallbackPath(it, current) &&
                !it.id.startsWith("bridge-") && !it.id.startsWith("mesh-")
        }
    }
}
