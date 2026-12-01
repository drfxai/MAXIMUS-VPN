package com.drfxai.maximus.core.lab

import com.drfxai.maximus.core.link.ConfigDraft
import com.drfxai.maximus.core.link.Node
import com.example.vpn.lab.ServiceCheck
import com.example.vpn.shadowlink.CaptivePortalProbe
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Android LAB (app/.../ui/lab, vpn/lab) for Windows: what it learns about each network (anonymous, salted key),
 * the experiments it ran, the discoveries those runs support, and the configs verified on this network. Every result
 * comes from a real request made on this PC; nothing is uploaded.
 */
@Serializable
data class NetworkSeen(val key: String, val label: String, val firstSeen: Long, val lastSeen: Long, val visits: Int = 1,
                       val successes: Int = 0, val failures: Int = 0) {
    /** 0..100 from the connection results seen here; null before any. */
    val health: Int? get() = (successes + failures).takeIf { it > 0 }?.let { successes * 100 / it }
}

@Serializable enum class ExperimentKind { PROTOCOLS, SHADOWLINK, LIVE, REVIVE, SERVICES, FRONTING, CHAIN }
@Serializable enum class ExperimentState { RUNNING, PASSED, FAILED, CANCELLED }

@Serializable
data class LabExperiment(val id: String, val kind: ExperimentKind, val network: String, val title: String, val state: ExperimentState,
                         val detail: String, val at: Long)

@Serializable enum class DiscoveryKind { TRANSPORT_WORKS, TRANSPORT_BLOCKED, DNS_TAMPERED, CAPTIVE_PORTAL, SERVICE_BLOCKED, CONFIG_REVIVED, FRONTING_WORKS }

@Serializable
data class LabDiscovery(val kind: DiscoveryKind, val network: String, val subject: String, val evidence: String, val at: Long)

@Serializable enum class PromotionState { CANDIDATE, VERIFIED, RETIRED }

@Serializable
data class VerifiedProfile(val nodeId: String, val name: String, val network: String, val passes: Int, val fails: Int, val lastMs: Long?,
                           val at: Long, val disabled: Boolean = false, val state: PromotionState = PromotionState.CANDIDATE)

@Serializable
data class LabBook(
    val networks: List<NetworkSeen> = emptyList(),
    val experiments: List<LabExperiment> = emptyList(),
    val discoveries: List<LabDiscovery> = emptyList(),
    val verified: List<VerifiedProfile> = emptyList(),
    val lastShadowLink: ShadowLinkReport? = null,
    val lastServices: ServiceReport? = null,
)

@Serializable
data class ServiceRow(val id: String, val title: String, val verdict: String, val detail: String, val ms: Long?)

@Serializable
data class ServiceReport(val rows: List<ServiceRow>, val exitIp: String?, val exitCountry: String?, val throughVpn: Boolean, val at: Long) {
    companion object {
        fun of(r: ServiceCheck.Report) = ServiceReport(r.results.map { ServiceRow(it.service.id, it.service.title, it.verdict.name, it.detail, it.ms) },
            r.exit?.ip, r.exit?.country, r.throughVpn, r.at)
    }
}

/** ShadowLink's one-line read on how reachable the open internet is (Android Egress). */
@Serializable enum class Egress { OPEN, FILTERED, TUNNEL_ONLY, BLOCKED, UNKNOWN }
@Serializable enum class Transport { UDP, TCP_TLS, TCP_PLAIN }

@Serializable data class TransportHint(val transport: Transport, val reason: String)

@Serializable
data class ShadowLinkReport(
    val networkKey: String, val networkLabel: String, val egress: Egress, val captivePortal: String, val dnsHonest: Boolean?,
    val udpOpen: Boolean?, val tlsOpen: Boolean?, val blockedServices: List<String>, val workingServices: List<String>,
    val exitCountry: String?, val recommended: List<TransportHint>, val priorWorking: List<String>, val confidence: Double, val at: Long,
)

object ShadowLink {
    /** What one discovery pass measured on the physical network (VPN off), each null when not measured. */
    data class Signals(val portal: CaptivePortalProbe.Portal, val dnsHonest: Boolean?, val udpOpen: Boolean?, val tlsOpen: Boolean?,
                       val services: ServiceCheck.Report?)

    /** Fuses the signals into an egress verdict, a transport order and a confidence (pure; the Android ShadowLink rules). */
    fun fuse(networkKey: String, label: String, s: Signals, prior: List<String>, now: Long = System.currentTimeMillis()): ShadowLinkReport {
        val works = s.services?.results?.filter { it.verdict == ServiceCheck.Verdict.WORKS }?.map { it.service.title }.orEmpty()
        val blocked = s.services?.results?.filter { it.verdict == ServiceCheck.Verdict.FILTERED || it.verdict == ServiceCheck.Verdict.NO_CONNECTION ||
            it.verdict == ServiceCheck.Verdict.REGION_BLOCKED || it.verdict == ServiceCheck.Verdict.REFUSED }?.map { it.service.title }.orEmpty()
        val egress = when {
            s.portal == CaptivePortalProbe.Portal.CAPTIVE -> Egress.BLOCKED
            s.tlsOpen == false && s.udpOpen == false -> Egress.BLOCKED
            s.services != null && works.isEmpty() && s.tlsOpen == true -> Egress.TUNNEL_ONLY
            blocked.isEmpty() && works.isNotEmpty() && s.dnsHonest != false -> Egress.OPEN
            works.isNotEmpty() || s.tlsOpen == true -> Egress.FILTERED
            else -> Egress.UNKNOWN
        }
        val hints = buildList {
            // What worked here before leads; then the physical capability: TLS over TCP first when DNS is tampered.
            if (s.tlsOpen == true) add(TransportHint(Transport.TCP_TLS, if (s.dnsHonest == false) "DNS is tampered; TLS to an IP or CDN edge still opens" else "TLS over TCP opens to international hosts"))
            if (s.udpOpen == true) add(TransportHint(Transport.UDP, "UDP answers: QUIC transports (Hysteria2, TUIC, WireGuard) may pass"))
            else if (s.udpOpen == false) add(TransportHint(Transport.UDP, "UDP is filtered here; QUIC transports are tried last"))
            if (s.tlsOpen != true) add(TransportHint(Transport.TCP_PLAIN, "TLS did not open; plain transports through a CDN are the fallback"))
        }.sortedBy { h -> if (prior.any { it.equals(h.transport.name, true) }) 0 else 1 }
        val measured = listOf(s.dnsHonest, s.udpOpen, s.tlsOpen).count { it != null } + (if (s.services != null) 1 else 0) +
            (if (s.portal != CaptivePortalProbe.Portal.UNKNOWN) 1 else 0)
        return ShadowLinkReport(networkKey, label, egress, s.portal.name, s.dnsHonest, s.udpOpen, s.tlsOpen, blocked, works,
            s.services?.exit?.country, hints, prior, (measured / 5.0).coerceIn(0.0, 1.0), now)
    }

    /** The transport a protocol family rides on (the same mapping [plan] orders by). */
    fun transportOf(f: LabFamily): Transport = when (f) {
        LabFamily.HYSTERIA2, LabFamily.WIREGUARD -> Transport.UDP
        LabFamily.WEBSOCKET, LabFamily.HTTPUPGRADE, LabFamily.OTHER -> Transport.TCP_PLAIN
        else -> Transport.TCP_TLS
    }

    /**
     * The transports that worked on [network] before, from the Protocols test's TRANSPORT_WORKS discoveries (their
     * subject is the family's display name). Unknown subjects are ignored rather than guessed as TLS.
     */
    fun priorTransports(discoveries: List<LabDiscovery>, network: String): List<String> = discoveries
        .filter { it.network == network && it.kind == DiscoveryKind.TRANSPORT_WORKS }
        .mapNotNull { d -> LabFamily.entries.firstOrNull { it.displayName == d.subject }?.let { transportOf(it).name } }
        .distinct()

    /** Saved configs ordered for this network: families of the recommended transports first, then recent latency. */
    fun plan(nodes: List<Node>, report: ShadowLinkReport?): List<Node> {
        val order = report?.recommended?.map { it.transport }.orEmpty()
        fun transportOf(n: Node): Transport = transportOf(LabFamily.of(n))
        return nodes.sortedWith(compareBy<Node> { order.indexOf(transportOf(it)).let { i -> if (i < 0) 99 else i } }
            .thenBy { if (it.lastTestOk == true) 0 else 1 }.thenBy { it.lastLatencyMs ?: Long.MAX_VALUE })
    }
}

/**
 * Revive configs (Android ConfigRevival on Windows): a config that stopped working on this network gets real-request
 * tests of a few repaired copies (another TLS fingerprint, ALPN, SNI from the host header, the CDN HTTPS ports, a clean
 * edge address), and the first that works is saved as a new config. The original is never changed.
 */
object ConfigRevival {
    data class Variant(val label: String, val draft: ConfigDraft)

    val CDN_PORTS = listOf("443", "2053", "2083", "2087", "2096", "8443")

    fun variants(d: ConfigDraft, cleanIps: List<String> = emptyList(), max: Int = 10): List<Variant> {
        val out = mutableListOf<Variant>()
        fun add(label: String, v: ConfigDraft) { if (v != d && out.none { it.draft == v }) out += Variant(label, v) }
        val tls = d.security == "tls" || d.security == "reality"
        // A dead Cloudflare config most often only needs a clean edge address (Android "Brings dead Cloudflare configs back"), so those come first.
        if (d.security == "tls" && d.network in setOf("ws", "grpc", "httpupgrade", "xhttp")) {
            val name = d.sni.ifBlank { d.host }.ifBlank { d.address }
            cleanIps.take(3).forEach { ip -> add("clean edge $ip", d.copy(address = ip, sni = d.sni.ifBlank { name }, host = d.host.ifBlank { name })) }
        }
        if (tls) {
            listOf("chrome", "firefox", "safari", "edge", "randomized").filter { it != d.fingerprint }.forEach { add("fingerprint $it", d.copy(fingerprint = it)) }
        }
        if (d.security == "tls") {
            listOf("http/1.1", "h2", "h2,http/1.1").filter { it != d.alpn }.forEach { add("ALPN $it", d.copy(alpn = it)) }
            if (d.host.isNotBlank() && d.sni != d.host) add("SNI from host", d.copy(sni = d.host))
            if (d.network in setOf("ws", "grpc", "httpupgrade", "xhttp")) {
                CDN_PORTS.filter { it != d.port }.take(3).forEach { add("port $it", d.copy(port = it)) }
            }
        }
        if (d.flow.isNotBlank() && d.network == "tcp") add("no flow", d.copy(flow = ""))
        return out.take(max)
    }

    const val REVIVED_SUFFIX = " · revived"

    /** The saved name of a revived copy: one suffix, never "· revived · revived". */
    fun revivedName(name: String): String = name.removeSuffix(REVIVED_SUFFIX).take(100) + REVIVED_SUFFIX

    /**
     * A saved copy of [original] that an earlier revival already produced (its link is one of [variantLinks]) and that
     * has not failed since, or null. Revival skips such a config, so each run (and Auto LAB on every network change)
     * does not save another copy of the same config.
     */
    fun alreadyRevived(original: Node, variantLinks: Set<String>, saved: List<Node>): Node? =
        saved.firstOrNull { it.id != original.id && it.link != null && it.link in variantLinks && it.lastTestOk != false }

    /** Domain fronting (Android LAB Domain Fronting): the same TLS/CDN config dialled at [edgeIp], SNI/host kept. */
    fun fronted(d: ConfigDraft, edgeIp: String, sni: String?, port: String?): ConfigDraft? {
        if (d.security != "tls" || d.network !in setOf("ws", "grpc", "httpupgrade", "xhttp", "http")) return null
        val name = d.sni.ifBlank { d.host }.ifBlank { d.address }
        return d.copy(address = edgeIp.trim(), sni = sni?.trim()?.ifBlank { null } ?: name, host = d.host.ifBlank { name },
            port = port?.trim()?.ifBlank { null } ?: d.port, name = (d.name.ifBlank { name }) + " · fronted")
    }
}

/** LAB Research: release notes from allowlisted repositories (sing-box is the engine the Windows app runs). */
object LabResearch {
    val ALLOWED = setOf("SagerNet/sing-box")
    data class Item(val id: String, val title: String, val url: String, val at: String, val prerelease: Boolean)

    fun parse(body: String): List<Item> = runCatching {
        Json.parseToJsonElement(body).jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            if (o["draft"]?.jsonPrimitive?.content == "true") return@mapNotNull null
            Item(o["tag_name"]?.jsonPrimitive?.content ?: return@mapNotNull null, o["name"]?.jsonPrimitive?.content.orEmpty().ifBlank { o["tag_name"]!!.jsonPrimitive.content },
                o["html_url"]?.jsonPrimitive?.content.orEmpty(), o["published_at"]?.jsonPrimitive?.content.orEmpty().take(10),
                o["prerelease"]?.jsonPrimitive?.content == "true")
        }.take(5)
    }.getOrDefault(emptyList())
}

/** Updates to a [LabBook] (pure, size-capped). */
object LabBooks {
    const val MAX_EXPERIMENTS = 60
    const val MAX_DISCOVERIES = 60

    /** A sighting within this long of the last one on the same network is the same visit. */
    const val VISIT_GAP_MS = 30 * 60 * 1000L

    /**
     * Marks [key] as seen. A visit is a return to the network (another network was the latest, or [VISIT_GAP_MS] has
     * passed), not every experiment or every time the LAB screen opens.
     */
    fun seen(b: LabBook, key: String, label: String, now: Long): LabBook {
        val cur = b.networks.firstOrNull { it.key == key }
        val latest = b.networks.maxByOrNull { it.lastSeen }
        val newVisit = cur != null && (latest?.key != key || now - cur.lastSeen >= VISIT_GAP_MS)
        val n = cur?.copy(lastSeen = now, visits = cur.visits + if (newVisit) 1 else 0, label = label) ?: NetworkSeen(key, label, now, now)
        return b.copy(networks = (listOf(n) + b.networks.filter { it.key != key }).take(20))
    }

    fun result(b: LabBook, key: String, ok: Boolean): LabBook = b.copy(networks = b.networks.map {
        if (it.key == key) it.copy(successes = it.successes + if (ok) 1 else 0, failures = it.failures + if (ok) 0 else 1) else it })

    fun experiment(b: LabBook, e: LabExperiment): LabBook = b.copy(experiments = (listOf(e) + b.experiments.filter { it.id != e.id }).take(MAX_EXPERIMENTS))

    fun discover(b: LabBook, d: LabDiscovery): LabBook =
        b.copy(discoveries = (listOf(d) + b.discoveries.filter { !(it.kind == d.kind && it.network == d.network && it.subject == d.subject) }).take(MAX_DISCOVERIES))

    /** A config passing twice on this network (and passing more than failing) becomes VERIFIED here. */
    fun verify(b: LabBook, node: Node, network: String, ok: Boolean, ms: Long?, now: Long): LabBook {
        val cur = b.verified.firstOrNull { it.nodeId == node.id && it.network == network }
        val p = (cur ?: VerifiedProfile(node.id, node.name, network, 0, 0, null, now)).let {
            val passes = it.passes + if (ok) 1 else 0
            val fails = it.fails + if (ok) 0 else 1
            it.copy(name = node.name, passes = passes, fails = fails, lastMs = if (ok) ms else it.lastMs, at = now,
                state = if (it.state == PromotionState.RETIRED) PromotionState.RETIRED else if (passes >= 2 && passes > fails) PromotionState.VERIFIED else PromotionState.CANDIDATE)
        }
        return b.copy(verified = (listOf(p) + b.verified.filter { !(it.nodeId == node.id && it.network == network) }).take(100))
    }

    fun retire(b: LabBook, nodeId: String, network: String) = b.copy(verified = b.verified.map { if (it.nodeId == nodeId && it.network == network) it.copy(state = PromotionState.RETIRED) else it })
    fun disable(b: LabBook, nodeId: String, network: String, off: Boolean) = b.copy(verified = b.verified.map { if (it.nodeId == nodeId && it.network == network) it.copy(disabled = off) else it })
}
