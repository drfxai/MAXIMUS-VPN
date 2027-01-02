package com.example.vpn.automation

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.RayApplication
import com.example.data.model.ConnectionStatus
import com.example.data.model.VlessProfile
import com.example.update.GeoFilesUpdater
import com.example.vpn.BundledResolvers
import com.example.vpn.VpnController
import com.example.vpn.cleanip.CdnEdgeScanner
import com.example.vpn.dns.ResolverScanner
import com.example.vpn.dnsfirst.DnsLadderRunner
import com.example.vpn.dnsfirst.DnsLadderWinners
import com.example.vpn.dnsfirst.DnsTunnelLadder
import com.example.vpn.dnsfirst.DnsTunnelSpecs
import com.example.vpn.dnsfirst.EngineKind
import com.example.vpn.dnsfirst.TunnelCaps
import com.example.vpn.dnsfirst.TunnelResolverProbe
import com.example.vpn.lab.ConfigRevival
import com.example.vpn.lab.EngineProbe
import com.example.vpn.sidecar.Sidecars
import com.example.vpn.smart.NetworkIdentity
import com.example.vpn.smart.NetworkKey
import com.example.vpn.subscription.SubscriptionPreset
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The upkeep task bodies, wired to the app's existing scanners and stores: the resolver scanner and its
 * per-network pool, the DNS tunnel ladder, the CDN clean-IP finder and its per-network cache, config revival
 * (whose winners the next connect uses), and the verified GeoFiles updater. Nothing here changes a saved
 * profile except: measured latency of configs that answered, and — only when the user turned it on — removal of
 * subscription configs that stayed dead ([ConfigHealthBook]).
 */
class AutomationTasks(
    private val context: Context,
    private val stopped: () -> Boolean = { false },
    /** False once the window beside this app's own traffic block closed ([OwnVpnWindow]); true otherwise. */
    private val windowIntact: () -> Boolean = { true }
) {
    private val app: RayApplication get() = RayApplication.instance

    fun network(): String = runCatching { NetworkIdentity.current(context) }.getOrElse { NetworkKey.current(context) }

    suspend fun profiles(): List<VlessProfile> =
        runCatching { app.serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())

    suspend fun env(profiles: List<VlessProfile>): AutomationEnv = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val vpns = runCatching {
            cm?.allNetworks.orEmpty().mapNotNull { cm?.getNetworkCapabilities(it) }.filter { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        }.getOrDefault(emptyList())
        val state = VpnController.connectionState.value
        // Android shows a VPN network only to the apps it applies to: while an engine program's session leaves this app
        // out of its own VPN, the VPN is invisible here. Build 175: at 10:23 a NETWORK_CHANGED run saw "no VPN" during
        // an Aether connect and ran config revival (engine starts) beside it. This app's own session state counts too.
        val vpnActive = vpns.isNotEmpty() || state.isBusy || state.isTunnelUp
        // Android runs one VPN per user, so while this app's service holds its blocking interface the VPN seen is
        // that one. From API 30 an owner UID that is reported and is another app's (a work-profile VPN) rules it out;
        // Android may also hide the owner (-1), which says nothing either way.
        val onlyOurs = vpns.all { caps ->
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                caps.ownerUid == android.os.Process.myUid() || caps.ownerUid < 0 else true
        }
        val tunnelUp = state.status == ConnectionStatus.CONNECTED
        val ownBlockOnly = vpnActive && !tunnelUp && onlyOurs && OwnVpnWindow.blockOnly()
        val metered = runCatching { cm?.isActiveNetworkMetered ?: true }.getOrDefault(true)
        val battery = runCatching { context.getSystemService(android.os.BatteryManager::class.java) }.getOrNull()
        val batteryPercent = runCatching { battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } }.getOrNull()
        val charging = runCatching { battery?.isCharging }.getOrNull()
        AutomationEnv(
            network = network(), vpnActive = vpnActive, tunnelUp = tunnelUp, metered = metered, now = System.currentTimeMillis(),
            hasDnsTunnels = dnsTunnels(profiles).isNotEmpty(),
            hasFronted = fronted(profiles).isNotEmpty(),
            hasRevivable = runCatching {
                app.configRevival.eligibleCount(revivable(profiles)) > 0 || stealthRevival.eligible(revivable(profiles), ::cdnRevivable).isNotEmpty()
            }.getOrDefault(false),
            batteryPercent = batteryPercent, charging = charging,
            geoNeedsTunnel = GeoFilesUpdater.viaVpn(context),
            ownBlockOnly = ownBlockOnly,
            // An engine program's session leaves this app out of its own VPN: its sockets reach the phone's network.
            appOutsideTunnel = tunnelUp && runCatching { com.example.vpn.RayVpnService.appOutsideVpn }.getOrDefault(false),
            ownConnecting = vpnActive && !tunnelUp && !ownBlockOnly && onlyOurs && state.isBusy,
            heavyNetwork = runCatching { app.networkMemory.profiles.profile(network()).heavyNow(System.currentTimeMillis()) }.getOrDefault(false),
            pathWorking = state.status != ConnectionStatus.FAILED
        )
    }

    fun bodies(profiles: List<VlessProfile>): Map<AutomationTask, TaskBody> = mapOf(
        AutomationTask.RESOLVER_SCAN to TaskBody { env -> resolverScan(env, profiles) },
        AutomationTask.DNS_LADDER to TaskBody { env -> dnsLadder(env, profiles) },
        AutomationTask.CLEAN_IP_SCAN to TaskBody { env -> cleanIps(env, profiles) },
        AutomationTask.CONFIG_REVIVAL to TaskBody { env -> revival(env, profiles) },
        AutomationTask.GEO_UPDATE to TaskBody { env -> geo(env) }
    )

    private fun sameNetwork(env: AutomationEnv) {
        check(network() == env.network) { "the network changed during the run" }
        // A connect or Disconnect ended the window beside the traffic block: later measurements may have been caught.
        check(windowIntact()) { "the traffic block changed during the run" }
        // Beside a tunnel the app was left out of: a session that puts the app inside its VPN (an in-process Xray
        // config) would have carried the later measurements through the tunnel.
        if (env.appOutsideTunnel) check(runCatching { com.example.vpn.RayVpnService.appOutsideVpn }.getOrDefault(false) ||
            VpnController.connectionState.value.status == ConnectionStatus.DISCONNECTED) { "this app joined its own tunnel during the run" }
    }

    private suspend fun resolverScan(env: AutomationEnv, profiles: List<VlessProfile>): TaskResult = withContext(Dispatchers.IO) {
        val configured = dnsTunnels(profiles).mapNotNull { DnsTunnelSpecs.spec(it) }.flatMap { it.configured }
            .filterNot { it.startsWith("https://") }
        val bundled = (0 until 4).flatMap { day -> BundledResolvers.labSample(env.network, env.now + day * 86_400_000L) } +
            BundledResolvers.discoverySample(env.network, env.now)
        val ranked = ResolverScanner.scan(ResolverScanner.candidates(configured, bundled))
        sameNetwork(env)
        app.resolverPool.record(env.network, ranked)
        TaskResult(ranked.size, ranked.take(3).joinToString { "${it.ip} ${it.score}" })
    }

    private suspend fun dnsLadder(env: AutomationEnv, profiles: List<VlessProfile>): TaskResult = withContext(Dispatchers.IO) {
        val tunnels = dnsTunnels(profiles)
        val specs = tunnels.mapNotNull { DnsTunnelSpecs.spec(it) }
        if (specs.isEmpty()) return@withContext TaskResult(0, "no DNS tunnel config can be read")
        val verified = app.resolverPool.verified(env.network).map { it.ip }
        val caps: Map<String, List<TunnelCaps>> = specs.groupBy { it.domain }.entries.take(MAX_DOMAINS).associate { (domain, group) ->
            // Verified resolvers first, then the profiles' own, then the Iranian resolvers that reach tunnel zones from
            // inside Iran (National Information Network mode included), so the wide rung has enough to choose from.
            val ips = (verified.take(12) + group.flatMap { it.configured }.filterNot { it.startsWith("https://") } +
                com.example.vpn.sidecar.VaydnsSidecar.DEFAULT_ORDER + BundledResolvers.discoverySample(env.network, env.now))
                .filter(BundledResolvers::publicIpv4).distinct().take(MAX_RESOLVERS)
            // Many resolvers in parallel, each at most PROBE_QPS queries a second (its own pacer), instead of one cap
            // shared by all: a filter judges the rate per destination, and a shared cap made a 16-resolver scan crawl.
            val udp = TunnelResolverProbe.scan(ips, domain, parallelism = TunnelResolverProbe.PARALLEL_RESOLVERS,
                deadlineMs = TunnelResolverProbe.scanDeadlineMs(ips.size, parallel = TunnelResolverProbe.PARALLEL_RESOLVERS)) { ip ->
                TunnelResolverProbe.probe(ip, domain, TunnelResolverProbe.Paced(TunnelResolverProbe.Udp(ip),
                    TunnelResolverProbe.Pacer(TunnelResolverProbe.PROBE_QPS)))
            }
            val pacer = TunnelResolverProbe.Pacer(TunnelResolverProbe.PROBE_QPS)
            val doh = if (group.none { it.kind == EngineKind.DNSTT }) emptyList() else {
                // dnstt accepts only IP-literal DoH URLs, so only the profiles' own DoH resolvers are candidates.
                val urls = group.flatMap { it.configured }.filter { it.startsWith("https://") }.distinct()
                TunnelResolverProbe.scan(urls, domain, parallelism = 2, deadlineMs = TunnelResolverProbe.scanDeadlineMs(urls.size)) { url ->
                    TunnelResolverProbe.probe(url, domain, TunnelResolverProbe.Paced(TunnelResolverProbe.Doh(url), pacer), kind = "doh")
                }
            }
            domain to (udp + doh)
        }
        sameNetwork(env)
        val memory = AutomationStores.ladder(context)
        val plan = DnsTunnelLadder.plan(specs, caps, memory, env.network)
        val byId = tunnels.associateBy { it.id }
        val report = DnsLadderRunner.run(plan, specs, memory, env.network, budgetMs = LADDER_BUDGET_MS,
            cancelled = { stopped() || !windowIntact() || network() != env.network }) test@{ rung ->
            val base = byId[rung.profileId] ?: return@test DnsLadderRunner.Outcome(false, failure = "config removed", notTested = true)
            val variant = DnsTunnelSpecs.apply(base, rung)
                ?: return@test DnsLadderRunner.Outcome(false, failure = "variant does not apply", notTested = true)
            val engine = Sidecars.forProfile(variant)
                ?: return@test DnsLadderRunner.Outcome(false, failure = "no engine", notTested = true)
            val r = EngineProbe.test(context, engine, variant, LADDER_REQUEST_SEC)
            when {
                r.stage.carriesTraffic -> DnsLadderRunner.Outcome(true, r.latencyMs)
                r.notTested -> DnsLadderRunner.Outcome(false, failure = r.failure, notTested = true)
                else -> DnsLadderRunner.Outcome(false, failure = r.failure)
            }
        }
        // Smart Connect's verified-path memory: automatic Aether's fallback and the pinned-restart offer can use them.
        DnsLadderWinners.publish(report, env.network,
            nameOf = { id -> byId[id]?.let { com.example.core.SecretRedactor.redact(it.name) } },
            record = { net, id, name -> app.networkMemory.winners.recordVerified(net, id, name) })
        val usable = caps.values.sumOf { list -> list.count { it.usable } }
        XrayLogManager.i("DNS", "DNS tunnel ladder: ${report.wins.size} of ${specs.size} tunnels verified, ${report.tested} variants tried, " +
            "$usable resolver paths reach the tunnel domains")
        TaskResult(report.wins.size, "${report.wins.size}/${specs.size} tunnels · ${report.tested} variants · $usable resolver paths")
    }

    private suspend fun cleanIps(env: AutomationEnv, profiles: List<VlessProfile>): TaskResult = withContext(Dispatchers.IO) {
        val finder = app.cdnCleanIps
        val country = app.networkCountry()
        // Sized by the phone's state: light beside a tunnel and on metered data, none on a low battery (CleanScanBudget).
        val budget = com.example.vpn.cleanip.CleanScanBudget.of(manual = env.manual, besideTunnel = AutomationPolicy.besideTunnel(AutomationTask.CLEAN_IP_SCAN, env),
            metered = env.metered, batteryPercent = env.batteryPercent, charging = env.charging)
            ?: return@withContext TaskResult(0, "skipped: battery low (${env.batteryPercent}%)")
        val targets = fronted(profiles).distinctBy { runCatching { finder.cdnOf(it) }.getOrNull() to CdnEdgeScanner.tlsName(it) }.take(budget.configs)
        var found = 0
        var verifiedCount = 0
        val notes = mutableListOf<String>()
        for (p in targets) {
            if (stopped() || !windowIntact()) break
            val f = runCatching { finder.find(p, env.network, country, speedTop = budget.speedTop, samples = budget.samples,
                narrow = budget.narrow, traceTop = budget.traceTop) }.getOrNull() ?: continue
            found += f.ips.size
            f.skipped?.let { notes += it }
            // A real request through the config at the best edges (address swapped; SNI, Host, path and credentials kept):
            // the ones that carried it lead this network's cache, the ones that did not leave it.
            if (budget.verifyTop > 0 && f.cdn != null && f.ips.isNotEmpty() && !stopped() && windowIntact()) runCatching {
                val top = f.ips.take(budget.verifyTop)
                val outcomes = com.example.xray.RealDelayProbe.measure(top.map { com.example.vpn.smart.RouteRecipe.pinEndpoint(p, it) }, CLEAN_IP_VERIFY_SEC)
                // Edge -> latency of its real request, or null when it carried none; edges the probe could not test are left out.
                val verified = top.indices.filter { i -> outcomes.getOrNull(i).let { it != null && it !is com.example.xray.RealDelayProbe.Outcome.NotRun } }
                    .associate { i -> top[i] to (outcomes[i] as? com.example.xray.RealDelayProbe.Outcome.Delay)?.latencyMs }
                verifiedCount += verified.count { it.value != null }
                sameNetwork(env)
                app.cleanIpCache.put(env.network, f.cdn, CdnEdgeScanner.tlsName(p)!!, com.example.vpn.cleanip.CleanScanBudget.verifiedFirst(f.ips, verified))
            }
        }
        sameNetwork(env)
        // Scanner v2 automatic mode: slow or failing fronted configs get a verified clean edge as a per-network override.
        val optimized = if (com.example.vpn.smartsni.SmartSniSettings.autoCleanIp && budget.verifyTop > 0 && !stopped() && windowIntact())
            runCatching { autoOptimize(env, profiles, budget, country) }.getOrDefault(0) else 0
        sameNetwork(env)
        // Build 181 Phase 5: Smart SNI / clean-IP / ECH key refresh while idle on this network, at most every 30 min.
        val smart = if (budget.smartScan && !stopped() && windowIntact() && com.example.vpn.cleanip.SmartIpScan.mayRefresh(
                com.example.vpn.smartsni.SmartSniSettings.cleanIpScan, idle = !env.vpnActive,
                com.example.vpn.cleanip.SmartIpScan.lastScanAt(env.network), env.now)) runCatching {
            val log: (String) -> Unit = { XrayLogManager.i("CLEANIP", it) }
            if (com.example.vpn.smartsni.SmartSniSettings.smartSni && com.example.vpn.smartsni.SmartSni.ranked(env.network).isEmpty())
                com.example.vpn.smartsni.SmartSni.probe(env.network, edges = com.example.vpn.cleanip.CdnRanges.sample(com.example.vpn.cleanip.Cdn.CLOUDFLARE, 3), log = log)
            val report = com.example.vpn.cleanip.SmartIpScan.scan(env.network, com.example.vpn.smartsni.SmartSni.pick(env.network), log = log)
            if (com.example.vpn.smartsni.SmartSniSettings.smartEch) com.example.vpn.smartsni.SmartEch.refresh(env.network, log = log)
            report
        }.getOrNull() else null
        sameNetwork(env)
        TaskResult(found + (smart?.count ?: 0), (listOf("${targets.size} fronted configs", "${budget.label} scan") +
            listOfNotNull(verifiedCount.takeIf { budget.verifyTop > 0 }?.let { "$it carried a real request" }, smart?.let { "smart scan ${it.count}" },
                optimized.takeIf { it > 0 }?.let { "$it IP optimized" }) +
            notes.distinct().take(1)).joinToString(" · "))
    }

    /**
     * Scanner v2 automatic mode ([com.example.vpn.cleanip.AutoCleanIp]): for the configs the user is likely to connect
     * with, one real request at the config's own address and one through each of the best clean edges of its CDN; a
     * clear winner becomes this network's override (a remembered route Smart Connect verifies before use, the config
     * itself untouched), and an override whose config is fine on its own address again is removed. Returns how many
     * configs now use an optimized IP here.
     */
    private suspend fun autoOptimize(env: AutomationEnv, profiles: List<VlessProfile>,
                                     budget: com.example.vpn.cleanip.CleanScanBudget.Budget, country: String?): Int {
        val auto = com.example.vpn.cleanip.AutoCleanIp
        val selected = runCatching { app.settingsRepository.settingsFlow.value.selectedProfileId }.getOrNull()
        val targets = auto.targets(profiles, selected, minOf(budget.configs, auto.MAX_CONFIGS),
            isCopy = { com.example.panels.CleanIpOptimizer.isCleanIpCopy(it) })
        var optimized = 0
        for (p in targets) {
            if (stopped() || !windowIntact()) break
            val name = CdnEdgeScanner.tlsName(p) ?: continue
            val f = app.cdnCleanIps.find(p, env.network, country, speedTop = 0, samples = budget.samples,
                narrow = budget.narrow, traceTop = budget.traceTop)
            val cdn = f.cdn ?: continue
            val edges = f.ips.filter { it != p.address.trim().removePrefix("[").removeSuffix("]") }.take(budget.verifyTop)
            if (edges.isEmpty()) continue
            if (stopped() || !windowIntact()) break
            // Index 0: the config at its own address; then each edge with the address swapped (identity kept).
            val outcomes = com.example.xray.RealDelayProbe.measure(listOf(p) + edges.map { auto.pin(p, it) }, CLEAN_IP_VERIFY_SEC)
            sameNetwork(env)
            val own = outcomes.getOrNull(0)
            if (own == null || own is com.example.xray.RealDelayProbe.Outcome.NotRun) continue
            val ownMs = (own as? com.example.xray.RealDelayProbe.Outcome.Delay)?.latencyMs
            val verified = edges.indices.filter { i -> outcomes.getOrNull(i + 1).let { it != null && it !is com.example.xray.RealDelayProbe.Outcome.NotRun } }
                .associate { i -> edges[i] to (outcomes[i + 1] as? com.example.xray.RealDelayProbe.Outcome.Delay)?.latencyMs }
            app.cleanIpCache.put(env.network, cdn, name, com.example.vpn.cleanip.CleanScanBudget.verifiedFirst(f.ips, verified))
            val choice = auto.choose(ownMs, verified, p.address)
            val now = System.currentTimeMillis()
            if (choice != null) {
                val old = app.cleanIpOverrides.get(env.network, p.id)
                if (old != null && old.ip != choice.ip) app.networkMemory.routes.drop(env.network, auto.routeId(p.id, old.ip))
                app.networkMemory.routes.recordVerified(auto.recipe(env.network, p, choice.ip, choice.ms, now))
                app.cleanIpOverrides.put(com.example.vpn.cleanip.CleanIpOverrides.Override(env.network, p.id, p.effectiveFingerprint,
                    choice.ip, choice.ms, choice.originalMs, choice.reason.name, now))
                optimized++
                XrayLogManager.i("CLEANIP", "IP optimized for ${com.example.core.SecretRedactor.redact(p.name)} on this network (${cdn.label}): ${auto.describe(choice)}")
            } else if (ownMs != null && !auto.needs(ownMs)) {
                // Its own address is good here again: the config goes back to it.
                if (app.resetCleanIpOverrides(env.network, p.id) > 0)
                    XrayLogManager.i("CLEANIP", "${com.example.core.SecretRedactor.redact(p.name)} is fast on its own address again ($ownMs ms); override removed")
            }
        }
        return optimized
    }

    private suspend fun revival(env: AutomationEnv, profiles: List<VlessProfile>): TaskResult = withContext(Dispatchers.IO) {
        // Revival keeps its winners under the carrier key, as the VPN reads them on connect.
        val coarse = NetworkKey.current(context)
        val cdnReport = app.configRevival.run(revivable(profiles), coarse, cancelled = { stopped() || !windowIntact() })
        check(windowIntact()) { "the traffic block changed during the run" }
        // The configs CDN revival does not cover (REALITY, TLS, Hysteria2, WireGuard...): their safe alternates, the
        // winner kept as this network's alternate for the next connect (StealthRevival).
        val variants = app.networkMemory.variants(coarse)
        val stealthResults = if (stopped() || !windowIntact()) emptyList() else runCatching {
            stealthRevival.run(stealthRevival.eligible(revivable(profiles), ::cdnRevivable), variants, cancelled = { stopped() || !windowIntact() })
        }.getOrDefault(emptyList())
        if (stealthResults.isNotEmpty()) {
            check(windowIntact()) { "the traffic block changed during the run" }
            if (NetworkKey.current(context) == coarse) runCatching { app.networkMemory.persist() }
        }
        val report = cdnReport.copy(results = cdnReport.results + stealthResults)
        val ok = setOf(ConfigRevival.Outcome.REVIVED, ConfigRevival.Outcome.ALREADY_WORKING)
        report.results.filter { it.outcome in ok }.forEach { r ->
            r.latencyMs?.let { runCatching { app.serverRepository.updateLatency(r.profileId, it) } }
        }
        val health = AutomationStores.health(context)
        health.record(env.network, report.results.associate { r ->
            r.profileId to when (r.outcome) {
                ConfigRevival.Outcome.REVIVED, ConfigRevival.Outcome.ALREADY_WORKING -> true
                ConfigRevival.Outcome.NOT_REVIVED -> false
                ConfigRevival.Outcome.NOT_TESTED -> null
            }
        })
        var dropped = 0
        if (AutomationStores.autoDrop(context)) {
            val selected = runCatching { app.settingsRepository.getSettings().selectedProfileId }.getOrNull()
            val ids = health.droppable(profiles.filter { it.id != selected }.map {
                ConfigHealthBook.Candidate(it.id, fromSubscription = !it.subscriptionUrl.isNullOrBlank() || !it.sourceSubscription.isNullOrBlank(), favorite = it.isFavorite)
            })
            ids.forEach { id -> if (runCatching { app.serverRepository.delete(id) }.isSuccess) dropped++ }
            health.forget(ids)
        }
        val alive = report.results.count { it.outcome in ok }
        val revived = report.results.count { it.outcome == ConfigRevival.Outcome.REVIVED }
        val stealthRevived = stealthResults.count { it.outcome == ConfigRevival.Outcome.REVIVED }
        stealthResults.filter { it.outcome == ConfigRevival.Outcome.REVIVED }.forEach {
            XrayLogManager.i("AUTO", "Revival: '${com.example.core.SecretRedactor.redact(it.name)}' carried traffic with ${it.detail.substringBefore(" · ")} (${it.latencyMs} ms)")
        }
        TaskResult(alive, "$alive of ${report.results.size} answer · $revived revived" +
            (if (stealthResults.isNotEmpty()) " ($stealthRevived by stealth alternates)" else "") + if (dropped > 0) " · $dropped dead removed" else "")
    }

    private suspend fun geo(env: AutomationEnv): TaskResult {
        return when (val o = GeoFilesUpdater.update(context, viaVpn = env.tunnelUp)) {
            is GeoFilesUpdater.Outcome.Updated -> TaskResult(1, "${o.previous} → ${o.tag}, SHA-256 verified")
            is GeoFilesUpdater.Outcome.UpToDate -> TaskResult(0, "up to date (${o.tag})")
        }
    }

    private val stealthRevival by lazy {
        com.example.vpn.lab.StealthRevival(probe = { list, sec -> com.example.xray.RealDelayProbe.measure(list, sec) })
    }

    /** Configs the CDN revival ([ConfigRevival]) works on; the stealth revival takes the others. */
    private fun cdnRevivable(p: VlessProfile): Boolean = runCatching { app.configRevival.eligibleCount(listOf(p)) > 0 }.getOrDefault(false)

    companion object {
        /** Seconds each real request through a scanned clean edge may take. */
        const val CLEAN_IP_VERIFY_SEC = 6
        const val MAX_DOMAINS = 3
        // Probes are paced to PROBE_QPS, so each resolver costs ~5 s; 8 keeps a domain under a minute.
        /** Resolvers probed per tunnel domain (16 since build 228: enough for the wide rung plus spares). */
        const val MAX_RESOLVERS = 16
        /** A worker gets ten minutes; the ladder keeps well inside that with the scans before it. */
        const val LADDER_BUDGET_MS = 4 * 60_000L
        const val LADDER_REQUEST_SEC = 20

        fun dnsTunnels(profiles: List<VlessProfile>): List<VlessProfile> = profiles.filter { DnsTunnelSpecs.kindOf(it) != null }
        fun fronted(profiles: List<VlessProfile>): List<VlessProfile> =
            profiles.filter { runCatching { CdnEdgeScanner.fronted(it) }.getOrDefault(false) }
        fun revivable(profiles: List<VlessProfile>): List<VlessProfile> = profiles.filter { SubscriptionPreset.autoSelectable(it) }
    }
}
