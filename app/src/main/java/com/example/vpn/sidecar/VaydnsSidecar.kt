package com.example.vpn.sidecar

import com.example.data.model.AppSettings
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * A DNS tunnel through vaydns-client (net2share/vaydns v0.4.1, CC0-1.0), in VayDNS's own wire format (no
 * -dnstt-compat). VayDNS started as a fork of dnstt and keeps its shape: one local TCP port carried to the server
 * inside DNS queries; the server forwards it to a SOCKS5 server, which Xray uses as its only proxy. It may check a
 * login, carried by the profile like a dnstt profile's.
 *
 * Why a second DNS-tunnel engine beside dnstt: the MAXIMUS dnstt client keeps every query under a strict per-second
 * cap over all resolvers together (about 4-7 KB/s), while VayDNS spreads queries over many resolvers at once, rests a
 * silent one by itself, moves to TCP/53 where UDP is dropped or forged, and repeats data a filter dropped in another
 * form. The same server and resolvers carried 66-150 KB/s with stock VayDNS against ~7 KB/s through patched dnstt.
 * So a VayDNS profile gets [DEFAULT_RESOLVERS] (the Iranian resolvers that reach tunnel zones from inside Iran, then
 * the public ones) when its link names none, and no query cap unless the link asks for one.
 *
 * vaydns-client usage at the pinned version:
 * `vaydns-client (-udp ADDR | -tcp ADDR | -doh URL | -dot ADDR)... -pubkey HEX -domain NAME -listen ADDR
 *  [-rps N] [-rps-per-resolver N] [-record-type T] [-max-qname-len N] [-utls SPEC]`; it logs `session XXXXXXXX ready`
 * once the Noise handshake with the server is done.
 *
 * Link format, chosen for this app (resolver parameters repeat, in order of preference):
 * `vaydns://<server public key hex>@<tunnel domain>?udp=<ip[:port]>|tcp=<ip[:port]>|doh=<url>|dot=<ip[:port]>[&...]
 *  [&rps=<n>][&perresolver=<n>][&record=<type>][&qname=<101-253>][&utls=<spec>][&socksuser=<u>&sockspass=<p>]#<name>`
 */
class VaydnsSidecar : SidecarEngine {
    override val id: String = ID
    override val binary: String = BINARY

    override fun handles(profile: VlessProfile): Boolean =
        ProfileExtras.read(profile).optString(KEY_ENGINE) == ENGINE_MARKER

    override fun problem(profile: VlessProfile): String? = runCatching { settings(profile) }.exceptionOrNull()?.message

    override fun prepare(profile: VlessProfile, settings: AppSettings, context: SidecarContext): SidecarLaunch {
        require(context.upstreamSocks == null) { "VayDNS cannot skip a requested carrier hop" }
        val s = settings(profile)
        return SidecarLaunch(
            command = command(s, context.executable.absolutePath, context.socksPort),
            readyTimeoutMs = READY_TIMEOUT_MS,
            readyLine = READY_LINE,
            socksAuth = s.hasSocksAuth,
            socksUserOverride = s.socksUser.takeIf { s.hasSocksAuth },
            socksPassOverride = s.socksPass.takeIf { s.hasSocksAuth },
            // vaydns-client never sees the SOCKS login (only Xray has it), so its log is safe to keep.
            logOutput = true
        )
    }

    enum class ResolverKind(val flag: String, val defaultPort: Int) {
        UDP("-udp", 53), TCP("-tcp", 53), DOH("-doh", 443), DOT("-dot", 853)
    }

    data class Resolver(val kind: ResolverKind, val address: String)

    data class Settings(
        val pubkey: String,
        val domain: String,
        val resolvers: List<Resolver>,
        /** Queries a second over all resolvers together; 0 = no cap. */
        val rps: Int = 0,
        /** Queries a second per resolver; 0 = none of its own. */
        val rpsPerResolver: Int = 0,
        val recordType: String = "",
        /** -max-qname-len; 0 keeps the client's default (101). */
        val maxQname: Int = 0,
        val utls: String = "",
        val socksUser: String = "",
        val socksPass: String = ""
    ) {
        val hasSocksAuth: Boolean get() = socksUser.isNotEmpty() && socksPass.isNotEmpty()
        override fun toString(): String =
            "Settings(domain=$domain, resolvers=${resolvers.size}, rps=$rps/$rpsPerResolver, hasSocksAuth=$hasSocksAuth)"
    }

    companion object {
        const val ID = "vaydns"
        const val BINARY = "vaydns"
        const val SCHEME = "vaydns"
        const val ENGINE_MARKER = "vaydns"
        const val VERSION = "v0.4.1"
        const val KEY_ENGINE = "engine"
        const val KEY_PUBKEY = "pubkey"
        const val KEY_DOMAIN = "domain"
        const val KEY_RESOLVERS = "resolvers"
        const val KEY_RPS = "rps"
        const val KEY_RPS_PER_RESOLVER = "rpsPerResolver"
        const val KEY_RECORD = "recordType"
        const val KEY_QNAME = "maxQname"
        const val KEY_UTLS = "utls"
        const val KEY_SOCKS_USER = "socksUser"
        const val KEY_SOCKS_PASS = "socksPass"
        const val MAX_RESOLVERS = 24
        const val MAX_RPS = 1000
        /** vaydns-client keeps a session through outages; the first handshake still has to come in this window. */
        const val READY_TIMEOUT_MS = 25_000L
        val READY_LINE = Regex("session [0-9a-f]{8} ready")
        val RECORD_TYPES = setOf("txt", "null", "cname", "a", "aaaa", "mx", "ns", "srv", "caa", "private", "https", "ptr")

        /**
         * Iranian resolvers tried for tunnel zones, best first by the Iran relay test of 2027-01-02 04:41 +0330:
         * 85.15.1.14 and 2.189.44.44 answered intermittently, 217.218.155.155 was not measured, 178.22.122.100 and
         * 185.51.200.2 failed (kept last: they answered on other networks and the ladder drops what fails here).
         */
        val IRAN_RESOLVERS = listOf("85.15.1.14", "2.189.44.44", "217.218.155.155", "178.22.122.100", "185.51.200.2")
        /** 8.8.8.8 was the only resolver stable from the Iran relay in that test. */
        val PUBLIC_RESOLVERS = listOf("8.8.8.8", "1.1.1.1", "9.9.9.9")

        /**
         * Resolvers for a link that names none, in the order the relay test supports: 8.8.8.8 (stable), the two
         * intermittent Iranian ones, the unmeasured ones, then the two that failed; TCP/53 via 8.8.8.8 last.
         * vaydns-client uses every one it is given and rests a silent one by itself.
         */
        val DEFAULT_ORDER: List<String> = listOf("8.8.8.8", "85.15.1.14", "2.189.44.44", "217.218.155.155", "1.1.1.1", "9.9.9.9",
            "178.22.122.100", "185.51.200.2")
        val DEFAULT_RESOLVERS: List<Resolver> =
            DEFAULT_ORDER.map { Resolver(ResolverKind.UDP, "$it:53") } + listOf(Resolver(ResolverKind.TCP, "8.8.8.8:53"))

        private val PUBKEY = Regex("^[0-9a-fA-F]{64}$")
        private val UTLS = Regex("^[A-Za-z0-9_.,*]{1,200}$")

        fun profile(
            pubkey: String,
            domain: String,
            resolvers: List<Pair<ResolverKind, String>> = emptyList(),
            name: String = "",
            rps: String = "",
            rpsPerResolver: String = "",
            recordType: String = "",
            maxQname: String = "",
            utls: String = "",
            socksUser: String = "",
            socksPass: String = ""
        ): VlessProfile {
            val s = validate(pubkey, domain, resolvers, rps, rpsPerResolver, recordType, maxQname, utls, socksUser, socksPass)
            return withSettings(VlessProfile(name = "", address = s.domain, port = 53, uuid = ""), s).copy(
                name = name.trim().ifEmpty { "VayDNS ${s.domain}" },
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.MIXED
            )
        }

        fun withSettings(profile: VlessProfile, s: Settings): VlessProfile {
            val extras = JSONObject(ProfileExtras.read(profile).toString())
            for (k in listOf(KEY_RESOLVERS, KEY_RPS, KEY_RPS_PER_RESOLVER, KEY_RECORD, KEY_QNAME, KEY_UTLS, KEY_SOCKS_USER, KEY_SOCKS_PASS)) extras.remove(k)
            extras.put(KEY_ENGINE, ENGINE_MARKER).put(KEY_PUBKEY, s.pubkey).put(KEY_DOMAIN, s.domain)
                .put(KEY_RESOLVERS, JSONArray(s.resolvers.map { JSONObject().put("kind", it.kind.name.lowercase()).put("address", it.address) }))
            if (s.rps > 0) extras.put(KEY_RPS, s.rps)
            if (s.rpsPerResolver > 0) extras.put(KEY_RPS_PER_RESOLVER, s.rpsPerResolver)
            if (s.recordType.isNotEmpty()) extras.put(KEY_RECORD, s.recordType)
            if (s.maxQname > 0) extras.put(KEY_QNAME, s.maxQname)
            if (s.utls.isNotEmpty()) extras.put(KEY_UTLS, s.utls)
            if (s.hasSocksAuth) extras.put(KEY_SOCKS_USER, s.socksUser).put(KEY_SOCKS_PASS, s.socksPass)
            return profile.copy(address = s.domain, port = 53, extraSettings = extras.toString())
        }

        fun settings(profile: VlessProfile): Settings {
            val e = ProfileExtras.read(profile)
            require(e.optString(KEY_ENGINE) == ENGINE_MARKER) { "Not a VayDNS profile." }
            val list = e.optJSONArray(KEY_RESOLVERS) ?: JSONArray()
            val resolvers = (0 until list.length()).map { i ->
                val o = list.optJSONObject(i) ?: JSONObject()
                val k = ResolverKind.values().firstOrNull { it.name.equals(o.optString("kind"), true) }
                    ?: throw IllegalArgumentException("A VayDNS resolver has no type (udp, tcp, doh or dot).")
                k to o.optString("address")
            }
            return validate(e.optString(KEY_PUBKEY), e.optString(KEY_DOMAIN), resolvers,
                e.optInt(KEY_RPS, 0).takeIf { it > 0 }?.toString().orEmpty(),
                e.optInt(KEY_RPS_PER_RESOLVER, 0).takeIf { it > 0 }?.toString().orEmpty(),
                e.optString(KEY_RECORD), e.optInt(KEY_QNAME, 0).takeIf { it > 0 }?.toString().orEmpty(),
                e.optString(KEY_UTLS), e.optString(KEY_SOCKS_USER), e.optString(KEY_SOCKS_PASS))
        }

        fun validate(
            pubkey: String,
            domain: String,
            resolvers: List<Pair<ResolverKind, String>>,
            rps: String = "",
            rpsPerResolver: String = "",
            recordType: String = "",
            maxQname: String = "",
            utls: String = "",
            socksUser: String = "",
            socksPass: String = ""
        ): Settings {
            val key = pubkey.trim().lowercase()
            require(PUBKEY.matches(key)) { "The VayDNS server public key must be 64 hex digits." }
            val zone = CottenDnsSidecar.domain(domain)
            require(socksUser.isEmpty() == socksPass.isEmpty()) { "The SOCKS username and password must be provided together." }
            require(socksUser.length <= 255 && socksPass.length <= 255 && socksUser.none { it.isISOControl() } &&
                socksPass.none { it.isISOControl() }) { "The SOCKS login is not valid." }
            val list = (if (resolvers.isEmpty()) DEFAULT_RESOLVERS else resolvers.map { (k, v) -> Resolver(k, address(k, v)) })
            require(list.size <= MAX_RESOLVERS) { "A VayDNS tunnel may use up to $MAX_RESOLVERS resolvers." }
            require(list.distinct().size == list.size) { "The same resolver is listed twice." }
            fun rate(v: String, what: String): Int {
                if (v.isBlank()) return 0
                val n = v.trim().toIntOrNull() ?: -1
                require(n in 0..MAX_RPS) { "The VayDNS $what must be 0 to $MAX_RPS queries a second." }
                return n
            }
            val record = recordType.trim().lowercase()
            require(record.isEmpty() || record in RECORD_TYPES || record.toIntOrNull() in 65280..65534) { "Unknown DNS record type $record." }
            val qname = if (maxQname.isBlank()) 0 else maxQname.trim().toIntOrNull() ?: -1
            require(qname == 0 || qname in 40..253) { "The query name length must be 40 to 253." }
            val fp = utls.trim()
            require(fp.isEmpty() || UTLS.matches(fp)) { "The uTLS setting is not valid." }
            return Settings(key, zone, list, rate(rps, "query rate"), rate(rpsPerResolver, "per-resolver rate"), record, qname, fp,
                socksUser, socksPass)
        }

        /** The resolver as vaydns-client takes it: IP-address hosts only (a lookup of its own would leak or loop). */
        fun address(kind: ResolverKind, value: String): String = when (kind) {
            ResolverKind.DOH -> DnsttSidecar.resolverAddress(DnsttSidecar.ResolverKind.DOH, value)
            ResolverKind.DOT -> DnsttSidecar.resolverAddress(DnsttSidecar.ResolverKind.DOT, value)
            ResolverKind.UDP -> DnsttSidecar.resolverAddress(DnsttSidecar.ResolverKind.UDP, value.removePrefix("udp://"))
            ResolverKind.TCP -> DnsttSidecar.resolverAddress(DnsttSidecar.ResolverKind.UDP, value.removePrefix("tcp://"))
        }

        fun command(s: Settings, executable: String, port: Int): List<String> {
            val args = mutableListOf(executable)
            for (r in s.resolvers) args += listOf(r.kind.flag, r.address)
            args += listOf("-pubkey", s.pubkey, "-domain", s.domain, "-listen", "127.0.0.1:$port")
            if (s.rps > 0) args += listOf("-rps", s.rps.toString())
            if (s.rpsPerResolver > 0) args += listOf("-rps-per-resolver", s.rpsPerResolver.toString())
            if (s.recordType.isNotEmpty()) args += listOf("-record-type", s.recordType)
            if (s.maxQname > 0) args += listOf("-max-qname-len", s.maxQname.toString())
            if (s.utls.isNotEmpty()) args += listOf("-utls", s.utls)
            return args
        }

        /** Parses a `vaydns://` link; throws [IllegalArgumentException] with a user-facing message. */
        fun parse(link: String): VlessProfile {
            val trimmed = link.trim()
            require(trimmed.startsWith("$SCHEME://", ignoreCase = true)) { "Not a vaydns:// link." }
            val rest = trimmed.substring(SCHEME.length + 3)
            val name = decode(rest.substringAfter('#', ""))
            val before = rest.substringBefore('#')
            val authority = before.substringBefore('?').removeSuffix("/")
            require(authority.contains('@')) { "The link needs the server public key before @ and the tunnel domain after it." }
            val pairs = before.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.map {
                DnsttSidecar.decodeKeepPlus(it.substringBefore('=')).lowercase() to DnsttSidecar.decodeKeepPlus(it.substringAfter('=', ""))
            }
            val params = pairs.toMap()
            val resolvers = pairs.mapNotNull { (k, v) ->
                ResolverKind.values().firstOrNull { it.name.lowercase() == k }?.takeIf { v.isNotBlank() }?.let { it to v }
            }
            return profile(DnsttSidecar.decodeKeepPlus(authority.substringBefore('@')), DnsttSidecar.decodeKeepPlus(authority.substringAfter('@')),
                resolvers, name, params["rps"].orEmpty(), params["perresolver"].orEmpty(), params["record"].orEmpty(),
                params["qname"].orEmpty(), params["utls"].orEmpty(), params["socksuser"].orEmpty(), params["sockspass"].orEmpty())
        }

        fun toLink(profile: VlessProfile): String {
            val s = settings(profile)
            val q = StringBuilder(s.resolvers.joinToString("&") { "${it.kind.name.lowercase()}=${encode(it.address)}" })
            if (s.rps > 0) q.append("&rps=").append(s.rps)
            if (s.rpsPerResolver > 0) q.append("&perresolver=").append(s.rpsPerResolver)
            if (s.recordType.isNotEmpty()) q.append("&record=").append(s.recordType)
            if (s.maxQname > 0) q.append("&qname=").append(s.maxQname)
            if (s.utls.isNotEmpty()) q.append("&utls=").append(encode(s.utls))
            if (s.hasSocksAuth) q.append("&socksuser=").append(encode(s.socksUser)).append("&sockspass=").append(encode(s.socksPass))
            return "$SCHEME://${s.pubkey}@${s.domain}?$q#${encode(profile.name)}"
        }

        /** [profile] with its resolvers replaced by [ips] (UDP, plus TCP/53 for those in [tcpToo]); null if it cannot be built. */
        fun withResolverIps(profile: VlessProfile, ips: List<String>, tcpToo: Collection<String> = emptyList(), maxQname: Int? = null): VlessProfile? =
            runCatching {
                val s = settings(profile)
                val list = (ips.map { Resolver(ResolverKind.UDP, address(ResolverKind.UDP, it)) } +
                    ips.filter { it in tcpToo }.map { Resolver(ResolverKind.TCP, address(ResolverKind.TCP, it)) })
                    .distinct().take(MAX_RESOLVERS)
                require(list.isNotEmpty())
                withSettings(profile, s.copy(resolvers = list, maxQname = maxQname ?: s.maxQname))
            }.getOrNull()

        private fun decode(value: String): String = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
