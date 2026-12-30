package com.example.vpn.netaware

/**
 * Whether a batch of replacement checks ran at all (issue #463, build 222). Pure.
 *
 * libXray runs a real-request probe in its own core instance and refuses while the VPN's own Xray core runs; the refusal
 * came back at once and the make-before-break preparation logged it as "1 checked in 5-8 ms", a check that never
 * happened. A batch in which no path was checked is reported as not run ([MakeBeforeBreak.NotRun]).
 */
object ReplacementCheck {
    /**
     * [notRun] holds, per path, the reason its check did not run (null: it ran, passed or failed). Returns the reason
     * when no path's check ran (the first one given), null when at least one ran or the batch is empty.
     */
    fun notRunReason(notRun: List<String?>): String? =
        if (notRun.isNotEmpty() && notRun.all { it != null }) notRun.first() else null
}
