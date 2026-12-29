package com.example.vpn.stealth

import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.engine.EngineSelectionPolicy
import com.example.vpn.stealth.recordslice.RecordSliceConfig
import com.example.vpn.stealth.recordslice.TlsRecordSlicer
import com.example.xray.RealityFingerprint
import org.json.JSONArray
import org.json.JSONObject

/**
 * Alternate ways to send the same connection that only change what the client puts on the wire, so
 * they work against the user's existing server without any server change:
 *
 * - TLS and REALITY over TCP (direct or through a CDN): the ClientHello split into small TCP pieces
 *   (DPI that does not reassemble cannot read the SNI), the two-stage split Iranian users rely on
 *   (1-byte TLS records sent as tiny TCP segments), another browser's TLS fingerprint, both, and
 *   for TLS with a domain name, Encrypted ClientHello fetched over DoH (hides the SNI entirely when the
 *   site supports ECH).
 * - Other TCP (VLESS Encryption, Shadowsocks, VMess): the first packets split into random pieces, which
 *   breaks first-packet length and entropy classifiers.
 * - QUIC (Hysteria2) and WireGuard: random junk datagrams before the handshake, as AmneziaWG does, so a
 *   classifier that looks at the first packet of a UDP flow sees noise. Servers drop the junk.
 *
 * - TLS and REALITY over TCP without ECH, as a further escalation: the ClientHello re-framed into several valid
 *   TLS records cut around the server name (3 records at its first dot, 7 records around it, or records of
 *   alternating versions), through a local bridge ([com.example.vpn.stealth.recordslice.RecordSliceBridge]).
 *
 * Every profile the app runs on Xray gets at least two alternates. Which one works is decided by a
 * real request through each ([StealthPathFinder]), never assumed.
 */
object StealthVariants {
    data class Variant(val key: String, val label: String, val profile: VlessProfile)

    const val FRAGMENT = "fragment"
    const val DOUBLE_FRAGMENT = "double-fragment"
    const val FINGERPRINT = "fingerprint"
    const val FRAGMENT_FINGERPRINT = "fragment+fingerprint"
    const val ECH = "ech"
    const val SPLIT_FIRST = "split-first"
    const val SPLIT_FIRST_THREE = "split-first-three"
    const val NOISE = "noise"
    const val NOISE_BURST = "noise-burst"
    /** Hiddify's mixed-case SNI ([TlsTricks]); TLS only, never REALITY. */
    const val MIXED_CASE_SNI = "mixed-case-sni"

    /** DoH resolver Xray asks for the site's ECH configuration (HTTPS record). */
    const val ECH_DNS = "https://1.1.1.1/dns-query"

    private val TCP_TRANSPORTS = setOf("tcp", "raw", "ws", "grpc", "xhttp", "splithttp", "httpupgrade", "http", "h2")

    /**
     * Alternates for [profile], best first; empty for profiles that do not run on Xray. MAXIMUS Autopilot (P0 item 8):
     * every alternate is security-valid by construction ([com.example.vpn.autopilot.PathSafety.mayGenerateVariant]):
     * never a Trojan without TLS (build 221, 00:48:25), never one that drops the TLS / REALITY layer, never a plain
     * credential-bearing path.
     */
    fun of(profile: VlessProfile): List<Variant> =
        candidates(profile).filter { com.example.vpn.autopilot.PathSafety.mayGenerateVariant(profile, it.profile) }

    private fun candidates(profile: VlessProfile): List<Variant> {
        if (profile.profileType == ProfileType.XRAY_JSON) return emptyList()
        if (EngineSelectionPolicy.select(profile) != EngineSelectionPolicy.Runtime.XRAY) return emptyList()
        val mask = parseMask(profile.finalMask) ?: return emptyList()
        return when {
            profile.protocolType == ProtocolType.HYSTERIA2 || profile.protocolType == ProtocolType.WIREGUARD ->
                udpVariants(profile, mask)
            profile.transport.lowercase().ifBlank { "tcp" } !in TCP_TRANSPORTS -> emptyList()
            profile.security.lowercase() in setOf("tls", "reality") -> tlsVariants(profile, mask)
            else -> plainTcpVariants(profile, mask)
        }
    }

    /**
     * Other browser fingerprints to try for [profile], in rotation order (chrome, then firefox, then safari),
     * without the one it already sends. Only post-quantum fingerprints are used: REALITY servers on Xray
     * v26.9.8+ drop a ClientHello without an X25519MLKEM768 key share ([RealityFingerprint]). For REALITY
     * the saved fingerprint counts as what is really sent (edge goes out as chrome), so it is not tried twice.
     * "unsafe" on TLS means Go TLS with custom cipher suites; another fingerprint would drop them.
     */
    fun fingerprintRotation(profile: VlessProfile): List<String> {
        val fp = profile.fingerprint.trim().lowercase()
        val reality = profile.security.equals("reality", ignoreCase = true)
        if (!reality && fp == "unsafe") return emptyList()
        val current = if (reality) RealityFingerprint.effectiveForRotation(fp) else
            RealityFingerprint.effectiveForRotation(fp).takeIf { RealityFingerprint.isPqCapable(fp) }
        return RealityFingerprint.PQ_ROTATION.filter { it != current }.take(MAX_FINGERPRINT_ALTERNATES)
    }

    /** The variant key of the fingerprint alternate that sends [fingerprint] (one key per browser, so a per-network winner is exact). */
    fun fingerprintKey(fingerprint: String): String = "$FINGERPRINT-${fingerprint.lowercase()}"

    /** The browser a variant key sends, or null when the key is not a fingerprint alternate. */
    fun fingerprintOf(key: String): String? = key.removePrefix("$FINGERPRINT-").takeIf { key.startsWith("$FINGERPRINT-") && it in RealityFingerprint.PQ_ROTATION }

    /** At most this many fingerprint alternates per profile; the third browser is the one it already sends. */
    const val MAX_FINGERPRINT_ALTERNATES = 2

    /** The variant with [key] for [profile], if it still applies (used to reuse the last winner). */
    fun find(profile: VlessProfile, key: String): Variant? = of(profile).firstOrNull { it.key == key }

    private fun tlsVariants(profile: VlessProfile, mask: JSONObject): List<Variant> {
        val out = mutableListOf<Variant>()
        val hasTcpMask = mask.optJSONArray("tcp")?.let { it.length() > 0 } == true
        val altFps = fingerprintRotation(profile)
        val altFp = altFps.firstOrNull()
        val fragmented = if (hasTcpMask) null else profile.copy(finalMask = withTcp(mask, helloFragment()).toString())
        fragmented?.let { out += Variant(FRAGMENT, "TLS handshake split into small pieces", it) }
        if (!hasTcpMask) {
            out += Variant(DOUBLE_FRAGMENT, "TLS handshake split into 1-byte records and tiny packets",
                profile.copy(finalMask = withTcpChain(mask, doubleFragment()).toString()))
        }
        altFps.forEach { out += Variant(fingerprintKey(it), "${it.replaceFirstChar(Char::uppercase)} TLS fingerprint", profile.copy(fingerprint = it)) }
        if (fragmented != null && altFp != null) {
            out += Variant(FRAGMENT_FINGERPRINT, "Split handshake with a $altFp fingerprint", fragmented.copy(fingerprint = altFp))
        }
        val sni = profile.sni.ifBlank { profile.host }
        if (profile.security.equals("tls", ignoreCase = true) && profile.echConfigList.isBlank() && isDomain(sni)) {
            out += Variant(ECH, "Encrypted ClientHello (hides the server name)", profile.copy(echConfigList = "$sni+$ECH_DNS"))
        }
        if (out.size < 2 && !hasTcpMask) {
            out += Variant(SPLIT_FIRST, "First packets split into random pieces", profile.copy(finalMask = withTcp(mask, packetFragment("1-3", "40-120")).toString()))
        }
        if (TlsTricks.mixedCaseApplies(profile) && !TlsTricks.mixedCaseOn(profile)) {
            out += Variant(MIXED_CASE_SNI, "Server name in mixed case (wWw.ExAmPle.CoM)", TlsTricks.withMixedCase(profile))
        }
        out += recordSliceVariants(profile)
        return out
    }

    /**
     * TLS record-layer slicing around the server name ([TlsRecordSlicer]) through the local bridge: the escalation
     * after the native fragment and fingerprint alternates. REALITY-safe (whole, non-empty records), so for REALITY
     * these are the only ClientHello splits beyond the 1-3 packet fragment [com.example.vpn.smart.FragmentPolicy]
     * allows. Never with ECH. Which one carries traffic is learned per network like every other alternate.
     */
    private fun recordSliceVariants(profile: VlessProfile): List<Variant> {
        if (!RecordSliceConfig.eligible(profile)) return emptyList()
        return RECORD_SLICE_ORDER.map { vector ->
            Variant(recordSliceKey(vector), vector.label, RecordSliceConfig.enable(profile, vector))
        }
    }

    /** Record-slicing vectors, in the order they are tried. */
    val RECORD_SLICE_ORDER = listOf(TlsRecordSlicer.Vector.SNI_DOT_3, TlsRecordSlicer.Vector.SNI_FIB_7, TlsRecordSlicer.Vector.ALT_VERSION)

    const val RECORD_SLICE_PREFIX = "record-"

    /** "record-sni-dot-3" and the like. */
    fun recordSliceKey(vector: TlsRecordSlicer.Vector): String = RECORD_SLICE_PREFIX + vector.key

    private fun plainTcpVariants(profile: VlessProfile, mask: JSONObject): List<Variant> {
        if (mask.optJSONArray("tcp")?.let { it.length() > 0 } == true) return emptyList()
        return listOf(
            Variant(SPLIT_FIRST, "First packet split into random pieces", profile.copy(finalMask = withTcp(mask, packetFragment("1-1", "20-60")).toString())),
            Variant(SPLIT_FIRST_THREE, "First three packets split into random pieces", profile.copy(finalMask = withTcp(mask, packetFragment("1-3", "50-150")).toString()))
        )
    }

    private fun udpVariants(profile: VlessProfile, mask: JSONObject): List<Variant> {
        val udp = mask.optJSONArray("udp") ?: JSONArray()
        // A config that already sends junk (AmneziaWG Jc) is its own noise variant.
        if ((0 until udp.length()).any { udp.optJSONObject(it)?.optString("type") == "noise" }) return emptyList()
        return listOf(
            Variant(NOISE, "Junk packet before the handshake", profile.copy(finalMask = withUdp(mask, noise(1, "40-120", "0")).toString())),
            Variant(NOISE_BURST, "Burst of junk packets before the handshake", profile.copy(finalMask = withUdp(mask, noise(4, "30-90", "5-15")).toString()))
        )
    }

    internal fun helloFragment(): JSONObject = JSONObject().put("type", "fragment").put(
        "settings", JSONObject().put("packets", "tlshello").put("length", "100-200").put("delay", "10-20")
    )

    /**
     * The two-stage split (patterniha's Serverless-for-Iran, FIX BPB without the empty record): the
     * ClientHello becomes a 104-byte TLS record followed by 1-byte records, all in one write (a single
     * zero delay merges them), then that write leaves as a 114-byte TCP segment and about ten 1-byte
     * segments 1 ms apart. Every TLS server accepts it; filters that read the SNI from one record or
     * one segment cannot.
     */
    internal fun doubleFragment(): JSONArray = JSONArray(
        JSONObject(com.example.panels.BpbFix.FINAL_MASK).getJSONArray("tcp").toString()
    )

    private fun packetFragment(packets: String, length: String): JSONObject = JSONObject().put("type", "fragment").put(
        "settings", JSONObject().put("packets", packets).put("length", length).put("delay", "5-15")
    )

    private fun noise(count: Int, length: String, delay: String): JSONObject {
        val items = JSONArray()
        repeat(count) { items.put(JSONObject().put("rand", length).put("delay", delay)) }
        return JSONObject().put("type", "noise").put("settings", JSONObject().put("reset", 120).put("noise", items))
    }

    private fun withTcp(mask: JSONObject, item: JSONObject): JSONObject =
        JSONObject(mask.toString()).put("tcp", JSONArray().put(item))

    private fun withTcpChain(mask: JSONObject, items: JSONArray): JSONObject =
        JSONObject(mask.toString()).put("tcp", items)

    private fun withUdp(mask: JSONObject, item: JSONObject): JSONObject {
        val copy = JSONObject(mask.toString())
        val udp = copy.optJSONArray("udp") ?: JSONArray()
        udp.put(item)
        return copy.put("udp", udp)
    }

    private fun parseMask(raw: String): JSONObject? =
        if (raw.isBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrNull()

    private fun isDomain(name: String): Boolean =
        name.contains('.') && !name.contains(':') && !name.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
}
