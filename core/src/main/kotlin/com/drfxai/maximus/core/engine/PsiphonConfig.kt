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

    /** The notice Psiphon prints once at least one tunnel is up. */
    val TUNNEL_UP = Regex("\"Tunnels\".*\"count\":\\s*[1-9]")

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

    fun build(networkSettings: JsonObject, socksPort: Int, dataDir: String, region: String = "", upstream: Upstream? = null): JsonObject {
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
        if (code.matches(Regex("^[A-Z]{2}$"))) map["EgressRegion"] = JsonPrimitive(code)
        if (!map.containsKey("DNSResolverAlternateServers")) map["DNSResolverAlternateServers"] = JsonArray(DEFAULT_DNS_SERVERS.map(::JsonPrimitive))
        if (upstream != null) {
            require(upstream.port in 1..65535)
            val auth = if (upstream.username != null && upstream.password != null)
                "${enc(upstream.username)}:${enc(upstream.password)}@" else ""
            map["UpstreamProxyURL"] = JsonPrimitive("socks5://${auth}127.0.0.1:${upstream.port}")
            // Our own local hop (Lantern) is the upstream, so every server entry source may be dialed through it.
            map["UpstreamProxyAllowAllServerEntrySources"] = JsonPrimitive(true)
        }
        return JsonObject(map)
    }

    fun render(config: JsonObject): String = json.encodeToString(JsonObject.serializer(), config)

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
