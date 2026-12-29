package com.drfxai.maximus.core.hub

import com.drfxai.maximus.core.link.Node
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The signed list the aggregator publishes (tools/aggregator, branch free-configs), as the Android HubManifest: the
 * manifest names each file's SHA-256 and is signed with ECDSA P-256; a list is accepted only when the signature checks
 * against the public key built into the app and the list's hash matches. Without the key every list is refused.
 */
object HubManifest {
    data class Manifest(val version: Int, val created: String, val count: Int, val sha256: Map<String, String>)
    class Refused(message: String) : IllegalArgumentException(message)

    fun verify(manifestJson: ByteArray, signatureBase64: String, publicKeyBase64: String): Manifest {
        if (publicKeyBase64.isBlank()) throw Refused("This build has no key for the configuration list")
        val signature = runCatching { Base64.getMimeDecoder().decode(signatureBase64.trim()) }.getOrNull()
        if (signature == null || signature.isEmpty()) throw Refused("The configuration list is not signed")
        val ok = runCatching {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64.trim())))
            Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(manifestJson); verify(signature) }
        }.getOrDefault(false)
        if (!ok) throw Refused("The configuration list's signature does not match")
        val root = runCatching { Json.parseToJsonElement(String(manifestJson, Charsets.UTF_8)).jsonObject }.getOrNull()
            ?: throw Refused("The configuration list's manifest is unreadable")
        val files = root["files"] as? JsonObject ?: throw Refused("The manifest lists no files")
        val sha = files.mapValues { (_, v) -> runCatching { v.jsonObject["sha256"]!!.jsonPrimitive.content }.getOrDefault("") }
        return Manifest(runCatching { root["version"]!!.jsonPrimitive.int }.getOrDefault(0),
            runCatching { root["created"]!!.jsonPrimitive.content }.getOrDefault(""),
            runCatching { root["count"]!!.jsonPrimitive.int }.getOrDefault(0), sha)
    }

    fun matches(manifest: Manifest, name: String, content: ByteArray): Boolean {
        val expected = manifest.sha256[name] ?: return false
        val digest = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
        return expected.equals(digest, ignoreCase = true)
    }
}

/** The project's free config list (Android FreeConfigList): fetched from GitHub or its CDN copies, signature-checked. */
object FreeConfigList {
    const val NAME = "MAXIMUS Free"
    const val OWNER = "drfxai"
    const val REPO = "MAXIMUS-VPN"
    const val BRANCH = "free-configs"
    const val FILE = "free.txt"
    const val URL = "https://raw.githubusercontent.com/$OWNER/$REPO/$BRANCH/$FILE"
    const val MAX_CONFIGS = 50
    val SITE_TAGS = listOf("YT", "TG", "X")
    private val COUNTRY_PREFIX = Regex("^([A-Z]{2}) \u00B7 ")

    fun available(key: String): Boolean = key.isNotBlank()

    /** The list's address and its CDN copies (the Android SubscriptionSources mirrors), raw GitHub first. */
    fun addresses(file: String = FILE): List<String> = listOf(
        "https://raw.githubusercontent.com/$OWNER/$REPO/$BRANCH/$file",
        "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@$BRANCH/$file",
        "https://fastly.jsdelivr.net/gh/$OWNER/$REPO@$BRANCH/$file",
        "https://gcore.jsdelivr.net/gh/$OWNER/$REPO@$BRANCH/$file",
        "https://testingcf.jsdelivr.net/gh/$OWNER/$REPO@$BRANCH/$file",
        "https://cdn.statically.io/gh/$OWNER/$REPO@$BRANCH/$file",
        "https://raw.githack.com/$OWNER/$REPO/$BRANCH/$file",
    )

    /** True when [url] is the list at GitHub or one of its copies. */
    fun isList(url: String): Boolean = url.trim() in addresses()

    /**
     * Downloads the list with [get] from the first address whose manifest and signature check out; throws the last
     * [HubManifest.Refused] (or I/O error) when none does. A copy that serves an old or changed file is skipped.
     */
    fun download(get: (String) -> String, key: String): String {
        var last: Exception = HubManifest.Refused("No copy of the list could be reached")
        for (url in addresses()) {
            try {
                val base = url.substringBeforeLast('/')
                val manifest = HubManifest.verify(get("$base/manifest.json").toByteArray(Charsets.UTF_8), get("$base/manifest.sig"), key)
                val list = get(url)
                if (!HubManifest.matches(manifest, FILE, list.toByteArray(Charsets.UTF_8))) throw HubManifest.Refused("The configuration list does not match its signed manifest")
                return list
            } catch (e: Exception) { last = e }
        }
        throw last
    }

    fun countryOf(name: String): String? = COUNTRY_PREFIX.find(name)?.groupValues?.get(1)

    fun sitesOf(name: String): Set<String> {
        val words = name.substringAfterLast(" \u00B7 ", "").trim().split(' ').filter { it.isNotEmpty() }
        return if (words.isNotEmpty() && words.all { it in SITE_TAGS }) words.toSet() else emptySet()
    }
}

/** The VIP subscription the admin fills from Telegram (Android VipSubscription). */
object VipSubscription {
    const val NAME = "MAXIMUS VIP"
    /** The subscription's identity; also the last address tried (workers.dev is often filtered in Iran). */
    const val URL = "https://maximus-bot.drpouriafx.workers.dev/vip"

    /**
     * Where the list is fetched from, in order (Android VipMirrors): two clean-domain mirrors that forward only the
     * /vip paths to the same Worker, then [URL].
     */
    val URLS: List<String> = listOf("https://get.drfxai.top/vip", "https://go.drfxai.top/vip", URL)
}

/** A public source the Free config hub offers (Android FreeConfigHubSources), plus the signed MAXIMUS list. */
data class FreeSource(val id: String, val name: String, val description: String, val protocols: String, val url: String)

object FreeConfigHub {
    val sources = listOf(
        FreeSource("patterniha", "Patterniha Free Configs", "Aggregated and tested public configurations; upstream refreshes the list automatically.",
            "VLESS • VMess • Trojan • Shadowsocks", "https://raw.githubusercontent.com/patterniha/Free-Configs/main/configs.txt"),
        FreeSource("whitedns", "WhiteDNS Public", "Public Mihomo catalogue used by the WhiteVPN ecosystem.",
            "Mihomo/Clash • VLESS • VMess • Trojan • Shadowsocks", "https://raw.githubusercontent.com/iampedii/whitedns-sub/main/mihomo.yaml"),
        FreeSource("vify_vless", "Vify Public VLESS", "Vify's currently alive public VLESS subscription feed.",
            "VLESS", "https://raw.githubusercontent.com/Mr-Meshky/vify/main/configs/alive/vless.txt"),
    )
    val maximusFree = FreeSource("maximus_free", FreeConfigList.NAME, "The signed MAXIMUS list, tested every 6 hours.", "Recommended", FreeConfigList.URL)

    fun all(offerFreeList: Boolean): List<FreeSource> = (if (offerFreeList) listOf(maximusFree) else emptyList()) + sources
}

/** Where a server stands after the last test on this network (Android NodeHealth). */
enum class NodeHealth { FAST, SLOW, OFFLINE, QUEUED }

enum class FreeSort { FASTEST, STABLE, COUNTRY }

/** One server of the free / VIP list as the screens show it (Android FreeNode). */
data class FreeNode(val node: Node, val country: String?, val latencyMs: Long?, val health: NodeHealth, val sites: Set<String> = emptySet()) {
    val online: Boolean get() = health == NodeHealth.FAST || health == NodeHealth.SLOW
    val protocol: String get() = node.protocol.label
    val tags: List<String> get() = NodeTraits.tags(node)
    /** What encrypts this server's traffic (VIP lock tag), or null when it travels readable. */
    val secureLabel: String? get() = NodeTraits.secureLabel(node)

    companion object {
        const val FAST_MS = 800L
        fun healthOf(latencyMs: Long?, tested: Boolean, ok: Boolean?): NodeHealth = when {
            !tested -> NodeHealth.QUEUED
            ok != true || latencyMs == null -> NodeHealth.OFFLINE
            latencyMs <= FAST_MS -> NodeHealth.FAST
            else -> NodeHealth.SLOW
        }

        fun of(n: Node): FreeNode = FreeNode(n, FreeConfigList.countryOf(n.name) ?: NodeTraits.countryFromName(n.name), n.lastLatencyMs,
            healthOf(n.lastLatencyMs, n.lastTestAt != null, n.lastTestOk), FreeConfigList.sitesOf(n.name))

        /** Online fastest first, then waiting for a test, then offline (Android VipUiState.rows / FASTEST sort). */
        fun rows(nodes: List<FreeNode>, sort: FreeSort = FreeSort.FASTEST): List<FreeNode> = when (sort) {
            FreeSort.COUNTRY -> nodes.sortedWith(compareBy<FreeNode> { it.country ?: "ZZ" }.thenBy { order(it.health) }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
            FreeSort.STABLE -> nodes.sortedWith(compareBy<FreeNode> { order(it.health) }.thenBy { it.node.lastError != null }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
            FreeSort.FASTEST -> nodes.sortedWith(compareBy<FreeNode> { order(it.health) }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
        }
        private fun order(h: NodeHealth) = when (h) { NodeHealth.FAST, NodeHealth.SLOW -> 0; NodeHealth.QUEUED -> 1; NodeHealth.OFFLINE -> 2 }
    }
}

/** Security, transport and country of a stored config, read from its share link or sing-box outbound. */
object NodeTraits {
    private val json = Json { ignoreUnknownKeys = true }

    private fun outbound(n: Node): JsonObject? = runCatching { json.parseToJsonElement(n.outbound).jsonObject }.getOrNull()

    /** "reality", "tls" or "none". */
    fun security(n: Node): String {
        val o = outbound(n) ?: return "none"
        val tls = o["tls"] as? JsonObject ?: return "none"
        if (tls["enabled"]?.jsonPrimitive?.content == "false") return "none"
        return if (tls["reality"] is JsonObject && (tls["reality"] as JsonObject)["enabled"]?.jsonPrimitive?.content != "false") "reality" else "tls"
    }

    /** sing-box transport type ("ws", "grpc", "httpupgrade", "http", "quic") or "tcp"; xhttp comes from the share link. */
    fun transport(n: Node): String {
        n.link?.let { link -> runCatching { URI(link.substringBefore('#')).rawQuery }.getOrNull()?.split('&')
            ?.firstOrNull { it.startsWith("type=") }?.substringAfter('=')?.lowercase()?.let { if (it == "xhttp" || it == "splithttp") return it } }
        val t = outbound(n)?.get("transport") as? JsonObject ?: return "tcp"
        return t["type"]?.jsonPrimitive?.content?.lowercase() ?: "tcp"
    }

    fun tags(n: Node): List<String> = buildList {
        when (n.protocol) {
            com.drfxai.maximus.core.link.NodeProtocol.HYSTERIA2, com.drfxai.maximus.core.link.NodeProtocol.TUIC -> { add("QUIC"); add("UDP") }
            com.drfxai.maximus.core.link.NodeProtocol.WIREGUARD -> add("UDP")
            com.drfxai.maximus.core.link.NodeProtocol.SHADOWSOCKS -> {
                if (outbound(n)?.get("method")?.jsonPrimitive?.content?.startsWith("2022") == true) add("2022")
                add(transportTag(transport(n)))
            }
            else -> { security(n).takeIf { it == "tls" || it == "reality" }?.let { add(it.uppercase()) }; add(transportTag(transport(n))) }
        }
    }.distinct()

    fun transportTag(t: String): String = when (t.lowercase()) {
        "ws", "websocket" -> "WS"; "grpc", "gun" -> "gRPC"; "xhttp", "splithttp" -> "XHTTP"; "httpupgrade" -> "HTTPUpgrade"
        "h2", "http" -> "H2"; "quic" -> "QUIC"; "kcp", "mkcp" -> "mKCP"; else -> "TCP"
    }

    fun secureLabel(n: Node): String? = when (n.protocol) {
        com.drfxai.maximus.core.link.NodeProtocol.HYSTERIA2, com.drfxai.maximus.core.link.NodeProtocol.TUIC -> "QUIC"
        com.drfxai.maximus.core.link.NodeProtocol.WIREGUARD -> "WireGuard"
        com.drfxai.maximus.core.link.NodeProtocol.SHADOWSOCKS -> "AEAD"
        else -> when (security(n)) { "reality" -> "REALITY"; "tls" -> "TLS"; else -> if (n.protocol == com.drfxai.maximus.core.link.NodeProtocol.VMESS) "AEAD" else null }
    }

    /** A country from a flag emoji or an "XX " / "XX-" prefix in the name, or null. */
    fun countryFromName(name: String): String? {
        val cps = name.codePoints().toArray()
        for (i in 0 until cps.size - 1) {
            val a = cps[i]; val b = cps[i + 1]
            if (a in 0x1F1E6..0x1F1FF && b in 0x1F1E6..0x1F1FF) return "${'A' + (a - 0x1F1E6)}${'A' + (b - 0x1F1E6)}"
        }
        return Regex("^([A-Z]{2})[ \\-_|·]").find(name.trim())?.groupValues?.get(1)
    }

    fun flag(country: String?): String = if (country == null || country.length != 2 || !country.all { it in 'A'..'Z' }) "" else
        String(Character.toChars(0x1F1E6 + (country[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (country[1] - 'A')))
}

/**
 * Subscription defaults (Android SubscriptionPreset): the countries Smart Connect should not pick from this
 * subscription. Android's "preferred core" choice does not apply on Windows, which runs every config with sing-box.
 */
object SubscriptionPresets {
    private val CODE = Regex("[A-Z]{2}")
    fun parse(text: String): Set<String>? {
        val codes = text.split(',', ' ', ';').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
        return codes.takeIf { c -> c.size <= 250 && c.all { CODE.matches(it) } }
    }

    /** True when [node] may be auto-selected (Smart Connect) under [excluded]. Unknown locations are never excluded. */
    fun autoSelectable(node: Node, excluded: Set<String>): Boolean {
        if (excluded.isEmpty()) return true
        val c = FreeConfigList.countryOf(node.name) ?: NodeTraits.countryFromName(node.name) ?: return true
        return c !in excluded
    }
}
