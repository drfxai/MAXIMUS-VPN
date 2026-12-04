package com.example.vpn.smart

import org.json.JSONObject

/**
 * What the phone's own network (outside the VPN) was measured to allow. Each field is a measurement:
 * true, false, or null when it was not measured. Nothing here names the user, the phone or the SIM;
 * routing decisions use these capabilities, not the operator's name.
 */
data class NetworkCapabilityProfile(
    /** wifi / cellular / ethernet / other: the kind of link, never its name. */
    val transport: String = "other",
    val ipv4Available: Boolean? = null,
    val ipv6Available: Boolean? = null,
    val udpAvailable: Boolean? = null,
    val tcpAvailable: Boolean? = null,
    val tlsAvailable: Boolean? = null,
    val http2Available: Boolean? = null,
    val quicAvailable: Boolean? = null,
    val cloudflareReachable: Boolean? = null,
    val echCapable: Boolean? = null,
    val uploadConstrained: Boolean? = null,
    val dnsWorking: Boolean? = null,
    val meteredNetwork: Boolean? = null,
    /** Diagnostic only (MCC+MNC of the carrier, no name, no number); never used to choose a route. */
    val carrierCode: String? = null,
    val measuredAt: Long = 0L,
    /** The network's DNS answered a foreign name with a block-page or private address. */
    val dnsManipulated: Boolean? = null,
    /** A DNS-over-HTTPS resolver at an IP literal answered over this network. */
    val dohReachable: Boolean? = null,
    /** How many of the international TLS references completed a handshake, out of [internationalTried]. */
    val internationalOk: Int? = null,
    val internationalTried: Int? = null,
    /** A domestic reference host accepted a TCP connection (it says nothing about leaving the country). */
    val domesticReachable: Boolean? = null,
    /**
     * TLS to the same address passed with a neutral SNI and was reset or silenced with a commonly filtered
     * one. Null when either handshake could not be compared (for example the neutral one failed too).
     */
    val sniFiltered: Boolean? = null,
    /** QUIC result in words (see NetworkCapabilityDetector.QuicStatus); [quicAvailable] is its yes/no/unknown form. */
    val quicStatus: String? = null,
    /** DNS-over-TLS to an IP-literal resolver completed a verified handshake. */
    val dotReachable: Boolean? = null,
    /**
     * A recursive resolver on this network forwarded a never-seen name to a foreign authoritative server
     * we control (nonce observed). Null = NOT TESTED; it is never inferred from a direct UDP answer.
     */
    val recursiveDnsEgress: Boolean? = null,
    /** SNI comparisons that could be made (neutral name passed) and how many of them cut the filtered name. */
    val sniPairs: Int? = null,
    val sniCut: Int? = null,
    /** International TLS over IPv6 (only measured when the network has IPv6). */
    val ipv6TlsOk: Boolean? = null,
    /** Local salted network identity, used only to reject measurements from a different link. */
    val networkIdentity: String? = null,
    /** Verified TLS handshake to Cloudflare over a literal IPv4 destination on the physical link. */
    val cloudflareIpv4Tls: Boolean? = null,
    /** Verified TLS handshake to Cloudflare over a literal IPv6 destination; null if no IPv6. */
    val cloudflareIpv6Tls: Boolean? = null,
    /**
     * Of the Cloudflare edges tried over IPv4 (fixed literals plus the addresses this network's DNS gave,
     * [CloudflareEdgeProbe]), how many completed a verified handshake. Null when not measured.
     */
    val cloudflareEdgesOk: Int? = null,
    val cloudflareEdgesTried: Int? = null
) {
    /** True when at least one international reference completed TLS; false only when all were tried and failed. */
    val internationalReachable: Boolean? get() = when {
        internationalTried == null || internationalTried == 0 -> null
        (internationalOk ?: 0) > 0 -> true
        else -> false
    }

    /**
     * An anonymous bucket for grouping measurements: the transport plus the capabilities that change
     * which servers can work. Two phones on the same kind of network share it.
     */
    fun key(): String = buildString {
        append(transport)
        append(":v4=").append(flag(ipv4Available))
        append(",v6=").append(flag(ipv6Available))
        append(",udp=").append(flag(udpAvailable))
        append(",tls=").append(flag(tlsAvailable))
        append(",cf=").append(flag(cloudflareReachable))
        append(",dns=").append(flag(dnsWorking))
    }

    /** Readable observations, one per measured capability; unmeasured ones are said to be unmeasured. */
    fun observations(): List<String> = listOf(
        "IPv4" to ipv4Available, "IPv6" to ipv6Available, "UDP (direct DNS abroad)" to udpAvailable, "TCP" to tcpAvailable,
        "TLS" to tlsAvailable, "HTTP/2" to http2Available, "QUIC" to quicAvailable,
        "Cloudflare reachable" to cloudflareReachable,
        "Cloudflare IPv4 TLS" to cloudflareIpv4Tls, "Cloudflare IPv6 TLS" to cloudflareIpv6Tls,
        "ECH" to echCapable, "DNS" to dnsWorking,
        "Upload constrained" to uploadConstrained, "Metered" to meteredNetwork,
        "DNS answers tampered" to dnsManipulated, "Encrypted DNS (DoH) reachable" to dohReachable,
        "International TLS" to internationalReachable, "Domestic sites reachable" to domesticReachable,
        "SNI interference (suspected)" to sniFiltered, "DNS over TLS reachable" to dotReachable,
        "Recursive DNS reaches abroad" to recursiveDnsEgress, "IPv6 international TLS" to ipv6TlsOk
    ).map { (name, value) ->
        when (value) {
            true -> "$name: yes"
            false -> "$name: no"
            null -> "$name: not measured"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("transport", transport)
        networkIdentity?.let { put("networkIdentity", it) }
        fun opt(name: String, v: Boolean?) = put(name, v ?: JSONObject.NULL)
        opt("ipv4Available", ipv4Available)
        opt("ipv6Available", ipv6Available)
        opt("udpAvailable", udpAvailable)
        opt("tcpAvailable", tcpAvailable)
        opt("tlsAvailable", tlsAvailable)
        opt("http2Available", http2Available)
        opt("quicAvailable", quicAvailable)
        opt("cloudflareReachable", cloudflareReachable)
        opt("cloudflareIpv4Tls", cloudflareIpv4Tls)
        opt("cloudflareIpv6Tls", cloudflareIpv6Tls)
        opt("echCapable", echCapable)
        opt("uploadConstrained", uploadConstrained)
        opt("dnsWorking", dnsWorking)
        opt("meteredNetwork", meteredNetwork)
        put("carrierCode", carrierCode ?: JSONObject.NULL)
        put("measuredAt", measuredAt)
        opt("dnsManipulated", dnsManipulated)
        opt("dohReachable", dohReachable)
        put("internationalOk", internationalOk ?: JSONObject.NULL)
        put("internationalTried", internationalTried ?: JSONObject.NULL)
        opt("domesticReachable", domesticReachable)
        opt("sniFiltered", sniFiltered)
        put("quicStatus", quicStatus ?: JSONObject.NULL)
        opt("dotReachable", dotReachable)
        opt("recursiveDnsEgress", recursiveDnsEgress)
        put("sniPairs", sniPairs ?: JSONObject.NULL)
        put("sniCut", sniCut ?: JSONObject.NULL)
        opt("ipv6TlsOk", ipv6TlsOk)
        put("cloudflareEdgesOk", cloudflareEdgesOk ?: JSONObject.NULL)
        put("cloudflareEdgesTried", cloudflareEdgesTried ?: JSONObject.NULL)
    }

    companion object {
        private fun flag(v: Boolean?) = when (v) { true -> "1"; false -> "0"; null -> "?" }

        fun fromJson(o: JSONObject): NetworkCapabilityProfile {
            fun b(name: String): Boolean? = if (!o.has(name) || o.isNull(name)) null else o.optBoolean(name)
            fun i(name: String): Int? = if (!o.has(name) || o.isNull(name)) null else o.optInt(name)
            return NetworkCapabilityProfile(
                transport = o.optString("transport", "other"),
                networkIdentity = o.optString("networkIdentity").takeIf { it.isNotBlank() },
                ipv4Available = b("ipv4Available"), ipv6Available = b("ipv6Available"),
                udpAvailable = b("udpAvailable"), tcpAvailable = b("tcpAvailable"), tlsAvailable = b("tlsAvailable"),
                http2Available = b("http2Available"), quicAvailable = b("quicAvailable"),
                cloudflareReachable = b("cloudflareReachable"),
                cloudflareIpv4Tls = b("cloudflareIpv4Tls"),
                cloudflareIpv6Tls = b("cloudflareIpv6Tls"), echCapable = b("echCapable"),
                uploadConstrained = b("uploadConstrained"), dnsWorking = b("dnsWorking"),
                meteredNetwork = b("meteredNetwork"),
                carrierCode = if (o.isNull("carrierCode")) null else o.optString("carrierCode").ifBlank { null },
                measuredAt = o.optLong("measuredAt"),
                dnsManipulated = b("dnsManipulated"), dohReachable = b("dohReachable"),
                internationalOk = if (!o.has("internationalOk") || o.isNull("internationalOk")) null else o.optInt("internationalOk"),
                internationalTried = if (!o.has("internationalTried") || o.isNull("internationalTried")) null else o.optInt("internationalTried"),
                domesticReachable = b("domesticReachable"), sniFiltered = b("sniFiltered"),
                quicStatus = if (!o.has("quicStatus") || o.isNull("quicStatus")) null else o.optString("quicStatus"),
                dotReachable = b("dotReachable"), recursiveDnsEgress = b("recursiveDnsEgress"),
                sniPairs = i("sniPairs"), sniCut = i("sniCut"), ipv6TlsOk = b("ipv6TlsOk"),
                cloudflareEdgesOk = i("cloudflareEdgesOk"), cloudflareEdgesTried = i("cloudflareEdgesTried")
            )
        }
    }
}
