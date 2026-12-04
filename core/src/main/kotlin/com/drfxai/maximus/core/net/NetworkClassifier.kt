package com.drfxai.maximus.core.net

import com.drfxai.maximus.core.engine.CloudflareState
import kotlinx.serialization.Serializable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * What the local network lets through, measured straight from the PC (never through a tunnel) before Smart Connect
 * plans: the Windows port of Android's NetworkCapabilityDetector (app/.../smart/NetworkCapabilityDetector.kt), with the
 * same quorum rules. Every field is null when its probe could not run ("not measured"), never a guess.
 *
 *  - UDP: a DNS question over UDP to two public resolvers, and QUIC version negotiation with two operators (a 1200-byte
 *    long-header packet with a reserved version; no handshake, no data). UDP counts as blocked only when every QUIC
 *    target stayed silent after a retry while TLS abroad worked.
 *  - Cloudflare: TLS (SNI checked) to Cloudflare edges taken from DNS answers for several Cloudflare names plus the fixed
 *    anycast edges, in parallel. 2026-12-03 real-PC test: the 3 fixed edges read 1/3 while the same PC reached Cloudflare
 *    3/3 by host name (DNS gave other edges), so the fixed list alone said "filtered" on a network where it was not.
 *  - SNI hint: on the same address, a neutral name against a commonly filtered one; a cut counts only where the neutral
 *    handshake completed, and two cut pairs are needed.
 *  - DNS hint: the system resolver's answer for a filtered name is a private or block-page address (tampered).
 *
 * About 20 small connections in ~5 s, made when connecting (Smart Connect) or on request (`--selftest --classify`).
 */
@Serializable
data class NetworkProfile(
    /** Some UDP answer came back (DNS or QUIC). */
    val udpWorks: Boolean? = null,
    /** UDP DNS (port 53) got an answer. */
    val udpDns: Boolean? = null,
    /** "available", "degraded", "blocked-suspected", "unresponsive", "not-measured". */
    val quic: String = "not-measured",
    val cloudflareReached: Int = 0,
    val cloudflareProbed: Int = 0,
    val tlsAbroadOk: Int? = null,
    val tlsAbroadTried: Int? = null,
    val sniFiltered: Boolean? = null,
    val dnsTampered: Boolean? = null,
    val measuredMs: Long = 0,
) {
    val cloudflare: CloudflareState get() = CloudflareState(cloudflareReached, cloudflareProbed)

    /** UDP engines (WireGuard, Hysteria2, TUIC, QUIC transports) are not worth a Smart Connect attempt here. */
    val udpBlocked: Boolean get() = quic == "blocked-suspected"

    /** key=value lines (selftest output and the helper log); no addresses. */
    fun lines(): List<String> = listOf(
        "udp_works=${udpWorks ?: "?"}", "udp_dns=${udpDns ?: "?"}", "quic=$quic", "udp_blocked=$udpBlocked",
        "cloudflare=${cloudflare.label}", "tls_abroad=${tlsAbroadOk ?: "?"}/${tlsAbroadTried ?: "?"}",
        "sni_filtered=${sniFiltered ?: "?"}", "dns_tampered=${dnsTampered ?: "?"}", "measured_ms=$measuredMs",
    )

    fun summary(): String = lines().joinToString(" ")
}

class NetworkClassifier(private val probes: Probes = Probes.Real()) {

    /** The probes, replaceable in tests. Each returns null when it could not run. */
    interface Probes {
        fun udpDns(resolver: ByteArray): Boolean?
        fun quic(target: ByteArray): Boolean?
        fun tls(ip: InetAddress, sni: String): TlsOutcome
        fun resolve(host: String): List<InetAddress>?

        class Real(private val timeoutMs: Int = 4000) : Probes {
            override fun udpDns(resolver: ByteArray): Boolean? = runCatching {
                DatagramSocket().use { s ->
                    s.soTimeout = timeoutMs
                    val q = dnsQuery()
                    s.send(DatagramPacket(q, q.size, InetAddress.getByAddress(resolver), 53))
                    val buf = ByteArray(512); val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    p.length > 12 && buf[0] == 0x12.toByte() && buf[1] == 0x34.toByte()
                }
            }.getOrElse { if (it is SocketTimeoutException || it is java.io.IOException) false else null }

            override fun quic(target: ByteArray): Boolean? {
                repeat(2) {
                    val answered = try {
                        DatagramSocket().use { s ->
                            s.soTimeout = timeoutMs / 2
                            val dcid = ByteArray(8).also(SecureRandom()::nextBytes); val scid = ByteArray(8).also(SecureRandom()::nextBytes)
                            val pkt = quicVersionProbe(dcid, scid)
                            s.send(DatagramPacket(pkt, pkt.size, InetAddress.getByAddress(target), 443))
                            val buf = ByteArray(1500); val p = DatagramPacket(buf, buf.size)
                            s.receive(p)
                            isVersionNegotiation(buf, p.length, scid)
                        }
                    } catch (_: SocketTimeoutException) { false } catch (_: SecurityException) { return null } catch (_: Exception) { false }
                    if (answered) return true
                }
                return false
            }

            override fun tls(ip: InetAddress, sni: String): TlsOutcome {
                val raw = Socket()
                try { raw.connect(InetSocketAddress(ip, 443), timeoutMs) } catch (_: SecurityException) { runCatching { raw.close() }; return TlsOutcome.NOT_RUN } catch (_: Exception) { runCatching { raw.close() }; return TlsOutcome.INTERFERED }
                return try {
                    ((SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, sni, 443, true) as SSLSocket).use {
                        it.soTimeout = timeoutMs
                        it.sslParameters = it.sslParameters.apply { serverNames = listOf(SNIHostName(sni)); endpointIdentificationAlgorithm = "HTTPS" }
                        it.startHandshake()
                        TlsOutcome.COMPLETED
                    }
                } catch (e: Exception) { tlsFailure(e) } finally { runCatching { raw.close() } }
            }

            override fun resolve(host: String): List<InetAddress>? = runCatching { InetAddress.getAllByName(host).toList() }.getOrElse {
                if (it is java.net.UnknownHostException) emptyList() else null
            }
        }
    }

    enum class TlsOutcome { COMPLETED, SERVER_ANSWERED, INTERFERED, NOT_RUN }

    companion object {
        val RESOLVERS = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8))
        val QUIC_TARGETS = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8))
        /** International TLS references by IP literal with a name their certificate covers. */
        val INTERNATIONAL = listOf(byteArrayOf(1, 1, 1, 1) to "one.one.one.one", byteArrayOf(8, 8, 8, 8) to "dns.google", byteArrayOf(9, 9, 9, 9) to "dns.quad9.net")
        val SNI_PAIRS = listOf(0 to "www.youtube.com", 1 to "twitter.com")
        /** Cloudflare names whose DNS answers give the edges this network actually routes to. */
        val CLOUDFLARE_NAMES = listOf("www.cloudflare.com", "speed.cloudflare.com", "one.one.one.one", "cloudflare-dns.com")
        /** Fixed anycast edges (the probe's old list), always included. */
        val FIXED_EDGES = listOf("1.1.1.1" to "one.one.one.one", "104.16.132.229" to "www.cloudflare.com", "162.159.36.1" to "cloudflare-dns.com")
        const val MAX_EDGES = 6
        const val DNS_REFERENCE = "www.youtube.com"

        fun dnsQuery(): ByteArray = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0x00, 0x01, 0x00, 0x01)

        fun quicVersionProbe(dcid: ByteArray, scid: ByteArray): ByteArray {
            val out = ByteArray(1200); var i = 0
            out[i++] = 0xC0.toByte()
            byteArrayOf(0x1a, 0x2a, 0x3a, 0x4a).forEach { out[i++] = it }
            out[i++] = dcid.size.toByte(); dcid.forEach { out[i++] = it }
            out[i++] = scid.size.toByte(); scid.forEach { out[i++] = it }
            return out
        }

        fun isVersionNegotiation(data: ByteArray, length: Int, scid: ByteArray): Boolean {
            if (length < 7 + scid.size || (data[0].toInt() and 0x80) == 0) return false
            if ((1..4).any { data[it].toInt() != 0 }) return false
            val dcidLen = data[5].toInt() and 0xff
            if (dcidLen != scid.size || length < 6 + dcidLen) return false
            return (0 until dcidLen).all { data[6 + it] == scid[it] }
        }

        fun tlsFailure(e: Throwable): TlsOutcome {
            var c: Throwable? = e
            while (c != null) {
                if (c is java.security.cert.CertificateException || c is javax.net.ssl.SSLPeerUnverifiedException) return TlsOutcome.SERVER_ANSWERED
                c = c.cause
            }
            val t = e.message.orEmpty()
            return if (t.contains("certificate", true) || t.contains("hostname", true) || t.contains("trust anchor", true) || t.contains("No subject alternative", true))
                TlsOutcome.SERVER_ANSWERED else TlsOutcome.INTERFERED
        }

        /** A block-page or private answer (a national block page's private address included), never a usable public address. */
        fun isBlockedAnswer(a: InetAddress): Boolean = a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress ||
            a.isSiteLocalAddress || (a is Inet4Address && (a.address[0].toInt() and 0xff) == 100 && (a.address[1].toInt() and 0xc0) == 64)

        /** Same rules as Android quicStatus. Pure. */
        fun quicStatus(answers: List<Boolean?>, udpWorked: Boolean?, tlsAbroadWorked: Boolean): String {
            val m = answers.filterNotNull()
            return when {
                m.isEmpty() -> "not-measured"
                m.all { it } -> "available"
                m.any { it } -> "degraded"
                m.size >= 2 && tlsAbroadWorked && udpWorked != null -> "blocked-suspected"
                else -> "unresponsive"
            }
        }

        /** Two or more comparable pairs, all cut → filtered; none cut → not; else unknown. Pure. */
        fun sniFiltered(pairs: List<Pair<TlsOutcome, TlsOutcome>>): Boolean? {
            val compared = pairs.mapNotNull { (n, s) -> if (n != TlsOutcome.COMPLETED || s == TlsOutcome.NOT_RUN) null else s == TlsOutcome.INTERFERED }
            return when { compared.isEmpty() -> null; compared.size >= 2 && compared.all { it } -> true; compared.none { it } -> false; else -> null }
        }

        /** Cloudflare edges to probe: distinct public answers for [CLOUDFLARE_NAMES] first, then the fixed ones, at most [MAX_EDGES]. Pure. */
        fun edges(answers: Map<String, List<InetAddress>?>): List<Pair<String, String>> {
            val fromDns = CLOUDFLARE_NAMES.flatMap { name -> answers[name].orEmpty().filter { it is Inet4Address && !isBlockedAnswer(it) }.take(2).map { it.hostAddress to name } }
            return (fromDns + FIXED_EDGES).distinctBy { it.first }.take(MAX_EDGES)
        }
    }

    fun classify(): NetworkProfile {
        val started = System.currentTimeMillis()
        val pool = Executors.newFixedThreadPool(16) { r -> Thread(r, "classify").apply { isDaemon = true } }
        try {
            fun <T> go(f: () -> T) = pool.submit(Callable { f() })
            val udp = RESOLVERS.map { r -> go { probes.udpDns(r) } }
            val quic = QUIC_TARGETS.map { t -> go { probes.quic(t) } }
            val intl = INTERNATIONAL.map { (ip, name) -> go { probes.tls(InetAddress.getByAddress(ip), name) } }
            val sensitive = SNI_PAIRS.map { (i, name) -> go { probes.tls(InetAddress.getByAddress(INTERNATIONAL[i].first), name) } }
            val dns = go { probes.resolve(DNS_REFERENCE) }
            val answers = CLOUDFLARE_NAMES.associateWith { n -> go { probes.resolve(n) } }.mapValues { (_, f) -> runCatching { f.get(6, TimeUnit.SECONDS) }.getOrNull() }
            val edges = edges(answers)
            val cf = edges.map { (ip, sni) -> go { probes.tls(InetAddress.getByName(ip), sni) == TlsOutcome.COMPLETED } }
            fun <T> java.util.concurrent.Future<T>.value(): T? = runCatching { get(12, TimeUnit.SECONDS) }.getOrNull()
            val udpR = udp.map { it.value() }
            val udpDns = when { udpR.any { it == true } -> true; udpR.all { it == null } -> null; else -> false }
            val intlR = intl.map { it.value() ?: TlsOutcome.NOT_RUN }
            val measured = intlR.filter { it != TlsOutcome.NOT_RUN }
            val tlsOk = measured.count { it == TlsOutcome.COMPLETED }
            val quicR = quic.map { it.value() }
            val quicS = quicStatus(quicR, udpDns, tlsOk > 0)
            val sni = sniFiltered(SNI_PAIRS.mapIndexed { k, (i, _) -> intlR[i] to (sensitive[k].value() ?: TlsOutcome.NOT_RUN) })
            val dnsTampered = dns.value()?.let { a -> if (a.isEmpty()) null else a.all { isBlockedAnswer(it) } }
            val reached = cf.count { it.value() == true }
            val udpWorks = when { udpDns == true || quicR.any { it == true } -> true; udpDns == null && quicR.all { it == null } -> null; else -> false }
            return NetworkProfile(udpWorks, udpDns, quicS, reached, edges.size, tlsOk.takeIf { measured.isNotEmpty() }, measured.size.takeIf { it > 0 },
                sni, dnsTampered, System.currentTimeMillis() - started)
        } finally { pool.shutdownNow() }
    }
}
