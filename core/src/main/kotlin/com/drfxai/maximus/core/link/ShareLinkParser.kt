package com.drfxai.maximus.core.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest
import java.util.UUID

/**
 * Parses share links into sing-box outbounds (sing-box 1.14 option names):
 * vless://, vmess:// (v2rayN base64 JSON and the URL form), trojan://, ss:// (SIP002, plain and legacy base64),
 * hysteria2:// / hy2://, tuic://, wireguard:// / wg://.
 *
 * Errors never echo the link, because links carry credentials.
 */
object ShareLinkParser {
    /** Why a VLESS Encryption (post-quantum, mlkem768x25519plus) link cannot run here; shown on import. */
    const val VLESS_ENCRYPTION_UNSUPPORTED = "VLESS Encryption (post-quantum mlkem768x25519plus) needs an Xray-based client; " +
        "sing-box, which this app runs, does not implement it. Use the MAXIMUS Android app, or ask for a link with encryption=none."

    val SCHEMES = listOf("vless", "vmess", "trojan", "ss", "hysteria2", "hy2", "tuic", "wireguard", "wg")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isShareLink(text: String): Boolean {
        val scheme = text.trim().substringBefore("://", "").lowercase()
        return scheme in SCHEMES
    }

    fun parse(link: String): ParseResult = try {
        val trimmed = link.trim()
        val scheme = trimmed.substringBefore("://", "").lowercase()
        val node = when (scheme) {
            "vless" -> vless(LinkUrl.parse(trimmed))
            "vmess" -> vmess(trimmed)
            "trojan" -> trojan(LinkUrl.parse(trimmed))
            "ss" -> shadowsocks(trimmed)
            "hysteria2", "hy2" -> hysteria2(LinkUrl.parse(trimmed))
            "tuic" -> tuic(LinkUrl.parse(trimmed))
            "wireguard", "wg" -> wireguard(LinkUrl.parse(trimmed))
            "" -> throw LinkParseException("not a share link")
            else -> throw LinkParseException("unsupported scheme $scheme://")
        }
        ParseResult.Ok(node)
    } catch (e: LinkParseException) {
        ParseResult.Error(e.message ?: "invalid link")
    } catch (e: RuntimeException) {
        ParseResult.Error("invalid link")
    }

    // ---- VLESS ----

    private fun vless(u: LinkUrl): ParsedNode {
        val host = requireHost(u.host)
        val port = u.port()
        val id = u.userInfo?.takeIf { it.isNotBlank() } ?: throw LinkParseException("missing VLESS id")
        val security = u.q("security")?.lowercase() ?: "none"
        val encryption = u.q("encryption")?.trim()?.ifEmpty { null } ?: "none"
        // VLESS Encryption (Xray-core#5067) is an Xray protocol layer that sing-box does not implement. Refuse it by
        // name: the server rejects plain VLESS, so dropping the key would only produce a config that never connects.
        if (encryption.lowercase().startsWith("mlkem768x25519plus"))
            throw LinkParseException(VLESS_ENCRYPTION_UNSUPPORTED)
        if (!encryption.equals("none", ignoreCase = true)) throw LinkParseException("VLESS encryption '${encryption.take(40)}' is not supported by sing-box")
        val tls = tls(security, u, host)
        val transport = transport(u.q("type") ?: "tcp", u, host)
        val flow = u.q("flow")?.takeIf { it.isNotBlank() }
        if (flow != null && flow != "xtls-rprx-vision" && flow != "xtls-rprx-vision-udp443")
            throw LinkParseException("VLESS flow '$flow' is not supported by sing-box")
        if (flow != null && transport != null) throw LinkParseException("VLESS flow needs the TCP transport")
        val outbound = buildJsonObject {
            put("type", "vless")
            put("server", host)
            put("server_port", port)
            put("uuid", toUuid(id))
            if (flow != null) put("flow", "xtls-rprx-vision")
            put("packet_encoding", u.q("packetencoding")?.lowercase()?.takeIf { it in setOf("xudp", "packetaddr", "none") }
                ?.takeIf { it != "none" } ?: "xudp")
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        return ParsedNode(name(u.fragment, "VLESS", host, port), NodeProtocol.VLESS, host, port, outbound,
            cdnTransport = cdn(tls, transport))
    }

    // ---- VMess ----

    private fun vmess(link: String): ParsedNode {
        val body = link.trim().substring("vmess://".length)
        val payload = body.substringBefore('#')
        val decoded = decodeBase64TextLenient(payload)
        if (decoded != null && decoded.trimStart().startsWith("{")) return vmessJson(decoded, body.substringAfter('#', "").ifEmpty { null })
        // URL form: vmess://uuid@host:port?type=ws&security=tls...
        val u = LinkUrl.parse(link)
        val host = requireHost(u.host)
        val port = u.port()
        val id = u.userInfo?.takeIf { it.isNotBlank() } ?: throw LinkParseException("missing VMess id")
        val tls = tls(u.q("security") ?: "none", u, host)
        val transport = transport(u.q("type") ?: "tcp", u, host)
        val outbound = buildJsonObject {
            put("type", "vmess"); put("server", host); put("server_port", port)
            put("uuid", toUuid(id))
            put("security", vmessCipher(u.q("encryption", "scy")))
            put("alter_id", u.q("aid", "alterid")?.toIntOrNull() ?: 0)
            put("packet_encoding", "xudp")
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        return ParsedNode(name(u.fragment, "VMess", host, port), NodeProtocol.VMESS, host, port, outbound, cdnTransport = cdn(tls, transport))
    }

    private fun vmessJson(text: String, fragment: String?): ParsedNode {
        val obj = runCatching { json.parseToJsonElement(text) as JsonObject }.getOrNull()
            ?: throw LinkParseException("VMess link is not valid JSON")
        fun s(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content?.trim()?.ifEmpty { null }
        val host = requireHost(s("add") ?: throw LinkParseException("missing VMess address"))
        val port = (obj["port"] as? JsonPrimitive)?.let { it.intOrNull ?: it.content.trim().toIntOrNull() }
            ?: throw LinkParseException("invalid port")
        if (port !in 1..65535) throw LinkParseException("port out of range")
        val id = s("id") ?: throw LinkParseException("missing VMess id")
        // Re-use the URL helpers by building the equivalent query.
        val query = buildMap {
            s("host")?.let { put("host", it) }
            s("path")?.let { put("path", it) }
            s("sni")?.let { put("sni", it) }
            s("alpn")?.let { put("alpn", it) }
            s("fp")?.let { put("fp", it) }
            s("type")?.let { put("headertype", it) }
            s("allowInsecure")?.let { put("allowinsecure", it) }
            if (s("net") == "grpc") s("path")?.let { put("servicename", it) }
        }
        val u = LinkUrl.parse("vmess://x@h:1?" + query.entries.joinToString("&") { (k, v) -> k + "=" + encodeQuery(v) })
        val tlsMode = when (s("tls")?.lowercase()) { "tls" -> "tls"; "reality" -> "reality"; else -> "none" }
        val tls = tls(tlsMode, u, host)
        val transport = transport(s("net") ?: "tcp", u, host)
        val outbound = buildJsonObject {
            put("type", "vmess"); put("server", host); put("server_port", port)
            put("uuid", toUuid(id))
            put("security", vmessCipher(s("scy")))
            put("alter_id", s("aid")?.toIntOrNull() ?: 0)
            put("packet_encoding", "xudp")
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        val name = s("ps") ?: fragment?.let(LinkUrl::percentDecode)
        return ParsedNode(name(name, "VMess", host, port), NodeProtocol.VMESS, host, port, outbound, cdnTransport = cdn(tls, transport))
    }

    private fun vmessCipher(value: String?): String {
        val v = value?.lowercase()?.ifEmpty { null } ?: return "auto"
        return if (v in setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-ctr")) v
        else throw LinkParseException("VMess security '$v' is not supported")
    }

    // ---- Trojan ----

    private fun trojan(u: LinkUrl): ParsedNode {
        val host = requireHost(u.host)
        val port = u.port()
        val password = u.userInfo?.takeIf { it.isNotEmpty() } ?: throw LinkParseException("missing Trojan password")
        val security = u.q("security")?.lowercase() ?: "tls"
        val tls = tls(security, u, host)
        val transport = transport(u.q("type") ?: "tcp", u, host)
        val outbound = buildJsonObject {
            put("type", "trojan"); put("server", host); put("server_port", port)
            put("password", password)
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        return ParsedNode(name(u.fragment, "Trojan", host, port), NodeProtocol.TROJAN, host, port, outbound, cdnTransport = cdn(tls, transport))
    }

    // ---- Shadowsocks ----

    val SS_METHODS = setOf(
        "none", "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "aes-128-ctr", "aes-192-ctr", "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
        "rc4-md5", "chacha20-ietf", "xchacha20",
    )

    private fun shadowsocks(link: String): ParsedNode {
        var body = link.trim().substring("ss://".length)
        val fragment = body.substringAfter('#', "").ifEmpty { null }
        body = body.substringBefore('#')
        val beforeQuery = body.substringBefore('?')
        // Legacy form: ss://base64(method:password@host:port)
        if ('@' !in beforeQuery) {
            val decoded = decodeBase64TextLenient(beforeQuery.trimEnd('/')) ?: throw LinkParseException("invalid Shadowsocks link")
            val rebuilt = "ss://" + decoded.substringBeforeLast('@').let(::encodeUserInfo) + "@" + decoded.substringAfterLast('@') +
                (body.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }) + (fragment?.let { "#$it" } ?: "")
            if ('@' !in decoded) throw LinkParseException("invalid Shadowsocks link")
            return shadowsocksUrl(LinkUrl.parse(rebuilt), plainUserInfo = true)
        }
        return shadowsocksUrl(LinkUrl.parse(link.trim()), plainUserInfo = false)
    }

    private fun shadowsocksUrl(u: LinkUrl, plainUserInfo: Boolean): ParsedNode {
        val host = requireHost(u.host)
        val port = u.port()
        val raw = u.rawUserInfo ?: throw LinkParseException("missing Shadowsocks credentials")
        val userInfo: String = if (plainUserInfo) LinkUrl.percentDecode(raw) else {
            val decodedRaw = LinkUrl.percentDecode(raw)
            // SIP002: base64url(method:password), or (2022 methods) percent-encoded method:password.
            if (':' in decodedRaw && decodedRaw.substringBefore(':').lowercase() in SS_METHODS) decodedRaw
            else decodeBase64TextLenient(decodedRaw)?.takeIf { ':' in it } ?: throw LinkParseException("invalid Shadowsocks credentials")
        }
        val method = userInfo.substringBefore(':').lowercase()
        val password = userInfo.substringAfter(':', "")
        if (method !in SS_METHODS) throw LinkParseException("Shadowsocks method '$method' is not supported")
        if (password.isEmpty() && method != "none") throw LinkParseException("missing Shadowsocks password")
        val plugin = u.q("plugin")?.let { spec ->
            val name = spec.substringBefore(';').trim()
            val opts = spec.substringAfter(';', "")
            val mapped = when (name) {
                "obfs-local", "simple-obfs" -> "obfs-local"
                "v2ray-plugin" -> "v2ray-plugin"
                else -> throw LinkParseException("Shadowsocks plugin '$name' is not supported")
            }
            mapped to opts
        }
        val outbound = buildJsonObject {
            put("type", "shadowsocks"); put("server", host); put("server_port", port)
            put("method", method); put("password", password)
            if (plugin != null) { put("plugin", plugin.first); put("plugin_opts", plugin.second) }
        }
        return ParsedNode(name(u.fragment, "Shadowsocks", host, port), NodeProtocol.SHADOWSOCKS, host, port, outbound)
    }

    // ---- Hysteria2 ----

    private fun hysteria2(u: LinkUrl): ParsedNode {
        val host = requireHost(u.host)
        val port = u.port()
        val password = u.userInfo ?: u.q("auth", "password") ?: ""
        val hops = buildList {
            u.portText?.split(',')?.drop(1)?.forEach { add(portRange(it)) }
            u.portText?.split(',')?.firstOrNull()?.takeIf { '-' in it }?.let { add(portRange(it)) }
            u.q("mport")?.split(',')?.filter { it.isNotBlank() }?.forEach { add(portRange(it)) }
        }.distinct()
        val obfs = u.q("obfs")?.lowercase()?.takeIf { it != "none" }
        if (obfs != null && obfs != "salamander") throw LinkParseException("Hysteria2 obfs '$obfs' is not supported")
        val outbound = buildJsonObject {
            put("type", "hysteria2"); put("server", host); put("server_port", port)
            if (hops.isNotEmpty()) putJsonArray("server_ports") { hops.forEach { add(JsonPrimitive(it)) } }
            if (password.isNotEmpty()) put("password", password)
            if (obfs != null) putJsonObject("obfs") {
                put("type", "salamander")
                put("password", u.q("obfs-password", "obfs_password") ?: throw LinkParseException("missing Hysteria2 obfs password"))
            }
            put("tls", tlsObject(u, host, defaultAlpn = listOf("h3"), forceAlpn = false, quic = true))
        }
        return ParsedNode(name(u.fragment, "Hysteria2", host, port), NodeProtocol.HYSTERIA2, host, port, outbound)
    }

    private fun portRange(text: String): String {
        val t = text.trim()
        val parts = t.split('-', ':')
        val a = parts[0].toIntOrNull(); val b = parts.getOrNull(1)?.toIntOrNull() ?: a
        if (a == null || b == null || a !in 1..65535 || b !in 1..65535 || b < a || parts.size > 2)
            throw LinkParseException("invalid port range")
        return "$a:$b"
    }

    // ---- TUIC ----

    private fun tuic(u: LinkUrl): ParsedNode {
        val host = requireHost(u.host)
        val port = u.port()
        val info = u.userInfo ?: throw LinkParseException("missing TUIC credentials")
        val uuid = info.substringBefore(':')
        val password = info.substringAfter(':', "").ifEmpty { u.q("password") ?: "" }
        if (runCatching { UUID.fromString(uuid) }.isFailure) throw LinkParseException("TUIC id is not a UUID")
        val cc = u.q("congestion_control", "congestion")?.lowercase() ?: "bbr"
        if (cc !in setOf("cubic", "new_reno", "bbr")) throw LinkParseException("TUIC congestion control '$cc' is not supported")
        val relay = u.q("udp_relay_mode")?.lowercase() ?: "native"
        if (relay !in setOf("native", "quic")) throw LinkParseException("TUIC UDP relay mode '$relay' is not supported")
        val outbound = buildJsonObject {
            put("type", "tuic"); put("server", host); put("server_port", port)
            put("uuid", uuid.lowercase()); put("password", password)
            put("congestion_control", cc); put("udp_relay_mode", relay)
            put("tls", tlsObject(u, host, defaultAlpn = listOf("h3"), forceAlpn = false,
                disableSni = truthy(u.q("disable_sni")), quic = true))
        }
        return ParsedNode(name(u.fragment, "TUIC", host, port), NodeProtocol.TUIC, host, port, outbound)
    }

    // ---- WireGuard (sing-box endpoint) ----

    private fun wireguard(u: LinkUrl): ParsedNode {
        val host = requireHost(u.host)
        val port = u.port()
        val privateKey = (u.userInfo?.takeIf { it.isNotBlank() } ?: u.q("privatekey", "private_key", "pk", "secretkey"))
            ?.let(::wgKey) ?: throw LinkParseException("missing WireGuard private key")
        val publicKey = u.q("publickey", "public_key", "peer_public_key", "peerpublickey")?.let(::wgKey)
            ?: throw LinkParseException("missing WireGuard peer public key")
        val psk = u.q("presharedkey", "pre_shared_key", "psk")?.let(::wgKey)
        val addresses = (u.q("address", "local_address", "ip", "addresses") ?: throw LinkParseException("missing WireGuard address"))
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { a -> if ('/' in a) a else if (':' in a) "$a/128" else "$a/32" }
        if (addresses.isEmpty()) throw LinkParseException("missing WireGuard address")
        val reserved = u.q("reserved")?.let { r ->
            val parts = r.split(',').map { it.trim().toIntOrNull() }
            if (parts.size != 3 || parts.any { it == null || it !in 0..255 }) {
                // Some links carry reserved bytes as base64 of 3 bytes.
                decodeBase64Lenient(r)?.takeIf { it.size == 3 }?.map { it.toInt() and 0xff }
                    ?: throw LinkParseException("invalid WireGuard reserved bytes")
            } else parts.map { it!! }
        }
        val mtu = u.q("mtu")?.toIntOrNull()?.takeIf { it in 576..9000 } ?: 1408
        val outbound = buildJsonObject {
            put("type", "wireguard")
            put("mtu", mtu)
            putJsonArray("address") { addresses.forEach { add(JsonPrimitive(it)) } }
            put("private_key", privateKey)
            putJsonArray("peers") {
                add(buildJsonObject {
                    put("address", host); put("port", port)
                    put("public_key", publicKey)
                    if (psk != null) put("pre_shared_key", psk)
                    putJsonArray("allowed_ips") { add(JsonPrimitive("0.0.0.0/0")); add(JsonPrimitive("::/0")) }
                    u.q("keepalive", "persistent_keepalive_interval")?.toIntOrNull()?.let { put("persistent_keepalive_interval", it) }
                    if (reserved != null) putJsonArray("reserved") { reserved.forEach { add(JsonPrimitive(it)) } }
                })
            }
        }
        return ParsedNode(name(u.fragment, "WireGuard", host, port), NodeProtocol.WIREGUARD, host, port, outbound, endpoint = true)
    }

    private fun wgKey(text: String): String {
        val bytes = decodeBase64Lenient(text.trim()) ?: throw LinkParseException("invalid WireGuard key")
        if (bytes.size != 32) throw LinkParseException("invalid WireGuard key")
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }

    // ---- shared pieces ----

    private val FINGERPRINTS = setOf("chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized")

    /** The tls object for vless/vmess/trojan, or null for security=none. */
    private fun tls(security: String, u: LinkUrl, host: String): JsonObject? = when (security.lowercase()) {
        "none", "" -> null
        "tls", "xtls" -> tlsObject(u, host, defaultAlpn = emptyList(), forceAlpn = false)
        "reality" -> {
            val pbk = u.q("pbk", "publickey", "public_key") ?: throw LinkParseException("REALITY link has no public key")
            if (decodeBase64Lenient(pbk)?.size != 32) throw LinkParseException("invalid REALITY public key")
            val sid = u.q("sid", "shortid", "short_id") ?: ""
            if (sid.length > 16 || !sid.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) throw LinkParseException("invalid REALITY short id")
            buildJsonObject {
                put("enabled", true)
                put("server_name", u.q("sni", "servername", "peer") ?: throw LinkParseException("REALITY link has no server name (sni)"))
                putJsonObject("utls") { put("enabled", true); put("fingerprint", fingerprint(u.q("fp")) ?: "chrome") }
                putJsonObject("reality") { put("enabled", true); put("public_key", pbk); put("short_id", sid.lowercase()) }
            }
        }
        else -> throw LinkParseException("security '$security' is not supported")
    }

    private fun tlsObject(u: LinkUrl, host: String, defaultAlpn: List<String>, forceAlpn: Boolean, disableSni: Boolean = false, quic: Boolean = false): JsonObject = buildJsonObject {
        put("enabled", true)
        val sni = u.q("sni", "servername", "peer") ?: host.takeUnless { isIpLiteral(it) }
        if (disableSni) put("disable_sni", true)
        if (sni != null) put("server_name", sni)
        val insecure = truthy(u.q("allowinsecure", "insecure", "allow_insecure", "skip-cert-verify"))
        if (insecure) put("insecure", true)
        val alpn = u.q("alpn")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() } ?: defaultAlpn
        if (alpn.isNotEmpty() || forceAlpn) putJsonArray("alpn") { alpn.forEach { add(JsonPrimitive(it)) } }
        // uTLS shapes TCP TLS hellos only; QUIC protocols (Hysteria2, TUIC) use their own.
        if (!quic) fingerprint(u.q("fp"))?.let { fp -> putJsonObject("utls") { put("enabled", true); put("fingerprint", fp) } }
        // cipherSuites ("cs" in v2rayN/PattN links): Go TLS names, colon- or comma-separated. uTLS fixes its own
        // suites, so they apply with fp=unsafe (plain Go TLS, as PattN does for sing-box) or no fingerprint.
        if (!quic) cipherSuites(u.q("cs", "ciphersuites", "cipher_suites"))?.let { list -> putJsonArray("cipher_suites") { list.forEach { add(JsonPrimitive(it)) } } }
        // Hysteria2 links pin the certificate's SHA-256, which sing-box cannot check. With normal certificate
        // verification the pin is only extra; with verification turned off it is the only check, so refuse then
        // rather than connect with no server authentication at all.
        if (insecure && u.q("pinsha256", "pin_sha256") != null)
            throw LinkParseException("certificate pinning (pinSHA256) with insecure TLS is not supported")
    }

    /** Go crypto/tls cipher suite names, e.g. TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256; anything else is dropped. */
    fun cipherSuites(raw: String?): List<String>? =
        raw?.split(':', ',', ' ')?.map { it.trim() }?.filter { Regex("^TLS_[A-Z0-9_]{6,80}$").matches(it) }?.distinct()?.takeIf { it.isNotEmpty() }

    private fun fingerprint(fp: String?): String? {
        val v = fp?.lowercase()?.trim()?.ifEmpty { null } ?: return null
        // "unsafe" (Xray/PattN): no uTLS hello at all, the standard Go TLS stack (sing-box's uTLS has no such name).
        if (v == "none" || v == "unsafe") return null
        return if (v in FINGERPRINTS) v else "chrome"
    }

    private fun transport(typeRaw: String, u: LinkUrl, host: String): JsonObject? {
        val type = typeRaw.lowercase().trim()
        val hostHeader = u.q("host")
        var path = u.q("path") ?: "/"
        return when (type) {
            "tcp", "raw", "", "none" -> {
                val header = u.q("headertype")?.lowercase()
                if (header != null && header != "none") throw LinkParseException("TCP header obfuscation '$header' is not supported by sing-box")
                null
            }
            "ws", "websocket" -> buildJsonObject {
                put("type", "ws")
                var earlyData = u.q("ed")?.toIntOrNull()
                if (path.contains("?ed=")) {
                    earlyData = path.substringAfter("?ed=").takeWhile { it.isDigit() }.toIntOrNull() ?: earlyData
                    path = path.substringBefore("?ed=")
                }
                put("path", if (path.startsWith("/")) path else "/$path")
                if (hostHeader != null) putJsonObject("headers") { put("Host", hostHeader) }
                if (earlyData != null && earlyData > 0) {
                    put("max_early_data", earlyData); put("early_data_header_name", "Sec-WebSocket-Protocol")
                }
            }
            "grpc" -> buildJsonObject {
                put("type", "grpc")
                put("service_name", u.q("servicename", "service_name") ?: u.q("path")?.trim('/') ?: "")
            }
            "http", "h2" -> buildJsonObject {
                put("type", "http")
                hostHeader?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let { hosts ->
                    putJsonArray("host") { hosts.forEach { add(JsonPrimitive(it)) } }
                }
                put("path", path)
            }
            "httpupgrade" -> buildJsonObject {
                put("type", "httpupgrade")
                if (hostHeader != null) put("host", hostHeader)
                put("path", path)
            }
            "quic" -> buildJsonObject { put("type", "quic") }
            else -> throw LinkParseException("transport '$type' is not supported by sing-box")
        }
    }

    private fun cdn(tls: JsonObject?, transport: JsonObject?): Boolean {
        val t = (transport?.get("type") as? JsonPrimitive)?.content ?: return false
        return tls != null && tls["reality"] == null && t in setOf("ws", "grpc", "httpupgrade", "http")
    }

    private fun requireHost(host: String): String {
        val h = host.trim()
        if (h.isEmpty()) throw LinkParseException("missing server address")
        if (h.any { it.isWhitespace() || it == '/' || it == '@' }) throw LinkParseException("invalid server address")
        return h
    }

    fun isIpLiteral(host: String): Boolean =
        host.contains(':') || host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))

    private fun truthy(v: String?) = v != null && v.lowercase() in setOf("1", "true", "yes")

    private fun name(fragment: String?, protocol: String, host: String, port: Int): String =
        fragment?.trim()?.take(120)?.ifEmpty { null } ?: "$protocol $host:$port"

    /** Xray's rule for VLESS/VMess ids that are not UUIDs: 1-30 bytes map to a name-based UUID (v5, nil namespace). */
    fun toUuid(id: String): String {
        val trimmed = id.trim()
        runCatching { return UUID.fromString(trimmed).toString().takeIf { trimmed.length == 36 }!! }
        val bytes = trimmed.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > 30) throw LinkParseException("id is not a UUID")
        val sha = MessageDigest.getInstance("SHA-1").apply { update(ByteArray(16)); update(bytes) }.digest()
        sha[6] = ((sha[6].toInt() and 0x0f) or 0x50).toByte()
        sha[8] = ((sha[8].toInt() and 0x3f) or 0x80).toByte()
        val hex = sha.take(16).joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    private fun encodeQuery(v: String): String = buildString {
        v.toByteArray(Charsets.UTF_8).forEach { b ->
            val c = b.toInt() and 0xff
            if (c.toChar().isLetterOrDigit() && c < 128 || c.toChar() in "-._~/") append(c.toChar()) else append("%%%02X".format(c))
        }
    }

    private fun encodeUserInfo(v: String): String = encodeQuery(v).replace("/", "%2F")

    internal fun element(text: String): JsonElement = json.parseToJsonElement(text)

    @Suppress("unused")
    private fun JsonArray.strings() = map { it.jsonPrimitive.content }
}
