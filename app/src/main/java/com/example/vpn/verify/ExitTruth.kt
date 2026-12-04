package com.example.vpn.verify

import java.util.Locale

/**
 * Exit truth: the country a connection says it exits in (its name's flag, country code or country name) next to the
 * country the exit check through the tunnel measured, with a warning when they differ.
 *
 * A config's name is a claim, not a measurement: free and shared lists often label a CDN-fronted server "🇩🇪 Germany"
 * while its traffic leaves from somewhere else. Only the name is read for the claim; the profile's stored country (set
 * by a clean-IP scan from the Cloudflare edge, for example) is not a claim about the exit.
 *
 * Pure (java.util only) and shared: the Android app and the Windows app compile this same file
 * (desktop/build.gradle.kts, sharedAndroidUi).
 */
object ExitTruth {
    enum class Verdict {
        /** The measured exit is the claimed country. */
        MATCH,
        /** The measured exit is another country than the name claims: warn. */
        MISMATCH,
        /** Nothing in the name claims a country (built-in engines, plain names): the measured country alone is shown. */
        NO_CLAIM,
        /** The exit has not been measured yet (or its check failed). */
        NOT_MEASURED,
        /** Cloudflare's trace reports a Tor exit as T1: the Tor network, not a country; never a mismatch. */
        TOR
    }

    data class Result(val claimed: String?, val measured: String?, val verdict: Verdict) {
        val warn: Boolean get() = verdict == Verdict.MISMATCH
    }

    const val TOR_CODE = "T1"

    private val ISO: Set<String> by lazy { Locale.getISOCountries().toSet() }

    /** Two-letter tokens that read as countries but mostly mean something else in config names. */
    private val NOT_COUNTRIES = setOf(
        "CF", // Cloudflare (Central African Republic)
        "TG", // the free list's Telegram tag (Togo)
        "YT", // YouTube tag (Mayotte)
        "WS", // WebSocket (Samoa)
        // English words written in capitals ("GO FAST", "MY VPN", "NO LIMIT")
        "TO", "IN", "IT", "NO", "AM", "BE", "ME", "IS", "AS", "AT", "BY", "DO", "GO", "SO", "AN", "OR", "MY", "ID", "PM"
    )

    /** Common aliases in names ("UK" is GB in ISO 3166). */
    private val ALIASES = mapOf("UK" to "GB", "EN" to "GB")

    /** Country names short or common enough as other words to give false claims. */
    private val AMBIGUOUS_NAMES = setOf("chad", "jersey", "jordan", "georgia", "niger", "guinea", "turkey", "monaco", "panama", "dominica")

    private val NAME_TO_CODE: List<Pair<Regex, String>> by lazy {
        val names = HashMap<String, String>()
        ISO.forEach { code ->
            val n = Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.ENGLISH)
            if (n.length >= 5 && n != code && n.lowercase(Locale.ROOT) !in AMBIGUOUS_NAMES) names[n] = code
        }
        // Spellings config names often use that Locale writes otherwise.
        mapOf("USA" to "US", "United States" to "US", "America" to "US", "Holland" to "NL", "Netherlands" to "NL",
            "England" to "GB", "Britain" to "GB", "United Kingdom" to "GB", "Russia" to "RU", "Korea" to "KR",
            "South Korea" to "KR", "Turkiye" to "TR", "Türkiye" to "TR", "Emirates" to "AE", "UAE" to "AE",
            "Hong Kong" to "HK", "Taiwan" to "TW", "Vietnam" to "VN", "Iran" to "IR", "Czechia" to "CZ").forEach { (n, c) -> names[n] = c }
        // Longest first, so "South Korea" is read before "Korea".
        names.entries.sortedByDescending { it.key.length }
            .map { (n, c) -> Regex("(?<![\\p{L}])" + Regex.escape(n) + "(?![\\p{L}])", RegexOption.IGNORE_CASE) to c }
    }

    /** A valid ISO 3166 alpha-2 code for [raw] (aliases applied), or null. */
    fun normalize(raw: String?): String? {
        val c = raw?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 } ?: return null
        val code = ALIASES[c] ?: c
        return code.takeIf { it in ISO }
    }

    /** The country a flag emoji pair names (🇩🇪 -> DE), the first one in [text]; null when there is none. */
    fun flagCountry(text: String): String? {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val next = i + Character.charCount(cp)
            if (cp in 0x1F1E6..0x1F1FF && next < text.length) {
                val cp2 = text.codePointAt(next)
                if (cp2 in 0x1F1E6..0x1F1FF) {
                    val code = "${'A' + (cp - 0x1F1E6)}${'A' + (cp2 - 0x1F1E6)}"
                    normalize(code)?.let { return it }
                }
            }
            i = next
        }
        return null
    }

    /** The free config list's prefix ("DE · VLESS 12", FreeConfigList): always a country. */
    private val LIST_PREFIX = Regex("^([A-Z]{2}) \u00B7 ")
    private val BRACKETED = Regex("[\\[(]([A-Za-z]{2})[\\])]")
    private val LEADING = Regex("^\\s*([A-Z]{2})(?=$|[\\s·|_\\-:,./#])")
    private val TOKEN = Regex("(?<![A-Za-z0-9])([A-Z]{2})(?![A-Za-z0-9])")

    /**
     * The country [name] claims: a flag, then a bracketed code ("[DE]", "(NL)"), then a leading upper-case code
     * ("DE · VLESS 12", "US-1"), then a country name ("Germany 3"), then any other standalone upper-case code that is
     * not a common transport or tag word. Null when the name claims nothing.
     */
    fun claimedCountry(name: String?): String? {
        val n = name?.takeIf { it.isNotBlank() } ?: return null
        flagCountry(n)?.let { return it }
        LIST_PREFIX.find(n)?.groupValues?.get(1)?.let { normalize(it) }?.let { return it }
        BRACKETED.find(n)?.groupValues?.get(1)?.let { normalize(it) }?.let { return it }
        LEADING.find(n)?.groupValues?.get(1)?.let { raw -> normalize(raw)?.takeIf { raw !in NOT_COUNTRIES } }?.let { return it }
        NAME_TO_CODE.firstOrNull { (re, _) -> re.containsMatchIn(n) }?.let { return it.second }
        TOKEN.findAll(n).map { it.groupValues[1] }.firstOrNull { it !in NOT_COUNTRIES && normalize(it) != null }?.let { return normalize(it) }
        return null
    }

    /** [claimed] (an ISO code, or null) against [measured] (the trace's loc, or null). */
    fun compare(claimed: String?, measured: String?): Result {
        val m = measured?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val c = normalize(claimed)
        return when {
            m == null -> Result(c, null, Verdict.NOT_MEASURED)
            m == TOR_CODE -> Result(c, m, Verdict.TOR)
            normalize(m) == null -> Result(c, null, Verdict.NOT_MEASURED)
            c == null -> Result(null, normalize(m), Verdict.NO_CLAIM)
            c == normalize(m) -> Result(c, normalize(m), Verdict.MATCH)
            else -> Result(c, normalize(m), Verdict.MISMATCH)
        }
    }

    /** The claim read from [names] (the first that claims a country) against [measured]. */
    fun of(measured: String?, vararg names: String?): Result =
        compare(names.firstNotNullOfOrNull { claimedCountry(it) }, measured)

    /** A one-line English summary for logs and the diagnostic report (UI text is localized by each app). */
    fun describe(r: Result): String = when (r.verdict) {
        Verdict.MATCH -> "exit ${r.measured} matches the claimed ${r.claimed}"
        Verdict.MISMATCH -> "exit ${r.measured} differs from the claimed ${r.claimed}"
        Verdict.NO_CLAIM -> "exit ${r.measured}; nothing claimed"
        Verdict.NOT_MEASURED -> "exit not measured" + (r.claimed?.let { "; claimed $it" } ?: "")
        Verdict.TOR -> "Tor exit" + (r.claimed?.let { "; claimed $it" } ?: "")
    }
}
