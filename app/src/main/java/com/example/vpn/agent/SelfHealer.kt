package com.example.vpn.agent

/**
 * Every capability of the app the agent may use as an action. The app registers a host ([AgentActionHost]) that says
 * which ones exist in this build/session and runs them; anything missing is reported as "advised" instead of done.
 */
enum class AgentCapability(val code: String) {
    CLEAN_IP_SCAN("clean-ip-scan"),
    CDN_FRONT_ECH("cdn-front-ech"),
    XHTTP_SPLIT("xhttp-split"),
    IRAN_RELAY("iran-relay"),
    FOREIGN_SERVER("foreign-server"),
    MAXIMUS_TUNNEL("maximus-tunnel"),
    REVERSE_TUNNEL("reverse-tunnel"),
    DNSTT("dnstt"),
    PSIPHON("psiphon"),
    WARP("warp"),
    FRAGMENT_TUNE("fragment"),
    MUX_TUNE("mux"),
    MTU_TUNE("mtu"),
    DOH_SWITCH("doh-switch"),
    SUBSCRIPTION_REFRESH("subscription-refresh"),
    CORE_RESTART("core-restart"),
    SETTINGS_REPAIR("settings-repair");

    companion object {
        fun byCode(code: String?) = values().firstOrNull { it.code == code }
    }
}

/** What the app lets the agent do. Implemented in the app; a fake in tests. */
interface AgentActionHost {
    fun available(capability: AgentCapability): Boolean
    /** Runs [action]; returns a short English result line (null when it could not run). Never blocks for long. */
    fun run(action: HealAction): String?
}

/** One repair the healer decided. [target] is a config fingerprint, a setting key or a network, as the kind needs. */
data class HealAction(val kind: Kind, val target: String? = null, val why: String, val capability: AgentCapability? = null) {
    enum class Kind {
        /** Soft quarantine of a dead config: the agent's advice sinks it for [SelfHealer.QUARANTINE_MS]; nothing is deleted. */
        QUARANTINE_CONFIG,
        /** The running core is stuck: ask the service's existing failover / hot swap to replace it. */
        RESTART_CORE,
        /** The DoH resolver in use does not answer here while another one does. */
        SWITCH_DOH,
        /** Subscriptions are stale or failing. */
        REFRESH_SUBSCRIPTION,
        /** A setting holds an impossible value: put it back to its default. */
        RESET_SETTING,
        /** CDN paths fail here and the clean-IP list is old: scan again. */
        RESCAN_CLEAN_IP,
        /** Every regular path failed here recently: prefer the paths that survive the worst filtering. */
        PREFER_RESILIENT,
        /** The agent's derived tables disagree with the journal: rebuild them from the raw events. */
        REBUILD_AGGREGATES
    }

    val key: String get() = "${kind.name}:${target ?: ""}"
}

/** What the healer looks at. Built by the app from its live state; every field is optional. */
data class HealthSnapshot(
    val now: Long,
    val network: String = "",
    val configs: List<ConfigHealth> = emptyList(),
    /** The session is up but no byte moved for this long (null: not connected / unknown). */
    val noTrafficForMs: Long? = null,
    /** Stuck in connecting for this long (null: not connecting). */
    val connectingForMs: Long? = null,
    /** The existing watchdog is already handling the session (the healer then stays out). */
    val watchdogActive: Boolean = false,
    val dnsBroken: Boolean = false,
    val dohInUse: String? = null,
    val dohReachable: List<String> = emptyList(),
    val dohMeasured: Boolean = false,
    /** Oldest successful subscription refresh among enabled subscriptions (0: never). */
    val subscriptionLastOkAt: Long? = null,
    val subscriptionFailures: Int = 0,
    val settingIssues: List<SettingsDoctor.Issue> = emptyList(),
    val cleanIpLastScanAt: Long? = null,
    /** CDN-kind failures on this network in the last hour. */
    val cdnFailuresLastHour: Int = 0,
    /** Distinct kinds that failed on this network in the last 10 minutes, and whether any kind succeeded. */
    val kindsFailedRecently: Int = 0,
    val anySuccessRecently: Boolean = true,
    val aggregatesConsistent: Boolean = true
)

data class ConfigHealth(
    val fingerprint: String,
    val consecutiveFailures: Int,
    val networksFailed: Int,
    val lastSuccessAt: Long,
    /** The user's own pinned / manual pick: never quarantined (pinned-pick behaviour unchanged). */
    val pinned: Boolean = false
)

/**
 * Rule-based self-healer. Pure: [plan] turns a [HealthSnapshot] into repairs, honouring per-action cool-downs and an
 * hourly cap ([MAX_ACTIONS_PER_HOUR]) so it can never thrash; [commit] records that an action ran. Its memory of when each
 * action last ran is part of the agent state.
 *
 * Rules (thresholds in the companion):
 * - dead config: ≥ [DEAD_FAILURES] consecutive failures on ≥ 2 networks and no success for [DEAD_NO_SUCCESS_MS] →
 *   soft quarantine (never the pinned pick, never deletes the config);
 * - stuck core: connected with no traffic for [STUCK_NO_TRAFFIC_MS] or connecting for [STUCK_CONNECTING_MS], and the
 *   watchdog is not already on it → ask for the existing failover;
 * - bad DNS: the DoH in use is silent while another answered → switch resolver;
 * - stale subscriptions: last good refresh older than [SUBSCRIPTION_STALE_MS] or ≥ 3 failures → refresh;
 * - corrupted settings: each impossible value → reset that one setting;
 * - CDN failing with an old clean-IP list → rescan;
 * - everything failing here → prefer relay / engines / DNS tunnel;
 * - derived tables inconsistent → rebuild them from the journal.
 */
class SelfHealer {
    private val lastRun = HashMap<String, Long>()
    private val runs = ArrayDeque<Long>()

    fun plan(s: HealthSnapshot): List<HealAction> {
        val out = mutableListOf<HealAction>()
        s.configs.filter { !it.pinned && it.consecutiveFailures >= DEAD_FAILURES && it.networksFailed >= 2 &&
            s.now - it.lastSuccessAt >= DEAD_NO_SUCCESS_MS }
            .forEach { out += HealAction(HealAction.Kind.QUARANTINE_CONFIG, it.fingerprint,
                "${it.consecutiveFailures} failures in a row on ${it.networksFailed} networks, no success for days") }
        if (!s.watchdogActive) {
            val stuck = (s.noTrafficForMs ?: 0) >= STUCK_NO_TRAFFIC_MS || (s.connectingForMs ?: 0) >= STUCK_CONNECTING_MS
            if (stuck) out += HealAction(HealAction.Kind.RESTART_CORE, s.network,
                if ((s.noTrafficForMs ?: 0) >= STUCK_NO_TRAFFIC_MS) "no traffic for ${(s.noTrafficForMs ?: 0) / 1000} s"
                else "connecting for ${(s.connectingForMs ?: 0) / 1000} s", AgentCapability.CORE_RESTART)
        }
        if (s.dohMeasured && s.dohInUse != null && s.dohReachable.isNotEmpty() && s.dohInUse !in s.dohReachable)
            out += HealAction(HealAction.Kind.SWITCH_DOH, s.dohReachable.first(), "${s.dohInUse} silent here, ${s.dohReachable.first()} answers",
                AgentCapability.DOH_SWITCH)
        val subStale = s.subscriptionLastOkAt != null && s.now - s.subscriptionLastOkAt >= SUBSCRIPTION_STALE_MS
        if (subStale || s.subscriptionFailures >= 3)
            out += HealAction(HealAction.Kind.REFRESH_SUBSCRIPTION, null,
                if (subStale) "subscriptions not refreshed for a day" else "${s.subscriptionFailures} refresh failures",
                AgentCapability.SUBSCRIPTION_REFRESH)
        s.settingIssues.forEach { out += HealAction(HealAction.Kind.RESET_SETTING, it.key, it.why, AgentCapability.SETTINGS_REPAIR) }
        val cleanOld = s.cleanIpLastScanAt == null || s.now - s.cleanIpLastScanAt >= CLEAN_IP_STALE_MS
        if (s.cdnFailuresLastHour >= CDN_FAILURES_FOR_RESCAN && cleanOld)
            out += HealAction(HealAction.Kind.RESCAN_CLEAN_IP, s.network, "${s.cdnFailuresLastHour} CDN failures this hour, clean IPs old",
                AgentCapability.CLEAN_IP_SCAN)
        if (!s.anySuccessRecently && s.kindsFailedRecently >= ALL_FAILING_KINDS)
            out += HealAction(HealAction.Kind.PREFER_RESILIENT, s.network, "${s.kindsFailedRecently} path kinds failed here in 10 min")
        if (!s.aggregatesConsistent) out += HealAction(HealAction.Kind.REBUILD_AGGREGATES, null, "derived tables differ from the journal")
        return gate(out, s.now)
    }

    private fun gate(actions: List<HealAction>, now: Long): List<HealAction> {
        while (runs.isNotEmpty() && now - runs.first() >= HOUR_MS) runs.removeFirst()
        val budget = (MAX_ACTIONS_PER_HOUR - runs.size).coerceAtLeast(0)
        return actions.distinctBy { it.key }
            .filter { a -> lastRun[a.key]?.let { now - it >= cooldown(a.kind) } ?: true }
            .take(budget)
    }

    /** Records that [action] ran at [now] (its cool-down starts). */
    fun commit(action: HealAction, now: Long) {
        lastRun[action.key] = now
        runs.addLast(now)
        while (lastRun.size > 512) lastRun.remove(lastRun.entries.minByOrNull { it.value }!!.key)
    }

    fun toJson(): org.json.JSONObject = org.json.JSONObject().also { o -> lastRun.forEach { (k, v) -> o.put(k, v) } }
    fun load(o: org.json.JSONObject?) { lastRun.clear(); o?.keys()?.forEach { k -> lastRun[k] = o.optLong(k) } }

    companion object {
        const val HOUR_MS = 60L * 60 * 1000
        const val DEAD_FAILURES = 6
        const val DEAD_NO_SUCCESS_MS = 3L * 24 * HOUR_MS
        const val QUARANTINE_MS = 24L * HOUR_MS
        const val STUCK_NO_TRAFFIC_MS = 60_000L
        const val STUCK_CONNECTING_MS = 120_000L
        const val SUBSCRIPTION_STALE_MS = 24L * HOUR_MS
        const val CLEAN_IP_STALE_MS = 7L * 24 * HOUR_MS
        const val CDN_FAILURES_FOR_RESCAN = 3
        const val ALL_FAILING_KINDS = 3
        const val MAX_ACTIONS_PER_HOUR = 6

        fun cooldown(kind: HealAction.Kind): Long = when (kind) {
            HealAction.Kind.QUARANTINE_CONFIG -> QUARANTINE_MS
            HealAction.Kind.RESTART_CORE -> 5L * 60 * 1000
            HealAction.Kind.SWITCH_DOH -> 10L * 60 * 1000
            HealAction.Kind.REFRESH_SUBSCRIPTION -> HOUR_MS
            HealAction.Kind.RESET_SETTING -> HOUR_MS
            HealAction.Kind.RESCAN_CLEAN_IP -> 6L * HOUR_MS
            HealAction.Kind.PREFER_RESILIENT -> 10L * 60 * 1000
            HealAction.Kind.REBUILD_AGGREGATES -> 6L * HOUR_MS
        }
    }
}

/**
 * Finds settings holding values the app cannot work with (a damaged preferences file, an old build's value out of range)
 * and gives each one's default. Only technical values; never the user's choices (pinned config, Autopilot / failover
 * switches, routing mode, theme). Pure.
 */
object SettingsDoctor {
    data class Issue(val key: String, val why: String)

    fun check(s: com.example.data.model.AppSettings): List<Issue> = buildList {
        if (s.mtu !in 1280..1500) add(Issue("mtu", "MTU ${s.mtu} outside 1280–1500"))
        if (!validDns(s.dnsServer)) add(Issue("dns_server", "DNS server not a URL or address"))
        if (s.failoverThresholdMs !in 100L..10_000L) add(Issue("failover_threshold", "failover threshold ${s.failoverThresholdMs} ms"))
        if (s.failoverPacketLossThreshold !in 0.0..100.0 || s.failoverPacketLossThreshold.isNaN())
            add(Issue("failover_loss", "packet-loss threshold ${s.failoverPacketLossThreshold}"))
        if (s.benchmarkConcurrency !in 1..32) add(Issue("benchmark_concurrency", "benchmark concurrency ${s.benchmarkConcurrency}"))
        if (s.localProxyPort != 0 && s.localProxyPort !in 1024..65535) add(Issue("local_proxy_port", "local proxy port ${s.localProxyPort}"))
        if (s.hotspotSharePort !in 1024..65535) add(Issue("hotspot_share_port", "hotspot port ${s.hotspotSharePort}"))
    }

    /** [s] with every [issues] key put back to the default of a fresh install. */
    fun repair(s: com.example.data.model.AppSettings, issues: List<Issue>): com.example.data.model.AppSettings {
        val d = com.example.data.model.AppSettings()
        var r = s
        issues.forEach { i ->
            r = when (i.key) {
                "mtu" -> r.copy(mtu = d.mtu)
                "dns_server" -> r.copy(dnsServer = d.dnsServer)
                "failover_threshold" -> r.copy(failoverThresholdMs = d.failoverThresholdMs)
                "failover_loss" -> r.copy(failoverPacketLossThreshold = d.failoverPacketLossThreshold)
                "benchmark_concurrency" -> r.copy(benchmarkConcurrency = d.benchmarkConcurrency)
                "local_proxy_port" -> r.copy(localProxyPort = d.localProxyPort)
                "hotspot_share_port" -> r.copy(hotspotSharePort = d.hotspotSharePort)
                else -> r
            }
        }
        return r
    }

    private fun validDns(v: String): Boolean {
        val t = v.trim()
        if (t.isEmpty()) return false
        if (t.startsWith("https://") || t.startsWith("tls://") || t.startsWith("quic://") || t.startsWith("udp://") || t.startsWith("tcp://"))
            return t.length > 8 && !t.contains(' ')
        return Regex("^[0-9a-fA-F:.]+$").matches(t) || Regex("^[A-Za-z0-9.-]+$").matches(t)
    }
}
