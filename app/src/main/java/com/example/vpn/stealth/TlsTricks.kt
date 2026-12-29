package com.example.vpn.stealth

import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import kotlin.random.Random

/**
 * Hiddify's TLS tricks as share links carry them (`mc=1`, `padsize=50-200`; HiddifyPanel `tls_mixed_case`,
 * `tls_padding_enable`):
 *
 * - **Mixed-case SNI**: the server name goes out as `wWw.ExAmPle.CoM`. Certificate checks ignore case (RFC 6125),
 *   so the server and CDN accept it, while a filter that matches the name byte for byte misses it. TLS only:
 *   REALITY servers compare the name exactly, so it is never used there. On Xray the letters are drawn again for
 *   every config build; it is also a per-network ladder step ([StealthVariants.MIXED_CASE_SNI]).
 * - **TLS padding**: kept from the link and written back on export so a Hiddify link round-trips, but not sent:
 *   neither stock Xray nor upstream sing-box can size the ClientHello padding extension (only Hiddify's own
 *   sing-box fork can), and padding added outside the TLS stack would break the handshake transcript.
 */
object TlsTricks {
    private val PADDING = Regex("\\d{1,4}(-\\d{1,4})?")

    fun mixedCaseOn(profile: VlessProfile): Boolean = ProfileExtras.read(profile).optBoolean(ProfileExtras.TLS_MIXED_CASE, false)

    /** The link's padding range (`50-200`), kept for export only. */
    fun padding(profile: VlessProfile): String? = ProfileExtras.read(profile).optString(ProfileExtras.TLS_PADDING).takeIf { it.matches(PADDING) }

    /** [name] with random upper/lower case letters; at least one letter differs from the lower-case form when it has letters. */
    fun mixedCase(name: String, random: Random = Random.Default): String {
        if (name.none { it.isLetter() }) return name
        val lower = name.lowercase()
        repeat(8) {
            val out = String(CharArray(lower.length) { i -> lower[i].let { c -> if (c in 'a'..'z' && random.nextBoolean()) c.uppercaseChar() else c } })
            if (out != lower) return out
        }
        val i = lower.indexOfFirst { it in 'a'..'z' }
        return if (i < 0) lower else lower.substring(0, i) + lower[i].uppercaseChar() + lower.substring(i + 1)
    }

    /** True for a TLS (not REALITY) profile whose server name is a domain name. */
    fun mixedCaseApplies(profile: VlessProfile): Boolean {
        if (!profile.security.equals("tls", ignoreCase = true)) return false
        val sni = profile.sni.ifBlank { profile.address }.trim()
        return sni.contains('.') && sni.any { it.isLetter() } && !sni.contains(':') && sni.lowercase().matches(Regex("[a-z0-9.-]+"))
    }

    /** [profile] with mixed-case SNI switched on; the server name is filled from the address when it was empty. */
    fun withMixedCase(profile: VlessProfile): VlessProfile {
        val p = if (profile.sni.isBlank()) profile.copy(sni = profile.address.trim()) else profile
        return ProfileExtras.with(p, ProfileExtras.TLS_MIXED_CASE, true)
    }

    /** The `mc` and `padsize` query pairs of a share link (raw, not yet URL-encoded). */
    fun query(profile: VlessProfile): List<Pair<String, String>> = buildList {
        if (mixedCaseOn(profile)) add("mc" to "1")
        padding(profile)?.let { add("padsize" to it) }
    }

    /** Reads `mc` and `padsize` from a TLS link's query into [profile]. */
    fun fromQuery(profile: VlessProfile, params: Map<String, String>): VlessProfile {
        if (!profile.security.equals("tls", ignoreCase = true)) return profile
        var p = profile
        params["mc"]?.trim()?.lowercase()?.let { if (it == "1" || it == "true") p = ProfileExtras.with(p, ProfileExtras.TLS_MIXED_CASE, true) }
        params["padsize"]?.trim()?.takeIf { it.matches(PADDING) }?.let { p = ProfileExtras.with(p, ProfileExtras.TLS_PADDING, it) }
        return p
    }
}
