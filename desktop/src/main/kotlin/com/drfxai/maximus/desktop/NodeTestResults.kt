package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.link.Node

/** "Test all" runs this many real-request tests (one sing-box each) at a time. */
const val PING_ALL_THREADS = 4

/** Seconds for one config in "Test all": sing-box start plus the HTTPS request through it. */
const val PING_ALL_TIMEOUT_S = 8L

/**
 * How a finished test is written onto a config. Pure.
 *
 * A test can take several seconds and the user may rename or edit the config meanwhile. The result goes onto the config
 * as it is now (so the edit stays), and only when the outbound it measured is still the config's outbound: a result for
 * an outbound the user replaced says nothing about the new one and is dropped (null). A failure never carries a latency.
 */
object NodeTestResults {
    fun apply(current: Node, tested: Node, ok: Boolean, latencyMs: Long?, error: String?, now: Long): Node? {
        if (current.id != tested.id || current.outbound != tested.outbound || current.endpoint != tested.endpoint) return null
        return if (ok && latencyMs != null) current.copy(lastTestAt = now, lastTestOk = true, lastLatencyMs = latencyMs, lastError = null)
        else current.copy(lastTestAt = now, lastTestOk = false, lastLatencyMs = null, lastError = (error ?: "failed").take(160))
    }

    /** A failure that ran out of time (shown as "Timeout" rather than "Failed"). */
    fun timedOut(error: String?): Boolean = error != null &&
        listOf("timed out", "timeout", "deadline").any { error.contains(it, ignoreCase = true) }
}
