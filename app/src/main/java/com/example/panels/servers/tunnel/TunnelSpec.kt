package com.example.panels.servers.tunnel

import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The ways the Iran server reaches the server abroad. Every one is an existing, audited protocol;
 * Maximus Tunnel only installs, rotates and switches between them.
 */
enum class TunnelTransport(val id: String, val title: String, val detail: String, val udp: Boolean) {
    REALITY("reality", "REALITY", "TCP · VLESS Vision, looks like a visit to a big website", false),
    XHTTP("xhttp", "XHTTP", "TCP · HTTP requests over REALITY, survives stricter filters", false),
    /**
     * REALITY without Vision, with Xray's multiplexer: a few warm connections to the server abroad
     * carry every request, so a new connection skips the TCP and TLS handshakes across the border
     * (the connection pool and mux of Backhaul's tcpmux and frp's tcpMux, done with Xray's own mux).
     */
    MUX("mux", "REALITY Mux", "TCP · a few warm REALITY links carry every connection, fastest to open pages", false),
    HYSTERIA2("hy2", "Hysteria2", "UDP · QUIC with Salamander, fastest on lossy links", true),
    /** The server abroad connects to the Iran server's phone port and the Iran server sends traffic back through it. */
    REVERSE("rv", "Reverse", "TCP · the server abroad connects to Iran, no open port abroad", false);

    /** Xray outbound tags on the Iran server start with this; the balancer selects by the prefix. */
    val tagPrefix: String get() = "t-$id"

    companion object {
        fun byId(id: String): TunnelTransport? = entries.firstOrNull { it.id == id }
        /** The transports whose port moves with rotation (Hysteria2 keeps one UDP port, Reverse uses the phone's port). */
        val ROTATING = listOf(REALITY, XHTTP, MUX)
        /** The transports where the Iran server connects to the server abroad. */
        val FORWARD = listOf(REALITY, XHTTP, MUX, HYSTERIA2)

        /**
         * The ways to use, from what the check found: every way that can work, so the balancer has
         * the most paths to pick from. null means that direction could not be tested; it counts as open.
         */
        fun recommended(iranReachesAbroad: Boolean?, abroadReachesIran: Boolean?): Set<TunnelTransport> {
            val forward = iranReachesAbroad != false
            val reverse = abroadReachesIran != false
            return buildSet {
                if (forward) addAll(FORWARD)
                if (reverse) add(REVERSE)
            }.ifEmpty { entries.toSet() }
        }
    }
}

/**
 * Everything both servers of one Maximus Tunnel need. The phone connects to the Iran server
 * ("entry"); the Iran server forwards to the server abroad ("exit") over [transports] and Xray
 * picks the fastest working one. It is stored in the tunnel tool's settings on both servers.
 */
data class TunnelSpec(
    val iranId: String,
    val abroadId: String,
    val transports: Set<TunnelTransport>,
    /** Ports of the rotating transports change every this many hours; 0 keeps them fixed. */
    val rotationHours: Int,
    /** Shared secret both servers derive the rotating ports from. */
    val seed: String,
    /** Ports the derivation never picks (anything either server already used when it was set up). */
    val avoidPorts: Set<Int>,
    /** Fixed ports of the rotating transports, used when [rotationHours] is 0. */
    val fixedPorts: Map<TunnelTransport, Int>,
    // Phone -> Iran server
    val entryPort: Int,
    val entryUuid: String,
    val entrySni: String,
    val entryPublicKey: String = "",
    val entryShortId: String,
    // Iran server -> server abroad
    val linkUuid: String,
    val exitSni: String,
    val exitPublicKey: String = "",
    val exitShortId: String,
    val xhttpPath: String,
    val hyPort: Int,
    val hyAuth: String,
    val hyObfs: String,
    /** The exit's self-signed Hysteria2 certificate (PEM), trusted as the only CA by the Iran server. */
    val hyCertPem: String = "",
    /** Loopback SOCKS port of the Hysteria2 client on the Iran server. */
    val hyLocalPort: Int,
    /** Id the server abroad signs in with for [TunnelTransport.REVERSE]; Xray lets it only carry reverse traffic. */
    val reverseUuid: String = "",
    /**
     * Loopback SOCKS port on the Iran server that sends only into the reverse link, so the status
     * check can push a real request over it. 0 on tunnels set up before it existed: their reverse
     * way can only be reported as linked until the next update.
     */
    val rvProbePort: Int = 0,
    /**
     * Loopback port of each server's Xray API, which lets a rotation add and remove ports without
     * restarting Xray. 0 on tunnels set up before it existed: they restart until the next update.
     */
    val apiPort: Int = 0,
    val spoof: SpoofCarrierSpec? = null,
    /**
     * Link tuning: TCP keepalive and a short user timeout on every link across the border (a dead
     * path fails in seconds, not minutes, so the balancer moves on), BBR where the kernel has it,
     * a small per-connection buffer for 1 GB servers, and per-path traffic counters. On the Iran
     * server it also turns on BBR + fq for the whole server. false on tunnels set up before it.
     */
    val tuning: Boolean = false,
    /**
     * A watchdog on both servers: every minute the Iran server sends a real request through the
     * tunnel (and the server abroad checks its reverse link); three misses in a row restart the
     * tunnel's own services. false on tunnels set up before it.
     */
    val watchdog: Boolean = false,
    /** Loopback SOCKS port on the Iran server into the balancer, for the watchdog's request. 0 without it. */
    val watchPort: Int = 0,
    /** Extra ports on the Iran server that forward through the tunnel to a fixed address abroad. */
    val forwards: List<PortForward> = emptyList(),
    /**
     * Camouflage sites the links to the server abroad take turns with (all answered TLS 1.3 + HTTP/2
     * from the server abroad, [exitSni] first). With two or more, each rotating way uses a different
     * one and they move with every rotation period (see [TunnelSni]); empty keeps [exitSni] on every way.
     */
    val exitSnis: List<String> = emptyList(),
    /**
     * Hardened link (2026-12): every path is probed every 10 s (not 30 s) and the balancer drops one at
     * its first failed probe (fast failover against "connected but no data"), Hysteria2 becomes the
     * fallback instead of a racer, XHTTP recycles its connections and sends HTTP/2 keepalives, and
     * [exitSnis] rotate.
     * false on tunnels set up before it.
     */
    val hardened: Boolean = false,
    /**
     * The tunnel's web panel on the Iran server (see [TunnelWeb]): off on tunnels set up before it. It
     * listens on 127.0.0.1:[webPort] (reached through an SSH tunnel from this phone) unless [webPublic],
     * which serves HTTPS with a self-signed certificate on [webPort] to everyone who has [webToken].
     */
    val webPanel: Boolean = false,
    val webPort: Int = 0,
    val webPublic: Boolean = false,
    /** The web panel's sign-in token. Only its SHA-256 is written to the server. */
    val webToken: String = "",
    /** SHA-256 fingerprint of the public web panel's self-signed certificate, as the server reported it. */
    val webCertSha256: String = "",
    /**
     * Automatic failover over BackPack: the server abroad keeps a REALITY exit on 127.0.0.1:[bpExitPort]
     * that a BackPack link forwards to, and once the BACKUP link carries it ([bpFailoverPort], its Iran
     * port), the balancer's fallback is that link ([TunnelConfigs.BP_TAG]): when every way across fails
     * its probe, traffic moves to BackPack's reverse link (the server abroad dials Iran, so it survives
     * filtering of outgoing connections) and comes back once a way passes again. On for new tunnels;
     * old tunnels get it through Update.
     */
    val bpFailover: Boolean = false,
    val bpExitPort: Int = 0,
    val bpFailoverPort: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
) {
    /** Whether the balancer falls back to the BackPack standby link right now. */
    val failoverActive: Boolean get() = bpFailover && bpExitPort > 0 && bpFailoverPort > 0

    /** Whether the rotating ways take turns with several camouflage sites. */
    val rotatesSni: Boolean get() = hardened && exitSnis.size >= 2

    val fallbackTransport: TunnelTransport get() = TunnelTransport.entries.first { it in transports }

    /**
     * The path the balancer uses when none of its paths passes a probe: [fallbackTransport], or on a
     * hardened link with other ways, Hysteria2 (it is kept out of the balancer's race, see
     * [TunnelConfigs.balancerSelector]).
     */
    val balancerFallback: TunnelTransport get() = if (hysteriaIsFallback) TunnelTransport.HYSTERIA2 else fallbackTransport

    /** A hardened link with Hysteria2 and at least one other way: Hysteria2 only takes over when the others fail. */
    val hysteriaIsFallback: Boolean get() = hardened && TunnelTransport.HYSTERIA2 in transports && transports.size > 1

    fun toSettings(role: String): Map<String, String> = buildMap {
        put(K_ROLE, role)
        put("iranId", iranId); put("abroadId", abroadId)
        put("transports", TunnelTransport.entries.filter { it in transports }.joinToString(",") { it.id })
        put("rotationHours", rotationHours.toString()); put("seed", seed)
        put("avoid", avoidPorts.sorted().joinToString(","))
        put("fixed", fixedPorts.entries.joinToString(",") { "${it.key.id}:${it.value}" })
        put("entryPort", entryPort.toString()); put("entryUuid", entryUuid); put("entrySni", entrySni)
        put("entryPublicKey", entryPublicKey); put("entryShortId", entryShortId)
        put("linkUuid", linkUuid); put("exitSni", exitSni)
        put("exitPublicKey", exitPublicKey); put("exitShortId", exitShortId)
        put("xhttpPath", xhttpPath)
        put("hyPort", hyPort.toString()); put("hyAuth", hyAuth); put("hyObfs", hyObfs); put("hyCertPem", hyCertPem)
        put("hyLocalPort", hyLocalPort.toString()); put("reverseUuid", reverseUuid)
        put("rvProbePort", rvProbePort.toString()); put("apiPort", apiPort.toString())
        put("tuning", if (tuning) "1" else "0"); put("watchdog", if (watchdog) "1" else "0")
        put("watchPort", watchPort.toString())
        put("forwards", PortForward.format(forwards))
        put("exitSnis", exitSnis.joinToString(","))
        put("hardened", if (hardened) "1" else "0")
        put("webPanel", if (webPanel) "1" else "0"); put("webPort", webPort.toString())
        put("webPublic", if (webPublic) "1" else "0"); put("webToken", webToken)
        put("webCertSha256", webCertSha256)
        put("bpFailover", if (bpFailover) "1" else "0"); put("bpExitPort", bpExitPort.toString())
        put("bpFailoverPort", bpFailoverPort.toString())
        put("createdAt", createdAt.toString())
        spoof?.let { putAll(it.settings()) }
    }

    companion object {
        const val K_ROLE = "role"
        const val ROLE_IRAN = "iran"
        const val ROLE_ABROAD = "abroad"
        val ROTATION_CHOICES = listOf(0, 6, 12, 24)

        fun fromSettings(s: Map<String, String>): TunnelSpec? = runCatching {
            fun i(k: String) = s.getValue(k).toInt()
            TunnelSpec(
                iranId = s.getValue("iranId"), abroadId = s.getValue("abroadId"),
                transports = s.getValue("transports").split(',').mapNotNull { TunnelTransport.byId(it.trim()) }.toSet(),
                rotationHours = i("rotationHours"), seed = s.getValue("seed"),
                avoidPorts = s["avoid"].orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toSet(),
                fixedPorts = s["fixed"].orEmpty().split(',').mapNotNull { e ->
                    val (k, v) = e.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
                    TunnelTransport.byId(k)?.let { t -> v.toIntOrNull()?.let { t to it } }
                }.toMap(),
                entryPort = i("entryPort"), entryUuid = s.getValue("entryUuid"), entrySni = s.getValue("entrySni"),
                entryPublicKey = s["entryPublicKey"].orEmpty(),
                entryShortId = s.getValue("entryShortId"),
                linkUuid = s.getValue("linkUuid"), exitSni = s.getValue("exitSni"),
                exitPublicKey = s["exitPublicKey"].orEmpty(),
                exitShortId = s.getValue("exitShortId"), xhttpPath = s.getValue("xhttpPath"),
                hyPort = i("hyPort"), hyAuth = s.getValue("hyAuth"), hyObfs = s.getValue("hyObfs"),
                hyCertPem = s["hyCertPem"].orEmpty(), hyLocalPort = i("hyLocalPort"),
                reverseUuid = s["reverseUuid"].orEmpty(),
                rvProbePort = s["rvProbePort"]?.toIntOrNull() ?: 0,
                apiPort = s["apiPort"]?.toIntOrNull() ?: 0,
                spoof = SpoofCarrierSpec.fromSettings(s),
                tuning = s["tuning"] == "1", watchdog = s["watchdog"] == "1",
                watchPort = s["watchPort"]?.toIntOrNull() ?: 0,
                forwards = PortForward.parseList(s["forwards"].orEmpty()),
                exitSnis = s["exitSnis"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
                hardened = s["hardened"] == "1",
                webPanel = s["webPanel"] == "1", webPort = s["webPort"]?.toIntOrNull() ?: 0,
                webPublic = s["webPublic"] == "1", webToken = s["webToken"].orEmpty(), webCertSha256 = s["webCertSha256"].orEmpty(),
                bpFailover = s["bpFailover"] == "1", bpExitPort = s["bpExitPort"]?.toIntOrNull() ?: 0,
                bpFailoverPort = s["bpFailoverPort"]?.toIntOrNull() ?: 0,
                createdAt = s["createdAt"]?.toLongOrNull() ?: 0L
            ).takeIf { it.transports.isNotEmpty() }
        }.getOrNull()
    }
}

/**
 * One forwarded port (or port range) on the Iran server: what arrives there crosses the tunnel and
 * leaves the server abroad for [targetHost]:[targetPort], like Backhaul's `ports = ["443-600:5201"]`
 * or frp's port range mapping. [network] is tcp, udp or both. The server abroad still refuses
 * private and loopback targets.
 */
data class PortForward(val from: Int, val to: Int, val network: String, val targetHost: String, val targetPort: Int) {
    val ports: IntRange get() = from..to
    /** Xray's `port` value: one port or a range. */
    val portText: String get() = if (from == to) "$from" else "$from-$to"
    /** Inbound tag, unique per forward. */
    val tag: String get() = "fw-$network-$from"

    override fun toString(): String = "$network:$portText=" +
        (if (targetHost.contains(':')) "[$targetHost]" else targetHost) + ":$targetPort"

    companion object {
        val NETWORKS = listOf("tcp", "udp", "both")
        /** Largest range one forward may open. */
        const val MAX_RANGE = 200
        private val LINE = Regex("^(?:(tcp|udp|both):)?(\\d{1,5})(?:-(\\d{1,5}))?=(\\[[0-9A-Fa-f:.]+]|[A-Za-z0-9.-]{1,253}):(\\d{1,5})$")

        /**
         * Reads one forward as the user types it: `[tcp|udp|both:]PORT[-PORT]=HOST:PORT`, e.g.
         * `8443=203.0.113.7:443` or `udp:2000-2010=1.2.3.4:53`; null when it does not read.
         */
        fun parse(text: String): PortForward? {
            val m = LINE.matchEntire(text.trim()) ?: return null
            val net = m.groupValues[1].ifEmpty { "tcp" }
            val from = m.groupValues[2].toInt()
            val to = m.groupValues[3].ifEmpty { m.groupValues[2] }.toInt()
            val host = m.groupValues[4].removePrefix("[").removeSuffix("]")
            val port = m.groupValues[5].toInt()
            if (from !in 1..65535 || to !in from..65535 || to - from >= MAX_RANGE || port !in 1..65535) return null
            return PortForward(from, to, net, host, port)
        }

        /** Several forwards separated by commas, semicolons or new lines; throws on the first that does not read. */
        fun parseUser(text: String): List<PortForward> = text.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            .map { requireNotNull(parse(it)) { "Cannot read the forward \"$it\" (use 8443=203.0.113.7:443 or udp:2000-2010=1.2.3.4:53)" } }

        fun parseList(text: String): List<PortForward> = text.split(';').mapNotNull { parse(it) }
        fun format(list: List<PortForward>): String = list.joinToString(";")
    }
}

/**
 * Which camouflage site each rotating way uses in one period, when [TunnelSpec.rotatesSni]: the ways
 * take consecutive entries of [TunnelSpec.exitSnis] from an offset that moves every period,
 * `offset = HMAC-SHA256(seed, "sni:epoch") mod n` (first 4 bytes), so two ways never share a site
 * while there are enough sites, and a blocked name only costs the ways that use it for one period.
 * Both servers compute it on their own in the rotate script, exactly as here; a port that stays open
 * across a rotation keeps the site it opened with, so its file and connections stay untouched.
 */
object TunnelSni {
    fun offset(seed: String, epoch: Long): Long {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(seed.toByteArray(), "HmacSHA256")) }.doFinal("sni:$epoch".toByteArray())
        return ((mac[0].toLong() and 0xff) shl 24) or ((mac[1].toLong() and 0xff) shl 16) or
            ((mac[2].toLong() and 0xff) shl 8) or (mac[3].toLong() and 0xff)
    }

    /** The site [t] uses in [epoch]; [TunnelSpec.exitSni] when the sites do not rotate. */
    fun at(spec: TunnelSpec, t: TunnelTransport, epoch: Long): String {
        if (!spec.rotatesSni || t !in TunnelTransport.ROTATING) return spec.exitSni
        val k = TunnelTransport.ROTATING.filter { it in spec.transports }.indexOf(t).coerceAtLeast(0)
        return spec.exitSnis[((offset(spec.seed, epoch) + k) % spec.exitSnis.size).toInt()]
    }
}

/** Random values for a new tunnel. */
object TunnelRandom {
    private val random = SecureRandom()

    fun hex(bytes: Int): String = ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    fun uuid(): String = UUID.randomUUID().toString()
    fun path(): String = "/" + hex(6)
}

/**
 * The rotating ports. Both servers compute them on their own from the shared seed and the clock,
 * so the phone never has to be online for a rotation: `port = 20000 + HMAC-SHA256(seed,
 * "name:epoch[:n]") mod 40000`, where the epoch is the number of whole rotation periods since
 * 1970 (UTC) and n counts up only to skip [TunnelSpec.avoidPorts]. The server-side script
 * (`openssl dgst -sha256 -hmac`) computes exactly the same numbers; a unit test pins vectors.
 */
object TunnelPorts {
    const val LOW = 20_000
    const val SPAN = 40_000

    fun epoch(rotationHours: Int, nowMs: Long = System.currentTimeMillis()): Long =
        if (rotationHours <= 0) 0 else (nowMs / 1000) / (rotationHours * 3600L)

    fun derive(seed: String, name: String, epoch: Long, avoid: Set<Int>): Int {
        var n = 0
        while (true) {
            val msg = if (n == 0) "$name:$epoch" else "$name:$epoch:$n"
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(seed.toByteArray(), "HmacSHA256")) }.doFinal(msg.toByteArray())
            val v = ((mac[0].toLong() and 0xff) shl 24) or ((mac[1].toLong() and 0xff) shl 16) or
                ((mac[2].toLong() and 0xff) shl 8) or (mac[3].toLong() and 0xff)
            val port = (LOW + v % SPAN).toInt()
            if (port !in avoid) return port
            n++
        }
    }

    /**
     * Every rotating transport's port for one period, in [TunnelTransport.ROTATING] order, each
     * avoiding the ones picked before it so two transports never share a port.
     */
    fun portsAt(spec: TunnelSpec, epoch: Long): Map<TunnelTransport, Int> {
        val taken = mutableSetOf<Int>()
        return TunnelTransport.ROTATING.filter { it in spec.transports }.associateWith { t ->
            derive(spec.seed, t.id, epoch, spec.avoidPorts + taken).also { taken += it }
        }
    }

    /**
     * The ports a rotating transport listens on now: this period's and, during rotation, the previous
     * one's, unless another transport listens on that port now.
     */
    fun current(spec: TunnelSpec, t: TunnelTransport, nowMs: Long = System.currentTimeMillis()): List<Int> {
        if (spec.rotationHours <= 0) return listOfNotNull(spec.fixedPorts[t])
        val e = epoch(spec.rotationHours, nowMs)
        val now = portsAt(spec, e)
        val port = now[t] ?: return emptyList()
        val prev = portsAt(spec, e - 1)[t]
        return if (prev == null || prev == port || prev in now.values) listOf(port) else listOf(port, prev)
    }

    /** When the ports change next, in epoch milliseconds; null without rotation. */
    fun nextChangeMs(rotationHours: Int, nowMs: Long = System.currentTimeMillis()): Long? =
        if (rotationHours <= 0) null else (epoch(rotationHours, nowMs) + 1) * rotationHours * 3_600_000L
}
