package com.example.vpn.verify

import com.example.vpn.smart.BulkGate

/**
 * 2026-12-07 Iranian-link test: "Shir o Khorshid over Lantern" became CONNECTED on one small request through the
 * engine's own port (1141 ms), then every request and every device flow timed out (SOCKS reply 1, 47 of 48 flows
 * reset). An engine chain whose small check passed through its port also has to move a short download through
 * that port before it counts as connected. If neither reference carries the download, the session stays "tunnel
 * up, no traffic yet", and other apps' traffic through the TUN can still verify it later.
 *
 * Pure apart from [run], which does the two downloads through [TrafficCheck.gateDownload].
 */
object ChainBulkCheck {
    /** One download's own deadline: a chain through Lantern is slower than a direct server. */
    const val STEP_MS = 9_000
    /** Both downloads together. */
    const val BUDGET_MS = 20_000L

    /** The second reference, on another provider. */
    val SECOND = TrafficCheck.Target("speed.cloudflare.com", 443, "/__down?bytes=${BulkGate.DOWNLOAD_BYTES}",
        BulkGate.DOWNLOAD_BYTES, cloudflare = true)

    /** The check runs: an engine chain, checked through its own port, whose small request passed, not already proved by device traffic. */
    fun applies(chain: Boolean, enginePort: Boolean, passed: Boolean, provedByDeviceTraffic: Boolean): Boolean =
        chain && enginePort && passed && !provedByDeviceTraffic

    /**
     * The chain carried a download: some read delivered [BulkGate.MIN_BYTES]. A read cut short, or no reference that could
     * be read at all (both refused through the engine), is a failure. Pure.
     */
    fun carried(reads: List<BulkGate.Read>): Boolean =
        reads.any { it is BulkGate.Read.Done && it.bytes >= BulkGate.MIN_BYTES ||
            it is BulkGate.Read.Cut && it.bytes >= BulkGate.MIN_BYTES }

    /** One line for the log. Pure. */
    fun describe(reads: List<BulkGate.Read>): String = reads.joinToString("; ") { BulkGate.describe(it) }

    /** The two downloads through [dialer], stopping at the first that carries. */
    fun run(dialer: Dialer): List<BulkGate.Read> {
        val check = TrafficCheck(dialer, stepTimeoutMs = STEP_MS)
        val first = runCatching { check.gateDownload() }.getOrElse { BulkGate.Read.NotTested(it.javaClass.simpleName) }
        if (carried(listOf(first))) return listOf(first)
        val second = runCatching { check.gateDownload(SECOND) }.getOrElse { BulkGate.Read.NotTested(it.javaClass.simpleName) }
        return listOf(first, second)
    }
}
