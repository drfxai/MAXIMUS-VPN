package com.example.vpn.netaware

/**
 * Why the engine connected the way it did, in words a person can check (issue #463, section 3.8), e.g.
 * "Irancell: UDP filtered; Hysteria2 skipped; Tunnel XHTTP selected; most stable path on this network."
 *
 * Holds only a network label (a carrier name or "Wi-Fi", never an SSID or address), config display names (redacted
 * before they get here) and reason codes. The Home screen renders it with localized strings (en / fa / ru); the
 * diagnostic report uses [englishLine].
 */
data class DecisionReason(
    val network: String,
    val udpFiltered: Boolean = false,
    val heavy: Boolean = false,
    /** Config names left out of the automatic pick, with why (UDP filtered, died here moments ago). */
    val skipped: List<Skipped> = emptyList(),
    val chosen: String? = null,
    val why: Why = Why.BEST_SCORE,
    /** The DNS ladder step that answered for the chosen path, when it was not plain system DNS. */
    val dnsStep: ResolveLadder.Step? = null
) {
    data class Skipped(val name: String, val reason: PathScorer.SkipReason)

    enum class Why(val english: String) {
        LAST_GOOD("last path that worked on this network"),
        BEST_SCORE("most stable path on this network"),
        RACE_WINNER("fastest verified path in the race"),
        MANUAL_PICK("your own pick"),
        /** The user picked a UDP config on a UDP-filtered network: allowed, with a warning. */
        MANUAL_UDP_WARNING("your own pick; UDP is filtered here, so it may disconnect")
    }

    /** The plain-English line for the report and logs. */
    fun englishLine(): String = buildList {
        add(network + ": " + listOfNotNull("UDP filtered".takeIf { udpFiltered }, "heavy filtering".takeIf { heavy })
            .ifEmpty { listOf("network checked") }.joinToString(", "))
        skipped.distinctBy { it.name }.take(MAX_SKIPPED).forEach { add("${it.name} skipped") }
        chosen?.let { add("$it selected") }
        dnsStep?.takeIf { it == ResolveLadder.Step.CACHE || it == ResolveLadder.Step.CLEAN_IP }?.let { add(it.label) }
        add(why.english)
    }.joinToString("; ") + "."

    companion object {
        const val MAX_SKIPPED = 3
    }
}
