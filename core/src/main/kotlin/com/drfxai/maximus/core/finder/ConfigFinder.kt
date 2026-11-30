package com.drfxai.maximus.core.finder

import com.drfxai.maximus.core.link.ShareLinkParser
import kotlinx.serialization.Serializable

/**
 * Config finder (patterned after LML-VPN's config search): fetch public subscription lists and public Telegram channel
 * previews, pull share links out of them, drop duplicates, then test each one INSIDE a real tunnel (the desktop app
 * runs one sing-box per candidate, in parallel) and keep only the ones that load real HTTPS pages. Everything found is
 * untrusted data; nothing found is ever saved as a personal config unless the user adds it.
 */
object ConfigFinder {
    /** A source the user can edit: `tg:<channel>` (public channel preview via the Google mirror) or an https URL. */
    @Serializable
    data class Source(val spec: String) {
        val channel: String? get() = spec.trim().removePrefix("tg:").takeIf { spec.trim().startsWith("tg:") && CHANNEL.matches(it) }
        val url: String? get() = spec.trim().takeIf { it.startsWith("https://") && it.length <= 2048 }
        val valid: Boolean get() = channel != null || url != null
    }

    private val CHANNEL = Regex("^[A-Za-z0-9_]{3,64}$")
    const val MAX_SOURCES = 400
    const val MAX_LINKS_PER_SOURCE = 700

    /** LML's method: Telegram's public preview page t.me/s/<channel>, fetched through Google Translate's proxy host. */
    const val GOOGLE_FRONT = "www.google.com"
    const val TRANSLATE_HOST = "t-me.translate.goog"
    fun channelPath(channel: String) = "/s/" + channel + "?_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en&_x_tr_pto=wapp"

    /** The bundled default channel list (resource finder/telegram-channels.txt). */
    fun defaultChannels(): List<String> = ConfigFinder::class.java.getResourceAsStream("/finder/telegram-channels.txt")
        ?.bufferedReader()?.readLines().orEmpty().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && CHANNEL.matches(it) }

    fun defaultSources(): List<Source> = defaultChannels().map { Source("tg:$it") }

    private val LINK = Regex("(?i)\\b(?:vless|vmess|trojan|ss|hysteria2|hy2|tuic)://[^\\s<>\"'`\\\\]+")

    fun decodeEntities(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        .replace(Regex("&#(\\d{1,6});")) { m -> m.groupValues[1].toIntOrNull()?.takeIf { it in 32..0x10FFFF }?.let { String(Character.toChars(it)) } ?: "" }
        .replace(Regex("&#x([0-9a-fA-F]{1,6});")) { m -> m.groupValues[1].toIntOrNull(16)?.takeIf { it in 32..0x10FFFF }?.let { String(Character.toChars(it)) } ?: "" }

    /** Share links in a page or a subscription body (base64 bodies are decoded first). */
    fun extractLinks(body: String): List<String> {
        val text0 = body.take(3_000_000)
        val text = if (!LINK.containsMatchIn(text0)) decodeBase64Body(text0) ?: text0 else text0
        val html = decodeEntities(text).replace("<br/>", "\n").replace("<br>", "\n")
        return LINK.findAll(html).map { it.value.trimEnd(')', ',', ';', '.', '<') }.distinct().take(MAX_LINKS_PER_SOURCE).toList()
    }

    private fun decodeBase64Body(s: String): String? {
        val compact = s.filter { !it.isWhitespace() }
        if (compact.length < 16 || !compact.all { it.isLetterOrDigit() || it in "+/=-_" }) return null
        return runCatching { String(java.util.Base64.getMimeDecoder().decode(compact.replace('-', '+').replace('_', '/')), Charsets.UTF_8) }.getOrNull()
    }

    /** A found config, parsed into sing-box form. [key] identifies the server+credentials, not its remark. */
    data class Candidate(val link: String, val name: String, val key: String, val outbound: String, val endpoint: Boolean, val source: String)

    /** Parses and de-duplicates [links]; links sing-box cannot run are dropped. */
    fun candidates(links: List<String>, source: String): List<Candidate> {
        val seen = HashSet<String>()
        return links.mapNotNull { link ->
            val p = (ShareLinkParser.parse(link) as? com.drfxai.maximus.core.link.ParseResult.Ok)?.node ?: return@mapNotNull null
            val key = dedupeKey(link)
            if (!seen.add(key)) return@mapNotNull null
            Candidate(link, p.name, key, p.outbound.toString(), p.endpoint, source)
        }
    }

    /** The link without its #remark: the same server and credentials under another name is the same config. */
    fun dedupeKey(link: String): String = link.substringBefore('#').trim().lowercase()

    @Serializable
    data class Result(
        val key: String,
        val name: String,
        val link: String,
        val source: String,
        val ok: Boolean,
        val latencyMs: Long? = null,
        val country: String? = null,
        val testedAtMs: Long = 0,
        val error: String? = null,
    )

    enum class Sort { LATENCY, COUNTRY, NAME }

    /** Working results, filtered by [country] (ISO code, null = all) and [maxLatencyMs], sorted. */
    fun view(results: Collection<Result>, country: String?, maxLatencyMs: Long?, sort: Sort, onlyWorking: Boolean = true): List<Result> =
        results.asSequence()
            .filter { !onlyWorking || it.ok }
            .filter { country == null || it.country.equals(country, ignoreCase = true) }
            .filter { maxLatencyMs == null || (it.latencyMs ?: Long.MAX_VALUE) <= maxLatencyMs }
            .sortedWith(when (sort) {
                Sort.LATENCY -> compareBy<Result> { it.latencyMs ?: Long.MAX_VALUE }.thenBy { it.name }
                Sort.COUNTRY -> compareBy<Result> { it.country ?: "ZZ" }.thenBy { it.latencyMs ?: Long.MAX_VALUE }
                Sort.NAME -> compareBy<Result> { it.name.lowercase() }
            }).toList()

    /** Countries among working results, most common first (for the filter chips). */
    fun countries(results: Collection<Result>): List<Pair<String, Int>> =
        results.filter { it.ok && it.country != null }.groupingBy { it.country!!.uppercase() }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key to it.value }

    /** Merges a re-test into the kept results (Stop keeps whatever finished). */
    fun merge(kept: Map<String, Result>, fresh: List<Result>): Map<String, Result> = LinkedHashMap(kept).apply { fresh.forEach { put(it.key, it) } }
}

/** Country flags from ISO 3166-1 alpha-2 codes (regional indicator symbols). */
object Flags {
    fun emoji(countryCode: String?): String {
        val cc = countryCode?.trim()?.uppercase()?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } } ?: return "\uD83C\uDF10"
        return String(Character.toChars(0x1F1E6 + (cc[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (cc[1] - 'A')))
    }
}
