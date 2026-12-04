package com.example.vpn.smart

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Measures [NetworkCapabilityProfile] on the phone's own network (never through the VPN). Each probe
 * is a single small request with a short time limit; a probe that cannot run leaves its field null
 * ("not measured") rather than guessing. QUIC, ECH and upload limits are not probed here.
 *
 * About ten small connections per measurement, made when the network changes or the user asks; never on
 * a timer. QUIC is checked with a version-negotiation exchange (no handshake, no data) with two operators.
 * International references are addressed by IP literal with their own certificate name, so
 * they measure the path abroad even when the network's DNS is tampered with.
 */
object NetworkCapabilityDetector {
    private const val TIMEOUT_MS = 4000

    /**
     * International TLS references from three independent operators: (IP literal, a name its certificate
     * covers). No DNS needed. A state is decided by quorum over them, never by one endpoint.
     */
    internal val INTERNATIONAL = listOf(
        byteArrayOf(1, 1, 1, 1) to "one.one.one.one",
        byteArrayOf(8, 8, 8, 8) to "dns.google",
        byteArrayOf(9, 9, 9, 9) to "dns.quad9.net"
    )

    /** IPv6 reference (Cloudflare's resolver), tried only when the network has IPv6. */
    private val INTERNATIONAL_V6 = byteArrayOf(0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0x11, 0x11) to "one.one.one.one"

    /** Domestic references (Iran), independent sites; a TCP connection only. Reachable says nothing about leaving the country. */
    internal val DOMESTIC = listOf("www.aparat.com", "www.digikala.com", "divar.ir", "www.varzesh3.com")

    /**
     * SNI comparisons: on each address, a neutral name (its own) against a commonly filtered name. A cut
     * counts only when the neutral handshake on the same address completed.
     */
    internal val SNI_PAIRS = listOf(0 to "www.youtube.com", 1 to "twitter.com")

    /** A foreign name whose system-DNS answer shows whether the network's resolver tampers with answers. */
    private const val DNS_REFERENCE = "www.google.com"

    @Volatile var last: NetworkCapabilityProfile? = null
        private set

    @Suppress("DEPRECATION")
    /** The phone's own network (not a VPN), or null. */
    fun physical(cm: ConnectivityManager): Network? {
        fun usable(network: Network): Boolean = cm.getNetworkCapabilities(network)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true
        // Match the physical active network when Android exposes it. If Always-on
        // VPN owns activeNetwork, prefer validated underlying links over the
        // arbitrary order of allNetworks (which could be a disconnected mobile SIM).
        cm.activeNetwork?.takeIf(::usable)?.let { return it }
        return cm.allNetworks.filter(::usable).sortedWith(compareByDescending<Network> {
            cm.getNetworkCapabilities(it)?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.thenByDescending {
            cm.getNetworkCapabilities(it)?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) == true
        }).firstOrNull()
    }

    /**
     * Probe time limit of the pre-connect classifier ([detect] with it, [NetworkClassifier]): every probe runs at once, so
     * the whole measurement stays within about 2 × this plus a second (TLS connect, then handshake).
     */
    const val QUICK_TIMEOUT_MS = 2_000

    /**
     * Measures now; returns null when there is no physical network. Runs off the main thread. [timeoutMs] is each probe's
     * own limit ([QUICK_TIMEOUT_MS] before a connect, the default otherwise).
     */
    suspend fun detect(context: Context, timeoutMs: Int = TIMEOUT_MS): NetworkCapabilityProfile? = withContext(Dispatchers.IO) {
        val t = timeoutMs
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext null
        val network = physical(cm) ?: return@withContext null
        val measuredIdentity = NetworkIdentity.current(context)
        val caps = cm.getNetworkCapabilities(network)
        val link = cm.getLinkProperties(network)
        val addresses = link?.linkAddresses.orEmpty().map { it.address }
        val hasV4 = addresses.any { it is Inet4Address }
        val hasV6 = addresses.any { it is Inet6Address && !it.isLinkLocalAddress && !it.isSiteLocalAddress }
        val transport = when {
            caps == null -> "other"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val carrier = if (transport == "cellular") runCatching {
            context.getSystemService(TelephonyManager::class.java)?.networkOperator?.takeIf { it.length in 5..6 && it.all(Char::isDigit) }
        }.getOrNull() else null
        coroutineScope {
            val dns = async { dnsProbe(network) }
            val tcp = async { probe { tcpConnect(network, InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), 443, t) } }
            // The general TLS/HTTP2 probe may use the physical resolver; Cloudflare
            // availability below is measured per address family.
            val tls = async { tlsProbe(network, "www.cloudflare.com", t) }
            // 2026-12-03: one fixed edge (1.1.1.1) failed while Cloudflare by name answered: several edges, fixed and
            // DNS-resolved (CloudflareEdgeProbe); any verified handshake counts.
            val cfV4 = if (hasV4) async { CloudflareEdgeProbe.probe(network, t) } else null
            val udp = async { udpAnswered(network, t) }
            val quic = QUIC_TARGETS.map { ip -> async { quicAnswered(network, ip, t) } }
            val intl = INTERNATIONAL.map { (ip, name) -> async { literalTls(network, InetAddress.getByAddress(ip), name, timeoutMs = t) } }
            val sensitive = SNI_PAIRS.map { (i, name) -> async { literalTls(network, InetAddress.getByAddress(INTERNATIONAL[i].first), name, timeoutMs = t) } }
            val domestic = async { domesticProbe(network, t) }
            val doh = async { probe { dohProbe(network) } }
            val dot = async { literalTls(network, InetAddress.getByAddress(INTERNATIONAL.first().first), INTERNATIONAL.first().second, 853, t) }
            val v6 = if (hasV6) async { literalTls(network,
                InetAddress.getByAddress(INTERNATIONAL_V6.first), INTERNATIONAL_V6.second, timeoutMs = t) } else null
            val tlsResult = tls.await()
            val edges = cfV4?.await()
            val cf4Tls = edges?.reachable
            val cf6Tls = verifiedCloudflareTls(v6?.await())
            val dnsResult = dns.await()
            val intlResults = intl.map { it.await() }
            val measuredIntl = intlResults.filter { it != TlsOutcome.NOT_RUN }
            val sni = sniEvidence(SNI_PAIRS.mapIndexed { k, (i, _) -> intlResults[i] to sensitive[k].await() })
            val udpResult = udp.await()
            val quicAnswers = quic.map { it.await() }
            val quicStatus = quicStatus(quicAnswers, udpResult, measuredIntl.any { it == TlsOutcome.COMPLETED })
            NetworkCapabilityProfile(
                transport = transport,
                networkIdentity = measuredIdentity,
                ipv4Available = hasV4,
                ipv6Available = hasV6,
                udpAvailable = udpAvailable(udpResult, quicAnswers),
                tcpAvailable = tcp.await(),
                tlsAvailable = tlsResult?.first,
                http2Available = tlsResult?.second,
                quicAvailable = quicStatus.available,
                cloudflareReachable = cloudflareFamilyReachability(cf4Tls, cf6Tls, hasV4, hasV6),
                cloudflareIpv4Tls = cf4Tls,
                cloudflareIpv6Tls = cf6Tls,
                echCapable = null,
                uploadConstrained = null,
                dnsWorking = dnsResult?.let { it == DnsOutcome.ANSWER },
                meteredNetwork = caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) },
                carrierCode = carrier,
                measuredAt = System.currentTimeMillis(),
                dnsManipulated = when (dnsResult) { DnsOutcome.TAMPERED -> true; DnsOutcome.ANSWER -> false; else -> null },
                dohReachable = doh.await(),
                internationalOk = measuredIntl.count { it == TlsOutcome.COMPLETED }.takeIf { measuredIntl.isNotEmpty() },
                internationalTried = measuredIntl.size.takeIf { it > 0 },
                domesticReachable = domestic.await(),
                sniFiltered = sni.suspected,
                quicStatus = quicStatus.name,
                dotReachable = when (dot.await()) { TlsOutcome.COMPLETED -> true; TlsOutcome.NOT_RUN -> null; else -> false },
                // Needs a foreign authoritative zone we control (nonce observation); not available yet.
                recursiveDnsEgress = null,
                sniPairs = sni.pairs,
                sniCut = sni.cut,
                ipv6TlsOk = cf6Tls,
                cloudflareEdgesOk = edges?.ok?.takeIf { edges.tried > 0 },
                cloudflareEdgesTried = edges?.tried?.takeIf { it > 0 }
            ).takeIf { NetworkIdentity.current(context) == measuredIdentity }?.also { last = it }
        }
    }

    /** Do not record a positive result from a certificate/name mismatch or silent socket. */
    internal fun verifiedCloudflareTls(outcome: TlsOutcome?): Boolean? = when (outcome) {
        TlsOutcome.COMPLETED -> true
        TlsOutcome.INTERFERED, TlsOutcome.SERVER_ANSWERED -> false
        TlsOutcome.NOT_RUN, null -> null
    }

    /** Both protocol families are independent. A failure of one never overrides a working other. */
    internal fun cloudflareFamilyReachability(
        v4: Boolean?, v6: Boolean?, hasV4: Boolean, hasV6: Boolean
    ): Boolean? {
        if (!hasV4 && !hasV6) return null
        if ((hasV4 && v4 == true) || (hasV6 && v6 == true)) return true
        if ((!hasV4 || v4 == false) && (!hasV6 || v6 == false)) return false
        return null
    }

    internal enum class DnsOutcome { ANSWER, TAMPERED, FAILED }

    /** ANSWER: a public address; TAMPERED: only block-page/private addresses; FAILED: no answer; null: could not run. */
    private fun dnsProbe(network: Network): DnsOutcome? = try {
        val answers = network.getAllByName(DNS_REFERENCE).toList()
        classifyDns(answers)
    } catch (_: java.net.UnknownHostException) {
        DnsOutcome.FAILED
    } catch (_: SecurityException) {
        null
    } catch (_: Exception) {
        DnsOutcome.FAILED
    }

    internal fun classifyDns(answers: List<InetAddress>): DnsOutcome = when {
        answers.isEmpty() -> DnsOutcome.FAILED
        answers.all { com.example.vpn.EndpointResolver.isBlockedAnswer(it) } -> DnsOutcome.TAMPERED
        else -> DnsOutcome.ANSWER
    }

    /**
     * How a TLS handshake ended. A certificate or name mismatch is still an answer from the server
     * ([TlsOutcome.SERVER_ANSWERED]); a reset, a silent drop or an early close is [TlsOutcome.INTERFERED].
     */
    internal enum class TlsOutcome { COMPLETED, SERVER_ANSWERED, INTERFERED, NOT_RUN }

    /** Time limit of [quickCloudflareTls]'s single handshake. */
    const val QUICK_CF_TIMEOUT_MS = 3_000

    /**
     * Before an automatic Aether start on a network with no fresh measurement (build 167): one TLS handshake to
     * Cloudflare by IP literal (1.1.1.1, one.one.one.one) on the phone's own network, at most ~2 × [timeoutMs].
     * True: Cloudflare TLS completes here. False: reset, silent drop or a wrong certificate (filtered). Null: not
     * measured (no physical network, IPv6 only, or the socket was not allowed). Blocking; call off the main thread.
     */
    fun quickCloudflareTls(context: Context, timeoutMs: Int = QUICK_CF_TIMEOUT_MS): Boolean? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = physical(cm) ?: return null
        val hasV4 = cm.getLinkProperties(network)?.linkAddresses.orEmpty().any { it.address is Inet4Address }
        if (!hasV4) return null
        // 2026-12-03: several edges, fixed and DNS-resolved, instead of 1.1.1.1 alone (CloudflareEdgeProbe).
        return CloudflareEdgeProbe.probe(network, timeoutMs).reachable
    }

    internal fun literalTls(network: Network, address: InetAddress, sni: String, port: Int = 443,
                           timeoutMs: Int = TIMEOUT_MS): TlsOutcome {
        val raw = try {
            network.socketFactory.createSocket().also { it.connect(InetSocketAddress(address, port), timeoutMs) }
        } catch (_: SecurityException) {
            return TlsOutcome.NOT_RUN
        } catch (_: Exception) {
            return TlsOutcome.INTERFERED
        }
        return try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, sni, port, true) as SSLSocket
            ssl.use {
                it.soTimeout = timeoutMs
                val params = it.sslParameters
                params.serverNames = listOf(SNIHostName(sni))
                params.endpointIdentificationAlgorithm = "HTTPS"
                it.sslParameters = params
                it.startHandshake()
                TlsOutcome.COMPLETED
            }
        } catch (e: Exception) {
            tlsFailure(e)
        } finally {
            runCatching { raw.close() }
        }
    }

    /** A certificate complaint means the server spoke TLS back; anything else is treated as interference. */
    internal fun tlsFailure(e: Throwable): TlsOutcome {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is java.security.cert.CertificateException || cause is javax.net.ssl.SSLPeerUnverifiedException) return TlsOutcome.SERVER_ANSWERED
            cause = cause.cause
        }
        val text = e.message.orEmpty()
        return if (text.contains("certificate", true) || text.contains("hostname", true) || text.contains("trust anchor", true)) TlsOutcome.SERVER_ANSWERED
        else TlsOutcome.INTERFERED
    }

    /** True when the neutral name passed and the filtered name was cut; null when they cannot be compared. */
    internal fun sniFiltered(neutral: TlsOutcome, sensitive: TlsOutcome): Boolean? = when {
        neutral != TlsOutcome.COMPLETED || sensitive == TlsOutcome.NOT_RUN -> null
        sensitive == TlsOutcome.INTERFERED -> true
        else -> false
    }

    internal data class SniEvidence(val pairs: Int, val cut: Int) {
        /**
         * Suspected only when at least two comparisons on different addresses could be made and every one
         * of them cut the filtered name; one differing pair is not enough. Null when nothing was comparable.
         */
        val suspected: Boolean? get() = when {
            pairs == 0 -> null
            pairs >= 2 && cut == pairs -> true
            cut == 0 -> false
            else -> null
        }
    }

    internal fun sniEvidence(results: List<Pair<TlsOutcome, TlsOutcome>>): SniEvidence {
        val compared = results.mapNotNull { (neutral, sensitive) -> sniFiltered(neutral, sensitive) }
        return SniEvidence(compared.size, compared.count { it })
    }

    /** True if any domestic reference accepts TCP; null when none of their names resolved (no evidence either way). */
    private fun domesticProbe(network: Network, t: Int): Boolean? {
        var resolved = false
        for (host in DOMESTIC) {
            val address = try { network.getAllByName(host).firstOrNull { !com.example.vpn.EndpointResolver.isBlockedAnswer(it) } } catch (_: Exception) { null }
                ?: continue
            resolved = true
            if (probe { tcpConnect(network, address, 443, t) } == true) return true
        }
        return if (resolved) false else null
    }

    /** One DNS-over-HTTPS question to an IP-literal resolver, sent over the physical network. */
    private fun dohProbe(network: Network): Boolean {
        val url = com.example.vpn.EndpointResolver.DOH_ENDPOINTS.first().format("example.com")
        return com.example.vpn.EndpointResolver.queryDoh(url) { network.openConnection(it) as java.net.HttpURLConnection } != null
    }

    private inline fun probe(block: () -> Boolean): Boolean? = try {
        block()
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        null
    } catch (_: Exception) {
        false
    }

    private fun tcpConnect(network: Network, address: InetAddress, port: Int, t: Int): Boolean =
        network.socketFactory.createSocket().use { s ->
            s.connect(InetSocketAddress(address, port), t)
            s.isConnected
        }

    /** (handshake completed, HTTP/2 offered by ALPN) or null when the probe could not run. */
    private fun tlsProbe(network: Network, host: String, t: Int): Pair<Boolean, Boolean?>? = try {
        val address = network.getAllByName(host).first()
        val raw = network.socketFactory.createSocket()
        raw.connect(InetSocketAddress(address, 443), t)
        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
        ssl.use {
            it.soTimeout = t
            val params = it.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            params.endpointIdentificationAlgorithm = "HTTPS"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) params.applicationProtocols = arrayOf("h2", "http/1.1")
            it.sslParameters = params
            it.startHandshake()
            val h2 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) it.applicationProtocol == "h2" else null
            true to h2
        }
    } catch (_: java.net.UnknownHostException) {
        null
    } catch (_: Exception) {
        false to null
    }

    /** UDP resolvers abroad from independent operators; one silent resolver is not "UDP blocked". */
    internal val UDP_RESOLVERS = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8), byteArrayOf(9, 9, 9, 9))

    /**
     * Direct UDP DNS to [UDP_RESOLVERS] at the same time: true when any answers, false when every one that could be
     * asked stayed silent, null when none could be asked (2026-12-03: a single 1.1.1.1 query decided "UDP blocked").
     */
    private fun udpAnswered(network: Network, t: Int): Boolean? {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(UDP_RESOLVERS.size) { r -> Thread(r, "udp-probe").apply { isDaemon = true } }
        return try {
            val tasks = UDP_RESOLVERS.map { ip -> pool.submit<Boolean?> { probe { udpDns(network, ip, t) } } }
            combineUdp(tasks.map { f -> runCatching { f.get(t + 1_000L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false) })
        } finally {
            pool.shutdownNow()
        }
    }

    /** Any answer is UDP; all asked and silent is no UDP; nothing asked is unknown. Pure. */
    internal fun combineUdp(answers: List<Boolean?>): Boolean? = when {
        answers.any { it == true } -> true
        answers.any { it == false } -> false
        else -> null
    }

    /**
     * What the profile reports as UDP abroad: a QUIC endpoint that answered proves UDP works even if every DNS
     * resolver was silent (port 53 alone may be filtered). Pure.
     */
    internal fun udpAvailable(dns: Boolean?, quicAnswers: List<Boolean?>): Boolean? =
        if (dns == true || quicAnswers.any { it == true }) true else dns

    /** A DNS query for "example.com" over UDP to [resolver]:53; true when any answer comes back. */
    private fun udpDns(network: Network, resolver: ByteArray, t: Int): Boolean {
        val query = byteArrayOf(
            0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0x00, 0x01, 0x00, 0x01
        )
        java.net.DatagramSocket().use { socket ->
            network.bindSocket(socket)
            socket.soTimeout = t
            val server = InetAddress.getByAddress(resolver)
            socket.send(DatagramPacket(query, query.size, server, 53))
            val buffer = ByteArray(512)
            val answer = DatagramPacket(buffer, buffer.size)
            socket.receive(answer)
            return answer.length > 12 && buffer[0] == 0x12.toByte() && buffer[1] == 0x34.toByte()
        }
    }

    /** QUIC references (Cloudflare and Google both serve HTTP/3 on these addresses). */
    private val QUIC_TARGETS = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8))

    /**
     * What the QUIC checks showed. Silence from one endpoint is never "blocked": it takes silence from
     * every target after a retry, while UDP DNS and TCP/TLS abroad worked (the control probes), to
     * suspect a block.
     */
    internal enum class QuicStatus(val available: Boolean?) {
        QUIC_AVAILABLE(true),
        QUIC_DEGRADED(true),
        QUIC_BLOCKED_SUSPECTED(false),
        QUIC_UNRESPONSIVE(null),
        QUIC_NOT_MEASURED(null)
    }

    internal fun quicStatus(answers: List<Boolean?>, udpWorked: Boolean?, tlsAbroadWorked: Boolean): QuicStatus {
        val measured = answers.filterNotNull()
        return when {
            measured.isEmpty() -> QuicStatus.QUIC_NOT_MEASURED
            measured.all { it } -> QuicStatus.QUIC_AVAILABLE
            measured.any { it } -> QuicStatus.QUIC_DEGRADED
            measured.size >= 2 && udpWorked == true && tlsAbroadWorked -> QuicStatus.QUIC_BLOCKED_SUSPECTED
            else -> QuicStatus.QUIC_UNRESPONSIVE
        }
    }

    /**
     * QUIC reachability without a QUIC stack: a 1200-byte long-header packet with a reserved version makes
     * any QUIC server answer with a Version Negotiation packet (RFC 9000 section 6). True on an answer,
     * false after two silent attempts, null when the probe could not run.
     */
    private fun quicAnswered(network: Network, target: ByteArray, t: Int): Boolean? {
        repeat(2) {
            val answered = try {
                quicOnce(network, InetAddress.getByAddress(target), t)
            } catch (_: java.net.SocketTimeoutException) {
                false
            } catch (_: SecurityException) {
                return null
            } catch (_: Exception) {
                false
            }
            if (answered) return true
        }
        return false
    }

    private fun quicOnce(network: Network, target: InetAddress, t: Int): Boolean {
        val random = java.security.SecureRandom()
        val dcid = ByteArray(8).also(random::nextBytes)
        val scid = ByteArray(8).also(random::nextBytes)
        val packet = quicVersionProbe(dcid, scid)
        java.net.DatagramSocket().use { socket ->
            network.bindSocket(socket)
            socket.soTimeout = t / 2
            socket.send(DatagramPacket(packet, packet.size, target, 443))
            val buffer = ByteArray(1500)
            val answer = DatagramPacket(buffer, buffer.size)
            socket.receive(answer)
            return isVersionNegotiation(buffer, answer.length, scid)
        }
    }

    /** Reserved version 0x?a?a?a?a: servers must not accept it, so they reply with Version Negotiation. */
    internal fun quicVersionProbe(dcid: ByteArray, scid: ByteArray): ByteArray {
        val out = ByteArray(1200)
        var i = 0
        out[i++] = 0xC0.toByte()
        byteArrayOf(0x1a, 0x2a, 0x3a, 0x4a).forEach { out[i++] = it }
        out[i++] = dcid.size.toByte(); dcid.forEach { out[i++] = it }
        out[i++] = scid.size.toByte(); scid.forEach { out[i++] = it }
        return out
    }

    /** A Version Negotiation packet: long header, version 0, and our source connection ID echoed as its destination. */
    internal fun isVersionNegotiation(data: ByteArray, length: Int, scid: ByteArray): Boolean {
        if (length < 7 + scid.size || (data[0].toInt() and 0x80) == 0) return false
        if ((1..4).any { data[it].toInt() != 0 }) return false
        val dcidLen = data[5].toInt() and 0xff
        if (dcidLen != scid.size || length < 6 + dcidLen) return false
        return (0 until dcidLen).all { data[6 + it] == scid[it] }
    }
}
