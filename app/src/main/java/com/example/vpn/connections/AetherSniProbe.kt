package com.example.vpn.connections

import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Build 181 (3.2): a ≤10 s pre-check that picks the TLS name WARP's MASQUE handshakes send (Aether `--masque-sni`,
 * `AETHER_MASQUE_SNI`) on networks that filter Cloudflare.
 *
 * Build 180 on a filtered mobile network: a ClientHello naming `*.cloudflareclient.com` was dropped silently, while the same addresses
 * answered other names with a ServerHello (`www.speedtest.net` @162.159.198.1, `x.cloudflare.com` @162.159.192.1).
 * Iran's SNI filter is a blocklist (net4people #630), so a random name that is no site passes too, and Cloudflare's MASQUE
 * edge answers a name it does not know with its own self-signed MASQUE certificate.
 *
 * Certificate pinning stays. The probe accepts no certificate except one whose key is one of Aether's MASQUE SPKI pins
 * ([MASQUE_PINS], copied from the pinned Aether source, consts.rs); for any other it records the key and aborts the
 * handshake, so nothing is ever sent over an unpinned connection. The MASQUE edge chooses its certificate only after the
 * client certificate (Aether's identity), which this probe does not send, so the probe's verdict is about reachability:
 * a ServerHello (or a TLS alert) came back, so the name is not dropped by the filter. Aether then checks the pins on its
 * own handshake; a start that fails with a picked name records it ([recordFailure]) and the next pre-check skips it, so a
 * name that brings another site's certificate is a failure, never accepted. The probe sends nothing after the handshake.
 *
 * The Zero Trust range (162.159.197.x) is probed too and logged, so a device test shows whether it is reachable;
 * consumer WARP does not dial it (it needs a Zero Trust team).
 */
object AetherSniProbe {
    const val TIMEOUT_MS = 10_000L
    /** How long a pick or an all-failed verdict steers the next start on a network. */
    const val MEMORY_MS = 6 * 60 * 60_000L

    /** SHA-256 of the SubjectPublicKeyInfo of Cloudflare's MASQUE edge certificates (Aether d58f9d5, consts.rs MASQUE_PINS). */
    val MASQUE_PINS = listOf(
        "eb591b36ab26ba617e98371918c10bcdeae3742db6e76543f94be524dce1d555",
        "2a38b69b256696c09a11fbf1474fe3902363633ab00dd9c297b2de649b72d72e",
        "3fbb1d7452d32b3881eb4b5d48421445b6b9d8f5225959f033532d502637b040"
    )

    data class Candidate(val sni: String, val host: String, val port: Int = 443, val zeroTrust: Boolean = false) {
        val endpoint: String get() = "$host:$port"
    }

    enum class Outcome(val label: String, val reached: Boolean = false) {
        PINNED("ServerHello, MASQUE pin OK", true),
        OTHER_CERT("ServerHello, certificate is not a MASQUE pin (aborted; Aether's client-certificate handshake decides)", true),
        ALERT("TLS alert from the edge (not dropped)", true),
        DROPPED("no ServerHello (dropped)"),
        RESET("connection reset or refused"),
        TCP("TCP connect failed"),
        ERROR("failed")
    }

    data class Result(val candidate: Candidate, val outcome: Outcome, val ms: Long, val detail: String = "")

    /** The label a random name is remembered under: each start draws a new one. */
    const val RANDOM = "*random*"

    /**
     * A random name that is no site (passes a blocklist, gets the edge's own certificate), then the names that got a
     * ServerHello on a filtered mobile network in Build 180, then the Zero Trust range (logged only).
     */
    fun candidates(random: String = randomName(), learned: List<String> = emptyList()): List<Candidate> =
        IRAN_WHITE.mapIndexed { i, n -> Candidate(n, if (i % 2 == 0) "162.159.198.1" else "162.159.198.2") } + listOf(
        Candidate(random, "162.159.198.1"),
        Candidate("x.cloudflare.com", "162.159.192.1")
    ) + learned.filter { it !in com.example.vpn.smartsni.SmartSni.LEARNED && it !in IRAN_WHITE && validName(it) }.distinct().take(2)
        .mapIndexed { i, n -> Candidate(n, if (i == 0) "162.159.198.2" else "162.159.192.2") } + listOf(
        Candidate(random, "162.159.198.2"),
        Candidate(random, "162.159.197.1", zeroTrust = true),
        Candidate(random, "162.159.197.3", zeroTrust = true)
    )

    /** A name under .com that is no site: 12 random letters. */
    fun randomName(rng: java.util.Random = SecureRandom()): String =
        (1..12).map { 'a' + rng.nextInt(26) }.joinToString("") + ".com"

    /**
     * The consumer candidate to use: one that reached a pinned MASQUE certificate first, else the first the edge answered
     * (ServerHello or alert), in candidate order, leaving out names that already failed in Aether here ([failed]). Pure.
     */
    fun choose(results: List<Result>, order: List<Candidate>, failed: Set<String> = emptySet()): Candidate? {
        val usable = order.filter { c -> !c.zeroTrust && labelOf(c.sni, order) !in failed }
        fun outcome(c: Candidate) = results.firstOrNull { it.candidate == c }?.outcome
        // 2026-12 Iran: a ServerHello is not proof. Names off the allowlist reach the edge and are then cut after a few
        // packets (net4people #626/#692), so an allowlisted name that the edge answered beats any other name.
        val white = usable.filter { it.sni in IRAN_WHITE }
        return white.firstOrNull { outcome(it) == Outcome.PINNED } ?: white.firstOrNull { outcome(it)?.reached == true }
            ?: usable.firstOrNull { outcome(it) == Outcome.PINNED } ?: usable.firstOrNull { outcome(it)?.reached == true }
    }

    /** The user's MASQUE SNI (Settings → Smart SNI → MASQUE SNI), else their general manual SNI, else null. */
    fun manualName(): String? = com.example.vpn.smartsni.SmartSniSettings.manualMasqueSni.takeIf { it.isNotBlank() }
        ?: com.example.vpn.smartsni.SmartSniSettings.manualSni.takeIf { it.isNotBlank() }

    /**
     * MASQUE TLS names reported allowlisted on Iran's IPv4 (late 2026). Since 2026-12 the filter drops MASQUE HTTP/2 that
     * sends Aether's default name `www.cloudflare.com` on IPv4 while `chatgpt.com` and other allowlisted names pass
     * (MASQUE over IPv6 still passes with any name, so IPv6 paths send [IPV6_DEFAULT] first, see [forFamily]).
     * `hcaptcha.com` was on the allowlist through the 2026 shutdown, `webiran.ir` is used by shared Iranian MASQUE
     * configs; the rest are names Iranian users report passing (2026-12-07 list: speed tests, academic and developer
     * sites, Iranian sites; `tgju.org` since Hiddify 6.0.0 added it next to speedtest.net to its WARP MASQUE names,
     * 2026-12-06). Cloudflare's MASQUE edge answers any name with its own pinned certificate, so these names
     * work outside Iran as well. Tried in this order (the name that carried traffic here comes first, [remembered]); a
     * name that fails here is skipped for [MEMORY_MS] ([recordFailure]) and the next one is used, except
     * [KEEP_IN_ROTATION], which comes back after one other name was tried ([skippedNames]).
     */
    val IRAN_WHITE = listOf(
        "chatgpt.com", "speed.cloudflare.com", "www.speedtest.net", "speedtest.net", "tgju.org", "scopus.com",
        "sourceforge.net", "npmjs.com", "tandfonline.com", "speedtest.org", "qaraati.ir", "iranva.ir", "yahoo.com",
        "hcaptcha.com", "webiran.ir"
    )

    /**
     * Aether 2.5 takes several MASQUE names (`AETHER_MASQUE_SNI=a,b,c`): its gateway scan tries about one gateway in
     * four with another name, and when only those answer it moves to that name. The names after the picked one, in order:
     * [KEEP_IN_ROTATION] first, then the names newer Iranian clients send (PattNG's default `www.chess.com`, 2026-12-14).
     * Never [IPV6_DEFAULT] on IPv4 paths (its MASQUE HTTP/2 is dropped there since 2026-12-07).
     * Iran VPS 2026-12-16: MASQUE HTTP/2 from the datacentre stalled after validation with every name tried (www.chess.com,
     * chess.com, chatgpt.com, eight Cloudflare-hosted names, the list and Aether's auto), on 2.4.0 and 2.5.2 alike, so the
     * order keeps the name last verified on mobile lines (chatgpt.com) ahead of www.chess.com.
     */
    val LIST_EXTRAS = listOf(KEEP_IN_ROTATION, "www.chess.com")

    /** How many names one start sends at most. */
    const val LIST_SIZE = 3

    /**
     * The MASQUE name list for one start: [primary] (the pick, the remembered name or the user's), then [LIST_EXTRAS];
     * on IPv6 Aether's default name leads ([forFamily] already made it the primary there) and chatgpt.com follows. The
     * user's own name ([manual]) goes alone. Pure.
     */
    fun masqueSniList(primary: String, family: String, manual: Boolean = false): List<String> {
        if (manual || !validName(primary)) return listOf(primary)
        val v6 = family == "ipv6"
        return (listOf(primary) + LIST_EXTRAS).distinct()
            .filter { it == primary || v6 || it != IPV6_DEFAULT }
            .filter(::validName).take(LIST_SIZE)
    }

    private val SERVED = Regex("^MAXIMUS_AETHER_SNI:([a-z0-9.-]{4,253}) opener=([a-z0-9+-]{1,24})$")

    /** The name (and opener) a `MAXIMUS_AETHER_SNI:` line of the patched Aether reports a scan's gateway answered. Pure. */
    fun parseServed(line: String): Pair<String, String>? =
        SERVED.matchEntire(line.trim())?.let { m -> m.groupValues[1].takeIf(::validName)?.let { it to m.groupValues[2] } }

    /** The name Aether's last scan moved to, and when. */
    @Volatile private var served: Pair<String, Long>? = null

    /** Called for every Aether output line; remembers the name a scan's gateway answered with. */
    fun noteServed(line: String, now: Long = System.currentTimeMillis()) {
        parseServed(line)?.let { served = it.first to now }
    }

    /** The name Aether reported using since [sinceMs] (its scan may have moved off the picked one), else [picked]. */
    fun servedSince(sinceMs: Long, picked: String): String = served?.takeIf { it.second >= sinceMs }?.first ?: picked

    /** Aether's own MASQUE name. Over IPv6 any name passes, so IPv6 paths send it first ([forFamily]). */
    const val IPV6_DEFAULT = "www.cloudflare.com"

    /**
     * The IPv4 MASQUE gateways that answer a name other than Aether's default with the pinned MASQUE certificate. Build 196
     * Iran retest: remembered h2 gateways 162.159.192.x and 162.159.195.x failed certificate/hostname verification with
     * `chatgpt.com` while 162.159.198.x connected with the same name ([CleanH2PeerMemory] then wrongly forgot the name).
     */
    const val ANY_NAME_V4_PREFIX = "162.159.198."

    /**
     * Whether the gateway [peer] ("162.159.198.7:443", "[2606:4700:…]:443") can be dialed with the MASQUE name [sni]:
     * Aether's default name (or none) works on every gateway; any other name only on [ANY_NAME_V4_PREFIX] over IPv4.
     * IPv6 gateways are kept (over IPv6 any MASQUE name passes, and IPv6 paths send the default first, [forFamily]). Pure.
     */
    fun gatewayAcceptsName(peer: String, sni: String?): Boolean {
        if (sni.isNullOrBlank() || sni == IPV6_DEFAULT) return true
        if (peer.startsWith("[") || peer.count { it == ':' } > 1) return true
        return peer.startsWith(ANY_NAME_V4_PREFIX)
    }

    /**
     * The MASQUE name for one path of [family] ("ipv6", "ipv4", "auto") when [picked] was chosen for the start: the
     * user's own name ([manual]) always; on IPv6 Aether's default [IPV6_DEFAULT] unless it failed here ([failed]);
     * else [picked]. Pure.
     */
    fun forFamily(picked: String?, family: String, manual: Boolean, failed: Set<String> = emptySet()): String? = when {
        picked == null -> null
        manual -> picked
        family == "ipv6" && IPV6_DEFAULT !in failed -> IPV6_DEFAULT
        else -> picked
    }

    /**
     * Names whose memory stays MASQUE-only, never moved on Smart SNI's (Cloudflare fronts') rotation: the IPv6 default
     * (it fails or passes for IPv6 reasons) and the allowlisted names that are not Smart SNI pool names.
     */
    private fun masqueOnly(sni: String) = sni == IPV6_DEFAULT || (sni in IRAN_WHITE && sni !in com.example.vpn.smartsni.SmartSni.POOL)

    /** Probes per batch and the longest one probe may wait, so the whole allowlist fits in the pre-check window. */
    const val PROBE_BATCH = 4
    const val PROBE_MS = 2_500L

    /**
     * The MASQUE name to send when the pre-check did not run or picked nothing: the user's manual name; none with Smart
     * SNI off (Aether keeps its default); else the name that carried traffic here, else the first [IRAN_WHITE] name that
     * has not failed on [network]. Null when every allowlisted name failed here recently.
     */
    fun whiteDefault(network: String?, now: Long = System.currentTimeMillis()): String? {
        manualName()?.let { return it }
        if (!com.example.vpn.smartsni.SmartSniSettings.smartSni) return null
        remembered(network, now)?.let { return it }
        val failed = failed(network, now)
        return IRAN_WHITE.firstOrNull { it !in failed }
    }

    /** Names kept by name (Smart SNI's pool, Build 181 Phase 5); anything else is a drawn random name. */
    val FIXED: Set<String> = com.example.vpn.smartsni.SmartSni.POOL.toSet() + IRAN_WHITE + IPV6_DEFAULT

    /** [RANDOM] for a drawn random name, else the name itself. Pure. */
    @Suppress("UNUSED_PARAMETER")
    fun labelOf(sni: String, order: List<Candidate> = emptyList()): String = if (sni in FIXED) sni else RANDOM

    /** One log line per probe: SNI, masked endpoint (no full address in logs), outcome, time. Pure. */
    fun describe(r: Result): String = "SNI ${r.candidate.sni} @ ${CleanH2PeerMemory.masked(r.candidate.endpoint)}" +
        (if (r.candidate.zeroTrust) " (Zero Trust range)" else "") + " · ${r.outcome.label} · ${r.ms} ms" +
        r.detail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()

    /** True when [spkiSha256Hex] is one of the MASQUE pins. Pure. */
    fun pinned(spkiSha256Hex: String): Boolean = MASQUE_PINS.any {
        MessageDigest.isEqual(it.toByteArray(), spkiSha256Hex.lowercase().toByteArray())
    }

    /** Installed by the VPN service: the probe measures the phone's network, never this app's own tunnel. */
    @Volatile var socketProtector: ((Socket) -> Boolean)? = null

    /** Replaced in tests. */
    @Volatile var handshake: (Candidate, Int) -> Result = ::probe

    // ---- per-network memory (BuiltinMethodMemory's store) -------------------------------------------------------

    private fun key(network: String) = "aetherMasqueSni#$network"
    private fun failedKey(network: String) = "aetherMasqueSniFailed#$network"

    /** Names (or [RANDOM]) that failed in Aether on [network] within [MEMORY_MS]. */
    fun failed(network: String?, now: Long = System.currentTimeMillis()): Set<String> {
        if (network.isNullOrBlank()) return emptySet()
        return ownFailed(network, now) + com.example.vpn.smartsni.SmartSni.cooling(network, now).filter { it in FIXED }
    }

    /**
     * The one name that carried data from Iran (VPS test 2026-12-10: every other allowlisted name passed Aether's
     * validation and then stalled). A failure never parks it for [MEMORY_MS]: see [skippedNames].
     */
    const val KEEP_IN_ROTATION = "chatgpt.com"

    /**
     * The names to skip, from the failures here in the order they happened: all of them, except that [KEEP_IN_ROTATION]
     * is skipped only while it is the latest failure, so the next start tries one other name and the start after that
     * comes back to it. Pure.
     */
    fun skippedNames(failedInOrder: List<String>): Set<String> {
        val all = failedInOrder.toSet()
        return if (KEEP_IN_ROTATION in all && failedInOrder.lastOrNull() != KEEP_IN_ROTATION) all - KEEP_IN_ROTATION else all
    }

    /** [failedInOrder] with [label] moved to the end (the latest failure). Pure. */
    fun withLatestFailure(failedInOrder: List<String>, label: String): List<String> = failedInOrder.filter { it != label } + label

    private fun ownFailed(network: String, now: Long): Set<String> = skippedNames(ownFailedInOrder(network, now))

    /** Every name that failed here within [MEMORY_MS], oldest failure first. */
    private fun ownFailedInOrder(network: String, now: Long): List<String> {
        val saved = runCatching { BuiltinMethodMemory.read(failedKey(network)) }.getOrNull() ?: return emptyList()
        val at = saved.substringAfter('@', "").toLongOrNull() ?: return emptyList()
        if (now - at !in 0 until MEMORY_MS) return emptyList()
        return saved.substringBefore('@').split(',').filter { it.isNotBlank() }.distinct()
    }

    /**
     * Aether failed with [sni] picked here: forget the pick, and skip the name next time ([KEEP_IN_ROTATION] only for the
     * next start, [skippedNames]). A random name counts as [RANDOM].
     */
    fun recordFailure(network: String?, sni: String, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank()) return
        val all = withLatestFailure(ownFailedInOrder(network, now), if (sni in FIXED) sni else RANDOM)
        // Smart SNI rotation: a named pick goes on the 6 h cooldown and the next ranked name is used. The MASQUE-only
        // allowlist names stay out of Smart SNI's pool (Cloudflare fronts of saved configs must never get them).
        if (sni in com.example.vpn.smartsni.SmartSni.POOL && !masqueOnly(sni)) com.example.vpn.smartsni.SmartSni.rotate(network, sni, now)
        runCatching {
            // The IPv6 default failing says nothing about the IPv4 name that carried traffic here: keep that one.
            if (sni != IPV6_DEFAULT || remembered(network, now) == IPV6_DEFAULT) BuiltinMethodMemory.write(key(network), null)
            BuiltinMethodMemory.write(failedKey(network), all.joinToString(",") + "@$now")
        }
    }

    /** Aether carried traffic with [sni]: keep it for this network and clear the failures. */
    fun recordSuccess(network: String?, sni: String, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank()) return
        sessionSni = network to sni
        if (sni == IPV6_DEFAULT) {
            // Over IPv6 only: never remembered as the name for this network's IPv4 paths (where it is dropped).
            val rest = ownFailedInOrder(network, now) - IPV6_DEFAULT
            runCatching { BuiltinMethodMemory.write(failedKey(network), rest.takeIf { it.isNotEmpty() }?.let { it.joinToString(",") + "@$now" }) }
            return
        }
        remember(network, sni, now)
        if (sni in com.example.vpn.smartsni.SmartSni.POOL && !masqueOnly(sni)) com.example.vpn.smartsni.SmartSni.recordSuccess(network, sni, now)
        runCatching { BuiltinMethodMemory.write(failedKey(network), null) }
    }

    /** The network and name of the MASQUE session that last carried verified traffic (Smart SNI mid-session rotation). */
    @Volatile var sessionSni: Pair<String, String>? = null

    /**
     * A running Aether session on [network] stopped carrying traffic (Smart failover moves on): its picked name goes
     * on Smart SNI's cooldown there and the next start uses the next name. Returns the name rotated away, or null.
     */
    fun sessionLost(network: String?, now: Long = System.currentTimeMillis()): String? {
        val (net, sni) = sessionSni ?: return null
        if (network.isNullOrBlank() || net != network) return null
        sessionSni = null
        recordFailure(network, sni, now)
        return sni
    }

    /** The remembered name for [network] (still fresh), or null. */
    fun remembered(network: String?, now: Long = System.currentTimeMillis()): String? {
        if (network.isNullOrBlank()) return null
        val saved = runCatching { BuiltinMethodMemory.read(key(network)) }.getOrNull() ?: return null
        val sni = saved.substringBefore('@')
        val at = saved.substringAfter('@', "").toLongOrNull() ?: return null
        return sni.takeIf { it.isNotBlank() && it != IPV6_DEFAULT && now - at in 0 until MEMORY_MS && validName(it) }
    }

    fun remember(network: String?, sni: String?, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank()) return
        runCatching { BuiltinMethodMemory.write(key(network), sni?.let { "$it@$now" }) }
    }

    /** A domain name Aether's `--masque-sni` accepts: letters, digits, hyphens, dots; not an address. Pure. */
    fun validName(name: String): Boolean = name.length in 4..253 &&
        Regex("^(?=.*[a-z])([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$").matches(name)

    /**
     * Probes the candidates in small parallel batches ([PROBE_BATCH] at a time, each at most [PROBE_MS]) within
     * [timeoutMs] in total, in candidate order, leaving out names that failed here in the last [MEMORY_MS]. Stops as
     * soon as an allowlisted name got an answer from the edge, so a working name early in the list costs one batch.
     * Each result goes to [log]. Returns the chosen name, or null when the edge answered none. A name is remembered for
     * the network only once Aether carried traffic with it ([recordSuccess]).
     */
    fun precheck(network: String?, timeoutMs: Long = TIMEOUT_MS, log: (String) -> Unit = {}): String? {
        // Build 181 Phase 5: a manual name wins; Smart SNI off leaves Aether's own default name.
        manualName()?.let {
            log("SNI pre-check: using the manual name $it (Settings → Smart SNI)"); return it
        }
        if (!com.example.vpn.smartsni.SmartSniSettings.smartSni) { log("SNI pre-check: Smart SNI is off; Aether keeps its default name"); return null }
        remembered(network)?.let { log("SNI pre-check: using $it, which carried traffic here before"); return it }
        val skipped = failed(network)
        if (skipped.isNotEmpty()) log("SNI pre-check: skipped (failed or cooling down here): ${skipped.joinToString()}")
        val all = candidates(learned = com.example.vpn.smartsni.SmartSni.ranked(network))
        val order = all.filter { it.zeroTrust || labelOf(it.sni, all) !in skipped }
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        val results = mutableListOf<Result>()
        var stopped = 0
        for ((i, batch) in order.chunked(PROBE_BATCH).withIndex()) {
            val left = deadline - System.currentTimeMillis()
            val budget = minOf(PROBE_MS, left)
            results += com.example.vpn.smartsni.SmartSni.bounded(batch, PROBE_BATCH, budget.coerceAtLeast(1),
                task = { c, ms -> handshake(c, ms) },
                missed = { c, late -> Result(c, Outcome.DROPPED, System.currentTimeMillis() - started,
                    if (late) "no answer in ${budget / 1000.0}s" else "not probed: time budget") })
            if (choose(results, order, skipped)?.sni in IRAN_WHITE) { stopped = order.size - (i + 1) * PROBE_BATCH; break }
        }
        results.forEach { log(describe(it)) }
        if (stopped > 0) log("SNI pre-check: an allowlisted name answered; $stopped later candidates not probed")
        val pick = choose(results, order, skipped)
        val fallback = if (pick == null) whiteDefault(network) else null
        log(pick?.let { "SNI pre-check: MASQUE will send ${it.sni} (edge answered; Aether checks the pins)" }
            ?: fallback?.let { "SNI pre-check: no name got an answer from the edge; MASQUE sends the allowlisted name $it" }
            ?: "SNI pre-check: no name got an answer from the edge; Aether keeps its default name")
        return pick?.sni ?: fallback
    }

    /**
     * A TLS 1.3 handshake to [c] with SNI [Candidate.sni]. Only a pinned MASQUE key completes it; any other certificate
     * is rejected by the trust manager (its key is logged), so no unpinned connection is ever used.
     */
    fun probe(c: Candidate, timeoutMs: Int): Result {
        val started = System.currentTimeMillis()
        fun done(o: Outcome, detail: String = "") = Result(c, o, System.currentTimeMillis() - started, detail)
        var seenKey: String? = null
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("client certificates are not used")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("empty certificate chain")
                val spki = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
                    .joinToString("") { "%02x".format(it) }
                seenKey = spki
                if (!pinned(spki)) throw CertificateException("certificate key is not a MASQUE pin")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val raw = Socket()
        return try {
            socketProtector?.let { protect ->
                if (!com.example.vpn.protectTcpSocket(raw, protect)) return done(Outcome.ERROR, "socket protection failed")
            }
            try {
                raw.connect(InetSocketAddress(c.host, c.port), minOf(timeoutMs, 5_000))
            } catch (e: Exception) {
                return done(Outcome.TCP, e.javaClass.simpleName)
            }
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
            val ssl = context.socketFactory.createSocket(raw, c.sni, c.port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.sslParameters = ssl.sslParameters.apply {
                serverNames = listOf(SNIHostName(c.sni))
                // TLS 1.3 like MASQUE where the phone has it (Android 10+); older phones use their default.
                if ("TLSv1.3" in ssl.supportedProtocols) protocols = arrayOf("TLSv1.3")
                if (android.os.Build.VERSION.SDK_INT >= 29) applicationProtocols = arrayOf("h2")
            }
            try {
                ssl.startHandshake()
                done(Outcome.PINNED)
            } catch (e: SSLHandshakeException) {
                val key = seenKey
                when {
                    key != null -> done(Outcome.OTHER_CERT, "key ${key.take(16)}…")
                    e.message.orEmpty().contains("alert", ignoreCase = true) -> done(Outcome.ALERT, e.message.orEmpty().take(80))
                    else -> done(Outcome.RESET, e.message.orEmpty().take(80))
                }
            } catch (_: SocketTimeoutException) {
                done(Outcome.DROPPED)
            } catch (e: java.net.SocketException) {
                done(Outcome.RESET, e.message.orEmpty().take(80))
            } finally {
                runCatching { ssl.close() }
            }
        } catch (e: Exception) {
            done(Outcome.ERROR, e.javaClass.simpleName)
        } finally {
            runCatching { raw.close() }
        }
    }
}
