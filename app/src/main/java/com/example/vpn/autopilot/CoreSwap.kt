package com.example.vpn.autopilot

/**
 * Whether a verified replacement can be switched to behind the same TUN (MAXIMUS Autopilot, P0 item 2). Pure.
 *
 * Android gives a VPN app one TUN at a time; until now every switch rebuilt it (Builder.establish), which apps see as
 * the VPN going away and coming back. The native Xray core reads the TUN through a file descriptor, so a switch from
 * one Xray-carried path to another can keep the TUN: the service hands the new core a duplicate of the same
 * descriptor, stops the old core, starts the new one on it and checks real traffic ([HOT_SWAP]). The interface, its
 * routes, DNS and the per-app rules never change, so open apps only see a short pause.
 *
 * The rebuild ([REBUILD]) stays for everything else: an engine program (Psiphon, Tor, Aether ...), a chain, the AI
 * overlay, the AmneziaWG native engine, the Kotlin tunnel, or a path that needs another MTU, DNS or app exclusion.
 */
object CoreSwap {
    enum class Mode { HOT_SWAP, REBUILD }

    /** The running session, as far as the swap cares. */
    data class Running(
        val tunOpen: Boolean,
        val nativeXray: Boolean,
        val engineProgram: Boolean,
        val chain: Boolean,
        val overlay: Boolean,
        val amnezia: Boolean,
        val mtu: Int
    )

    /** The verified replacement. */
    data class Next(
        val runsOnNativeXray: Boolean,
        val needsEngineProgram: Boolean,
        val needsChain: Boolean,
        val needsOverlay: Boolean,
        /** The MTU the replacement would get on this network (WireGuard / MASQUE paths use a lower one). */
        val mtu: Int
    )

    data class Decision(val mode: Mode, val why: String)

    fun decide(r: Running, n: Next): Decision {
        val blocker = when {
            !r.tunOpen -> "no TUN is open"
            !r.nativeXray -> "the running path is not on the native Xray core"
            r.engineProgram || r.chain || r.overlay || r.amnezia -> "the running path uses an engine program"
            !n.runsOnNativeXray -> "the replacement does not run on the native Xray core"
            n.needsEngineProgram || n.needsChain || n.needsOverlay -> "the replacement needs an engine program"
            n.mtu != r.mtu -> "the replacement needs another MTU"
            else -> null
        }
        return if (blocker == null) Decision(Mode.HOT_SWAP, "same TUN kept; only the core restarts")
        else Decision(Mode.REBUILD, blocker)
    }

    /** The whole hot swap (core stop, core start on the kept TUN, real-traffic check) must finish within this. */
    const val HOT_SWAP_BUDGET_MS = 6_000L

    /** Issue #463: the bulk download each hot swap must carry after its small request (the bulk gate's budget, two references). */
    const val BULK_VERIFY_BUDGET_MS = 7_000L

    /** Issue #463: verified replacements tried behind the same TUN after a failover, and the window they share. */
    const val HOT_SWAP_TRIES = 3
    const val HOT_SWAP_WINDOW_MS = 15_000L

    /**
     * Whether a hot swap's bulk download lets the new path stay: a pass, or no reference measurable at all (inconclusive:
     * the small request through the TUN stands, and the quality monitor measures again). 0 B ([BulkGate.Verdict.FAILED]), a
     * ~16 KB freeze or no bulk read at all fail it. Pure.
     */
    fun bulkAccepts(verdict: com.example.vpn.smart.BulkGate.Verdict?): Boolean = when (verdict) {
        com.example.vpn.smart.BulkGate.Verdict.PASS, com.example.vpn.smart.BulkGate.Verdict.INCONCLUSIVE -> true
        else -> false
    }
}
