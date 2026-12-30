package com.example.vpn.netaware

import org.json.JSONArray
import org.json.JSONObject

/**
 * The persistent per-network profile of the network-aware engine (issue #463, section 3.1).
 *
 * One profile per network identity: the carrier code on mobile data ("cell:43235") or the salted local fingerprint of a
 * Wi-Fi / Ethernet link ([com.example.vpn.smart.NetworkIdentity]; never the raw SSID). It keeps:
 *
 * - whether UDP passes here ([UdpStatus]), with a decay: a FILTERED verdict expires after [UDP_VERDICT_TTL_MS], or when
 *   a UDP config carries verified traffic here once the verdict is older than [UDP_RETEST_AFTER_MS], so a network that
 *   improves is tested again;
 * - whether the network's DNS is healthy, poisoned or failing ([DnsStatus], decays after [DNS_VERDICT_TTL_MS]);
 * - the `heavy` classification (DNS poisoned + TLS path failure + UDP filtered), decaying after [HEAVY_TTL_MS];
 * - per config, keyed by its stable fingerprint ([com.example.data.model.VlessProfile.effectiveFingerprint], content
 *   based, so it survives app restarts and subscription refreshes that reorder or re-id the list): successes,
 *   connect failures, mid-session deaths, time to verified traffic, latency, throughput and how long the last session
 *   lived before it died;
 * - the last path that carried verified traffic here, typical latency and the failure history (bounded).
 *
 * Stored as JSON through [load] / [save] (SharedPreferences in the app, memory in tests). Holds no address, UUID or
 * password: configs are only referenced by their one-way fingerprint. Thread-safe.
 */
class NetworkProfileBook(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis
) {
    enum class UdpStatus { OPEN, FILTERED, UNKNOWN }

    /**
     * One outcome as it was recorded, for observers (the on-device agent's journal, [com.example.vpn.agent.AiAgent]):
     * [type] is success / failure / death / throughput / upload. Never holds an address or credential.
     */
    data class Observation(val type: String, val network: String, val fingerprint: String, val kind: String? = null,
                           val timeToTrafficMs: Long? = null, val latencyMs: Long? = null, val sessionMs: Long? = null,
                           val bytes: Long? = null, val kbps: Long? = null, val ok: Boolean? = null)

    /** Called after every recorded outcome; must not throw or block (the agent posts to its own thread). */
    @Volatile var observer: ((Observation) -> Unit)? = null

    private fun observe(o: Observation) { if (o.network.isNotBlank()) runCatching { observer?.invoke(o) } }
    enum class DnsStatus { HEALTHY, POISONED, FAILING, UNKNOWN }

    /** What one config did on one network. Latency and time-to-traffic are running averages. */
    data class ConfigStats(
        val successes: Int = 0,
        val connectFailures: Int = 0,
        val midSessionDeaths: Int = 0,
        val lastSuccessAt: Long = 0L,
        val lastFailureAt: Long = 0L,
        val lastDeathAt: Long = 0L,
        val timeToTrafficMs: Long? = null,
        val latencyMs: Long? = null,
        val throughputKbps: Long? = null,
        /** How long the last session that died mid-way had carried traffic before it died. */
        val sessionMsBeforeDeath: Long? = null,
        val family: PathFamily.Family = PathFamily.Family.TCP,
        /** Autopilot v2: the transfer check's 64 KB upload through this config here went through / failed. */
        val uploadOk: Int = 0,
        val uploadFailed: Int = 0,
        val lastUploadAt: Long = 0L
    ) {
        val lastSeenAt: Long get() = maxOf(lastSuccessAt, lastFailureAt, lastDeathAt)
    }

    /**
     * Autopilot v2: what every config of one [com.example.vpn.autopilot.PathKind] did on one network together. A config
     * never tried here inherits it, so a new subscription entry of a kind that keeps dying here is not raced first.
     */
    data class KindStats(
        val successes: Int = 0,
        val failures: Int = 0,
        val deaths: Int = 0,
        val lastAt: Long = 0L
    ) {
        val attempts: Int get() = successes + failures + deaths
    }

    /** One mid-session death on a network: when, after how long, after how many bytes (null: unknown). */
    data class DeathSample(val at: Long, val sessionMs: Long, val bytes: Long?)

    data class Profile(
        val key: String,
        val udp: UdpStatus = UdpStatus.UNKNOWN,
        val udpVerdictAt: Long = 0L,
        val dns: DnsStatus = DnsStatus.UNKNOWN,
        val dnsVerdictAt: Long = 0L,
        val heavy: Boolean = false,
        val heavyAt: Long = 0L,
        /** Fingerprint of the last config that carried verified traffic here. */
        val lastGood: String? = null,
        val lastGoodAt: Long = 0L,
        val typicalLatencyMs: Long? = null,
        val failures: List<Long> = emptyList(),
        val configs: Map<String, ConfigStats> = emptyMap(),
        val updatedAt: Long = 0L,
        /**
         * MAXIMUS Autopilot: what each path carried before it died mid-session here (time in ms, bytes), newest last,
         * at most [MAX_DEATH_SAMPLES]. The rotation timer learns the network's kill window from it.
         */
        val deaths: List<DeathSample> = emptyList(),
        /** Autopilot v2: per path kind ([com.example.vpn.autopilot.PathKind.code]), bounded by [MAX_KINDS]. */
        val kinds: Map<String, KindStats> = emptyMap()
    ) {
        /** Time-to-death samples (ms) of this network. */
        val deathMs: List<Long> get() = deaths.map { it.sessionMs }.filter { it > 0 }

        /** Bytes-to-death samples of this network (only deaths whose volume was known). */
        val deathBytes: List<Long> get() = deaths.mapNotNull { it.bytes?.takeIf { b -> b > 0 } }

        val lastDeathAt: Long get() = deaths.maxOfOrNull { it.at } ?: 0L

        /** UDP was found filtered here and the verdict has not expired. */
        fun udpFiltered(now: Long): Boolean = udp == UdpStatus.FILTERED && now - udpVerdictAt in 0 until UDP_VERDICT_TTL_MS

        /** The heavy classification still holds. */
        fun heavyNow(now: Long): Boolean = heavy && now - heavyAt in 0 until HEAVY_TTL_MS

        /** The network's DNS was seen poisoned or failing recently. */
        fun dnsBroken(now: Long): Boolean = (dns == DnsStatus.POISONED || dns == DnsStatus.FAILING) &&
            now - dnsVerdictAt in 0 until DNS_VERDICT_TTL_MS

        /** Something carried verified traffic here before: the next connect starts from what was learned. */
        val learned: Boolean get() = lastGood != null || configs.values.any { it.successes > 0 }

        /** "UDP filtered · heavy · DNS poisoned · learned" for the report; capabilities only, no identifiers. */
        fun summary(now: Long): String = listOfNotNull(
            when { udpFiltered(now) -> "UDP filtered"; udp == UdpStatus.OPEN -> "UDP open"; else -> "UDP unknown" },
            "heavy".takeIf { heavyNow(now) },
            when { dnsBroken(now) -> "DNS ${dns.name.lowercase()}"; dns == DnsStatus.HEALTHY -> "DNS healthy"; else -> null },
            if (learned) "learned (${configs.values.count { it.successes > 0 }} working path(s))" else "nothing learned yet",
            typicalLatencyMs?.let { "typical latency $it ms" }
        ).joinToString(" · ")
    }

    private val profiles: LinkedHashMap<String, Profile> by lazy { parse(runCatching { load() }.getOrNull()) }

    /** The profile of [network] (an empty one before anything was recorded). Never null. */
    @Synchronized
    fun profile(network: String): Profile = profiles[network] ?: Profile(network)

    /** Every network with a profile, most recently used last. */
    @Synchronized
    fun networks(): List<String> = profiles.keys.toList()

    /** UDP verdict from a measurement or from what UDP configs did here. */
    @Synchronized
    fun recordUdp(network: String, filtered: Boolean) = update(network) {
        val now = clock()
        it.copy(udp = if (filtered) UdpStatus.FILTERED else UdpStatus.OPEN, udpVerdictAt = now)
    }

    @Synchronized
    fun recordDns(network: String, status: DnsStatus) = update(network) { it.copy(dns = status, dnsVerdictAt = clock()) }

    /** The connect-time classification (NetworkEnvironment HEAVY or the DNS + TLS + UDP signals together). */
    @Synchronized
    fun recordHeavy(network: String, heavy: Boolean) = update(network) {
        if (heavy) it.copy(heavy = true, heavyAt = clock()) else it.copy(heavy = false)
    }

    /** [fingerprint] carried verified traffic after [timeToTrafficMs] with [latencyMs]: it becomes the last good path. */
    @Synchronized
    fun recordSuccess(network: String, fingerprint: String, family: PathFamily.Family, timeToTrafficMs: Long?, latencyMs: Long?,
                      kind: String? = null) {
        update(network) { p0 ->
            val p = withKind(p0, kind) { it.copy(successes = it.successes + 1) }
            val now = clock()
            val s = p.configs[fingerprint] ?: ConfigStats(family = family)
            val next = s.copy(
                successes = s.successes + 1, lastSuccessAt = now, family = family,
                timeToTrafficMs = ewma(s.timeToTrafficMs, timeToTrafficMs?.coerceAtLeast(0)),
                latencyMs = ewma(s.latencyMs, latencyMs?.coerceAtLeast(0))
            )
            // A UDP config that carries verified traffic is proof UDP passes here now, except right after UDP was found
            // filtered: on Irancell Hysteria2 verified at connect and died about 150 s later, so a fresh FILTERED verdict
            // is only lifted by a success once it is older than [UDP_RETEST_AFTER_MS] (or by its expiry).
            val keepFiltered = p.udp == UdpStatus.FILTERED && now - p.udpVerdictAt in 0 until UDP_RETEST_AFTER_MS
            val udp = if (family == PathFamily.Family.UDP && !keepFiltered) UdpStatus.OPEN to now else p.udp to p.udpVerdictAt
            p.copy(configs = p.configs + (fingerprint to next), lastGood = fingerprint, lastGoodAt = now,
                typicalLatencyMs = ewma(p.typicalLatencyMs, latencyMs?.coerceAtLeast(0)),
                udp = udp.first, udpVerdictAt = udp.second)
        }
        observe(Observation("success", network, fingerprint, kind, timeToTrafficMs, latencyMs, ok = true))
    }

    /** [fingerprint] did not carry traffic at connect time (a fast failure). */
    @Synchronized
    fun recordConnectFailure(network: String, fingerprint: String, family: PathFamily.Family, kind: String? = null) {
        update(network) { p0 ->
            val p = withKind(p0, kind) { it.copy(failures = it.failures + 1) }
            val now = clock()
            val s = p.configs[fingerprint] ?: ConfigStats(family = family)
            val next = s.copy(connectFailures = s.connectFailures + 1, lastFailureAt = now, family = family)
            var updated = p.copy(configs = p.configs + (fingerprint to next), failures = (p.failures + now).takeLast(MAX_FAILURES))
            // UDP configs failing here with none working: UDP counts as filtered.
            if (family == PathFamily.Family.UDP && udpFailingHere(updated)) updated = updated.copy(udp = UdpStatus.FILTERED, udpVerdictAt = now)
            updated
        }
        observe(Observation("failure", network, fingerprint, kind, ok = false))
    }

    /**
     * [fingerprint] carried verified traffic and then died after [sessionMs] (the watchdog's failover). Penalised more
     * than a fast connect failure; a UDP config dying like this marks UDP filtered here (the Irancell Hysteria2 report:
     * verified at connect, dead about 150 s later).
     */
    @Synchronized
    fun recordMidSessionDeath(network: String, fingerprint: String, family: PathFamily.Family, sessionMs: Long?,
                              bytes: Long? = null, kind: String? = null) {
        update(network) { p0 ->
            val p = withKind(p0, kind) { it.copy(deaths = it.deaths + 1) }
            val now = clock()
            val s = p.configs[fingerprint] ?: ConfigStats(family = family)
            val next = s.copy(midSessionDeaths = s.midSessionDeaths + 1, lastDeathAt = now, family = family,
                sessionMsBeforeDeath = sessionMs?.coerceAtLeast(0))
            var updated = p.copy(configs = p.configs + (fingerprint to next), failures = (p.failures + now).takeLast(MAX_FAILURES),
                lastGood = p.lastGood.takeUnless { it == fingerprint }, lastGoodAt = if (p.lastGood == fingerprint) 0L else p.lastGoodAt,
                deaths = if (sessionMs != null && sessionMs > 0) (p.deaths + DeathSample(now, sessionMs, bytes?.takeIf { it > 0 }))
                    .takeLast(MAX_DEATH_SAMPLES) else p.deaths)
            if (family == PathFamily.Family.UDP) updated = updated.copy(udp = UdpStatus.FILTERED, udpVerdictAt = now)
            updated
        }
        observe(Observation("death", network, fingerprint, kind, sessionMs = sessionMs, bytes = bytes, ok = false))
    }

    @Synchronized
    fun recordThroughput(network: String, fingerprint: String, kbps: Long) {
        update(network) { p ->
            val s = p.configs[fingerprint] ?: return@update p
            p.copy(configs = p.configs + (fingerprint to s.copy(throughputKbps = ewma(s.throughputKbps, kbps.coerceAtLeast(0)))))
        }
        observe(Observation("throughput", network, fingerprint, kbps = kbps))
    }

    /**
     * Autopilot v2: the transfer check's 64 KB upload through [fingerprint] here went through ([ok]) or failed. A path
     * whose downloads pass while its uploads fail is the build 222 Wi-Fi failure; the score weighs it ([com.example.vpn.autopilot.AutopilotScore]).
     */
    @Synchronized
    fun recordUpload(network: String, fingerprint: String, ok: Boolean) {
        update(network) { p ->
            val s = p.configs[fingerprint] ?: return@update p
            val next = if (ok) s.copy(uploadOk = s.uploadOk + 1, lastUploadAt = clock())
                else s.copy(uploadFailed = s.uploadFailed + 1, lastUploadAt = clock())
            p.copy(configs = p.configs + (fingerprint to next))
        }
        observe(Observation("upload", network, fingerprint, ok = ok))
    }

    private fun withKind(p: Profile, kind: String?, change: (KindStats) -> KindStats): Profile {
        if (kind.isNullOrBlank()) return p
        val next = change(p.kinds[kind] ?: KindStats()).copy(lastAt = clock())
        val all = p.kinds + (kind to next)
        val bounded = if (all.size <= MAX_KINDS) all
            else all.entries.sortedByDescending { it.value.lastAt }.take(MAX_KINDS).associate { it.key to it.value }
        return p.copy(kinds = bounded)
    }

    /** Forgets every network (Settings → clear what was learned). */
    @Synchronized
    fun clear() {
        profiles.clear()
        persist()
    }

    private fun udpFailingHere(p: Profile): Boolean {
        val udp = p.configs.values.filter { it.family == PathFamily.Family.UDP }
        return udp.none { it.successes > 0 && it.lastSuccessAt >= it.lastFailureAt } &&
            udp.sumOf { it.connectFailures + it.midSessionDeaths } >= UDP_FAILURES_TO_FILTER
    }

    private fun update(network: String, change: (Profile) -> Profile) {
        if (network.isBlank()) return
        val current = profiles.remove(network) ?: Profile(network)
        val next = change(current).let { trimConfigs(it.copy(updatedAt = clock())) }
        profiles[network] = next
        while (profiles.size > MAX_NETWORKS) profiles.remove(profiles.keys.first())
        persist()
    }

    private fun trimConfigs(p: Profile): Profile {
        if (p.configs.size <= MAX_CONFIGS) return p
        val keep = p.configs.entries.sortedByDescending { it.value.lastSeenAt }.take(MAX_CONFIGS).associate { it.key to it.value }
        // The last good path is never the one evicted.
        val withLastGood = p.lastGood?.let { lg -> p.configs[lg]?.let { keep + (lg to it) } } ?: keep
        return p.copy(configs = withLastGood)
    }

    private fun persist() {
        val root = JSONObject()
        profiles.values.forEach { p -> root.put(p.key, toJson(p)) }
        runCatching { save(JSONObject().put("v", SCHEMA).put("n", root).toString()) }
    }

    companion object {
        const val SCHEMA = 1
        const val MAX_NETWORKS = 16
        const val MAX_CONFIGS = 64
        const val MAX_FAILURES = 20
        const val MAX_DEATH_SAMPLES = 24
        const val MAX_KINDS = 16
        /** A UDP-filtered verdict is re-tested after three days (or at once when a UDP config works here). */
        const val UDP_VERDICT_TTL_MS = 3L * 24 * 60 * 60 * 1000
        const val HEAVY_TTL_MS = 3L * 24 * 60 * 60 * 1000
        /** A UDP success lifts a FILTERED verdict only when the verdict is at least this old (a later re-test). */
        const val UDP_RETEST_AFTER_MS = 12L * 60 * 60 * 1000
        const val DNS_VERDICT_TTL_MS = 24L * 60 * 60 * 1000
        /** Failed UDP attempts (connect failures or mid-session deaths) with no UDP success that mark UDP filtered. */
        const val UDP_FAILURES_TO_FILTER = 2
        private const val ALPHA = 0.3

        internal fun ewma(old: Long?, sample: Long?): Long? = when {
            sample == null -> old
            old == null -> sample
            else -> (old * (1 - ALPHA) + sample * ALPHA).toLong()
        }

        private fun toJson(p: Profile): JSONObject = JSONObject()
            .put("u", p.udp.name).put("ua", p.udpVerdictAt)
            .put("d", p.dns.name).put("da", p.dnsVerdictAt)
            .put("h", p.heavy).put("ha", p.heavyAt)
            .put("g", p.lastGood ?: "").put("ga", p.lastGoodAt)
            .put("l", p.typicalLatencyMs ?: -1L)
            .put("f", JSONArray(p.failures))
            .put("t", p.updatedAt)
            .put("dl", JSONArray().apply { p.deaths.forEach { put(JSONArray().put(it.at).put(it.sessionMs).put(it.bytes ?: -1L)) } })
            .put("c", JSONObject().apply {
                p.configs.forEach { (fp, s) ->
                    put(fp, JSONObject()
                        .put("s", s.successes).put("cf", s.connectFailures).put("md", s.midSessionDeaths)
                        .put("ls", s.lastSuccessAt).put("lf", s.lastFailureAt).put("ld", s.lastDeathAt)
                        .put("ttt", s.timeToTrafficMs ?: -1L).put("lat", s.latencyMs ?: -1L)
                        .put("kb", s.throughputKbps ?: -1L).put("sd", s.sessionMsBeforeDeath ?: -1L)
                        .put("fa", s.family.name)
                        .put("uo", s.uploadOk).put("uf", s.uploadFailed).put("ua", s.lastUploadAt))
                }
            })
            .put("k", JSONObject().apply {
                p.kinds.forEach { (k, s) -> put(k, JSONArray().put(s.successes).put(s.failures).put(s.deaths).put(s.lastAt)) }
            })

        private fun optLong(o: JSONObject, k: String): Long? = o.optLong(k, -1L).takeIf { it >= 0 }

        private inline fun <reified E : Enum<E>> enumOr(name: String?, fallback: E): E =
            runCatching { enumValueOf<E>(name.orEmpty()) }.getOrDefault(fallback)

        internal fun parse(text: String?): LinkedHashMap<String, Profile> {
            val out = LinkedHashMap<String, Profile>()
            val root = runCatching { JSONObject(text ?: return out) }.getOrNull() ?: return out
            if (root.optInt("v", 0) != SCHEMA) return out
            val nets = root.optJSONObject("n") ?: return out
            nets.keys().forEach { key ->
                val o = nets.optJSONObject(key) ?: return@forEach
                val configs = LinkedHashMap<String, ConfigStats>()
                o.optJSONObject("c")?.let { c ->
                    c.keys().forEach { fp ->
                        val s = c.optJSONObject(fp) ?: return@forEach
                        configs[fp] = ConfigStats(
                            successes = s.optInt("s"), connectFailures = s.optInt("cf"), midSessionDeaths = s.optInt("md"),
                            lastSuccessAt = s.optLong("ls"), lastFailureAt = s.optLong("lf"), lastDeathAt = s.optLong("ld"),
                            timeToTrafficMs = optLong(s, "ttt"), latencyMs = optLong(s, "lat"),
                            throughputKbps = optLong(s, "kb"), sessionMsBeforeDeath = optLong(s, "sd"),
                            family = enumOr(s.optString("fa"), PathFamily.Family.TCP),
                            uploadOk = s.optInt("uo"), uploadFailed = s.optInt("uf"), lastUploadAt = s.optLong("ua"))
                    }
                }
                val failures = o.optJSONArray("f")?.let { a -> (0 until a.length()).map { a.optLong(it) } }.orEmpty()
                val deaths = o.optJSONArray("dl")?.let { a -> (0 until a.length()).mapNotNull { i ->
                    a.optJSONArray(i)?.let { d -> DeathSample(d.optLong(0), d.optLong(1), d.optLong(2, -1L).takeIf { it > 0 }) }
                } }.orEmpty()
                out[key] = Profile(
                    key = key,
                    udp = enumOr(o.optString("u"), UdpStatus.UNKNOWN), udpVerdictAt = o.optLong("ua"),
                    dns = enumOr(o.optString("d"), DnsStatus.UNKNOWN), dnsVerdictAt = o.optLong("da"),
                    heavy = o.optBoolean("h"), heavyAt = o.optLong("ha"),
                    lastGood = o.optString("g").ifBlank { null }, lastGoodAt = o.optLong("ga"),
                    typicalLatencyMs = optLong(o, "l"), failures = failures, configs = configs, updatedAt = o.optLong("t"),
                    deaths = deaths,
                    kinds = o.optJSONObject("k")?.let { k ->
                        k.keys().asSequence().mapNotNull { name ->
                            k.optJSONArray(name)?.let { a -> name to KindStats(a.optInt(0), a.optInt(1), a.optInt(2), a.optLong(3)) }
                        }.toMap()
                    }.orEmpty())
            }
            return out
        }
    }
}
