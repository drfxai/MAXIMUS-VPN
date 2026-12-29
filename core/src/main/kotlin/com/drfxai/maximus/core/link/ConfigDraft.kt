package com.drfxai.maximus.core.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

/**
 * The editable fields of a share-link config, as the Android Add server / Edit configuration screens show them
 * (server, credentials, transport, security, certificate). A draft is read from a stored config's share link and
 * written back as a share link, which the same parser then checks and turns into the sing-box outbound, so an edit
 * can never produce a config the importer would refuse. Query parameters the editor has no field for are kept.
 */
data class ConfigDraft(
    val protocol: String = "vless",
    val name: String = "",
    val address: String = "",
    val port: String = "443",
    /** UUID (VLESS/VMess), password (Trojan/SS/Hysteria2), uuid:password (TUIC), private key (WireGuard). */
    val secret: String = "",
    /** VMess cipher / Shadowsocks method / VLESS Encryption client key (empty for "none"). */
    val encryption: String = "",
    val flow: String = "",
    val network: String = "tcp",
    val host: String = "",
    val path: String = "",
    val serviceName: String = "",
    val xhttpMode: String = "",
    val security: String = "none",
    val fingerprint: String = "",
    /** TLS cipherSuites (`cs` in v2rayN / PattN links): Go TLS names, ':' or ',' separated; they apply with fp=unsafe. */
    val cipherSuites: String = "",
    val sni: String = "",
    val alpn: String = "",
    val allowInsecure: Boolean = false,
    val publicKey: String = "",
    val shortId: String = "",
    val spiderX: String = "",
    /** Hysteria2 obfs password, WireGuard peer public key + address. */
    val obfsPassword: String = "",
    val peerPublicKey: String = "",
    val localAddress: String = "",
    val extras: Map<String, String> = emptyMap(),
) {
    val portNumber: Int? get() = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    companion object {
        val PROTOCOLS = listOf("vless", "vmess", "trojan", "ss", "hysteria2", "tuic", "wireguard")
        val NETWORKS = listOf("tcp", "ws", "grpc", "httpupgrade", "http", "xhttp")
        val SECURITIES = listOf("none", "tls", "reality")
        val FINGERPRINTS = listOf("", "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized", "unsafe")
        val ALPNS = listOf("", "h2", "http/1.1", "h2,http/1.1", "h3")
        val FLOWS = listOf("", "xtls-rprx-vision")
        val SS_METHODS = listOf("aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305")
        val VMESS_CIPHERS = listOf("auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero")
        val XHTTP_MODES = listOf("", "auto", "packet-up", "stream-up", "stream-one")

        private val KNOWN = setOf("type", "security", "encryption", "flow", "host", "path", "servicename", "mode", "fp", "sni", "alpn",
            "allowinsecure", "insecure", "pbk", "sid", "spx", "obfs", "obfs-password", "publickey", "address", "headertype",
            "cs", "ciphersuites", "cipher_suites")

        fun blank(protocol: String): ConfigDraft = when (protocol) {
            "vmess" -> ConfigDraft(protocol = "vmess", encryption = "auto")
            "ss" -> ConfigDraft(protocol = "ss", encryption = "aes-256-gcm", port = "8388")
            "hysteria2" -> ConfigDraft(protocol = "hysteria2", security = "tls", network = "udp")
            "tuic" -> ConfigDraft(protocol = "tuic", security = "tls", network = "udp", alpn = "h3")
            "wireguard" -> ConfigDraft(protocol = "wireguard", port = "51820", network = "udp")
            "trojan" -> ConfigDraft(protocol = "trojan", security = "tls")
            else -> ConfigDraft(protocol = "vless", security = "reality", flow = "xtls-rprx-vision", fingerprint = "chrome")
        }

        private fun dec(s: String) = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

        /** Reads a draft from [link]; null when the link is not one the editor can show field by field. */
        fun fromLink(link: String): ConfigDraft? = runCatching {
            val text = link.trim()
            val scheme = text.substringBefore("://").lowercase()
            if (scheme == "vmess") return fromVmess(text)
            val proto = when (scheme) { "hy2" -> "hysteria2"; "wg" -> "wireguard"; else -> scheme }
            if (proto !in PROTOCOLS) return null
            val u = LinkUrl.parse(text)
            val q = u.query
            var secret = u.userInfo.orEmpty()
            var method = ""
            if (proto == "ss") {
                val raw = u.rawUserInfo.orEmpty()
                val plain = if (':' in dec(raw)) dec(raw) else runCatching { String(Base64.getUrlDecoder().decode(raw.trimEnd('=').padEnd((raw.trimEnd('=').length + 3) / 4 * 4, '=')), Charsets.UTF_8) }.getOrNull() ?: return null
                method = plain.substringBefore(':'); secret = plain.substringAfter(':')
            }
            ConfigDraft(
                protocol = proto, name = u.fragment.orEmpty(), address = u.host, port = u.portText.orEmpty(), secret = secret,
                encryption = if (proto == "ss") method else q["encryption"].orEmpty().takeIf { it != "none" }.orEmpty(),
                flow = q["flow"].orEmpty(), network = q["type"] ?: if (proto in setOf("hysteria2", "tuic", "wireguard")) "udp" else "tcp",
                host = q["host"].orEmpty(), path = q["path"].orEmpty(), serviceName = q["servicename"].orEmpty(), xhttpMode = q["mode"].orEmpty(),
                security = q["security"] ?: if (proto in setOf("trojan", "hysteria2", "tuic")) "tls" else "none",
                fingerprint = q["fp"].orEmpty(), sni = q["sni"].orEmpty(), alpn = q["alpn"].orEmpty(),
                cipherSuites = (q["cs"] ?: q["ciphersuites"] ?: q["cipher_suites"]).orEmpty(),
                allowInsecure = (q["allowinsecure"] ?: q["insecure"]).let { it == "1" || it == "true" },
                publicKey = q["pbk"].orEmpty(), shortId = q["sid"].orEmpty(), spiderX = q["spx"].orEmpty(),
                obfsPassword = q["obfs-password"].orEmpty(), peerPublicKey = q["publickey"].orEmpty(), localAddress = q["address"].orEmpty(),
                extras = q.filterKeys { it !in KNOWN },
            )
        }.getOrNull()

        private fun fromVmess(link: String): ConfigDraft? {
            val body = link.substring("vmess://".length).substringBefore('#')
            val decoded = runCatching { String(Base64.getDecoder().decode(body.trim().padEnd((body.trim().length + 3) / 4 * 4, '=')), Charsets.UTF_8) }.getOrNull()
                ?: runCatching { String(Base64.getUrlDecoder().decode(body.trim()), Charsets.UTF_8) }.getOrNull() ?: return null
            val o = runCatching { Json.parseToJsonElement(decoded).jsonObject }.getOrNull() ?: return null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.content?.trim().orEmpty()
            return ConfigDraft(protocol = "vmess", name = s("ps"), address = s("add"), port = s("port"), secret = s("id"),
                encryption = s("scy").ifEmpty { "auto" }, network = s("net").ifEmpty { "tcp" }, host = s("host"), path = s("path"),
                serviceName = if (s("net") == "grpc") s("path") else "", security = s("tls").ifEmpty { "none" }, sni = s("sni"), alpn = s("alpn"),
                fingerprint = s("fp"), extras = buildMap { s("aid").takeIf { it.isNotEmpty() && it != "0" }?.let { put("aid", it) } })
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** The share link for this draft (validated by [ShareLinkParser] in [check]). */
    fun toLink(): String {
        val p = portNumber ?: 0
        val hostPart = if (address.contains(':') && !address.startsWith("[")) "[${address.trim()}]" else address.trim()
        val label = name.trim().takeIf { it.isNotEmpty() }?.let { "#" + enc(it) } ?: ""
        if (protocol == "vmess") {
            val o = buildJsonObject {
                put("v", "2"); put("ps", name.trim()); put("add", address.trim()); put("port", p.toString()); put("id", secret.trim())
                put("aid", extras["aid"] ?: "0"); put("scy", encryption.ifBlank { "auto" }); put("net", network); put("type", "none")
                put("host", host.trim()); put("path", if (network == "grpc") serviceName.trim() else path.trim())
                put("tls", if (security == "tls") "tls" else ""); put("sni", sni.trim()); put("alpn", alpn.trim()); put("fp", fingerprint.trim())
            }
            return "vmess://" + Base64.getEncoder().encodeToString(o.toString().toByteArray(Charsets.UTF_8))
        }
        val q = linkedMapOf<String, String>()
        when (protocol) {
            "vless", "trojan" -> {
                // Keep a VLESS Encryption key as it was: writing "none" over it would save a config the server refuses.
                if (protocol == "vless") q["encryption"] = encryption.trim().ifEmpty { "none" }
                q["type"] = network
                q["security"] = security
                if (flow.isNotBlank()) q["flow"] = flow
                when (network) {
                    "grpc" -> if (serviceName.isNotBlank()) q["serviceName"] = serviceName.trim()
                    "tcp" -> Unit
                    else -> { if (host.isNotBlank()) q["host"] = host.trim(); if (path.isNotBlank()) q["path"] = path.trim(); if (network == "xhttp" && xhttpMode.isNotBlank()) q["mode"] = xhttpMode }
                }
                if (security != "none") { if (sni.isNotBlank()) q["sni"] = sni.trim(); if (fingerprint.isNotBlank()) q["fp"] = fingerprint.trim() }
                if (security == "tls") {
                    if (alpn.isNotBlank()) q["alpn"] = alpn.trim(); if (allowInsecure) q["allowInsecure"] = "1"
                    if (cipherSuites.isNotBlank()) q["cs"] = cipherSuites.trim()
                }
                if (security == "reality") { q["pbk"] = publicKey.trim(); if (shortId.isNotBlank()) q["sid"] = shortId.trim(); if (spiderX.isNotBlank()) q["spx"] = spiderX.trim() }
            }
            "hysteria2", "tuic" -> {
                if (sni.isNotBlank()) q["sni"] = sni.trim()
                if (alpn.isNotBlank()) q["alpn"] = alpn.trim()
                if (allowInsecure) q["insecure"] = "1"
                if (protocol == "hysteria2" && obfsPassword.isNotBlank()) { q["obfs"] = "salamander"; q["obfs-password"] = obfsPassword.trim() }
            }
            "wireguard" -> { q["publickey"] = peerPublicKey.trim(); if (localAddress.isNotBlank()) q["address"] = localAddress.trim() }
        }
        extras.forEach { (k, v) -> if (k !in q && k.lowercase() !in q.keys.map { it.lowercase() }) q[k] = v }
        val query = q.entries.joinToString("&") { (k, v) -> "$k=${enc(v)}" }.let { if (it.isEmpty()) "" else "?$it" }
        val user = when (protocol) {
            "ss" -> Base64.getUrlEncoder().withoutPadding().encodeToString("${encryption.trim()}:${secret.trim()}".toByteArray(Charsets.UTF_8))
            else -> enc(secret.trim()).replace("%3A", ":")
        }
        val scheme = protocol
        return "$scheme://$user@$hostPart:$p$query$label"
    }

    /** Why the draft cannot be saved, or null with the parsed config. */
    fun check(): Pair<String?, ParsedNode?> {
        if (address.isBlank()) return "Address is required." to null
        if (portNumber == null) return "Port must be between 1 and 65535." to null
        if (secret.isBlank()) return "The credential field is empty." to null
        if (security == "reality" && publicKey.isBlank() && protocol in setOf("vless", "trojan")) return "REALITY needs the server's public key (pbk)." to null
        return when (val r = ShareLinkParser.parse(toLink())) {
            is ParseResult.Ok -> null to r.node
            is ParseResult.Error -> r.reason to null
        }
    }
}

/** Reads the parts of a stored config that the editor can show when the config has no share link (sing-box JSON). */
object OutboundFields {
    private val json = Json { ignoreUnknownKeys = true }
    fun summary(outbound: String): Map<String, String> = runCatching {
        val o = json.parseToJsonElement(outbound).jsonObject
        buildMap {
            o["type"]?.jsonPrimitive?.content?.let { put("type", it) }
            o["server"]?.jsonPrimitive?.content?.let { put("server", it) }
            o["server_port"]?.jsonPrimitive?.content?.let { put("port", it) }
            (o["transport"] as? JsonObject)?.get("type")?.jsonPrimitive?.content?.let { put("transport", it) }
            (o["tls"] as? JsonObject)?.get("server_name")?.jsonPrimitive?.content?.let { put("sni", it) }
        }
    }.getOrDefault(emptyMap())
}
