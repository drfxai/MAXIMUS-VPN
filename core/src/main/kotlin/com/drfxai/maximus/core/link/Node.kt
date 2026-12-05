package com.drfxai.maximus.core.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** The proxy protocols a personal config (node) can use. */
@Serializable
enum class NodeProtocol(val label: String) {
    VLESS("VLESS"), VMESS("VMess"), TROJAN("Trojan"), SHADOWSOCKS("Shadowsocks"), HYSTERIA2("Hysteria2"),
    TUIC("TUIC"), WIREGUARD("WireGuard"), SINGBOX("sing-box JSON")
}

/** Where a node came from. */
@Serializable
enum class NodeSource { LINK, JSON, SUBSCRIPTION }

/**
 * One parsed personal config, ready for sing-box: [outbound] is a sing-box outbound object (or, when [endpoint] is
 * true, a sing-box endpoint object such as WireGuard), without its tag; the config builder sets the tag.
 */
data class ParsedNode(
    val name: String,
    val protocol: NodeProtocol,
    val server: String,
    val port: Int,
    val outbound: JsonObject,
    val endpoint: Boolean = false,
    /** Uses a transport that is usually fronted by a CDN (WebSocket, gRPC, HTTPUpgrade with TLS). */
    val cdnTransport: Boolean = false,
)

/** A stored personal config. [outbound] is the sing-box JSON of [ParsedNode.outbound] as text. */
@Serializable
data class Node(
    val id: String,
    val name: String,
    val protocol: NodeProtocol,
    val server: String,
    val port: Int,
    val outbound: String,
    val endpoint: Boolean = false,
    val cdnTransport: Boolean = false,
    val source: NodeSource = NodeSource.LINK,
    val subscriptionId: String? = null,
    /** The share link it was imported from, kept so it can be exported again; null for JSON imports. */
    val link: String? = null,
    val lastTestAt: Long? = null,
    val lastLatencyMs: Long? = null,
    val lastTestOk: Boolean? = null,
    val lastError: String? = null,
    /**
     * Phase 3: the user added this as their own personal server (a TCP-only profile checked by
     * [com.example.vpn.personal.PersonalServerProfile]); its kind label, e.g. "VLESS REALITY". Null for other configs.
     */
    val personalKind: String? = null,
    /** For a personal server: its path needs Cloudflare directly (the server is a Cloudflare IP). */
    val personalNeedsCloudflare: Boolean = false,
) {
    val personal: Boolean get() = personalKind != null
}

/** A subscription URL whose nodes are refreshed together. */
@Serializable
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val lastUpdatedAt: Long? = null,
    val lastError: String? = null,
    /** Subscription preset: countries Smart Connect does not pick from this subscription (ISO codes). */
    val excludedCountries: List<String> = emptyList(),
    /** The User-Agent it is fetched with; null for the default (SubscriptionLink.DEFAULT_USER_AGENT). */
    val userAgent: String? = null,
    /** The name came from the address, not the user: the panel's `profile-title` replaces it. */
    val autoName: Boolean = false,
    /** What the panel's headers said on the last successful update (profile-title, subscription-userinfo, ...). */
    val title: String? = null,
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    /** 0 or null: unlimited. */
    val totalBytes: Long? = null,
    /** Epoch seconds (or milliseconds), 0 or null: never. */
    val expire: Long? = null,
    val updateIntervalHours: Int? = null,
    val supportUrl: String? = null,
) {
    val usedBytes: Long? get() = if (uploadBytes == null && downloadBytes == null) null else (uploadBytes ?: 0L) + (downloadBytes ?: 0L)
    val expiresAtMs: Long? get() = expire?.takeIf { it > 0 }?.let { if (it < 100_000_000_000L) it * 1000 else it }

    /** This subscription after an update whose headers said [meta]; what they left out stays as it was. */
    fun withMeta(meta: com.example.vpn.subscription.SubscriptionLink.Meta): Subscription = copy(
        name = if (autoName && meta.title != null) meta.title else name,
        title = meta.title ?: title,
        uploadBytes = meta.usage?.upload ?: if (meta.usage != null) null else uploadBytes,
        downloadBytes = meta.usage?.download ?: if (meta.usage != null) null else downloadBytes,
        totalBytes = meta.usage?.total ?: if (meta.usage != null) null else totalBytes,
        expire = meta.usage?.expire ?: if (meta.usage != null) null else expire,
        updateIntervalHours = meta.updateIntervalHours ?: updateIntervalHours,
        supportUrl = meta.supportUrl ?: supportUrl,
    )
}

/** The outcome of parsing one link or one JSON object. */
sealed class ParseResult {
    data class Ok(val node: ParsedNode) : ParseResult()
    /** [reason] never contains credentials from the input. */
    data class Error(val reason: String) : ParseResult()
}

class LinkParseException(message: String) : IllegalArgumentException(message)

/** Which personal configs need UDP to reach their server (blocked on many filtered networks). Pure. */
object NodeTransport {
    private val UDP_TYPES = setOf("wireguard", "hysteria", "hysteria2", "tuic")
    private val TYPE = Regex("\"type\"\\s*:\\s*\"([a-z0-9]+)\"")

    fun needsUdp(protocol: NodeProtocol, outbound: String): Boolean {
        if (protocol == NodeProtocol.WIREGUARD || protocol == NodeProtocol.HYSTERIA2 || protocol == NodeProtocol.TUIC) return true
        val types = TYPE.findAll(outbound).map { it.groupValues[1] }.toList()
        return types.any { it in UDP_TYPES || it == "quic" }
    }
}
