package com.example.vpn.sidecar

import com.example.data.model.AppSettings
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.safety.DnsResolvers
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * A DNS tunnel through dnstt-client (public domain). The client carries one local TCP port to the
 * server inside DNS queries sent through a public resolver (DoH, DoT or plain UDP DNS); the server
 * end forwards it to whatever its operator runs there. For this app that has to be a SOCKS5 server,
 * since Xray's only proxy becomes the local port. It may check a login: the profile then carries it
 * (socksuser/sockspass) and Xray sends exactly that login through the tunnel.
 *
 * dnstt-client usage at the pinned version:
 * `dnstt-client [-doh URL | -dot HOST:PORT | -udp HOST:PORT] [-pubkey HEX | -pubkey-file FILE]
 *  [-utls SPEC] [-qps N] DOMAIN LOCALADDR`. Exactly one resolver option; the key is the server's 32-byte
 * Noise public key as 64 hex digits; -utls picks the TLS fingerprint for DoH/DoT (a weighted random
 * choice by default, "none" for Go's own). -qps comes from this app's patch
 * (scripts/engines/dnstt-query-rate.patch): it caps DNS queries per second, data and polls together.
 *
 * Some networks block a client that sends more than about 5 DNS queries a second, so the app always
 * passes a cap of [MAX_QPS] or less ([DEFAULT_QPS] unless the profile asks for fewer).
 *
 * scripts/engines/dnstt-multipath.patch adds the rest: the resolver options may be repeated (queries
 * are spread over up to [MAX_RESOLVERS] resolvers, and one that stops answering is rested for a while,
 * never over "name does not exist" answers alone, which some networks fake); -domains lists up to
 * [MAX_BACKUP_DOMAINS] backup tunnel domains the client moves to when the current one stops answering
 * (the session carries on when the server answers them all, as the Install Center's server does); and
 * -qps-per-resolver applies the rate limit to each resolver instead of to all of them together.
 *
 * It listens on LOCALADDR before it has talked to the server (the Noise handshake happens after), so
 * readiness also waits for its "session ready" line. scripts/engines/dnstt-session-watch.patch makes it exit
 * (log line DNSTT_SESSION_DEAD) when the handshake gets no answer in -handshake-timeout or the session
 * dies later (smux keepalive timeout after a server restart, long sleep or resolver blackout), so the
 * app never shows Connected on a dead tunnel; resolvers are used in the order given, the first taking
 * most queries.
 *
 * The resolver must be reachable without a DNS lookup of its own (see [DnsResolvers]): a DoH URL
 * whose host is an IP address (well-known DoH names are swapped for their addresses), or an IP
 * address for DoT and UDP.
 *
 * scripts/engines/dnstt-alphabet.patch adds -alphabet: query names are written in a custom 32-character
 * alphabet (a-z, 0-9) behind a marker character instead of base32, because some networks (Iran, Nov 2026)
 * cut a plain-UDP DNS flow once its names look like base32. Servers from the Install Center (server-tools-v3)
 * answer both kinds; against an older server the client goes back to base32 by itself after a run of
 * "name does not exist" answers. A profile without an alphabet keeps plain base32.
 *
 * Link format, chosen for this app (resolver parameters may be repeated, in order of preference):
 * `dnstt://<server public key hex>@<tunnel domain>?doh=<url>|dot=<ip[:port]>|udp=<ip[:port]>[&...][&utls=<spec>][&qps=<1-4>]
 *  [&perresolver=1][&domains=<backup>,<backup>][&alphabet=<32 chars>|default]
 *  [&socksuser=<user>&sockspass=<pass>]#<name>
 * A link with sockspass is a secret, like a password.`
 */
class DnsttSidecar : SidecarEngine {
    override val id: String = ID
    override val binary: String = BINARY

    override fun handles(profile: VlessProfile): Boolean =
        ProfileExtras.read(profile).optString(KEY_ENGINE) == ENGINE_MARKER

    override fun problem(profile: VlessProfile): String? = runCatching { settings(profile) }.exceptionOrNull()?.message

    override fun prepare(profile: VlessProfile, settings: AppSettings, context: SidecarContext): SidecarLaunch {
        require(context.upstreamSocks == null) { "Dnstt cannot skip a requested carrier hop" }
        val s = settings(profile)
        return SidecarLaunch(
            // Build 222: a lone DoH resolver whose connection the network closes ("recvLoop doh https://8.8.8.8/dns-query:
            // read dummy dummy: operation on closed connection") ended the engine; backups of other kinds go after it.
            command = command(withFallbackResolvers(s), context.executable.absolutePath, context.socksPort),
            // The port opens before the handshake, so ready waits for the client's "session ready" line too: the
            // connection is never reported up before the server has answered. The client gives up (and exits) after
            // HANDSHAKE_TIMEOUT_S; it also exits when its session dies later, which the engine watcher turns into a
            // reconnect.
            readyTimeoutMs = READY_TIMEOUT_MS,
            readyLine = READY_LINE,
            // Only a profile login is sent; without one the far end is taken to check none.
            socksAuth = s.hasSocksAuth,
            socksUserOverride = s.socksUser.takeIf { s.hasSocksAuth },
            socksPassOverride = s.socksPass.takeIf { s.hasSocksAuth },
            // dnstt-client never sees the SOCKS login (only Xray has it), so its log is safe to keep.
            logOutput = true
        )
    }

    enum class ResolverKind(val flag: String, val defaultPort: Int) { DOH("-doh", 443), DOT("-dot", 853), UDP("-udp", 53) }

    /** One resolver: the DoH URL, or HOST:PORT for DoT and UDP, with an IP-address host. */
    data class Resolver(val kind: ResolverKind, val address: String)

    data class Settings(
        val pubkey: String,
        val domain: String,
        /** At least one, at most [MAX_RESOLVERS], in order of preference. */
        val resolvers: List<Resolver>,
        val utls: String = "",
        /** DNS queries per second, 1 to [MAX_QPS]: over all resolvers, or each one's with [perResolver]. */
        val qps: Int = DEFAULT_QPS,
        /** Tunnel domains on the same server to move to when [domain] stops answering. */
        val backupDomains: List<String> = emptyList(),
        /** The rate limit counts per resolver, so the total is [qps] times the number of resolvers. */
        val perResolver: Boolean = false,
        /** Query name alphabet: "" for base32, [ALPHABET_DEFAULT], or 32 distinct characters from a-z0-9. */
        val alphabet: String = "",
        /** Login of the SOCKS5 server at the tunnel's far end; both empty when it checks none. */
        val socksUser: String = "",
        val socksPass: String = ""
    ) {
        val hasSocksAuth: Boolean get() = socksUser.isNotEmpty() && socksPass.isNotEmpty()
        val kind: ResolverKind get() = resolvers.first().kind
        val resolver: String get() = resolvers.first().address
        /** The most queries a second this profile may send in all. */
        val totalQps: Int get() = if (perResolver) qps * resolvers.size else qps

        /** Never print the SOCKS password. */
        override fun toString(): String =
            "Settings(domain=$domain, resolvers=$resolvers, qps=$qps, hasSocksAuth=$hasSocksAuth)"
    }

    companion object {
        /** Matches the EngineRegistry id. */
        const val ID = "dns-tunnel"
        const val BINARY = "dnstt"
        const val SCHEME = "dnstt"
        const val ENGINE_MARKER = "dnstt"
        const val KEY_ENGINE = "engine"
        const val KEY_PUBKEY = "pubkey"
        const val KEY_DOMAIN = "domain"
        const val KEY_RESOLVER_KIND = "resolverKind"
        const val KEY_RESOLVER = "resolver"
        const val KEY_UTLS = "utls"
        const val KEY_QPS = "qps"
        /** Every resolver, as [{"kind": "doh", "address": "..."}]; the first is also in [KEY_RESOLVER] for older builds. */
        const val KEY_RESOLVERS = "resolvers"
        const val KEY_BACKUP_DOMAINS = "backupDomains"
        const val KEY_PER_RESOLVER = "qpsPerResolver"
        const val KEY_ALPHABET = "alphabet"
        const val KEY_SOCKS_USER = "socksUser"
        const val KEY_SOCKS_PASS = "socksPass"
        /** dnstt-client's built-in custom alphabet, which every server-tools-v3 (and later) server knows. */
        const val ALPHABET_DEFAULT = "default"
        /** 8 since build 228: the ladder's wide rung runs 8 resolvers at their own rate (-qps-per-resolver). */
        const val MAX_RESOLVERS = 8
        const val MAX_BACKUP_DOMAINS = 3
        /** Queries per second when a profile names none: under the ~5 a second that gets blocked. */
        const val DEFAULT_QPS = 4
        const val MAX_QPS = 4
        /**
         * How long dnstt-client waits for the server's handshake answer before it exits. Issue #463 (build 222): an
         * unanswered handshake held the rescue for 45 s and then ended the session; a DNS tunnel is one rescue candidate
         * among others, so its wait is capped and a timeout is one failed candidate, never fatal.
         */
        const val HANDSHAKE_TIMEOUT_S = 15

        /**
         * Backups appended after a profile's only resolver when it is DoH (other kinds first, so one closed DoH connection
         * or one blocked transport does not take the whole tunnel down). IP-address hosts only (no lookup of their own).
         */
        val FALLBACK_RESOLVERS: List<Pair<ResolverKind, String>> = listOf(
            ResolverKind.UDP to "8.8.8.8:53",
            ResolverKind.DOT to "1.1.1.1:853",
            ResolverKind.DOH to "https://1.1.1.1/dns-query",
            ResolverKind.DOH to "https://9.9.9.9/dns-query"
        )

        /**
         * [s] with [FALLBACK_RESOLVERS] after its resolver when it has exactly one and that one is DoH; unchanged otherwise
         * (a profile that lists several resolvers chose them). Never above [MAX_RESOLVERS]; the rate limit stays the
         * profile's (over all resolvers unless it asked for per-resolver limits). Pure.
         */
        fun withFallbackResolvers(s: Settings): Settings {
            if (s.resolvers.size != 1 || s.kind != ResolverKind.DOH) return s
            val extra = FALLBACK_RESOLVERS.map { Resolver(it.first, it.second) }.filter { r -> s.resolvers.none { it.address == r.address } }
            return s.copy(resolvers = (s.resolvers + extra).take(MAX_RESOLVERS))
        }
        /** Program start plus the handshake through DNS. */
        const val READY_TIMEOUT_MS = (HANDSHAKE_TIMEOUT_S + 5) * 1_000L
        /** dnstt-client's line once the Noise handshake is done and the session is up. */
        val READY_LINE = Regex("(^|\\s)session ready$")
        /** Expected throughput: about 1.2 KB down per query, so ~4-5 KB/s at 4 queries a second. */
        const val BYTES_PER_QUERY = 1_200

        /**
         * Resolvers for links made by the server installers, in order of preference: DoH and DoT often
         * blocked on some networks, so plain UDP DNS is listed too. The app reorders by what it verified.
         */
        val INSTALLER_RESOLVERS: List<Pair<ResolverKind, String>> = listOf(
            ResolverKind.DOH to DEFAULT_DOH,
            ResolverKind.DOH to "https://8.8.8.8/dns-query",
            ResolverKind.DOT to "1.1.1.1:853",
            ResolverKind.UDP to "8.8.8.8:53"
        )

        /** The resolver part of an installer link's query. */
        fun installerResolverQuery(): String =
            INSTALLER_RESOLVERS.joinToString("&") { (k, v) -> "${k.name.lowercase()}=${encode(v)}" }

        /** `&socksuser=..&sockspass=..` for a link, or "" without a login. */
        fun socksLoginQuery(user: String, pass: String): String =
            if (user.isEmpty() || pass.isEmpty()) "" else "&socksuser=${encode(user)}&sockspass=${encode(pass)}"

        /** Rough expected download speed in KB/s for [s], to set expectations in the editor. */
        fun expectedKbPerSecond(s: Settings): Int = (s.totalQps * BYTES_PER_QUERY + 512) / 1_024
        const val MAX_SOCKS_CREDENTIAL = 255
        /** dnstt's default DoH resolver choice for a new profile. */
        const val DEFAULT_DOH = "https://1.1.1.1/dns-query"

        private val PUBKEY = Regex("^[0-9a-fA-F]{64}$")
        private val LABEL = Regex("^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
        private val UTLS = Regex("^[A-Za-z0-9_.,*]{1,200}$")
        private val ALPHABET = Regex("^[a-z0-9]{32}$")
        private const val BASE32_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"

        /**
         * A query name alphabet as dnstt-client -alphabet takes it: "" (base32), [ALPHABET_DEFAULT], or 32
         * distinct characters from a-z and 0-9. Throws with a user-facing message.
         */
        fun normalizeAlphabet(value: String): String {
            val v = value.trim().lowercase()
            if (v.isEmpty() || v == "base32" || v == BASE32_ALPHABET) return ""
            if (v == ALPHABET_DEFAULT || v == "auto") return ALPHABET_DEFAULT
            require(ALPHABET.matches(v) && v.toSet().size == 32) {
                "The query alphabet must be 32 different characters from a-z and 0-9, or \"default\"."
            }
            return v
        }

        /** A new DNS tunnel profile; throws [IllegalArgumentException] with a user-facing message. */
        fun profile(
            pubkey: String,
            domain: String,
            resolver: String = DEFAULT_DOH,
            kind: ResolverKind = ResolverKind.DOH,
            name: String = "",
            utls: String = "",
            qps: String = "",
            /** Resolvers after the first, in order. */
            moreResolvers: List<Pair<ResolverKind, String>> = emptyList(),
            backupDomains: List<String> = emptyList(),
            perResolver: Boolean = false,
            alphabet: String = "",
            socksUser: String = "",
            socksPass: String = ""
        ): VlessProfile {
            val s = validate(pubkey, domain, listOf(kind to resolver) + moreResolvers, utls, qps, backupDomains, perResolver, alphabet,
                socksUser, socksPass)
            return withSettings(VlessProfile(name = "", address = s.domain, port = 53, uuid = ""), s).copy(
                name = name.trim().ifEmpty { "DNS tunnel ${s.domain}" },
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.MIXED
            )
        }

        /** [profile] with its DNS tunnel settings replaced by [s] (already validated). */
        fun withSettings(profile: VlessProfile, s: Settings): VlessProfile {
            // Other extras on the profile are kept; the DNS tunnel's own keys are rewritten.
            val extras = JSONObject(ProfileExtras.read(profile).toString())
            for (k in listOf(KEY_RESOLVERS, KEY_UTLS, KEY_QPS, KEY_BACKUP_DOMAINS, KEY_PER_RESOLVER, KEY_ALPHABET,
                KEY_SOCKS_USER, KEY_SOCKS_PASS)) extras.remove(k)
            extras
                .put(KEY_ENGINE, ENGINE_MARKER)
                .put(KEY_PUBKEY, s.pubkey)
                .put(KEY_DOMAIN, s.domain)
                .put(KEY_RESOLVER_KIND, s.kind.name.lowercase())
                .put(KEY_RESOLVER, s.resolver)
            if (s.resolvers.size > 1) {
                extras.put(KEY_RESOLVERS, org.json.JSONArray(s.resolvers.map {
                    JSONObject().put("kind", it.kind.name.lowercase()).put("address", it.address)
                }))
            }
            if (s.utls.isNotEmpty()) extras.put(KEY_UTLS, s.utls)
            if (s.qps != DEFAULT_QPS) extras.put(KEY_QPS, s.qps)
            if (s.backupDomains.isNotEmpty()) extras.put(KEY_BACKUP_DOMAINS, org.json.JSONArray(s.backupDomains))
            if (s.perResolver) extras.put(KEY_PER_RESOLVER, true)
            if (s.alphabet.isNotEmpty()) extras.put(KEY_ALPHABET, s.alphabet)
            if (s.hasSocksAuth) extras.put(KEY_SOCKS_USER, s.socksUser).put(KEY_SOCKS_PASS, s.socksPass)
            return profile.copy(address = s.domain, port = 53, extraSettings = extras.toString())
        }

        /**
         * [fresh] (from a server install) with the phone-side choices of [old] kept: its resolvers, rate,
         * per-resolver setting and uTLS, and its SOCKS login when [fresh] carries none. The key, domain,
         * backup domains and query alphabet come from [fresh]. When [old]
         * is not a usable DNS tunnel profile, [fresh] is returned as it is.
         */
        fun carryOver(old: VlessProfile, fresh: VlessProfile): VlessProfile {
            val before = runCatching { settings(old) }.getOrNull() ?: return fresh
            val now = settings(fresh)
            return withSettings(fresh, now.copy(resolvers = before.resolvers, utls = before.utls, qps = before.qps,
                perResolver = before.perResolver,
                socksUser = if (now.hasSocksAuth) now.socksUser else before.socksUser,
                socksPass = if (now.hasSocksAuth) now.socksPass else before.socksPass))
        }

        /** Parses a `dnstt://` link; throws [IllegalArgumentException] with a user-facing message. */
        fun parse(link: String): VlessProfile {
            val trimmed = link.trim()
            require(trimmed.startsWith("$SCHEME://", ignoreCase = true)) { "Not a dnstt:// link." }
            val rest = trimmed.substring(SCHEME.length + 3)
            // The name may come from tools that write a space as '+'; everywhere else '+' is kept as it is.
            val name = rest.substringAfter('#', "").let { decode(it) }
            val beforeFragment = rest.substringBefore('#')
            val authority = beforeFragment.substringBefore('?').removeSuffix("/")
            val query = beforeFragment.substringAfter('?', "")
            require(authority.contains('@')) { "The link needs the server public key before @ and the tunnel domain after it." }
            val pubkey = decodeKeepPlus(authority.substringBefore('@'))
            val domain = decodeKeepPlus(authority.substringAfter('@'))
            val pairs = query.split('&').filter { it.isNotEmpty() }.map {
                decodeKeepPlus(it.substringBefore('=')).lowercase() to decodeKeepPlus(it.substringAfter('=', ""))
            }
            val params = pairs.toMap()
            // Resolvers in link order; none means Cloudflare's DoH.
            val resolvers = pairs.mapNotNull { (k, v) ->
                ResolverKind.values().firstOrNull { it.name.lowercase() == k }?.takeIf { v.isNotBlank() }?.let { it to v }
            }.ifEmpty { listOf(ResolverKind.DOH to DEFAULT_DOH) }
            val backups = params["domains"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val perResolver = params["perresolver"].let { it == "1" || it.equals("true", true) }
            val (kind, resolver) = resolvers.first()
            return profile(pubkey, domain, resolver, kind, name, params["utls"].orEmpty(), params["qps"].orEmpty(),
                resolvers.drop(1), backups, perResolver, params["alphabet"].orEmpty(),
                params["socksuser"].orEmpty(), params["sockspass"].orEmpty())
        }

        fun parseOrNull(link: String): VlessProfile? = runCatching { parse(link) }.getOrNull()

        /** A resolver as one line of the editor: a DoH URL, `tls://HOST:PORT` for DoT, or `HOST:PORT` for UDP. */
        fun resolverLine(r: Resolver): String = when (r.kind) {
            ResolverKind.DOH -> r.address
            ResolverKind.DOT -> "tls://${r.address}"
            ResolverKind.UDP -> r.address
        }

        /** Resolvers typed one per line (see [resolverLine]); `udp://` is accepted too. Not yet validated. */
        fun parseResolverLines(text: String): List<Pair<ResolverKind, String>> =
            text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
                when {
                    line.startsWith("https://", true) || line.startsWith("http://", true) -> ResolverKind.DOH to line
                    line.startsWith("tls://", true) -> ResolverKind.DOT to line.substring(6)
                    line.startsWith("udp://", true) -> ResolverKind.UDP to line.substring(6)
                    else -> ResolverKind.UDP to line
                }
            }

        /** The share link for a DNS tunnel profile. */
        fun toLink(profile: VlessProfile): String {
            val s = settings(profile)
            val query = StringBuilder(s.resolvers.joinToString("&") { "${it.kind.name.lowercase()}=${encode(it.address)}" })
            if (s.utls.isNotEmpty()) query.append("&utls=").append(encode(s.utls))
            if (s.qps != DEFAULT_QPS) query.append("&qps=").append(s.qps)
            if (s.perResolver) query.append("&perresolver=1")
            if (s.backupDomains.isNotEmpty()) query.append("&domains=").append(s.backupDomains.joinToString(",") { encode(it) })
            if (s.alphabet.isNotEmpty()) query.append("&alphabet=").append(s.alphabet)
            if (s.hasSocksAuth) query.append("&socksuser=").append(encode(s.socksUser))
                .append("&sockspass=").append(encode(s.socksPass))
            return "$SCHEME://${s.pubkey}@${s.domain}?$query#${encode(profile.name)}"
        }

        /** The validated settings stored in [profile]; throws with a user-facing message. */
        fun settings(profile: VlessProfile): Settings {
            val extras = ProfileExtras.read(profile)
            val kind = ResolverKind.values().firstOrNull { it.name.equals(extras.optString(KEY_RESOLVER_KIND), true) }
                ?: throw IllegalArgumentException("This DNS tunnel has no resolver type (doh, dot or udp).")
            val list = extras.optJSONArray(KEY_RESOLVERS)
            val resolvers = if (list == null || list.length() == 0) listOf(kind to extras.optString(KEY_RESOLVER)) else
                (0 until list.length()).map { i ->
                    val o = list.optJSONObject(i) ?: JSONObject()
                    val k = ResolverKind.values().firstOrNull { it.name.equals(o.optString("kind"), true) }
                        ?: throw IllegalArgumentException("A DNS tunnel resolver has no type (doh, dot or udp).")
                    k to o.optString("address")
                }
            val backups = extras.optJSONArray(KEY_BACKUP_DOMAINS)?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            return validate(
                extras.optString(KEY_PUBKEY), extras.optString(KEY_DOMAIN), resolvers,
                extras.optString(KEY_UTLS), extras.optString(KEY_QPS), backups, extras.optBoolean(KEY_PER_RESOLVER, false),
                extras.optString(KEY_ALPHABET), extras.optString(KEY_SOCKS_USER), extras.optString(KEY_SOCKS_PASS)
            )
        }

        fun command(s: Settings, executable: String, port: Int): List<String> {
            val args = mutableListOf(executable)
            for (r in s.resolvers) args += listOf(r.kind.flag, r.address)
            args += listOf("-pubkey", s.pubkey)
            if (s.utls.isNotEmpty()) args += listOf("-utls", s.utls)
            args += listOf("-qps", s.qps.coerceIn(1, MAX_QPS).toString())
            if (s.perResolver && s.resolvers.size > 1) args += "-qps-per-resolver"
            if (s.backupDomains.isNotEmpty()) args += listOf("-domains", s.backupDomains.joinToString(","))
            if (s.alphabet.isNotEmpty()) args += listOf("-alphabet", s.alphabet)
            args += listOf("-handshake-timeout", "${HANDSHAKE_TIMEOUT_S}s")
            args += listOf(s.domain, "127.0.0.1:$port")
            return args
        }

        fun validate(pubkey: String, domain: String, kind: ResolverKind, resolver: String, utls: String, qps: String = ""): Settings =
            validate(pubkey, domain, listOf(kind to resolver), utls, qps)

        fun validate(
            pubkey: String,
            domain: String,
            resolvers: List<Pair<ResolverKind, String>>,
            utls: String,
            qps: String = "",
            backupDomains: List<String> = emptyList(),
            perResolver: Boolean = false,
            alphabet: String = "",
            socksUser: String = "",
            socksPass: String = ""
        ): Settings {
            require(socksUser.isEmpty() == socksPass.isEmpty()) {
                "The SOCKS username and password must be provided together."
            }
            require(socksUser.length <= MAX_SOCKS_CREDENTIAL && socksPass.length <= MAX_SOCKS_CREDENTIAL &&
                socksUser.none { it.isISOControl() } && socksPass.none { it.isISOControl() }) {
                "The SOCKS login is not valid."
            }
            val key = pubkey.trim().lowercase()
            require(PUBKEY.matches(key)) { "The DNS tunnel server public key must be 64 hex digits." }
            val zone = domain.trim().trimEnd('.').lowercase()
            require(validDomain(zone)) { "The DNS tunnel domain is not a valid domain name." }
            val fingerprint = utls.trim()
            require(fingerprint.isEmpty() || UTLS.matches(fingerprint)) { "The uTLS setting is not valid." }
            val rate = if (qps.isBlank()) DEFAULT_QPS else qps.trim().toIntOrNull() ?: -1
            require(rate in 1..MAX_QPS) {
                "The DNS query rate must be 1 to $MAX_QPS per second; networks block more than about 5 a second."
            }
            require(resolvers.isNotEmpty()) { "Add at least one DNS resolver." }
            require(resolvers.size <= MAX_RESOLVERS) { "A DNS tunnel may use up to $MAX_RESOLVERS resolvers." }
            val list = resolvers.map { (k, v) -> Resolver(k, resolverAddress(k, v)) }
            require(list.distinct().size == list.size) { "The same resolver is listed twice." }
            val backups = backupDomains.map { it.trim().trimEnd('.').lowercase() }.filter { it.isNotEmpty() }
            require(backups.size <= MAX_BACKUP_DOMAINS) { "A DNS tunnel may have up to $MAX_BACKUP_DOMAINS backup domains." }
            backups.forEach { require(validDomain(it)) { "The backup domain $it is not a valid domain name." } }
            require((backups + zone).distinct().size == backups.size + 1) { "A backup domain repeats the tunnel domain or another backup." }
            return Settings(key, zone, list, fingerprint, rate, backups, perResolver && list.size > 1,
                normalizeAlphabet(alphabet), socksUser, socksPass)
        }

        /**
         * The resolver as dnstt-client takes it, with an IP-address host. Known DoH names become their
         * addresses; any other host name is refused, since looking it up would leak or loop.
         */
        fun resolverAddress(kind: ResolverKind, resolver: String): String {
            val value = resolver.trim()
            return when (kind) {
                ResolverKind.DOH -> {
                    require(value.startsWith("https://", ignoreCase = true)) { "A DoH resolver must be an https:// URL." }
                    val literal = DnsResolvers.literal(value)
                    require(DnsResolvers.isUsable(literal)) {
                        "The DoH resolver must use an IP address (for example https://1.1.1.1/dns-query), not a host name."
                    }
                    literal
                }
                ResolverKind.DOT, ResolverKind.UDP -> {
                    val (host, port) = splitHostPort(value.removePrefix("tls://").removePrefix("udp://"), kind.defaultPort)
                    require(host.isNotEmpty() && DnsResolvers.isUsable(host) && !host.startsWith("https://")) {
                        "The ${kind.name} resolver must be an IP address (for example 1.1.1.1), not a host name."
                    }
                    require(port in 1..65535) { "The ${kind.name} resolver port is not valid." }
                    if (host.contains(':')) "[$host]:$port" else "$host:$port"
                }
            }
        }

        private fun splitHostPort(value: String, defaultPort: Int): Pair<String, Int> {
            if (value.startsWith("[")) {
                val host = value.substring(1).substringBefore(']')
                val port = value.substringAfter("]", "").removePrefix(":")
                return host to (if (port.isEmpty()) defaultPort else port.toIntOrNull() ?: -1)
            }
            return when (value.count { it == ':' }) {
                0 -> value to defaultPort
                1 -> value.substringBefore(':') to (value.substringAfter(':').toIntOrNull() ?: -1)
                else -> value to defaultPort // a bare IPv6 address
            }
        }

        private fun validDomain(domain: String): Boolean {
            if (domain.isEmpty() || domain.length > 253) return false
            val labels = domain.split('.')
            return labels.size >= 2 && labels.all { LABEL.matches(it) }
        }

        private fun decode(value: String): String = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

        /** Percent-decoding that keeps a literal '+' (a password or DoH path may hold one); links from this app write a space as %20. */
        internal fun decodeKeepPlus(value: String): String = decode(value.replace("+", "%2B"))

        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}

