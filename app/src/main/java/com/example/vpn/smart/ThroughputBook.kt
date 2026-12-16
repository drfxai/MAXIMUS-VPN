package com.example.vpn.smart

/**
 * What the throughput checks ([ThroughputVerdict]) found on each network in the last [WINDOW_MS]: how many tunnels came
 * up silent, how many flows stopped within the first ~10 packets, and how many UDP-carried engines answered and then
 * carried nothing. [BlockSignature] reads it as evidence. In memory only (a network's filtering changes within hours),
 * keyed by the salted network identity, never by anything that names the network. Thread-safe; [clock] for tests.
 */
class ThroughputBook(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Mark(val at: Long, val verdict: ThroughputVerdict.Verdict, val udp: Boolean)

    private val marks = HashMap<String, ArrayDeque<Mark>>()

    @Synchronized
    fun record(network: String, verdict: ThroughputVerdict.Verdict, udpCarried: Boolean) {
        if (verdict == ThroughputVerdict.Verdict.NOT_TESTED) return
        val q = marks.getOrPut(network) { ArrayDeque() }
        q.addLast(Mark(clock(), verdict, udpCarried))
        while (q.size > MAX_MARKS) q.removeFirst()
    }

    data class Counts(val silent: Int, val earlyCutoff: Int, val udpCutoff: Int, val passed: Int)

    @Synchronized
    fun counts(network: String): Counts {
        val now = clock()
        val recent = marks[network].orEmpty().filter { now - it.at in 0 until WINDOW_MS }
        return Counts(
            silent = recent.count { it.verdict == ThroughputVerdict.Verdict.SILENT && !it.udp },
            earlyCutoff = recent.count { it.verdict == ThroughputVerdict.Verdict.EARLY_CUTOFF && !it.udp },
            udpCutoff = recent.count { it.udp && it.verdict.dead },
            passed = recent.count { it.verdict == ThroughputVerdict.Verdict.PASSED }
        )
    }

    @Synchronized
    fun clear() = marks.clear()

    companion object {
        const val WINDOW_MS = 3L * 60 * 60 * 1000
        const val MAX_MARKS = 40
        val shared = ThroughputBook()
    }
}
