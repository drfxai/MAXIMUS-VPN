package com.example.vpn.connections

import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherSettings
import com.example.vpn.sidecar.AetherSidecar

/**
 * Automatic Aether MASQUE attempts take the first gateway that passes Aether's own transport validation (`--scan turbo`)
 * instead of the default balanced scan, on every network. The Irancell plan already did this ([IrancellWarp.forAttempt]).
 *
 * Iran VPS test, 2026-12-10 (Aether v2.4.0, MASQUE over HTTP/2, SNI chatgpt.com, IPv4, whole ClientHello): balanced
 * waits for six gateways and a quiet period and served SOCKS after 56–69 s; turbo served after 3.0, 5.1, 7.7 and 4.0 s
 * through gateways of the same range, with the same end-to-end data check. On a measured Cloudflare-filtered link the
 * HTTP/2 attempt's window is 60 s ([ConnectionEngineRunner.FILTERED_BUDGET_MS]), so a balanced scan was cut just before
 * it would have served, and the ladder went on to HTTP/3 and WireGuard, whose data the same link blocked. A turbo
 * HTTP/3 scan also gives up after 45 s instead of 120 s, which leaves the rest of the ladder its time.
 *
 * A scan the user set (anything but balanced, the default), a pinned endpoint, a remembered clean gateway (no scan at
 * all) and Tor/Psiphon carriers keep their own settings.
 */
object AetherFirstGateway {
    const val SCAN = "turbo"
    val CARRIERS = setOf("h2", "h3", "gool")

    /** Whether [extras] is an attempt this rule changes. Pure. */
    fun applies(extras: org.json.JSONObject, automatic: Boolean): Boolean {
        if (!automatic || extras.optString("carrier") !in CARRIERS) return false
        val options = AetherSettings.read(extras)
        return options.scan == "balanced" && options.endpoint.isBlank() && options.tor == "off" && options.psiphon == "off" &&
            extras.optString(AetherSidecar.CLEAN_H2_PEER).isBlank() && extras.optString(AetherSidecar.CLEAN_PEER).isBlank()
    }

    /** [candidate] with the first-verified-gateway scan when [applies]; otherwise unchanged. Pure. */
    fun forAttempt(candidate: VlessProfile, automatic: Boolean): VlessProfile {
        val extras = ProfileExtras.read(candidate)
        if (!applies(extras, automatic)) return candidate
        return candidate.copy(extraSettings = org.json.JSONObject(extras.toString()).put("scan", SCAN).toString())
    }
}
