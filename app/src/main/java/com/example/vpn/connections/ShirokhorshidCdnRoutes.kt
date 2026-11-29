package com.example.vpn.connections

import com.example.vpn.cleanip.Cdn
import com.example.vpn.cleanip.CdnEdgeScanner
import com.example.vpn.cleanip.CdnRanges
import com.example.vpn.sidecar.ShirokhorshidSidecar
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Build 184: Shir o Khorshid's multi-CDN scan. Before a Shir o Khorshid start with CDN fronting on, the phone tries
 * one well-known front on each of Fastly, Akamai, CloudFront, Bunny and Cloudflare ([FRONTS]) with a TCP connect and
 * a TLS handshake that is fully verified: the phone's own trust store checks the chain and the name ([CdnEdgeScanner],
 * the same check the clean-IP scan uses). An edge whose certificate does not verify for the front's name never counts.
 *
 * For each CDN that answers, a route is built for the core: a fronted meek dial override (the fork's
 * `FrontedMeekDialOverrides`) that dials the verified edges, sends the front's name, verifies the server certificate
 * against that same name ([OVERRIDE_VERIFY]) and sends uTLS's Chrome ClientHello ([TLS_PROFILE]). Certificate checks
 * are never skipped: no route carries `SkipCertVerify`, and a route without a name to verify is not built.
 *
 * Routes are kept per network ([BuiltinMethodMemory] network key, like [com.example.vpn.sidecar.ShirokhorshidEdgeMemory])
 * for [TTL_MS] ([EMPTY_TTL_MS] when no CDN answered), so a start on a known network does not scan again; a route whose
 * edge then carried a tunnel ([promote]) goes first. The core still decides: it dials these overrides after the
 * user's own edges and before its built-in corpus.
 *
 * Out of scope on purpose: the app's own probe is a plain Android TLS handshake (no Chrome fingerprint in Kotlin), and
 * the fork's QUIC CDN protocol ignores certificate settings for every override (its own behaviour, unchanged here).
 * Pure apart from [scan] (network I/O through [CdnEdgeScanner]) and the memory calls.
 */
object ShirokhorshidCdnRoutes {
    /**
     * One CDN front: [sni] is a name every listed edge of [cdn] serves with a publicly trusted certificate. [hostOctet]:
     * edges are taken at this last octet of the CDN's ranges (Fastly serves a name only on its own address map:
     * pypi.org on the .223 addresses, measured 2026-11-29).
     */
    data class Front(val cdn: Cdn, val sni: String, val hostOctet: Int? = null)

    /** In the owner's order; the scan runs them in parallel and ranks the answers by handshake time. */
    val FRONTS: List<Front> = listOf(
        Front(Cdn.FASTLY, "pypi.org", hostOctet = 223),
        Front(Cdn.AKAMAI, "a248.e.akamai.net"),
        Front(Cdn.CLOUDFRONT, "aws.amazon.com"),
        Front(Cdn.BUNNY, "bunny.net"),
        Front(Cdn.CLOUDFLARE, "www.cloudflare.com")
    )

    /** uTLS Chrome, as the fork names it (psiphon common/protocol TLS_PROFILE_CHROME_131). */
    const val TLS_PROFILE = "Chrome-131"
    const val OVERRIDE_PREFIX = "maximus-"
    /** Candidates handshaken per CDN. */
    const val SAMPLES = 12
    /** Verified edges kept per route. */
    const val EDGES_PER_ROUTE = 4
    /** Concurrent handshakes per CDN (five CDNs run at once). */
    const val CONCURRENCY = 6
    const val HANDSHAKE_TIMEOUT_MS = 1_800
    /** The whole scan, all CDNs together; a start never waits longer for it. */
    const val SCAN_BUDGET_MS = 8_000L
    const val TTL_MS = 6 * 60 * 60_000L
    /** No CDN answered: scanned again after this, not at every start. */
    const val EMPTY_TTL_MS = 30 * 60_000L

    data class Route(
        val cdn: Cdn,
        val sni: String,
        /** Verified edges, best first. */
        val edges: List<String>,
        /** Median TCP + TLS time of the best edge. */
        val medianMs: Long,
        /** When an edge of this route carried a Shir o Khorshid tunnel on the network, or 0. */
        val carriedAt: Long = 0L
    )

    /** Whether a start with [options] uses CDN fronting, so routes help it: not Conduit-only, no personal pairing. */
    fun applies(options: ShirokhorshidSidecar.Options, chained: Boolean): Boolean =
        options.cdnFronting && options.mode != ShirokhorshidSidecar.Mode.CONDUIT && options.personalPairing.isEmpty() && !chained

    /** Addresses to handshake for [front]: spread over its CDN's ranges, at [Front.hostOctet] when it has one. Pure. */
    fun candidates(front: Front, count: Int = SAMPLES, random: Random = Random.Default): List<String> {
        val octet = front.hostOctet ?: return CdnRanges.sample(front.cdn, count, random)
        return CdnRanges.sample(front.cdn, count * 2, random)
            .mapNotNull { ip -> CdnRanges.ipv4(ip)?.let { CdnRanges.format((it and 0xffffff00L) or octet.toLong()) } }
            .filter { CdnRanges.cdnOf(it) == front.cdn }
            .distinct().take(count)
    }

    /** The route [front]'s scan found, or null when no edge completed a verified handshake. Pure. */
    fun routeOf(front: Front, edges: List<CdnEdgeScanner.Edge>): Route? {
        val ranked = CdnEdgeScanner.rank(edges).filter { it.cdn == front.cdn && CdnRanges.cdnOf(it.ip) == front.cdn }
        val best = ranked.firstOrNull() ?: return null
        val kept = CdnRanges.diverse(ranked.map { it.ip }).take(EDGES_PER_ROUTE)
        return Route(front.cdn, front.sni, kept, best.medianMs ?: return null)
    }

    /** Routes that carried a tunnel here first (newest first), then by handshake time. Pure. */
    fun rank(routes: List<Route>): List<Route> = routes.distinctBy { it.cdn }
        .sortedWith(compareByDescending<Route> { it.carriedAt }.thenBy { it.medianMs })

    /**
     * One verified handshake scan of every front not in [skip] (a Cloudflare that this network proxies by name cannot
     * help). [preferred]: edges remembered per CDN, tried first. Cancellation propagates (the caller bounds it with
     * [SCAN_BUDGET_MS]); a failed handshake is just a missing edge.
     */
    suspend fun scan(
        scanner: CdnEdgeScanner = CdnEdgeScanner(concurrency = CONCURRENCY, timeoutMs = HANDSHAKE_TIMEOUT_MS),
        skip: Set<Cdn> = emptySet(),
        preferred: Map<Cdn, List<String>> = emptyMap(),
        random: Random = Random.Default
    ): List<Route> = coroutineScope {
        FRONTS.filter { it.cdn !in skip }.map { front ->
            async {
                val list = (preferred[front.cdn].orEmpty() + candidates(front, SAMPLES, random)).distinct()
                routeOf(front, scanner.scan(front.cdn, front.sni, 443, preferred = list, samples = 0, tries = 1,
                    enough = EDGES_PER_ROUTE))
            }
        }.awaitAll().filterNotNull().let(::rank)
    }

    /** The certificate names a route's override verifies: always the front's own name, never empty. Pure. */
    fun overrideVerify(route: Route): List<String> = listOf(route.sni)

    /**
     * The core's `FrontedMeekDialOverrides` for [routes] (psiphon common/parameters FrontedMeekDialOverride). Every
     * CDN-fronted server entry matches (as the fork's own built-in scan does); routes without edges or a name are left
     * out. No `SkipCertVerify`, ever. Pure.
     */
    fun overrides(routes: List<Route>): JSONArray = JSONArray(rank(routes).mapNotNull { r ->
        val edges = r.edges.filter { ShirokhorshidSidecar.validEdge(it) && !it.contains('/') }.distinct()
        if (edges.isEmpty() || r.sni.isBlank()) return@mapNotNull null
        JSONObject()
            .put("OverrideID", OVERRIDE_PREFIX + r.cdn.name.lowercase())
            .put("MatchDialAddressRegexes", JSONArray(listOf(".*")))
            .put("DialAddresses", JSONArray(edges))
            .put("SNIServerName", r.sni)
            .put(OVERRIDE_VERIFY, JSONArray(overrideVerify(r)))
            .put("ALPNProtocols", JSONArray(listOf("http/1.1")))
            .put("TLSProfile", TLS_PROFILE)
    })

    const val OVERRIDE_VERIFY = "VerifyServerNames"

    /** "Fastly 41 ms (3 edges), Akamai 88 ms (4 edges)" for logs. Pure. */
    fun describe(routes: List<Route>): String =
        if (routes.isEmpty()) "no CDN answered a verified handshake"
        else rank(routes).joinToString(", ") { "${it.cdn.label} ${it.medianMs} ms (${it.edges.size} edge${if (it.edges.size == 1) "" else "s"})" }

    // --- Per-network memory -------------------------------------------------------------------------------------

    /** What the last scan on a network found and when. */
    data class Scan(val routes: List<Route>, val at: Long)

    private fun key(network: String) = "$PREFIX$network"
    const val PREFIX = "sokRoutes#"

    /** "{at, r:[{c, s, e, m, w}]}". Pure. */
    internal fun encode(scan: Scan): String = JSONObject().put("at", scan.at).put("r", JSONArray(scan.routes.map { r ->
        JSONObject().put("c", r.cdn.name).put("s", r.sni).put("e", JSONArray(r.edges)).put("m", r.medianMs)
            .apply { if (r.carriedAt > 0) put("w", r.carriedAt) }
    })).toString()

    /** Null for anything malformed. A route whose front changed since it was saved is dropped. Pure. */
    internal fun decode(value: String?): Scan? {
        val o = runCatching { JSONObject(value ?: return null) }.getOrNull() ?: return null
        val at = o.optLong("at", -1L).takeIf { it > 0 } ?: return null
        val list = o.optJSONArray("r") ?: return null
        val routes = (0 until list.length()).mapNotNull { i ->
            val r = list.optJSONObject(i) ?: return@mapNotNull null
            val cdn = Cdn.entries.firstOrNull { it.name == r.optString("c") } ?: return@mapNotNull null
            val front = FRONTS.firstOrNull { it.cdn == cdn && it.sni == r.optString("s") } ?: return@mapNotNull null
            val e = r.optJSONArray("e") ?: return@mapNotNull null
            val edges = (0 until e.length()).map { e.optString(it) }
                .filter { ShirokhorshidSidecar.validEdge(it) && !it.contains('/') && CdnRanges.cdnOf(it) == cdn }
                .distinct().take(EDGES_PER_ROUTE)
            if (edges.isEmpty()) null else Route(cdn, front.sni, edges, r.optLong("m").coerceAtLeast(1), r.optLong("w"))
        }
        return Scan(routes, at)
    }

    /** The last scan on [network], while it is fresh. */
    fun fresh(network: String?, now: Long = System.currentTimeMillis()): Scan? {
        if (network.isNullOrBlank()) return null
        val scan = runCatching { decode(BuiltinMethodMemory.read(key(network))) }.getOrNull() ?: return null
        val ttl = if (scan.routes.isEmpty()) EMPTY_TTL_MS else TTL_MS
        return scan.takeIf { now - it.at in 0 until ttl }
    }

    /** A start on [network] scans first: nothing fresh is remembered there. */
    fun needsScan(network: String?, now: Long = System.currentTimeMillis()): Boolean =
        !network.isNullOrBlank() && fresh(network, now) == null

    /** The routes a start on [network] gets, best first; empty when none are fresh. */
    fun routes(network: String?, now: Long = System.currentTimeMillis()): List<Route> = fresh(network, now)?.routes?.let(::rank).orEmpty()

    /** Edges of the last scan per CDN (also stale ones), tried first by the next scan. */
    fun rememberedEdges(network: String?): Map<Cdn, List<String>> {
        if (network.isNullOrBlank()) return emptyMap()
        return runCatching { decode(BuiltinMethodMemory.read(key(network))) }.getOrNull()?.routes
            ?.associate { it.cdn to it.edges }.orEmpty()
    }

    /** Keeps [routes] as [network]'s scan result; a route that carried a tunnel before keeps that mark. */
    fun record(network: String?, routes: List<Route>, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank()) return
        runCatching {
            val before = decode(BuiltinMethodMemory.read(key(network)))?.routes.orEmpty().associateBy { it.cdn }
            val kept = routes.map { r -> before[r.cdn]?.carriedAt?.takeIf { it > 0 }?.let { r.copy(carriedAt = it) } ?: r }
            BuiltinMethodMemory.write(key(network), encode(Scan(rank(kept), now)))
        }
    }

    /** The core's scan reported a tunnel through [ip] on [network]: the route holding it goes first there. */
    fun promote(network: String?, ip: String, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank()) return
        runCatching {
            val scan = decode(BuiltinMethodMemory.read(key(network))) ?: return
            if (scan.routes.none { ip in it.edges }) return
            val routes = scan.routes.map { if (ip in it.edges) it.copy(carriedAt = now) else it }
            BuiltinMethodMemory.write(key(network), encode(Scan(rank(routes), scan.at)))
        }
    }
}
