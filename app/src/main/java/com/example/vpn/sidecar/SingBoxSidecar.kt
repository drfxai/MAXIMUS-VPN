package com.example.vpn.sidecar

import com.example.data.model.AppSettings
import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A separately distributed sing-box process; Xray retains TUN, DNS and traffic protection. */
object SingBoxSidecar : SidecarEngine {
    override val id = "sing-box"
    override val binary = "singbox"
    const val VERSION = "1.14.13"

    override fun handles(profile: VlessProfile): Boolean = profile.profileType != ProfileType.XRAY_JSON &&
        (profile.engineType == EngineType.SING_BOX || ProfileExtras.read(profile).optString("engine") == id)

    /** Refuse lossy conversions. In particular a leaf certificate pin is NOT an SPKI pin. */
    fun conversionProblem(p: VlessProfile): String? = when {
        p.profileType != ProfileType.VLESS || p.rawConfig.isNotBlank() -> "Raw engine configurations cannot be converted to sing-box."
        p.protocolType !in setOf(ProtocolType.VLESS, ProtocolType.VMESS, ProtocolType.TROJAN, ProtocolType.SHADOWSOCKS,
            ProtocolType.HTTP, ProtocolType.SOCKS5) -> "This protocol has no normalized sing-box adapter."
        p.address.isBlank() || p.port !in 1..65535 ||
            (p.uuid.isBlank() && p.protocolType !in setOf(ProtocolType.HTTP, ProtocolType.SOCKS5)) -> "Missing sing-box server, port or credentials."
        p.protocolType in setOf(ProtocolType.HTTP, ProtocolType.SOCKS5) && !p.transport.equals("tcp", true) ->
            "HTTP and SOCKS proxies require a TCP transport."
        p.protocolType == ProtocolType.SOCKS5 && p.security.lowercase() !in setOf("", "none") ->
            "SOCKS5 proxy TLS requires the original engine."
        p.protocolType == ProtocolType.HTTP && p.security.equals("reality", true) ->
            "HTTP proxies do not support REALITY in this adapter."
        p.transport.lowercase() !in setOf("tcp", "ws", "grpc", "httpupgrade") -> "This transport must remain on its original engine."
        p.security.lowercase() !in setOf("", "none", "tls", "reality") -> "Unsupported sing-box security mode."
        p.allowInsecure || p.pinnedPeerCertSha256.isNotBlank() || p.verifyPeerCertByName.isNotBlank() -> "Certificate pin semantics require the original Xray engine."
        p.finalMask.isNotBlank() || p.echSockopt.isNotBlank() || p.echConfigList.isNotBlank() || p.fakeSniPool.isNotBlank() -> "Xray masking and ECH settings cannot be discarded during engine selection."
        p.fingerprint.equals("unsafe", true) -> "The unsafe fingerprint is not supported by this sing-box adapter."
        p.headerType.isNotBlank() && !p.headerType.equals("none", true) -> "TCP header settings require Xray."
        ProfileExtras.read(p).let { it.has(ProfileExtras.MLDSA65_VERIFY) || it.has("engine") && it.optString("engine") != id } -> "Engine-specific settings require their original engine."
        ProfileExtras.read(p).keys().asSequence().any { it !in setOf("engine", "alterId", "coreLocked", "subscriptionPresetCore", "subscriptionAutoExcluded") } -> "Unrecognized protocol extras require the original engine."
        p.security.equals("reality", true) && (p.publicKey.isBlank() || p.sni.isBlank()) -> "REALITY requires a public key and SNI."
        p.flow.isNotBlank() && (p.protocolType != ProtocolType.VLESS || p.flow != "xtls-rprx-vision") -> "Unsupported flow."
        p.protocolType == ProtocolType.VLESS && !p.encryption.let { it.isBlank() || it == "none" } -> "VLESS encryption requires Xray."
        else -> null
    }

    override fun problem(profile: VlessProfile): String? = conversionProblem(profile)

    /**
     * sing-box (1.14.4 and 1.15.0-alpha.13, common/tls/reality_client.go) removes X25519MLKEM768 from the
     * uTLS curves and key shares of every REALITY ClientHello. Xray REALITY servers v26.9.8+ treat such a
     * hello as a foreign client (XTLS/Xray-core#7259, "for sing-box: cannot connect"), so REALITY stays on
     * the bundled Xray core, which sends the post-quantum share.
     */
    const val REALITY_PQ_PROBLEM = "sing-box strips the post-quantum key share that Xray REALITY servers v26.9.8+ require; REALITY stays on Xray."

    /**
     * [conversionProblem], plus what makes an automatic move to sing-box (preferred engine, subscription
     * preset core, recovery second core) a bad trade even though the conversion itself is lossless.
     * A profile the user pinned to sing-box is still run as they chose.
     */
    fun autoSelectProblem(p: VlessProfile): String? = conversionProblem(p)
        ?: REALITY_PQ_PROBLEM.takeIf { p.security.equals("reality", ignoreCase = true) }

    /**
     * Build 228: Xray 26.x refuses plain VLESS (no TLS, no REALITY, no VLESS Encryption) to a public address
     * ("VLESS without TLS is prohibited"). Such a share link (ws, grpc, httpupgrade or raw TCP to a public IP or
     * hostname) still works through sing-box, which has no such rule, so it is moved there instead of failing.
     * Private, loopback and link-local addresses stay on Xray, which still allows them.
     */
    fun xrayRefusesPlainVless(p: VlessProfile): Boolean =
        p.profileType == ProfileType.VLESS && p.rawConfig.isBlank() && p.protocolType == ProtocolType.VLESS &&
            p.security.lowercase() in setOf("", "none") && p.encryption.let { it.isBlank() || it.equals("none", true) } &&
            p.address.isNotBlank() && !localAddress(p.address)

    /** True for an IP literal in a private, loopback, link-local or CGNAT range; a hostname counts as public. */
    internal fun localAddress(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        val v4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(h)
        if (v4 != null) {
            val b = v4.groupValues.drop(1).map { it.toInt() }
            if (b.any { it > 255 }) return false
            return b[0] == 10 || b[0] == 127 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168) ||
                (b[0] == 169 && b[1] == 254) || (b[0] == 100 && b[1] in 64..127) || b[0] == 0
        }
        if (h.contains(':')) {
            val l = h.lowercase()
            return l == "::1" || l.startsWith("fe80:") || l.startsWith("fc") || l.startsWith("fd")
        }
        return h.equals("localhost", true)
    }

    /**
     * The engine a saved profile should start on: sing-box when the user prefers it and the move is a good trade
     * ([autoSelectProblem]), or when Xray would refuse it as plain VLESS and sing-box can carry it losslessly;
     * otherwise the profile unchanged. [singBoxBundled] is whether the sing-box program ships in this build.
     */
    fun autoRoute(p: VlessProfile, preferSingBox: Boolean, singBoxBundled: Boolean): VlessProfile {
        if (!singBoxBundled || handles(p)) return p
        if (preferSingBox && autoSelectProblem(p) == null) return select(p)
        if (xrayRefusesPlainVless(p) && conversionProblem(p) == null) return select(p)
        return p
    }

    fun select(profile: VlessProfile): VlessProfile {
        require(conversionProblem(profile) == null) { conversionProblem(profile).orEmpty() }
        return ProfileExtras.with(profile.copy(engineType = EngineType.SING_BOX, canonicalFingerprint = ""), "engine", id)
    }

    override fun prepare(profile: VlessProfile, settings: AppSettings, context: SidecarContext): SidecarLaunch {
        problem(profile)?.let { error(it) }
        if (profile.security.equals("reality", ignoreCase = true)) {
            com.example.xray.XrayLogManager.w("SING-BOX", "REALITY on sing-box: no X25519MLKEM768 key share is sent, so " +
                "Xray REALITY servers v26.9.8+ will reject '${profile.name}'. Switch this server back to the Xray engine if it fails.")
        }
        val file = File(context.workDir, "sing-box.json")
        PrivateEngineFile.write(file, config(profile, context).toString())
        return SidecarLaunch(listOf(context.executable.absolutePath, "run", "-D", context.workDir.absolutePath,
            "-c", file.absolutePath), readyTimeoutMs = 15_000L)
    }

    fun config(p: VlessProfile, c: SidecarContext): JSONObject {
        require(conversionProblem(p) == null) { conversionProblem(p).orEmpty() }
        require((c.upstreamUser == null) == (c.upstreamPass == null)) { "Incomplete carrier credentials" }
        val type = when (p.protocolType) {
            ProtocolType.VLESS -> "vless"
            ProtocolType.VMESS -> "vmess"
            ProtocolType.TROJAN -> "trojan"
            ProtocolType.SHADOWSOCKS -> "shadowsocks"
            ProtocolType.HTTP -> "http"
            ProtocolType.SOCKS5 -> "socks"
            else -> error("Unsupported sing-box protocol")
        }
        val outbound = JSONObject().put("type", type).put("tag", "node")
            .put("server", p.address.removePrefix("[").removeSuffix("]")).put("server_port", p.port)
            .put("domain_resolver", "bootstrap")
        when (p.protocolType) {
            ProtocolType.VLESS -> { outbound.put("uuid", p.uuid); if (p.flow.isNotBlank()) outbound.put("flow", p.flow) }
            ProtocolType.VMESS -> {
                outbound.put("uuid", p.uuid).put("security", p.encryption.ifBlank { "auto" })
                outbound.put("alter_id", ProfileExtras.read(p).optInt("alterId", 0))
            }
            ProtocolType.SHADOWSOCKS -> outbound.put("method", p.encryption).put("password", p.uuid)
            ProtocolType.HTTP, ProtocolType.SOCKS5 -> {
                if (p.protocolType == ProtocolType.SOCKS5) outbound.put("version", "5")
                if (p.uuid.isNotBlank()) {
                    outbound.put("username", p.uuid.substringBefore(':'))
                        .put("password", p.uuid.substringAfter(':', ""))
                }
            }
            else -> outbound.put("password", p.uuid)
        }
        if (p.security.equals("tls", true) || p.security.equals("reality", true)) {
            val tls = JSONObject().put("enabled", true).put("insecure", false)
                .put("server_name", p.sni.ifBlank { p.host.ifBlank { p.address } })
            if (p.alpn.isNotBlank()) tls.put("alpn", JSONArray(p.alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
            if (p.cipherSuites.isNotBlank()) tls.put("cipher_suites", JSONArray(p.cipherSuites.split(',', ':').map { it.trim() }.filter { it.isNotEmpty() }))
            if (p.fingerprint.isNotBlank() || p.security.equals("reality", true))
                tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", p.fingerprint.ifBlank { "chrome" }))
            if (p.security.equals("reality", true)) tls.put("reality", JSONObject().put("enabled", true)
                .put("public_key", p.publicKey).put("short_id", p.shortId))
            // Build 181 Phase 5 (B): a config's own base64 ECHConfigList (sing-box 1.14 tls.ech, PEM form).
            if (!p.security.equals("reality", true) && com.example.vpn.smartsni.SmartEch.validConfigList(p.echConfigList))
                tls.put("ech", JSONObject().put("enabled", true).put("config", JSONArray(listOf(
                    "-----BEGIN ECH CONFIGS-----", p.echConfigList.trim(), "-----END ECH CONFIGS-----"))))
            outbound.put("tls", tls)
        }
        if (!p.transport.equals("tcp", true)) {
            val transport = JSONObject().put("type", p.transport.lowercase())
            if (p.transport.equals("grpc", true)) transport.put("service_name", p.serviceName)
            else {
                transport.put("path", p.path.ifBlank { "/" })
                if (p.host.isNotBlank()) transport.put("headers", JSONObject().put("Host", p.host))
            }
            outbound.put("transport", transport)
        }
        val outbounds = JSONArray().put(outbound)
        if (c.upstreamSocks != null) {
            outbound.put("detour", "carrier")
            val carrier = JSONObject().put("type", "socks").put("tag", "carrier")
                .put("server", "127.0.0.1").put("server_port", c.upstreamSocks).put("version", "5")
            c.upstreamUser?.let { carrier.put("username", it).put("password", c.upstreamPass) }
            outbounds.put(carrier)
        }
        // The default DoH's bootstrap address (DohChain.GOOGLE), as an IP literal: no lookup, no SNI to filter.
        val resolver = JSONObject().put("type", "https").put("tag", "bootstrap")
            .put("server", com.example.vpn.safety.DohChain.GOOGLE.bootstrap.first()).put("path", "/dns-query")
        val route = JSONObject().put("final", "node")
        if (c.upstreamSocks != null) {
            resolver.put("detour", "carrier")
            route.put("default_domain_resolver", "bootstrap")
        }
        return JSONObject().put("log", JSONObject().put("level", "warn"))
            .put("inbounds", JSONArray().put(JSONObject().put("type", "socks").put("tag", "local")
                .put("listen", "127.0.0.1").put("listen_port", c.socksPort)
                .put("users", JSONArray().put(JSONObject().put("username", c.socksUser).put("password", c.socksPass)))))
            .put("dns", JSONObject().put("servers", JSONArray().put(resolver)))
            .put("outbounds", outbounds).put("route", route)
    }
}
