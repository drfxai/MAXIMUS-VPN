package com.example.vpn.engine

import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where the patterniha (PattN / Free-Configs) share-link fields stored in [ProfileExtras] go in an Xray outbound.
 *
 * Checked against the JSON names in infra/conf of XTLS/Xray-core v26.11.9 (the core in the bundled libXray) and of
 * patterniha/Xray-core be084ad (v26.12.15, the Serverless program; unchanged from 15494e0 / v26.12.1, 7131abd / v26.11.24, 40fd599 /
 * v26.11.23 and 41a9fa6 / v26.11.22 for these names, except that v26.12.1 adds the `ttl` dialMode family and v26.12.14 the
 * `Decoy222` dialMode option):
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
     * The `dialMode` grammar of the fork (transport/internet/dialmode.go, v26.12.15): ';'-separated options from two
     * families, `oob` (`oob.`, `oob4.`, `oob6.` + a ',' list of bytes 0..255) and `ttl` (`ttl.`, `ttl4.`, `ttl6.` + a
     * ',' list of TTL / hop-limit values 1..255); `_` in a list passes that write through. Each option at most once,
     * and within a family the unfiltered form not together with the 4/6 forms. An `oob` and a `ttl` option may be
     * combined ("oob.9,8;ttl.1,10"). Before v26.12.1 only the `oob` family existed.
     *
     * v26.12.14 adds `Decoy222.[strict.][<method>.]<drop>.<name>` ([validDecoy]), which stands alone (never with `oob`
     * or `ttl`).
     */
    fun validDialMode(mode: String): Boolean {
        if (mode.isEmpty()) return false
        if (mode.contains(DECOY_PREFIX.removeSuffix("."), ignoreCase = true)) {
            // The fork: a Decoy222 option can't be combined with oob or ttl, and appears once.
            return !mode.contains(';') && mode.startsWith(DECOY_PREFIX) && validDecoy(mode.removePrefix(DECOY_PREFIX))
        }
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

    /** What precedes the decoy spec in a `dialMode` (case-sensitive in the fork). */
    const val DECOY_PREFIX = "Decoy222."

    private val DECOY_METHODS = setOf("clienthello", "fullhello", "hellostart", "hostname", "hex")
    private val DECOY_DROPS = setOf("auto", "auto-ipopt", "ipopt", "md5")
    private val HEX = Regex("^(?:[0-9a-fA-F]{2})+$")

    /**
     * What follows [DECOY_PREFIX], as the fork's decoy.Parse reads it (transport/internet/decoy/decoy.go, v26.12.15):
     * `[strict.][clienthello|fullhello|hellostart|hostname|hex.]<auto|auto-ipopt|1..255|ipopt|md5>.<name>`, where
     * name is a DNS name ([validDecoyName]) or, with `hex`, more than 5 bytes in hex.
     */
    fun validDecoy(spec: String): Boolean {
        var rest = spec
        fun next(): String { val w = rest.substringBefore('.'); rest = if (rest.contains('.')) rest.substringAfter('.') else ""; return w }
        var word = next()
        if (word == "strict") word = next()
        var method = "clienthello"
        if (word in DECOY_METHODS) { method = word; word = next() }
        val dropOk = word in DECOY_DROPS || (word.toIntOrNull()?.let { it in 1..255 && it.toString() == word } == true)
        if (!dropOk) return false
        return if (method == "hex") HEX.matches(rest) && rest.length / 2 > 5 else validDecoyName(rest)
    }

    /** The fork's decoy.ValidName: a DNS name (letters, digits, '-', '.'), not an IP address, labels 1..63, at most 253. */
    fun validDecoyName(name: String): Boolean {
        if (name.isEmpty() || name.length > 253) return false
        if (name.all { it.isDigit() || it == '.' } || name.contains(':')) return false
        if (name.split('.').any { it.isEmpty() || it.length > 63 }) return false
        return name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' }
    }

    /**
     * Rootless SNI spoofing in the fork (Linux and Android only): before the TLS ClientHello a decoy ClientHello with
     * [sni] goes out with a TTL the fork measures per server ("auto"), so it reaches the firewall but dies before the
     * server; the kernel's retransmission then carries the real ClientHello. Not "strict": when the decoy can't be
     * sent the connection goes out unchanged, which the Serverless decoy variant then falls back from to OOB.
     */
    fun decoyDialMode(sni: String): String {
        require(validDecoyName(sni)) { "invalid decoy SNI" }
        return "${DECOY_PREFIX}auto.${sni.lowercase()}"
    }

    /**
     * Decoy SNIs offered for [decoyDialMode], the default first. chatgpt.com is PattN's preset
     * (`Decoy222.auto.chatgpt.com`); auth.vercel.com is patterniha/SNI-Spoofing's default whitelisted name; www.chess.com
     * is PattNG's newest MASQUE SNI; www.google.com stays reachable everywhere. On the Iran test server (TLS handshakes to
     * six SNI-blocked sites, 2026-12-16) they carried 88/90, 59/60, 59/60 and 27/30. Each must stay reachable inside
     * Iran, or the firewall blocks the decoy itself.
     */
    val DECOY_SNIS = listOf("chatgpt.com", "auth.vercel.com", "www.chess.com", "www.google.com")
    const val DEFAULT_DECOY_SNI = "chatgpt.com"

    private val DIAL_MODE_OPTIONS = setOf("oob", "oob4", "oob6", "ttl", "ttl4", "ttl6")

    /**
     * The `ttl` preset next to patterniha's `oob` (Serverless variant "ttl", [com.example.vpn.sidecar.ServerlessSidecar]):
     * the first write (the first piece of the fragmented ClientHello) leaves with TTL 1, so it dies at the first hop and
     * the kernel resends it after the rest; the server gets the ClientHello out of order, the way ByeDPI's "disorder"
     * method does it, but inside the fork with no root and no raw socket.
     */
    const val TTL_DIAL_MODE = "ttl.1"
}
