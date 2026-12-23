package com.example.ui.vip

import com.example.data.model.ProtocolType
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import java.util.Locale

/** Numbers, latency and names the way the VIP screen shows them. Pure code, shared with the tests. */
object VipFormat {

    /** Persian (Extended Arabic-Indic) digits for the fa locale; Latin digits elsewhere. Codes are never passed here. */
    fun digits(text: String, persian: Boolean): String {
        if (!persian) return text
        val out = StringBuilder(text.length)
        for (ch in text) out.append(if (ch in '0'..'9') '\u06F0' + (ch - '0') else ch)
        return out.toString()
    }

    fun num(n: Long, persian: Boolean): String = digits(n.toString(), persian)
    fun num(n: Int, persian: Boolean): String = digits(n.toString(), persian)

    /** How healthy a latency reads: green below 120 ms, amber from 120 ms, nothing without a measurement. */
    enum class Tier { GOOD, SLOW, NONE }

    const val SLOW_FROM_MS = 120L

    fun tier(ms: Long?): Tier = when {
        ms == null || ms < 0 -> Tier.NONE
        ms < SLOW_FROM_MS -> Tier.GOOD
        else -> Tier.SLOW
    }

    /** Lit segments of the 5-segment latency bar: <50 ms 5, <80 ms 4, <120 ms 3, slower 2, unmeasured 0. */
    fun segments(ms: Long?): Int = when {
        ms == null || ms < 0 -> 0
        ms < 50 -> 5
        ms < 80 -> 4
        ms < SLOW_FROM_MS -> 3
        else -> 2
    }

    /** A session length as hh:mm:ss (LTR-isolated by the caller). */
    fun duration(seconds: Long, persian: Boolean): String {
        val s = seconds.coerceAtLeast(0)
        return digits(String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60), persian)
    }

    /** A clock time hh:mm in [zone]; empty for 0 (never updated). */
    fun clock(epochMs: Long, persian: Boolean, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        if (epochMs <= 0L) return ""
        val f = java.text.SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = zone }
        return digits(f.format(java.util.Date(epochMs)), persian)
    }

    /** The country's name in [locale] (Persian names come from the platform's ICU data), or null. */
    fun countryName(code: String?, locale: Locale): String? {
        if (code == null || code.length != 2) return null
        val name = Locale("", code.uppercase(Locale.ROOT)).getDisplayCountry(locale)
        return name.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
    }

    /**
     * The second line of a location card: the server's own name without flag emoji, which usually names the city
     * ("Amsterdam 02"). Never the address.
     */
    fun serverLabel(name: String): String {
        val cleaned = buildString {
            var i = 0
            while (i < name.length) {
                val cp = name.codePointAt(i)
                // Regional-indicator letters (flags) and variation selectors.
                if (cp !in 0x1F1E6..0x1F1FF && cp != 0xFE0F) appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
        return cleaned.replace(Regex("\\s+"), " ").trim().trim('-', '|', '·', '_').trim().take(28)
    }

    /** The protocol tag on a card: the transport people know for UDP protocols, otherwise what encrypts it. */
    fun protocolTag(node: FreeNode): String = when (node.profile.protocolType) {
        ProtocolType.HYSTERIA2 -> "Hysteria2"
        ProtocolType.WIREGUARD -> "WireGuard"
        ProtocolType.TUIC -> "TUIC"
        else -> node.secureLabel() ?: node.protocol
    }

    /** How a location card is drawn. */
    enum class CardState { CONNECTED, TESTING, WAITING, UNTESTED, OFFLINE, ONLINE }

    fun cardState(node: FreeNode, state: VipUiState): CardState = when {
        state.connectedId != null && node.profile.id == state.connectedId -> CardState.CONNECTED
        state.testing && node.profile.id == state.testingId -> CardState.TESTING
        node.health == NodeHealth.OFFLINE -> CardState.OFFLINE
        node.health == NodeHealth.QUEUED -> if (state.testing) CardState.WAITING else CardState.UNTESTED
        else -> CardState.ONLINE
    }
}
