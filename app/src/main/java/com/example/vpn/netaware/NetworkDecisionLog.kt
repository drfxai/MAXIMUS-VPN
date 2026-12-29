package com.example.vpn.netaware

/**
 * The network-aware engine's decision trail for the diagnostic report (issue #463, section 3.8): network profile
 * summary, scores of the top candidates, why each skipped candidate was skipped, race timings, watchdog events and
 * the DNS ladder step used. Bounded ([MAX_LINES]); every line passes the report redaction when recorded, so no
 * address, UUID, token or subscription URL can reach the report through it.
 */
object NetworkDecisionLog {
    const val MAX_LINES = 80

    private val lines = ArrayDeque<String>()

    @Synchronized
    fun record(kind: String, text: String, now: Long = System.currentTimeMillis()) {
        val safe = redact(text).replace('\n', ' ').take(MAX_LINE_CHARS)
        lines.addLast("${clock(now)} [$kind] $safe")
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun lines(): List<String> = lines.toList()

    @Synchronized
    fun clear() = lines.clear()

    /** The report section body. */
    fun render(): String = lines().joinToString("\n").ifBlank { "No network-aware decision recorded in this run." }

    internal fun redact(text: String): String =
        runCatching { com.example.vpn.diagnostics.report.ReportRedaction.secondPass(text) }.getOrDefault("[unavailable]")

    private fun clock(now: Long): String {
        val s = (now / 1000) % 86_400
        return "%02d:%02d:%02dZ".format(java.util.Locale.US, s / 3600, (s / 60) % 60, s % 60)
    }

    private const val MAX_LINE_CHARS = 400
}
