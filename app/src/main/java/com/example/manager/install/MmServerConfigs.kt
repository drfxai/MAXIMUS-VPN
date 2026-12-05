package com.example.manager.install

import org.json.JSONArray
import org.json.JSONObject

/** Which protocols a sing-box server carries, with their ports and secrets. */
data class MmSingBoxSpec(
    val realityPort: Int? = 443,
    val hysteria2Port: Int? = null,
    val tuicPort: Int? = null,
    val trojanPort: Int? = null,
    val uuid: String,
    val reality: MmSecrets.RealityKeys,
    val shortId: String,
    /** The site REALITY borrows its TLS from; must speak TLS 1.3 and HTTP/2. */
    val realitySni: String = "www.microsoft.com",
    /** The name on the self-signed certificate Hysteria2, TUIC and Trojan use (the phone pins it). */
    val certName: String = "www.bing.com",
    val hy2Password: String,
    val hy2Obfs: String,
    val tuicPassword: String,
    val trojanPassword: String
) {
    val needsCert: Boolean get() = hysteria2Port != null || tuicPort != null || trojanPort != null
    val tcpPorts: List<Int> get() = listOfNotNull(realityPort, trojanPort)
    val udpPorts: List<Int> get() = listOfNotNull(hysteria2Port, tuicPort)
    override fun toString(): String = "MmSingBoxSpec(reality=$realityPort, hy2=$hysteria2Port, tuic=$tuicPort, trojan=$trojanPort)"

    init {
        val all = tcpPorts.map { "tcp$it" } + udpPorts.map { "udp$it" }
        require(all.size == all.toSet().size) { "Two protocols use the same port" }
        require(all.isNotEmpty()) { "Choose at least one protocol" }
        (tcpPorts + udpPorts).forEach { require(it in 1..65535) { "Invalid port $it" } }
        require(MmInstallScripts.DOMAIN.matches(realitySni) && MmInstallScripts.DOMAIN.matches(certName)) { "Invalid server name" }
    }
}

object MmServerConfigs {
    const val SINGBOX_DIR = "/etc/maximus-manager/sing-box"
    const val XRAY_DIR = "/etc/maximus-manager/xray"

    /** sing-box 1.14 server configuration for [spec]; certificate files are made on the server. */
    fun singBox(spec: MmSingBoxSpec): JSONObject {
        val inbounds = JSONArray()
        fun certTls(alpn: List<String>?) = JSONObject().put("enabled", true).put("server_name", spec.certName)
            .put("certificate_path", "$SINGBOX_DIR/cert.pem").put("key_path", "$SINGBOX_DIR/key.pem")
            .apply { if (alpn != null) put("alpn", JSONArray(alpn)) }
        spec.realityPort?.let { port ->
            inbounds.put(JSONObject().put("type", "vless").put("tag", "vless-reality").put("listen", "::").put("listen_port", port)
                .put("users", JSONArray().put(JSONObject().put("name", "maximus").put("uuid", spec.uuid).put("flow", "xtls-rprx-vision")))
                .put("tls", JSONObject().put("enabled", true).put("server_name", spec.realitySni)
                    .put("reality", JSONObject().put("enabled", true)
                        .put("handshake", JSONObject().put("server", spec.realitySni).put("server_port", 443))
                        .put("private_key", spec.reality.privateKey)
                        .put("short_id", JSONArray().put(spec.shortId)))))
        }
        spec.hysteria2Port?.let { port ->
            inbounds.put(JSONObject().put("type", "hysteria2").put("tag", "hysteria2").put("listen", "::").put("listen_port", port)
                .put("users", JSONArray().put(JSONObject().put("name", "maximus").put("password", spec.hy2Password)))
                .apply { if (spec.hy2Obfs.isNotEmpty()) put("obfs", JSONObject().put("type", "salamander").put("password", spec.hy2Obfs)) }
                .put("tls", certTls(listOf("h3"))))
        }
        spec.tuicPort?.let { port ->
            inbounds.put(JSONObject().put("type", "tuic").put("tag", "tuic").put("listen", "::").put("listen_port", port)
                .put("users", JSONArray().put(JSONObject().put("name", "maximus").put("uuid", spec.uuid).put("password", spec.tuicPassword)))
                .put("congestion_control", "bbr")
                .put("tls", certTls(listOf("h3"))))
        }
        spec.trojanPort?.let { port ->
            inbounds.put(JSONObject().put("type", "trojan").put("tag", "trojan").put("listen", "::").put("listen_port", port)
                .put("users", JSONArray().put(JSONObject().put("name", "maximus").put("password", spec.trojanPassword)))
                .put("tls", certTls(listOf("h2", "http/1.1"))))
        }
        return JSONObject()
            .put("log", JSONObject().put("level", "warn").put("timestamp", true))
            .put("inbounds", inbounds)
            .put("outbounds", JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject().put("rules", JSONArray().put(JSONObject().put("ip_is_private", true).put("action", "reject")))
                .put("final", "direct"))
    }

    fun singBoxLinks(host: String, spec: MmSingBoxSpec, certPin: String, label: String): List<String> = buildList {
        spec.realityPort?.let { add(MmClientLinks.vlessReality(host, it, spec.uuid, spec.reality.publicKey, spec.shortId, spec.realitySni, "$label · REALITY")) }
        spec.hysteria2Port?.let { add(MmClientLinks.hysteria2(host, it, spec.hy2Password, spec.certName, certPin, spec.hy2Obfs, "$label · Hysteria2")) }
        spec.tuicPort?.let { add(MmClientLinks.tuic(host, it, spec.uuid, spec.tuicPassword, spec.certName, certPin, "$label · TUIC")) }
        spec.trojanPort?.let { add(MmClientLinks.trojan(host, it, spec.trojanPassword, spec.certName, certPin, "$label · Trojan")) }
    }

    /** Xray server: VLESS + REALITY + Vision on [port]. */
    fun xrayReality(port: Int, uuid: String, keys: MmSecrets.RealityKeys, shortId: String, sni: String): JSONObject {
        require(port in 1..65535)
        require(MmInstallScripts.DOMAIN.matches(sni)) { "Invalid server name" }
        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(JSONObject()
                .put("tag", "vless-reality").put("listen", "0.0.0.0").put("port", port).put("protocol", "vless")
                .put("settings", JSONObject().put("clients", JSONArray().put(JSONObject().put("id", uuid).put("flow", "xtls-rprx-vision").put("email", "maximus")))
                    .put("decryption", "none"))
                .put("streamSettings", JSONObject().put("network", "tcp").put("security", "reality")
                    .put("realitySettings", JSONObject().put("show", false).put("dest", "$sni:443").put("target", "$sni:443").put("xver", 0)
                        .put("serverNames", JSONArray().put(sni)).put("privateKey", keys.privateKey).put("shortIds", JSONArray().put(shortId))))
                .put("sniffing", JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")).put("routeOnly", true))))
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
                .put(JSONObject().put("protocol", "blackhole").put("tag", "block")))
            .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject().put("type", "field").put("ip", JSONArray(PRIVATE_NETS)).put("outboundTag", "block"))))
    }

    /** Private and local ranges clients must not reach through the server (no geo files needed). */
    val PRIVATE_NETS = listOf("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
        "192.168.0.0/16", "::1/128", "fc00::/7", "fe80::/10")

    /** A 3X-UI inbound (settings, streamSettings, sniffing) for VLESS + REALITY + Vision. */
    fun xuiRealityInbound(uuid: String, keys: MmSecrets.RealityKeys, shortId: String, sni: String): Triple<JSONObject, JSONObject, JSONObject> {
        val settings = JSONObject().put("clients", JSONArray().put(JSONObject().put("id", uuid).put("flow", "xtls-rprx-vision")
            .put("email", "maximus-${MmSecrets.token(6).lowercase()}").put("limitIp", 0).put("totalGB", 0).put("expiryTime", 0)
            .put("enable", true).put("tgId", 0).put("subId", MmSecrets.token(16).lowercase()).put("comment", "").put("reset", 0)))
            .put("decryption", "none").put("fallbacks", JSONArray())
        val stream = JSONObject().put("network", "tcp").put("security", "reality").put("externalProxy", JSONArray())
            .put("realitySettings", JSONObject().put("show", false).put("xver", 0).put("dest", "$sni:443").put("target", "$sni:443")
                .put("serverNames", JSONArray().put(sni)).put("privateKey", keys.privateKey).put("minClient", "").put("maxClient", "")
                .put("maxTimediff", 0).put("shortIds", JSONArray().put(shortId))
                .put("settings", JSONObject().put("publicKey", keys.publicKey).put("fingerprint", "chrome").put("serverName", "").put("spiderX", "/")))
            .put("tcpSettings", JSONObject().put("acceptProxyProtocol", false).put("header", JSONObject().put("type", "none")))
        val sniffing = JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")).put("metadataOnly", false).put("routeOnly", false)
        return Triple(settings, stream, sniffing)
    }

    /** Marzban's Xray config with one VLESS + REALITY inbound, tagged as the user create call expects. */
    fun marzbanXray(port: Int, keys: MmSecrets.RealityKeys, shortId: String, sni: String): JSONObject = JSONObject()
        .put("log", JSONObject().put("loglevel", "warning"))
        .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject().put("ip", JSONArray().put("geoip:private")).put("outboundTag", "BLOCK").put("type", "field"))))
        .put("inbounds", JSONArray().put(JSONObject().put("tag", MARZBAN_INBOUND).put("listen", "0.0.0.0").put("port", port).put("protocol", "vless")
            .put("settings", JSONObject().put("clients", JSONArray()).put("decryption", "none"))
            .put("streamSettings", JSONObject().put("network", "tcp").put("tcpSettings", JSONObject()).put("security", "reality")
                .put("realitySettings", JSONObject().put("show", false).put("dest", "$sni:443").put("xver", 0)
                    .put("serverNames", JSONArray().put(sni)).put("privateKey", keys.privateKey).put("shortIds", JSONArray().put(shortId))))
            .put("sniffing", JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")))))
        .put("outbounds", JSONArray().put(JSONObject().put("protocol", "freedom").put("tag", "DIRECT")).put(JSONObject().put("protocol", "blackhole").put("tag", "BLOCK")))

    const val MARZBAN_INBOUND = "VLESS TCP REALITY"
}
