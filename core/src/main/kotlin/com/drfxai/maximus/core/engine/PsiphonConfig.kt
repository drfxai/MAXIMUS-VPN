package com.drfxai.maximus.core.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder

/**
 * The config file Psiphon's ConsoleClient reads on Windows: the bundled public network settings plus what this
 * connection decides. Same rules as the Android app's PsiphonSidecar.buildConfig (local fields replaced, no upgrade
 * download, no split tunnel, diagnostic notices on, chain hop through Lantern's authenticated SOCKS).
 */
object PsiphonConfig {
    private val json = Json { prettyPrint = true }
    val REQUIRED = listOf("PropagationChannelId", "SponsorId")
    val DEFAULT_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")

    /** Fields the app decides (compared case-insensitively). */
    private val LOCAL_FIELDS = listOf(
        "LocalSocksProxyPort", "LocalHttpProxyPort", "DisableLocalSocksProxy", "DisableLocalHTTPProxy",
        "DataRootDirectory", "MigrateDataStoreDirectory", "ListenInterface", "UseUnixDomainSockets",
        "LocalSocksProxyUnixPath", "LocalHttpProxyUnixPath", "EgressRegion", "EnableUpgradeDownload",
        "UpgradeDownloadURLs", "UpgradeDownloadClientVersionHeader", "UseNoticeFiles", "DisableTunnels",
        "UpstreamProxyURL", "UpstreamProxyUrl", "UpstreamProxyAllowAllServerEntrySources", "NetworkID",
        "EmitDiagnosticNetworkParameters", "EmitSensitiveNetworkParameters", "EmitDiagnosticNotices",
        "SplitTunnelOwnRegion", "SplitTunnelRegions",
    ).map { it.lowercase() }.toSet()

    /**
     * The notice Psiphon prints once at least one tunnel is up: `{"data":{"count":1},"noticeType":"Tunnels",...}`.
     * The count comes before the notice type, so the old pattern ("Tunnels" then "count") never matched: on the real-PC
     * test (2026-12-01) Psiphon and Shir o Khorshid over Lantern had an ActiveTunnel in about 2 s, yet the helper waited out
     * the whole budget and reported PSIPHON_NO_TUNNEL / ENGINE_TIMEOUT. Matches either field order.
     */
    val TUNNEL_UP = Regex("^(?=.*\"noticeType\":\\s*\"Tunnels\")(?=.*\"count\":\\s*[1-9]).*")

    /** Null when the settings can run Psiphon; otherwise why not. */
    fun incompleteReason(settings: JsonObject): String? {
        REQUIRED.firstOrNull { (settings[it] as? JsonPrimitive)?.content.isNullOrBlank() }?.let { return "Psiphon settings are missing $it" }
        val lists = listOf("RemoteServerListURLs", "ObfuscatedServerListRootURLs").any { (settings[it] as? JsonArray)?.isNotEmpty() == true }
        if (!lists) return "Psiphon settings have no server list address"
        if ((settings["RemoteServerListSignaturePublicKey"] as? JsonPrimitive)?.content.isNullOrBlank())
            return "Psiphon settings are missing RemoteServerListSignaturePublicKey"
        return null
    }

    data class Upstream(val port: Int, val username: String?, val password: String?)

    /**
     * Shir o Khorshid's CDN edge option (its FrontedMeekCDNScanSpec): IPv4 addresses or CIDRs of CDN edges to try for
     * fronted meek, and optional SNI names. Plain Psiphon ignores these fields.
     */
    data class CdnEdge(val ips: List<String>, val sniNames: List<String> = emptyList())

    /** Parses the user's CDN edge box (IPv4/CIDR, space/comma/line separated, max 100); null when empty or invalid. */
    fun parseCdnEdge(ipsText: String, sniText: String = ""): Result<CdnEdge?> {
        fun split(t: String) = t.split(Regex("[\\s,;]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val ips = split(ipsText); val names = split(sniText).map { it.lowercase().trimEnd('.') }
        if (ips.size > 100 || names.size > 100) return Result.failure(IllegalArgumentException("at most 100 addresses or names"))
        val v4 = Regex("^((25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1?\\d?\\d)(/([0-9]|[12][0-9]|3[0-2]))?$")
        ips.firstOrNull { !v4.matches(it) }?.let { return Result.failure(IllegalArgumentException("not an IPv4 address or CIDR: $it")) }
        val host = Regex("^(?!-)[a-z0-9-]{1,63}(?<!-)(\\.(?!-)[a-z0-9-]{1,63}(?<!-))+$")
        names.firstOrNull { !host.matches(it) }?.let { return Result.failure(IllegalArgumentException("not a host name: $it")) }
        if (names.isNotEmpty() && ips.isEmpty()) return Result.failure(IllegalArgumentException("custom SNI names need at least one CDN edge IP"))
        return Result.success(if (ips.isEmpty()) null else CdnEdge(ips, names))
    }

    /**
     * Psiphon's CDN-fronted meek protocols (psiphon-tunnel-core common/protocol), as Android's PsiphonSidecar: the tunnel
     * and the server-list fetch go to a CDN edge, so a network that drops Psiphon server addresses still sees CDN traffic.
     */
    val FRONTED_PROTOCOLS = listOf("FRONTED-MEEK-OSSH", "FRONTED-MEEK-HTTP-OSSH", "FRONTED-MEEK-QUIC-OSSH")
    /** TCP transports only (no QUIC or refraction), for the ladder's TCP-only steps. */
    val TCP_PROTOCOLS = listOf("SSH", "OSSH", "TLS-OSSH", "SHADOWSOCKS-OSSH", "UNFRONTED-MEEK-OSSH",
        "UNFRONTED-MEEK-HTTPS-OSSH", "UNFRONTED-MEEK-SESSION-TICKET-OSSH", "FRONTED-MEEK-OSSH", "FRONTED-MEEK-HTTP-OSSH")

    /**
     * [tcpOnly]: TCP protocols only. [fronted]: only [FRONTED_PROTOCOLS] (TCP ones when [tcpOnly]); the egress region is
     * never pinned then (few regions host fronted servers) and tactics may not narrow the set again.
     */
    fun build(networkSettings: JsonObject, socksPort: Int, dataDir: String, region: String = "", upstream: Upstream? = null,
              cdnEdge: CdnEdge? = null, shirokhorshid: Boolean = false, tcpOnly: Boolean = false, fronted: Boolean = false): JsonObject {
        require(socksPort in 1..65535)
        val map = LinkedHashMap(networkSettings.filterKeys { it.lowercase() !in LOCAL_FIELDS })
        map["LocalSocksProxyPort"] = JsonPrimitive(socksPort)
        map["DisableLocalHTTPProxy"] = JsonPrimitive(true)
        map["DataRootDirectory"] = JsonPrimitive(dataDir)
        map["EnableUpgradeDownload"] = JsonPrimitive(false)
        map["SplitTunnelOwnRegion"] = JsonPrimitive(false)
        map["EmitDiagnosticNetworkParameters"] = JsonPrimitive(false)
        map["EmitSensitiveNetworkParameters"] = JsonPrimitive(false)
        map["EmitDiagnosticNotices"] = JsonPrimitive(true)
        if (!map.containsKey("ClientPlatform")) map["ClientPlatform"] = JsonPrimitive("Windows")
        val code = region.trim().uppercase()
        if (code.matches(Regex("^[A-Z]{2}$")) && !fronted) map["EgressRegion"] = JsonPrimitive(code)
        if (!map.containsKey("DNSResolverAlternateServers")) map["DNSResolverAlternateServers"] = JsonArray(DEFAULT_DNS_SERVERS.map(::JsonPrimitive))
        if (upstream != null) {
            require(upstream.port in 1..65535)
            val auth = if (upstream.username != null && upstream.password != null)
                "${enc(upstream.username)}:${enc(upstream.password)}@" else ""
            map["UpstreamProxyURL"] = JsonPrimitive("socks5://${auth}127.0.0.1:${upstream.port}")
            // Our own local hop (Lantern) is the upstream, so every server entry source may be dialed through it.
            map["UpstreamProxyAllowAllServerEntrySources"] = JsonPrimitive(true)
        }
        if (shirokhorshid) {
            map.keys.removeAll { it.equals("FrontedMeekCDNScanSpec", true) || it.equals("FrontedMeekCDNScanUseBuiltInSpec", true) }
            map["FrontedMeekCDNScanUseBuiltInSpec"] = JsonPrimitive(true)
            if (cdnEdge != null) map["FrontedMeekCDNScanSpec"] = kotlinx.serialization.json.buildJsonObject {
                put("IPCandidates", JsonArray(cdnEdge.ips.map(::JsonPrimitive)))
                if (cdnEdge.sniNames.isNotEmpty()) put("SNIServerNames", JsonArray(cdnEdge.sniNames.map(::JsonPrimitive)))
            }
        }
        if (fronted || tcpOnly) {
            val previous = map.entries.firstOrNull { it.key.equals("LimitTunnelProtocols", true) }?.value as? JsonArray
            val restricted = previous?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
            map.keys.removeAll { k -> listOf("InitialLimitTunnelProtocols", "InitialLimitTunnelProtocolsCandidateCount", "TunnelProtocol", "LimitTunnelProtocols").any { it.equals(k, true) } }
            val protocols = if (fronted) {
                val base = (if (restricted.isEmpty()) FRONTED_PROTOCOLS else restricted.filter { it in FRONTED_PROTOCOLS }).ifEmpty { FRONTED_PROTOCOLS }
                if (tcpOnly) base.filter { it in TCP_PROTOCOLS } else base
            } else {
                (if (restricted.isEmpty()) TCP_PROTOCOLS else restricted.filter { it in TCP_PROTOCOLS }).ifEmpty { TCP_PROTOCOLS }
            }
            map["LimitTunnelProtocols"] = JsonArray(protocols.map(::JsonPrimitive))
            if (fronted) map["DisableTactics"] = JsonPrimitive(true)
        }
        return JsonObject(map)
    }

    fun render(config: JsonObject): String = json.encodeToString(JsonObject.serializer(), config)

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
