package com.example.vpn.health

import com.example.data.model.ProfileType
import com.example.data.model.VlessProfile
import org.json.JSONObject

/**
 * Nodes a ping or latency test says nothing about (patterniha's Serverless-for-Iran notes: "don't latency-test these
 * configs; the test result is meaningless"):
 * - **Direct Serverless** ([com.example.vpn.sidecar.ServerlessSidecar]): there is no server; every site is dialled
 *   directly with DPI masks, so a "server" ping measures nothing.
 * - **Serverless-type and MITM-DomainFronting-type Xray JSON**: whole configs whose only way out is `freedom`/`direct`
 *   (with finalmask / dialMode tricks), or that terminate TLS locally (`verifyPeerCertByName: "fromMitm"`) and re-send
 *   to the same CDN address with another SNI. A latency probe through them either fails for no reason or passes when
 *   real sites do not.
 * - **XDRIVE** ([com.example.vpn.engine.XDriveImport]): the server is never dialled (its address is a placeholder);
 *   data goes through files in a storage folder, so a ping is meaningless and the round trip is seconds by design.
 *
 * Their only health signal is a verified HTTPS fetch through the TUN (TunMeter / the active-tunnel probe). Tests
 * report them as not measured ([com.example.data.model.ServerTestStatus.Idle]) instead of down or fast, and Smart's
 * latency gate does not reject them. Pure.
 */
object LatencyExempt {
    const val REASON = "measured only by a verified HTTPS fetch through the tunnel (a latency test means nothing here)"

    fun exempt(profile: VlessProfile): Boolean {
        if (com.example.vpn.sidecar.ServerlessSidecar.handles(profile)) return true
        if (com.example.vpn.engine.XDriveImport.isXDrive(profile)) return true
        if (profile.verifyPeerCertByName.trim().equals("fromMitm", ignoreCase = true)) return true
        if (profile.profileType != ProfileType.XRAY_JSON) return false
        val root = runCatching { JSONObject(profile.rawConfig) }.getOrNull() ?: return false
        return mitmFronting(root) || serverlessShaped(root)
    }

    /** True when any outbound checks the peer certificate `fromMitm` (MITM-DomainFronting). Pure. */
    fun mitmFronting(root: JSONObject): Boolean {
        val outbounds = root.optJSONArray("outbounds") ?: return false
        for (i in 0 until outbounds.length()) {
            val tls = outbounds.optJSONObject(i)?.optJSONObject("streamSettings")?.optJSONObject("tlsSettings") ?: continue
            if (tls.optString("verifyPeerCertByName").equals("fromMitm", ignoreCase = true)) return true
        }
        return false
    }

    /**
     * True when the config has no proxy outbound at all (only freedom/direct, blackhole/block, dns, loopback) and at
     * least one direct outbound carries a DPI trick (finalmask or sockopt.dialMode): the Serverless shape. Pure.
     */
    fun serverlessShaped(root: JSONObject): Boolean {
        val outbounds = root.optJSONArray("outbounds") ?: return false
        var tricks = false
        for (i in 0 until outbounds.length()) {
            val o = outbounds.optJSONObject(i) ?: continue
            when (o.optString("protocol").lowercase()) {
                "freedom", "direct" -> {
                    val stream = o.optJSONObject("streamSettings")
                    if (stream?.has("finalmask") == true || stream?.optJSONObject("sockopt")?.has("dialMode") == true) tricks = true
                }
                "blackhole", "block", "dns", "loopback" -> Unit
                else -> return false
            }
        }
        return tricks
    }
}
