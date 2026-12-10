package com.example.vpn.sidecar

/**
 * Iran VPS test, 2026-12-10 (Aether v2.4.0, MASQUE over HTTP/2): with the names www.cloudflare.com, hcaptcha.com and
 * webiran.ir, Aether logged "tunnel validated (end-to-end data confirmed); exposing socks5" and then, after a few KB,
 * "no PING response from edge within 20s; connection is stalled" / "h2 keepalive timeout". The filter lets the
 * handshake through and cuts the flow, so the MASQUE name is what failed. Only chatgpt.com carried data.
 *
 * [SidecarProcess] watches Aether's output with these matchers; a stall after a validated tunnel makes the HTTPS check
 * give up at once ([ConnectionEngineRunner.boundedCheck]) and counts against the MASQUE name, so the next name is tried
 * promptly instead of after the whole check window. Pure.
 */
object AetherEdgeStall {
    private val VALIDATED = listOf("tunnel validated")
    private val STALLED = listOf("no PING response from edge", "connection is stalled", "h2 keepalive timeout")

    /** Aether's own end-to-end validation passed (it is about to expose SOCKS). */
    fun validated(line: String): Boolean = VALIDATED.any { line.contains(it, ignoreCase = true) }

    /** The MASQUE HTTP/2 connection to the edge stopped answering. */
    fun stalled(line: String): Boolean = STALLED.any { line.contains(it, ignoreCase = true) }

    /** The failure recorded for the attempt. */
    const val REASON = "Aether's tunnel validated, then the edge stopped answering (no PING response; connection stalled): " +
        "the MASQUE name is filtered here; trying the next name"
}
