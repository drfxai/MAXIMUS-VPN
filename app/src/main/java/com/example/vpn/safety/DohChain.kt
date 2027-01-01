package com.example.vpn.safety

import org.json.JSONArray
import org.json.JSONObject

/**
 * The app-wide default DNS (2027-01-01, owner decision): DNS-over-HTTPS to Google with a pinned bootstrap address, a
 * Cloudflare DoH fallback, and the system resolver last.
 *
 *  1. `https://dns.google/dns-query`, bootstrap 8.8.4.4 (then 8.8.8.8). The name dns.google is never looked up over
 *     plain DNS: Xray gets it from its `hosts` table, and every direct (pre-tunnel) use goes to the IP literal.
 *  2. `https://cloudflare-dns.com/dns-query`, bootstrap 1.1.1.1 (then 1.0.0.1).
 *  3. The system resolver ("localhost" in Xray), for a national-network / whitelist link where both DoH services are
 *     unreachable. Only with [AppSettings.dnsSystemFallback]; a user who turned it off keeps DoH-only DNS.
 *
 * Measured from the Iran relay on 2027-01-01 (scripts/data/resolver-scan): DoH to the IP literals 8.8.4.4, 8.8.8.8,
 * 1.1.1.1 and 1.0.0.1 answered (HTTP 200), while the same servers with the TLS name dns.google or cloudflare-dns.com
 * never finished the handshake (a neutral name on the same address did): the names are SNI-filtered there. So a
 * direct, pre-tunnel DoH always uses the literal ([directUrl]); the named URL is used only inside the tunnel, where
 * the censor cannot see the name.
 *
 * The chain applies to the default (Google DoH in any of its spellings); any other resolver the user picked is used
 * alone, as before. Pure apart from the JSON it writes, so the rules are unit-tested.
 */
object DohChain {
    data class Upstream(val url: String, val host: String, val bootstrap: List<String>) {
        /** The same endpoint at its first bootstrap address: no name to resolve and none for a censor to read. */
        val directUrl: String get() = "https://${bootstrap.first()}/dns-query"
    }

    const val DEFAULT_URL = "https://dns.google/dns-query"
    val GOOGLE = Upstream(DEFAULT_URL, "dns.google", listOf("8.8.4.4", "8.8.8.8"))
    val CLOUDFLARE = Upstream("https://cloudflare-dns.com/dns-query", "cloudflare-dns.com", listOf("1.1.1.1", "1.0.0.1"))

    /** Xray's name for the operating system's resolver. */
    const val SYSTEM = "localhost"

    /** Spellings of the default: the new URL and the IP-literal forms earlier builds saved as the default. */
    private val DEFAULT_SPELLINGS = setOf(
        DEFAULT_URL, "https://8.8.4.4/dns-query", "https://8.8.8.8/dns-query", "https://dns.google/dns-query/"
    )

    fun isDefault(dnsServer: String): Boolean = dnsServer.trim().lowercase() in DEFAULT_SPELLINGS

    /** Whether [dnsServer] gets the fallback chain: it is the default and the user left the chain on. */
    fun applies(dnsServer: String, chainEnabled: Boolean): Boolean = chainEnabled && isDefault(dnsServer)

    /** The DoH services, in order, for a chain. */
    val UPSTREAMS: List<Upstream> = listOf(GOOGLE, CLOUDFLARE)

    /**
     * Xray `dns` servers for the chain: the named DoH URLs (resolved through [hostsJson], never over plain DNS), then
     * the system resolver when [systemFallback]. [timeoutMs] on each DoH entry.
     */
    fun xrayServers(systemFallback: Boolean, timeoutMs: Int): JSONArray = JSONArray().apply {
        UPSTREAMS.forEach { put(JSONObject().put("address", it.url).put("timeoutMs", timeoutMs)) }
        if (systemFallback) put(SYSTEM)
    }

    /** Xray `dns.hosts`: each DoH name pinned to its bootstrap addresses. */
    fun hostsJson(): JSONObject = JSONObject().apply {
        UPSTREAMS.forEach { u -> put(u.host, JSONArray(u.bootstrap)) }
    }

    /** Every address a chain may dial (for checks that the bootstrap never needs a lookup). */
    fun bootstrapAddresses(): List<String> = UPSTREAMS.flatMap { it.bootstrap }

    /**
     * For a direct (pre-tunnel) DoH client that takes one URL: the default becomes Google's literal (8.8.4.4), anything
     * else is left to [DnsResolvers.literal].
     */
    fun directUrl(dnsServer: String): String = if (isDefault(dnsServer)) GOOGLE.directUrl else dnsServer

    /** Direct DoH URLs to try in order for the default; a single entry for any other resolver. */
    fun directUrls(dnsServer: String, chainEnabled: Boolean): List<String> =
        if (applies(dnsServer, chainEnabled)) UPSTREAMS.map { it.directUrl } else listOf(DnsResolvers.literal(dnsServer))
}
