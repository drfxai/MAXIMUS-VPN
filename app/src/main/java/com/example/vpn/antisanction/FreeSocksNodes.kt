package com.example.vpn.antisanction

import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile

/**
 * The user's own FreeSocks subscription (Unredacted's free service: Xray / Remnawave, VLESS over WebSocket + TLS behind
 * a CDN, "freedom-ws", and VLESS REALITY). The app ships no shared key: each user pastes their own subscription address,
 * which the app's normal subscription importer fetches and parses (with its mirrors and offline copy).
 *
 * The FreeSocks control plane (github.com/unredacted/freesocks-control-plane, docs/backends.md) serves a member's
 * subscription at `<site>/api/v1/sub/<token>`, where the token is an opaque per-key capability. The 32-digit account
 * number is only a sign-in secret (stored hashed, docs/account-number-design.md); the address cannot be derived from it,
 * so the wizard asks for the address and explains where to copy it. Pure, so the rules are unit-tested.
 */
object FreeSocksNodes {
    /** Free tier as the wizard states it: 50 GB a month for 90 days, then the key must be renewed. */
    const val FREE_TIER_GB = 50
    const val FREE_TIER_DAYS = 90
    const val SITE = "https://freesocks.org"

    sealed class Input {
        data class Subscription(val url: String) : Input()
        /** A 32-digit account number: not enough to fetch anything (see the class comment). */
        object AccountNumber : Input()
        object Invalid : Input()
    }

    fun classify(raw: String): Input {
        val t = raw.trim()
        val digits = t.filter { !it.isWhitespace() && it != '-' }
        if (digits.length == 32 && digits.all { it.isDigit() }) return Input.AccountNumber
        val first = t.split(Regex("\\s+")).firstOrNull().orEmpty()
        return if (first.startsWith("https://", ignoreCase = true) && first.length in 12..2048 && first.none { it.isISOControl() })
            Input.Subscription(t) else Input.Invalid
    }

    /** Ranks the transports: WebSocket/HTTPUpgrade/XHTTP over TLS (CDN-fronted, "freedom-ws") first, then REALITY. */
    fun rank(p: VlessProfile): Int {
        val transport = p.transport.trim().lowercase()
        val security = p.security.trim().lowercase()
        return when {
            security == "tls" && transport in setOf("ws", "websocket", "httpupgrade", "xhttp", "splithttp") -> 0
            security == "reality" -> 1
            security == "tls" -> 2
            else -> 3
        }
    }

    /** A node this mode may use: VLESS or Trojan with TLS or REALITY, not in a country the AI services refuse. */
    fun usable(p: VlessProfile): Boolean {
        if (p.profileType != ProfileType.VLESS) return false
        if (p.protocolType != ProtocolType.VLESS && p.protocolType != ProtocolType.TROJAN) return false
        if (p.address.isBlank() || p.port !in 1..65535) return false
        if (rank(p) > 2) return false
        val country = countryHint(p.name) ?: p.countryCode?.uppercase()
        return country == null || country !in AiServices.UNSUPPORTED_COUNTRIES
    }

    /** The ISO country of the first flag emoji in a node name ("🇩🇪 Germany"), or null. */
    fun countryHint(name: String): String? {
        val cps = name.codePoints().toArray()
        for (i in 0 until cps.size - 1) {
            val a = cps[i] - REGIONAL_A
            val b = cps[i + 1] - REGIONAL_A
            if (a in 0..25 && b in 0..25) return "${'A' + a}${'A' + b}"
        }
        return null
    }

    private const val REGIONAL_A = 0x1F1E6

    /**
     * The nodes to try, best first: the one that worked last on this network, then by transport [rank], keeping the
     * subscription's own order inside a rank. At most [limit] (libXray tests five configs per call).
     */
    fun order(nodes: List<VlessProfile>, lastGoodId: String?, limit: Int = 4): List<VlessProfile> {
        val usable = nodes.filter(::usable)
        val last = usable.firstOrNull { it.id == lastGoodId }
        val rest = usable.filter { it.id != lastGoodId }.withIndex()
            .sortedWith(compareBy({ rank(it.value) }, { it.index })).map { it.value }
        return (listOfNotNull(last) + rest).take(limit)
    }
}
