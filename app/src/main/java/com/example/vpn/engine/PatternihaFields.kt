package com.example.vpn.engine

import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where the patterniha (PattN / Free-Configs) share-link fields stored in [ProfileExtras] go in an Xray outbound.
 *
 * Checked against the JSON names in infra/conf of XTLS/Xray-core v26.11.9 (the core in the bundled libXray) and of
 * patterniha/Xray-core 15494e0 (v26.12.1, the Serverless program; unchanged from 7131abd / v26.11.24, 40fd599 / v26.11.23 and 41a9fa6 / v26.11.22
 * for these names, except that v26.12.1 adds the `ttl` dialMode family):
 * - `tut` → `sockopt.tcpUserTimeout`, `esr` → `tlsSettings.enableSessionResumption`, `cp` → `tlsSettings.curvePreferences`
 *   exist in both cores, so [applyStock] writes them on stock Xray too; they do not need the fork.
 * - `dialMode` → `sockopt.dialMode` exists only in the fork. The fork parses it before every dial and fails the dial
 *   when it does not parse ([validDialMode] follows that grammar), so an invalid value never reaches it.
 * - finalmask `merge`, `borrow` and `proxy-protocol` TCP masks and the `tcp4`/`tcp6`/`udp4`/`udp6` family lists are
 *   fork-only too (see vpn/sidecar/ForkXraySidecar).
 */
object PatternihaFields {
    private val ATOI = Regex("[+-]?[0-9]+")

    /**
     * Whether the outbound of [profile] connects over TCP, the only place `tcpUserTimeout` means anything (the rule
     * PattN applies too): not Hysteria2, WireGuard or TUIC (UDP), not mKCP, and not XHTTP with TLS whose only ALPN is
     * `h3`, which Xray dials over QUIC.
     */
    fun tcpUserTimeoutApplies(profile: VlessProfile): Boolean {
        if (profile.protocolType in setOf(ProtocolType.HYSTERIA2, ProtocolType.WIREGUARD, ProtocolType.TUIC)) return false
        val transport = profile.transport.trim().lowercase()
        if (transport == "kcp" || transport == "mkcp") return false
        if ((transport == "xhttp" || transport == "splithttp") && profile.security.equals("tls", ignoreCase = true)) {
            val alpn = profile.alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (alpn == listOf("h3")) return false
        }
        return true
    }

    /** The link's `tut` in milliseconds where it applies ([tcpUserTimeoutApplies]), else null. */
    fun tcpUserTimeout(profile: VlessProfile): Int? =
        ProfileExtras.read(profile).optInt(ProfileExtras.PATT_TCP_USER_TIMEOUT, 0)
            .takeIf { it > 0 && tcpUserTimeoutApplies(profile) }

    /** The link's `cp` as a list: split on ',' (PattN) or ':' (OpenSSL style), trimmed, blanks dropped. */
    fun curvePreferences(profile: VlessProfile): List<String> =
        ProfileExtras.read(profile).optString(ProfileExtras.PATT_CURVE_PREFERENCES)
            .split(',', ':').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * Writes `tut`, `esr` and `cp` of [profile] into [stream] (an outbound's streamSettings). Session resumption and
     * curve preferences are TLS settings; REALITY has neither, so they are only written into an existing tlsSettings.
     */
    fun applyStock(stream: JSONObject, profile: VlessProfile): JSONObject {
        tcpUserTimeout(profile)?.let { timeout ->
            val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
            sockopt.put("tcpUserTimeout", timeout)
        }
        stream.optJSONObject("tlsSettings")?.let { tls ->
            if (ProfileExtras.read(profile).optBoolean(ProfileExtras.PATT_SESSION_RESUMPTION, false)) {
                tls.put("enableSessionResumption", true)
            }
            curvePreferences(profile).takeIf { it.isNotEmpty() }?.let { tls.put("curvePreferences", JSONArray(it)) }
        }
        return stream
    }

    /** The link's `dialMode` when the fork would accept it ([validDialMode]), else null. */
    fun dialMode(profile: VlessProfile): String? =
        ProfileExtras.read(profile).optString(ProfileExtras.PATT_DIAL_MODE).trim().takeIf { validDialMode(it) }

    /**
     * The `dialMode` grammar of the fork (transport/internet/dialmode.go, v26.12.1): ';'-separated options from two
     * families, `oob` (`oob.`, `oob4.`, `oob6.` + a ',' list of bytes 0..255) and `ttl` (`ttl.`, `ttl4.`, `ttl6.` + a
     * ',' list of TTL / hop-limit values 1..255); `_` in a list passes that write through. Each option at most once,
     * and within a family the unfiltered form not together with the 4/6 forms. An `oob` and a `ttl` option may be
     * combined ("oob.9,8;ttl.1,10"). Before v26.12.1 only the `oob` family existed.
     */
    fun validDialMode(mode: String): Boolean {
        if (mode.isEmpty()) return false
        val seen = mutableSetOf<String>()
        for (entry in mode.split(';')) {
            val name = entry.substringBefore('.', missingDelimiterValue = "")
            if (name !in DIAL_MODE_OPTIONS || !entry.startsWith("$name.")) return false
            if (!seen.add(name)) return false
            val list = entry.removePrefix("$name.")
            if (list.isEmpty()) return false
            val range = if (name.startsWith("ttl")) 1..255 else 0..255
            for (part in list.split(',')) {
                if (part == "_") continue
                // Go's strconv.Atoi: optional sign, ASCII digits only.
                if (!ATOI.matches(part)) return false
                if ((part.toIntOrNull() ?: return false) !in range) return false
            }
        }
        for (family in listOf("oob", "ttl")) {
            if (family in seen && ("${family}4" in seen || "${family}6" in seen)) return false
        }
        return true
    }

    private val DIAL_MODE_OPTIONS = setOf("oob", "oob4", "oob6", "ttl", "ttl4", "ttl6")

    /**
     * The `ttl` preset next to patterniha's `oob` (Serverless variant "ttl", [com.example.vpn.sidecar.ServerlessSidecar]):
     * the first write (the first piece of the fragmented ClientHello) leaves with TTL 1, so it dies at the first hop and
     * the kernel resends it after the rest; the server gets the ClientHello out of order, the way ByeDPI's "disorder"
     * method does it, but inside the fork with no root and no raw socket.
     */
    const val TTL_DIAL_MODE = "ttl.1"
}
