package com.example.data.model

import com.example.vpn.engine.ProfileExtras
import java.util.Locale

/** Display only the resolved runtime profile, never a guessed Auto transport. */
object ConnectionRoute {
    /**
     * Cloudflare's trace reports a Tor exit as loc=T1 (not a country). Build 176 showed "Tor · Unknown country" for a
     * working Tor exit; it is named for what it is.
     */
    const val TOR_EXIT_CODE = "T1"
    const val TOR_EXIT_NAME = "Tor network"

    /** The exit's English name: a country, "Tor network" for T1, or null when unknown. Pure. */
    fun exitName(countryCode: String?): String? {
        val code = countryCode?.trim()?.uppercase(Locale.US) ?: return null
        if (code == TOR_EXIT_CODE) return TOR_EXIT_NAME
        return code.takeIf { it.length == 2 && it in Locale.getISOCountries() }
            ?.let { Locale.Builder().setRegion(it).build().getDisplayCountry(Locale.ENGLISH) }
    }

    /**
     * The route with its exit, read from the traces through the tunnel (never from an engine's default label):
     *  - Tor routes are the Tor network;
     *  - a WARP route whose trace says Iran is labelled as WARP (Build 200 Iran rig: WARP exits 104.28.x geolocate as IR,
     *    so services see an Iranian address; it is not a clean exit);
     *  - more than one country in [seen] (an engine that spreads connections over several exits, such as Lantern) shows
     *    them all as varying;
     *  - no trace yet while the exit is still being read ([pending]) says so instead of "Unknown country".
     * Pure.
     */
    fun withExitCountry(route: String, countryCode: String?, seen: List<String> = emptyList(), pending: Boolean = false): String =
        "$route · ${exitText(route, countryCode, seen, pending)}"

    const val WARP_IRAN_EXIT = "WARP exit (geolocated as Iran)"
    const val CHECKING_EXIT = "checking exit…"
    const val UNKNOWN_EXIT = "Unknown country"

    /** Whether [route] leaves through Cloudflare WARP (Aether, MASQUE, Matrix's WARP carriers). Pure. */
    fun exitsThroughWarp(route: String): Boolean = route.contains("WARP") || route.startsWith("MASQUE")

    fun exitText(route: String, countryCode: String?, seen: List<String> = emptyList(), pending: Boolean = false): String {
        if (exitsThroughTor(route) && (countryCode == null || countryCode.trim().uppercase(Locale.US) == TOR_EXIT_CODE)) return TOR_EXIT_NAME
        val code = countryCode?.trim()?.uppercase(Locale.US)
        val name = exitName(code) ?: return if (pending) CHECKING_EXIT else UNKNOWN_EXIT
        if (code == "IR" && exitsThroughWarp(route)) return WARP_IRAN_EXIT
        val names = (seen.map { it.trim().uppercase(Locale.US) } + code!!).distinct().mapNotNull { exitName(it) }
        return if (names.size > 1) names.joinToString(" / ") + " (exit varies)" else name
    }

    /**
     * Build 179 device test (N6): a working Tor session showed "Tor · Unknown country" because the exit trace through
     * Tor had not answered yet (the country is read from it). A route whose exit hop is Tor is the Tor network whatever
     * the trace says. Pure.
     */
    fun exitsThroughTor(route: String): Boolean {
        val r = route.trim()
        return r == "Tor" || r.startsWith("Tor ·") || r.startsWith("Tor over ") || r.contains("Tor (chain)") || r.contains("Tor (only)")
    }

    /**
     * A chain of engines by its hops, entry hop first, the way the app names it ("Psiphon over Lantern / Radiance").
     * Build 176 labelled Psiphon over Lantern "Psiphon · Spain": the label was read from the entry hop alone. Pure.
     */
    fun chainLabel(hopTitles: List<String>): String = hopTitles.joinToString(" over ")

    fun label(profile: VlessProfile): String {
        val e = ProfileExtras.read(profile)
        val method = when (e.optString("engine")) {
            "serverless" -> "Direct Serverless · " + when (e.optString("variant")) {
                "oob" -> "OOB"
                "ttl" -> "TTL (disorder)"
                "decoy" -> "Decoy SNI"
                "fragA" -> "Fragment A"
                "fragB" -> "Fragment B"
                else -> "method not reported"
            }
            "aether" -> "Aether WARP · " + when (e.optString("carrier")) {
                "h2" -> "MASQUE HTTP/2"
                "h3" -> "MASQUE HTTP/3"
                "wireguard" -> "WireGuard"
                "wiw" -> "WARP-in-WARP"
                "mim" -> "MASQUE-in-MASQUE"
                "gool" -> "WireGuard over MASQUE"
                else -> "transport not reported"
            }
            "tor" -> "Tor"
            "psiphon" -> "Psiphon"
            "shirokhorshid" -> "Shir o Khorshid · " + when (e.optString("sokMode")) {
                "conduit" -> "Conduit"
                "direct" -> if (e.optBoolean("sokCdn", true)) "Direct + CDN fronting" else "Direct"
                else -> if (e.optBoolean("sokCdn", true)) "Auto + CDN fronting" else "Auto"
            }
            "sing-box" -> "sing-box · ${profile.protocolType}"
            "" -> "${profile.protocolType} · ${profile.transport}"
            else -> e.optString("engine")
        }
        // Build 179 device test (N7): "Aether over Lantern" showed as plain "Aether WARP · MASQUE HTTP/2": the Lantern hop
        // it dials WARP through is part of the route.
        val lantern = if (e.optString("engine") == "aether" && e.optBoolean("lanternHop")) " over Lantern" else ""
        val exit = lantern + if (e.optString("exitNode").isNotBlank()) " · custom exit" else ""
        val relays = listOf("tor" to "Tor", "psiphon" to "Psiphon").mapNotNull { (key, title) ->
            e.optString(key, "off").takeIf { it != "off" }?.let { "$title ($it)" }
        }
        return (listOf(method + exit) + relays).joinToString(" · ")
    }
}
