package com.drfxai.maximus.core.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.random.Random

/**
 * Windows System Proxy mode: the user's own Internet Settings (HKCU ...\Internet Settings) before we change them,
 * kept on disk so they are restored after Disconnect, after Exit, and on the next launch after a crash.
 */
@Serializable
data class ProxyState(
    val proxyEnable: Int = 0,
    val proxyServer: String? = null,
    val proxyOverride: String? = null,
    val autoConfigUrl: String? = null,
)

object SystemProxyPlan {
    /** Never proxied: loopback, LAN, and (when Iranian sites go direct) the .ir zone. */
    fun bypass(iranDirect: Boolean): String = (listOf("<local>", "localhost", "127.*", "10.*", "172.16.*", "172.17.*", "172.18.*",
        "172.19.*", "172.20.*", "172.21.*", "172.22.*", "172.23.*", "172.24.*", "172.25.*", "172.26.*", "172.27.*", "172.28.*", "172.29.*", "172.30.*", "172.31.*", "192.168.*", "169.254.*") + (if (iranDirect) listOf("*.ir") else emptyList())).joinToString(";")

    fun ours(port: Int, iranDirect: Boolean) = ProxyState(1, "127.0.0.1:$port", bypass(iranDirect), null)

    /** True when [current] is still what we set (so restoring after a crash will not undo the user's own change). */
    fun isOurs(current: ProxyState, port: Int?): Boolean =
        current.proxyEnable == 1 && current.proxyServer?.startsWith("127.0.0.1:") == true && (port == null || current.proxyServer == "127.0.0.1:$port")

    /** What to write back: the saved state, or a clean "no proxy" when nothing was saved. */
    fun restoreTarget(saved: ProxyState?): ProxyState = saved ?: ProxyState()
}

/** The address LAN devices use for the Mobile/LAN Gateway: a private IPv4 of a real adapter (not the tunnel's). */
object LanAddress {
    fun isPrivate4(a: InetAddress): Boolean {
        if (a !is Inet4Address) return false
        val b = a.address.map { it.toInt() and 0xFF }
        return b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168)
    }

    /** From (interface name, address) pairs, the best LAN address: 192.168 first, then 10, then 172.16/12; never the tunnel. */
    fun pick(candidates: List<Pair<String, InetAddress>>, tunnelName: String = "MAXIMUS"): String? =
        candidates.filter { (n, a) -> !n.contains(tunnelName, ignoreCase = true) && isPrivate4(a) && !a.hostAddress.startsWith("172.19.0.") }
            .sortedBy { (_, a) -> val b0 = a.address[0].toInt() and 0xFF; when (b0) { 192 -> 0; 10 -> 1; else -> 2 } }
            .firstOrNull()?.second?.hostAddress
}

/** Clean Cloudflare IP finder: random addresses from Cloudflare's published ranges, ranked by TLS handshake time. */
object CleanIpFinder {
    /** IPv4 ranges from https://www.cloudflare.com/ips-v4 (also in the Android app's CloudflareRanges). */
    val RANGES_V4 = listOf(
        "173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22", "141.101.64.0/18", "108.162.192.0/18",
        "190.93.240.0/20", "188.114.96.0/20", "197.234.240.0/22", "198.41.128.0/17", "162.158.0.0/15", "104.16.0.0/13",
        "104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22",
    )

    private fun parse(cidr: String): Pair<Long, Int> {
        val (ip, bits) = cidr.split('/')
        val v = ip.split('.').fold(0L) { acc, p -> (acc shl 8) or p.toLong() }
        return v to bits.toInt()
    }

    private fun str(v: Long) = listOf(24, 16, 8, 0).joinToString(".") { ((v shr it) and 0xFF).toString() }

    /** [n] distinct random host addresses spread over [ranges] (weighted by size), never .0 or .255. */
    fun sample(n: Int, random: Random = Random.Default, ranges: List<String> = RANGES_V4): List<String> {
        val parsed = ranges.map(::parse)
        val sizes = parsed.map { 1L shl (32 - it.second) }
        val total = sizes.sum()
        val out = LinkedHashSet<String>()
        var guard = 0
        while (out.size < n && guard++ < n * 20) {
            var r = random.nextLong(total)
            var i = 0
            while (r >= sizes[i]) { r -= sizes[i]; i++ }
            val v = parsed[i].first + r
            val last = (v and 0xFF).toInt()
            if (last == 0 || last == 255) continue
            out += str(v)
        }
        return out.toList()
    }

    fun inRanges(ip: String, ranges: List<String> = RANGES_V4): Boolean {
        val p = ip.split('.'); if (p.size != 4) return false
        val v = p.fold(0L) { acc, x -> (acc shl 8) or (x.toLongOrNull()?.takeIf { it in 0..255 } ?: return false) }
        return ranges.map(::parse).any { (base, bits) -> val mask = if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL; (v and mask) == (base and mask) }
    }

    data class Probe(val ip: String, val ok: Boolean, val handshakeMs: Long?)

    /** Working IPs, fastest first. */
    fun rank(probes: List<Probe>): List<Probe> = probes.filter { it.ok && it.handshakeMs != null }.sortedBy { it.handshakeMs }
}

/**
 * ECH key cache: the ECHConfigList a domain publishes in its DNS HTTPS record, kept with its TTL so a later
 * connection can use it without a fresh (possibly filtered) DNS lookup. Values are base64 as in the record.
 */
class EchCache(private val now: () -> Long = System::currentTimeMillis, private val maxEntries: Int = 256) {
    private data class Entry(val config: String, val expiresAtMs: Long)
    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)

    @Synchronized fun put(domain: String, echConfigBase64: String, ttlSeconds: Long) {
        val ttl = ttlSeconds.coerceIn(60, 7 * 24 * 3600)
        map[domain.lowercase().trimEnd('.')] = Entry(echConfigBase64.trim(), now() + ttl * 1000)
        while (map.size > maxEntries) map.remove(map.keys.first())
    }

    @Synchronized fun get(domain: String): String? {
        val k = domain.lowercase().trimEnd('.')
        val e = map[k] ?: return null
        if (e.expiresAtMs <= now()) { map.remove(k); return null }
        return e.config
    }

    @Synchronized fun size(): Int = map.size

    /** "ech=<base64>" from an HTTPS RR's presentation form, if present. */
    companion object {
        fun echFromHttpsRecord(rdata: String): String? = Regex("\\bech=\"?([A-Za-z0-9+/=]{8,})\"?").find(rdata)?.groupValues?.get(1)
    }
}

/** The public IP card: what the exit looks like from outside (address, country, city, network). */
@Serializable
data class PublicIp(val ip: String, val countryCode: String? = null, val country: String? = null, val city: String? = null, val asn: String? = null, val org: String? = null)

object PublicIpLookup {
    /** ipwho.is answers over HTTPS with country code, city and ASN in one JSON object. */
    const val HOST = "ipwho.is"
    const val PATH = "/?fields=ip,success,country,country_code,city,connection"
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): PublicIp? {
        val o = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: return null
        fun s(obj: JsonObject?, k: String) = (obj?.get(k) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
        if (s(o, "success") == "false") return null
        val ip = s(o, "ip") ?: return null
        val conn = o["connection"] as? JsonObject
        return PublicIp(ip, s(o, "country_code")?.uppercase(), s(o, "country"), s(o, "city"), s(conn, "asn")?.let { "AS$it" }, s(conn, "org") ?: s(conn, "isp"))
    }
}

/** Live up/down figures: the Clash API's /traffic samples and connection totals, formatted for the Home card. */
object TrafficFormat {
    fun bytes(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        n < 1024L * 1024 * 1024 -> "%.1f MB".format(n / 1024.0 / 1024)
        else -> "%.2f GB".format(n / 1024.0 / 1024 / 1024)
    }

    fun rate(bytesPerSecond: Long): String = bytes(bytesPerSecond) + "/s"

    /** 0:42, 12:05, 1:02:09. */
    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** One line of the Clash API /traffic stream: {"up":123,"down":456}. */
    fun parseTraffic(line: String): Pair<Long, Long>? {
        val up = Regex("\"up\"\\s*:\\s*(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val down = Regex("\"down\"\\s*:\\s*(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        return up to down
    }

    /** uploadTotal / downloadTotal from the Clash API /connections answer. */
    fun parseTotals(body: String): Pair<Long, Long>? {
        val up = Regex("\"uploadTotal\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val down = Regex("\"downloadTotal\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        return up to down
    }
}

/**
 * Quick-start wizard: from a few direct checks of the user's network, which mode and engine to start with.
 * Facts are measured on the user's network (no tunnel); the answer is a starting point, not a promise.
 */
object NetworkWizard {
    data class Facts(
        /** Cloudflare edges reachable directly (cf=N of the Smart Connect probe, 0..N). */
        val cloudflareReachable: Int,
        val cloudflareProbed: Int,
        /** A foreign site (google.com) loads directly. */
        val foreignHttpsOk: Boolean,
        /** youtube.com loads directly (it is filtered in Iran; true means an open network). */
        val youtubeOk: Boolean,
        /** The system resolver answered a known-filtered name with a private/bogus address (DNS hijack). */
        val dnsHijacked: Boolean,
        /** The user has personal configs. */
        val hasPersonalConfigs: Boolean,
        /** The app can get administrator rights (UAC) for TUN. */
        val canElevate: Boolean = true,
    )

    enum class Mode { TUN, SYSTEM_PROXY }

    data class Advice(val mode: Mode, val selection: String, val reasonEn: String, val reasonFa: String)

    fun advise(f: Facts): Advice {
        val mode = if (f.canElevate) Mode.TUN else Mode.SYSTEM_PROXY
        return when {
            f.youtubeOk -> Advice(mode, "smart", "This network looks open: Smart Connect will pick the fastest path.", "این شبکه باز به نظر می‌رسد: اتصال هوشمند سریع‌ترین مسیر را انتخاب می‌کند.")
            f.hasPersonalConfigs && f.cloudflareReachable > 0 -> Advice(mode, "smart", "Cloudflare is reachable: your configs are tried first, with Psiphon as a fallback.", "کلادفلر در دسترس است: ابتدا کانفیگ‌های شما و سپس سایفون امتحان می‌شود.")
            f.cloudflareProbed > 0 && f.cloudflareReachable == 0 -> Advice(mode, "psiphon-lantern", "Cloudflare is blocked here: Psiphon over Lantern is the most robust start.", "کلادفلر این‌جا مسدود است: سایفون روی لنترن مقاوم‌ترین شروع است.")
            f.dnsHijacked -> Advice(mode, "psiphon", "DNS answers are being tampered with: Psiphon carries its own DNS.", "پاسخ‌های DNS دستکاری می‌شوند: سایفون DNS خودش را دارد.")
            else -> Advice(mode, "smart", "Filtered network: Smart Connect tries Lantern and Psiphon and keeps what works here.", "شبکهٔ فیلترشده: اتصال هوشمند لنترن و سایفون را امتحان می‌کند و آن‌چه این‌جا کار می‌کند را نگه می‌دارد.")
        }
    }

    /** Addresses a hijacking resolver typically returns for filtered names (Iran: 10.10.34.x). */
    fun looksHijacked(addresses: List<String>): Boolean = addresses.isNotEmpty() && addresses.all {
        it.startsWith("10.10.34.") || it.startsWith("10.") || it.startsWith("127.") || it == "0.0.0.0" || it.startsWith("192.168.")
    }
}
