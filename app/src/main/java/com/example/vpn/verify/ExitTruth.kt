package com.example.vpn.verify

import java.util.Locale

/**
 * Exit truth: the country a connection says it exits in (its name's flag, country code or country name) next to the
 * country the exit check through the tunnel measured, with a warning when they differ.
 *
 * A config's name is a claim, not a measurement: free and shared lists often label a CDN-fronted server "🇩🇪 Germany"
 * while its traffic leaves from somewhere else. Only explicit markers in the name are read for the claim (see
 * [claimedCountry]); the profile's stored country (set by a clean-IP scan from the Cloudflare edge, for example) is not
 * a claim about the exit.
 *
 * The measured side must come from a real geo lookup through the tunnel (the Cloudflare trace's loc); callers pass
 * null when they have none, and the verdict is then NOT_MEASURED (shown as "unknown"), never a guess.
 *
 * Pure (java.util only) and shared: the Android app and the Windows app compile this same file
 * (core/build.gradle.kts, sharedAndroidSources).
 */
object ExitTruth {
    enum class Verdict {
        /** The measured exit is the claimed country. */
        MATCH,
        /** The measured exit is another country than the name claims: warn. */
        MISMATCH,
        /** Nothing in the name explicitly claims a country (built-in engines, plain names): the measured country alone is shown. */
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

    /** Common aliases in explicit markers ("[UK]" is GB in ISO 3166). */
    private val ALIASES = mapOf("UK" to "GB")

    /**
     * Two-letter codes that are never taken as a claim even inside an explicit marker: tags and transport words that
     * are also ISO codes (CF Cloudflare, TG Telegram, YT YouTube, WS WebSocket, SS Shadowsocks, LA Los Angeles, AI,
     * TV...), and IR, because a connection from Iran is never meant to exit in Iran ("🇮🇷 → 🇩🇪" relays).
     */
    private val NEVER_CLAIMED = setOf("CF", "TG", "YT", "WS", "SS", "LA", "AI", "TV", "GG", "MS", "PS", "SA", "ST", "IR")

    /** A valid ISO 3166 alpha-2 code for [raw] (aliases applied), or null. */
    fun normalize(raw: String?): String? {
        val c = raw?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 } ?: return null
        val code = ALIASES[c] ?: c
        return code.takeIf { it in ISO }
    }

    /** Every country flag emoji pair in [text], in order (🇩🇪 -> DE). */
    fun flagCountries(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val next = i + Character.charCount(cp)
            if (cp in 0x1F1E6..0x1F1FF && next < text.length) {
                val cp2 = text.codePointAt(next)
                if (cp2 in 0x1F1E6..0x1F1FF) {
                    normalize("${'A' + (cp - 0x1F1E6)}${'A' + (cp2 - 0x1F1E6)}")?.let { out += it }
                    i = next + Character.charCount(cp2)
                    continue
                }
            }
            i = next
        }
        return out
    }

    /** The country a flag emoji pair names, the first one in [text]; null when there is none. */
    fun flagCountry(text: String): String? = flagCountries(text).firstOrNull()

    /** The free config list's prefix ("DE · VLESS 12", FreeConfigList, set from a geo lookup): always a country. */
    private val LIST_PREFIX = Regex("^([A-Z]{2}) \u00B7 ")
    private val BRACKETED = Regex("[\\[(]([A-Z]{2})[\\])]")

    /**
     * The country [name] explicitly claims, or null. Only explicit markers count: a flag emoji (the last one when a
     * name lists several, as in "🇮🇷 → 🇩🇪" relays), the free list's "DE · " prefix, or a bracketed upper-case code ("[DE]", "(NL)").
     * Bare two-letter words, TLDs and country names in free text are not read: guessing from them gave false
     * mismatches (SS Shadowsocks, LA Los Angeles, AI, TV, "Iran Tunnel"), so a name without a marker claims nothing
     * and only the measured exit is shown.
     */
    fun claimedCountry(name: String?): String? {
        val n = name?.takeIf { it.isNotBlank() } ?: return null
        flagCountries(n).lastOrNull { it !in NEVER_CLAIMED }?.let { return it }
        if (flagCountries(n).isNotEmpty()) return null
        LIST_PREFIX.find(n)?.groupValues?.get(1)?.let { claim(it) }?.let { return it }
        BRACKETED.findAll(n).map { it.groupValues[1] }.mapNotNull { claim(it) }.lastOrNull()?.let { return it }
        return null
    }

    private fun claim(raw: String): String? = normalize(raw)?.takeIf { raw.uppercase(Locale.ROOT) !in NEVER_CLAIMED && it !in NEVER_CLAIMED }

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
