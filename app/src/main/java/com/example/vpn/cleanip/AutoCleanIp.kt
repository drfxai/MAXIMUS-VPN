package com.example.vpn.cleanip

import com.example.data.model.VlessProfile
import com.example.vpn.smart.RouteRecipe
import org.json.JSONArray
import org.json.JSONObject

/**
 * Clean-IP scanner v2: automatic mode (Settings → Anti-censorship → "Automatic clean IP for configs", on by default).
 *
 * In the background upkeep run (CLEAN_IP_SCAN: on a network change, after a failed connect, daily, and from Run now;
 * sized by [CleanScanBudget] for battery, metered data and a tunnel beside it), each CDN-fronted config the user is
 * likely to connect with ([targets]) gets one real request at its own address and one through each of the best clean
 * edges found for it (address swapped; SNI, Host, path and credentials unchanged). When the config's own address
 * failed, is slow, or a clean edge is clearly faster ([choose]), the winner becomes a **per-network override**:
 *
 * - it is written as a remembered route ([recipe]) for this network, which Smart Connect's stage A replays on the
 *   next connect and only uses after it carries a fresh real request; a failure there (or a live stall) counts
 *   against it and the connect goes on with the config's own address, so the original stays the fallback;
 * - the saved config (and its subscription) is never edited; [CleanIpOverrides] keeps what the UI shows ("IP
 *   optimized") and what Reset removes;
 * - an override expires after [TTL_MS] (clean addresses leak and get filtered) and is dropped when the config's own
 *   address is good again.
 *
 * Everything here is pure except [CleanIpOverrides]'s persistence callbacks.
 */
object AutoCleanIp {
    /** The config's own address is "slow" at or above this real-request time. */
    const val SLOW_MS = 1_500L
    /** A clean edge replaces a working address only when at least this much faster… */
    const val MIN_GAIN_MS = 150L
    /** …and at most this share of its time. */
    const val MIN_GAIN_RATIO = 0.8
    /** How long an override lives on one network. */
    const val TTL_MS = 12 * 60 * 60_000L
    /** Configs optimized per run at most (each takes one remembered-route slot on the network). */
    const val MAX_CONFIGS = 3
    /** The remembered route's kind, for logs. */
    const val KIND = "CLEAN_IP"

    enum class Reason { ORIGINAL_FAILED, ORIGINAL_SLOW, FASTER }

    data class Choice(val ip: String, val ms: Long, val originalMs: Long?, val reason: Reason)

    /** Whether the config's own address needs help here: no real request went through, or it was slow. */
    fun needs(originalMs: Long?): Boolean = originalMs == null || originalMs >= SLOW_MS

    /**
     * The edge to use instead of the config's own address, or null to keep it. [originalMs]: the real request at the
     * config's own address (null: it failed). [verified]: each edge → its real request time (null: failed).
     * [originalAddress] is never chosen as its own replacement.
     */
    fun choose(originalMs: Long?, verified: Map<String, Long?>, originalAddress: String = ""): Choice? {
        val own = originalAddress.trim().removePrefix("[").removeSuffix("]")
        val best = verified.entries
            .filter { (ip, ms) -> ms != null && ms > 0 && ip.trim() != own && CdnRanges.isIp(ip.trim()) }
            .minWithOrNull(compareBy<Map.Entry<String, Long?>>({ it.value!! }, { it.key })) ?: return null
        val ip = best.key.trim()
        val ms = best.value!!
        return when {
            originalMs == null -> Choice(ip, ms, null, Reason.ORIGINAL_FAILED)
            originalMs >= SLOW_MS && ms < originalMs -> Choice(ip, ms, originalMs, Reason.ORIGINAL_SLOW)
            ms <= originalMs * MIN_GAIN_RATIO && originalMs - ms >= MIN_GAIN_MS -> Choice(ip, ms, originalMs, Reason.FASTER)
            else -> null
        }
    }

    /**
     * The configs worth optimizing, at most [limit]: CDN-fronted over verified TLS ([CdnEdgeScanner.fronted]), not a
     * clean-IP copy ([isCopy]); the selected one first, then favourites, then the rest in list order.
     */
    fun targets(profiles: List<VlessProfile>, selectedId: String?, limit: Int = MAX_CONFIGS,
                isCopy: (VlessProfile) -> Boolean = { false }): List<VlessProfile> {
        val ok = profiles.filter { runCatching { CdnEdgeScanner.fronted(it) }.getOrDefault(false) && !isCopy(it) }
        val ordered = ok.filter { it.id == selectedId } + ok.filter { it.id != selectedId && it.isFavorite } +
            ok.filter { it.id != selectedId && !it.isFavorite }
        return ordered.distinctBy { it.id }.take(limit.coerceAtLeast(0))
    }

    /**
     * [profile] dialled at [ip] with its TLS identity kept: the SNI stays the config's TLS name and WebSocket-style
     * transports keep their Host, also when the config's own address is a literal IP (a "clean IP" config).
     */
    fun pin(profile: VlessProfile, ip: String): VlessProfile {
        // What the core would have sent with the config's own address: its domain when the SNI or Host is blank.
        val domain = profile.address.trim().takeUnless { CdnRanges.isIp(it) || it.contains(':') }.orEmpty()
        val name = domain.ifBlank { CdnEdgeScanner.tlsName(profile).orEmpty() }
        val usesHost = profile.transport.lowercase() in setOf("ws", "xhttp", "httpupgrade", "splithttp", "h2", "http")
        return profile.copy(
            address = ip.trim().removePrefix("[").removeSuffix("]"),
            canonicalFingerprint = profile.effectiveFingerprint,
            sni = profile.sni.ifBlank { name },
            host = if (usesHost) profile.host.ifBlank { name } else profile.host
        )
    }

    /** The remembered route that makes the next connect on [network] try [ip] first. */
    fun recipe(network: String, profile: VlessProfile, ip: String, ms: Long, now: Long): RouteRecipe = RouteRecipe(
        network = network, profileId = profile.id, profileFingerprint = profile.effectiveFingerprint,
        endpoint = ip.trim().removePrefix("[").removeSuffix("]"), kind = KIND, latencyMs = ms.coerceAtLeast(1),
        verifiedAt = now, expiresAt = now + TTL_MS
    )

    /** The remembered route's id for an override (as [RouteRecipe.id] computes it). */
    fun routeId(profileId: String, ip: String): String = listOf(profileId, "", "", ip).joinToString("|")

    /**
     * Overrides still in force: their remembered route is still there (a route that failed twice in a row, or
     * expired, was dropped by the route book, and with it the "IP optimized" badge).
     */
    fun active(overrides: List<CleanIpOverrides.Override>, routes: List<RouteRecipe>): List<CleanIpOverrides.Override> {
        val live = routes.filter { it.endpoint != null }.map { it.profileId to it.endpoint }.toSet()
        return overrides.filter { (it.profileId to it.ip) in live }
    }

    /** One log line for a decision: counts and times only, no address. */
    fun describe(c: Choice): String = when (c.reason) {
        Reason.ORIGINAL_FAILED -> "own address carried nothing; clean edge ${c.ms} ms"
        Reason.ORIGINAL_SLOW -> "own address slow (${c.originalMs} ms); clean edge ${c.ms} ms"
        Reason.FASTER -> "clean edge ${c.ms} ms vs own address ${c.originalMs} ms"
    }
}

/**
 * The per-network clean-IP overrides the automatic mode made: which config uses which edge on which network, and
 * why. Never edits a config. Bounded ([maxEntries]), expiring ([AutoCleanIp.TTL_MS]); a changed config (another
 * fingerprint) makes its override stale.
 */
class CleanIpOverrides(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    val ttlMs: Long = AutoCleanIp.TTL_MS,
    val maxEntries: Int = 64
) {
    data class Override(
        val network: String,
        val profileId: String,
        val fingerprint: String,
        val ip: String,
        val ms: Long,
        val originalMs: Long?,
        val reason: String,
        val at: Long
    )

    private var entries: MutableList<Override>? = null

    @Synchronized
    fun get(network: String, profileId: String, fingerprint: String? = null): Override? =
        fresh().firstOrNull { it.network == network && it.profileId == profileId && (fingerprint == null || it.fingerprint == fingerprint) }

    @Synchronized
    fun forNetwork(network: String): List<Override> = fresh().filter { it.network == network }

    @Synchronized
    fun put(o: Override) {
        val list = all()
        list.removeAll { it.network == o.network && it.profileId == o.profileId }
        list += o
        persist()
    }

    /** Removes [profileId]'s override on [network]; returns it, or null when there was none. */
    @Synchronized
    fun remove(network: String, profileId: String): Override? {
        val list = all()
        val old = list.firstOrNull { it.network == network && it.profileId == profileId } ?: return null
        list.remove(old)
        persist()
        return old
    }

    /** Removes every override on [network] (null: on every network); returns what was removed. */
    @Synchronized
    fun clear(network: String? = null): List<Override> {
        val list = all()
        val gone = list.filter { network == null || it.network == network }
        list.removeAll(gone.toSet())
        persist()
        return gone
    }

    private fun fresh(): List<Override> { val now = clock(); return all().filter { now - it.at in 0 until ttlMs } }

    private fun all(): MutableList<Override> {
        entries?.let { return it }
        val list = mutableListOf<Override>()
        runCatching {
            val a = JSONObject(load() ?: "{}").optJSONArray("o") ?: JSONArray()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                list += Override(
                    network = o.getString("n"), profileId = o.getString("p"), fingerprint = o.optString("fp"),
                    ip = o.getString("ip"), ms = o.optLong("ms"),
                    originalMs = if (o.has("om")) o.getLong("om") else null,
                    reason = o.optString("why"), at = o.getLong("at")
                )
            }
        }
        entries = list
        return list
    }

    private fun persist() {
        val now = clock()
        val list = all()
        list.removeAll { now - it.at !in 0 until ttlMs }
        while (list.size > maxEntries) list.remove(list.minByOrNull { it.at }!!)
        val a = JSONArray()
        list.forEach { o ->
            a.put(JSONObject().put("n", o.network).put("p", o.profileId).put("fp", o.fingerprint).put("ip", o.ip)
                .put("ms", o.ms).put("why", o.reason).put("at", o.at).apply { o.originalMs?.let { put("om", it) } })
        }
        runCatching { save(JSONObject().put("v", 1).put("o", a).toString()) }
    }
}
