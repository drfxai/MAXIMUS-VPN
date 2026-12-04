package com.example.vpn.personal

import com.example.vpn.connections.CloudflareRanges
import java.net.URI
import java.net.URLDecoder

/**
 * Phase 3 (transport diversity): the user's OWN server, imported from a share link, a QR code or pasted text, and
 * carried by the existing Xray / sing-box core. Only TCP profiles are accepted, so a network that blocks UDP cannot
 * break it:
 *
 *  - VLESS + REALITY (TCP, or gRPC), straight to the server.
 *  - VLESS or Trojan over WebSocket or gRPC with TLS, usually behind a CDN. Any CDN is fine; [Cdn.CLOUDFLARE] is only
 *    marked (from Cloudflare's pinned ranges when the server is an IP literal) so Smart Connect can put it last on a
 *    network where Cloudflare is unreachable. Nothing here works around Cloudflare's own controls.
 *
 * QUIC/HTTP-3, KCP, Hysteria2, TUIC and WireGuard need UDP and are refused with a reason. No server is shipped with
 * the app; the profile lives only in the user's local store. Pure (no Android, no JSON library), so the Windows core
 * compiles this same file and both platforms share its unit tests.
 */
object PersonalServerProfile {
    enum class Kind(val label: String, val protocol: String, val transport: String) {
        VLESS_REALITY("VLESS REALITY", "vless", "tcp"),
        VLESS_REALITY_GRPC("VLESS REALITY over gRPC", "vless", "grpc"),
        VLESS_WS("VLESS over WebSocket (TLS)", "vless", "ws"),
        VLESS_GRPC("VLESS over gRPC (TLS)", "vless", "grpc"),
        TROJAN_WS("Trojan over WebSocket (TLS)", "trojan", "ws"),
        TROJAN_GRPC("Trojan over gRPC (TLS)", "trojan", "grpc");

        val reality: Boolean get() = this == VLESS_REALITY || this == VLESS_REALITY_GRPC
    }

    /** Where the server sits. [NONE]: reached directly (REALITY); [OTHER]: a CDN or front that is not known to be Cloudflare. */
    enum class Cdn { NONE, CLOUDFLARE, OTHER }

    /** Why a link is not a personal-server profile. The text never repeats the link's credentials. */
    enum class Rejection(val reason: String) {
        NOT_A_LINK("Not a share link. Paste a vless:// or trojan:// link."),
        UNSUPPORTED_SCHEME("Only VLESS and Trojan links can be a personal server."),
        NEEDS_UDP("This profile needs UDP (QUIC, HTTP/3, KCP, Hysteria2, TUIC or WireGuard); personal servers are TCP only."),
        UNSUPPORTED_TRANSPORT("Use REALITY over TCP or gRPC, or WebSocket / gRPC with TLS."),
        NEEDS_TLS("WebSocket and gRPC need TLS (security=tls) for a personal server."),
        INSECURE("Certificate checks are turned off in this link (allowInsecure); fix the server certificate instead."),
        MISSING_CREDENTIAL("The link has no user ID / password."),
        MISSING_HOST("The link has no server address or port."),
        REALITY_INCOMPLETE("REALITY needs the server's public key (pbk) and a server name (sni)."),
        PLACEHOLDER("This is a placeholder address, not a real server.");
    }

    data class Profile(
        val kind: Kind,
        val server: String,
        val port: Int,
        /** TLS / REALITY server name, or null when the link leaves it to the address. */
        val sni: String?,
        /** WebSocket Host header (ws) when it differs from [sni]. */
        val host: String?,
        val cdn: Cdn,
        val name: String,
    ) {
        /** Its path needs Cloudflare reachable directly: Smart Connect puts it last under cf=0. */
        val needsCloudflare: Boolean get() = cdn == Cdn.CLOUDFLARE
        /** Short text for a list row, e.g. "Personal server · VLESS REALITY". No credentials, no address. */
        val summary: String get() = "Personal server · ${kind.label}"
    }

    sealed class Verdict {
        data class Ok(val profile: Profile, val link: String) : Verdict()
        data class Rejected(val rejection: Rejection) : Verdict() { val reason: String get() = rejection.reason }
    }

    private val UDP_SCHEMES = setOf("hysteria2", "hy2", "hysteria", "tuic", "wireguard", "wg")
    private val UDP_TRANSPORTS = setOf("kcp", "mkcp", "quic", "h3")
    private val TCP_TRANSPORTS = setOf("tcp", "raw", "")

    /**
     * Every share link in [text] (a paste, a QR code's text, a file), one verdict per link in order. Blank lines and
     * comments are skipped; a line without "://" is [Rejection.NOT_A_LINK].
     */
    fun classifyAll(text: String): List<Verdict> = text.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
        .take(MAX_LINKS).map(::classify).toList()

    /** The accepted profiles in [text]. */
    fun accepted(text: String): List<Verdict.Ok> = classifyAll(text).filterIsInstance<Verdict.Ok>()

    fun classify(raw: String): Verdict {
        val link = raw.trim()
        if (link.length > MAX_LINK_CHARS || "://" !in link || link.any { it.isISOControl() }) return Verdict.Rejected(Rejection.NOT_A_LINK)
        val scheme = link.substringBefore("://").lowercase()
        if (scheme in UDP_SCHEMES) return Verdict.Rejected(Rejection.NEEDS_UDP)
        if (scheme != "vless" && scheme != "trojan") return Verdict.Rejected(Rejection.UNSUPPORTED_SCHEME)
        val uri = runCatching { URI(link.substringBefore('#').replace(" ", "%20")) }.getOrNull() ?: return Verdict.Rejected(Rejection.NOT_A_LINK)
        val credential = uri.rawUserInfo?.let(::decode).orEmpty()
        if (credential.isBlank()) return Verdict.Rejected(Rejection.MISSING_CREDENTIAL)
        val server = uri.host?.removePrefix("[")?.removeSuffix("]").orEmpty()
        val port = uri.port.takeIf { it in 1..65535 } ?: (if (uri.port == -1 && server.isNotEmpty()) 443 else -1)
        if (server.isEmpty() || port !in 1..65535) return Verdict.Rejected(Rejection.MISSING_HOST)
        if (server.endsWith(".invalid") || server == "0.0.0.0" || credential == "00000000-0000-0000-0000-000000000000") {
            return Verdict.Rejected(Rejection.PLACEHOLDER)
        }
        val q = query(uri.rawQuery)
        val type = (q["type"] ?: q["net"] ?: "tcp").lowercase()
        val security = (q["security"] ?: if (scheme == "trojan") "tls" else "none").lowercase()
        val alpn = q["alpn"]?.lowercase()?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (type in UDP_TRANSPORTS) return Verdict.Rejected(Rejection.NEEDS_UDP)
        // HTTP/3 only (no h2/http/1.1 to fall back to) cannot run without UDP.
        if (alpn.isNotEmpty() && alpn.all { it == "h3" || it.startsWith("h3-") }) return Verdict.Rejected(Rejection.NEEDS_UDP)
        if (truthy(q["allowinsecure"]) || truthy(q["insecure"])) return Verdict.Rejected(Rejection.INSECURE)
        val sni = (q["sni"] ?: q["servername"] ?: q["peer"])?.trim()?.ifEmpty { null }
        val wsHost = q["host"]?.trim()?.ifEmpty { null }
        val kind = when {
            security == "reality" -> {
                if (scheme != "vless") return Verdict.Rejected(Rejection.UNSUPPORTED_TRANSPORT)
                if (q["pbk"].isNullOrBlank() || sni == null) return Verdict.Rejected(Rejection.REALITY_INCOMPLETE)
                when (type) { in TCP_TRANSPORTS -> Kind.VLESS_REALITY; "grpc" -> Kind.VLESS_REALITY_GRPC; else -> return Verdict.Rejected(Rejection.UNSUPPORTED_TRANSPORT) }
            }
            type == "ws" || type == "grpc" -> {
                if (security != "tls") return Verdict.Rejected(Rejection.NEEDS_TLS)
                when (scheme to type) {
                    "vless" to "ws" -> Kind.VLESS_WS
                    "vless" to "grpc" -> Kind.VLESS_GRPC
                    "trojan" to "ws" -> Kind.TROJAN_WS
                    else -> Kind.TROJAN_GRPC
                }
            }
            else -> return Verdict.Rejected(Rejection.UNSUPPORTED_TRANSPORT)
        }
        val cdn = when {
            kind.reality -> if (CloudflareRanges.contains(server)) Cdn.CLOUDFLARE else Cdn.NONE
            CloudflareRanges.contains(server) -> Cdn.CLOUDFLARE
            else -> Cdn.OTHER
        }
        val name = link.substringAfter('#', "").let { runCatching { decode(it) }.getOrDefault(it) }.trim()
            .filter { !it.isISOControl() }.take(80).ifEmpty { kind.label }
        return Verdict.Ok(Profile(kind, server, port, sni, wsHost?.takeIf { it != sni }, cdn, name), link)
    }

    const val MAX_LINKS = 64
    const val MAX_LINK_CHARS = 4_096

    private fun truthy(v: String?) = v != null && v.trim().lowercase() in setOf("1", "true", "yes")

    private fun decode(s: String): String = URLDecoder.decode(s.replace("+", "%2B"), Charsets.UTF_8.name())

    /** Query keys lower-cased; the first value of a key wins. */
    private fun query(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        raw.split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val k = runCatching { decode(pair.substringBefore('=')) }.getOrNull()?.lowercase() ?: return@forEach
            val v = runCatching { decode(pair.substringAfter('=', "")) }.getOrNull() ?: return@forEach
            out.putIfAbsent(k, v)
        }
        return out
    }
}
