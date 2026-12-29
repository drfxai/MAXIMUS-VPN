package com.example.vpn.netaware

/**
 * Keeps diagnostic reports readable (issue #463, comment item 7): repetitive engine lines (Psiphon's "updated server"
 * DEBUG line repeated hundreds of times) are collapsed, decision lines stay. Pure.
 *
 * - Lines are grouped by a [signature]: lower case, digits, hex runs and quoted values normalised, so the same message
 *   with another time stamp, counter or server tag is one signature.
 * - The first [KEEP_PER_SIGNATURE] lines of a signature are kept in place; later ones are dropped and one marker line
 *   ("… 412 more similar lines collapsed: [psiphon] updated server …") is put where the first dropped one was.
 * - Decision lines (Smart Connect, failover, the network-aware engine, VPN state) are never collapsed.
 * - The result is bounded to [maxLines]: the head and the tail are kept with a marker between them.
 */
object LogNoise {
    const val KEEP_PER_SIGNATURE = 3
    const val DEFAULT_MAX_LINES = 1_500
    private const val HEAD_LINES = 200

    private val DECISION_TAGS = listOf("[SMART]", "[FAILOVER]", "[NETAWARE]", "[VPN]", "[GOD_MODE]", "[DNS]", "[RECOVERY]")
    private val QUOTED = Regex("\"[^\"]*\"|'[^']*'")
    private val HEX = Regex("\\b[0-9a-f]{6,}\\b")
    private val DIGITS = Regex("\\d+")
    private val SPACES = Regex("\\s+")

    fun signature(line: String): String = line.lowercase()
        .replace(QUOTED, "\"_\"")
        .replace(HEX, "h")
        .replace(DIGITS, "#")
        .replace(SPACES, " ")
        .trim()

    fun isDecision(line: String): Boolean = DECISION_TAGS.any { line.contains(it) }

    fun collapse(lines: List<String>, maxLines: Int = DEFAULT_MAX_LINES): List<String> {
        val counts = HashMap<String, Int>()
        val markerAt = HashMap<String, Int>()
        val out = ArrayList<String>(minOf(lines.size, maxLines + 8))
        val dropped = HashMap<String, Int>()
        for (line in lines) {
            if (isDecision(line)) { out += line; continue }
            val sig = signature(line)
            val seen = (counts[sig] ?: 0) + 1
            counts[sig] = seen
            if (seen <= KEEP_PER_SIGNATURE) { out += line; continue }
            if (sig !in markerAt) { markerAt[sig] = out.size; out += "" }
            dropped[sig] = (dropped[sig] ?: 0) + 1
        }
        markerAt.forEach { (sig, index) ->
            out[index] = "… ${dropped[sig] ?: 0} more similar lines collapsed: ${sig.take(120)}"
        }
        if (out.size <= maxLines) return out
        val head = minOf(HEAD_LINES, maxLines / 2)
        val tail = maxLines - head - 1
        return out.take(head) + "… ${out.size - head - tail} lines left out to keep the report readable …" + out.takeLast(tail)
    }
}
