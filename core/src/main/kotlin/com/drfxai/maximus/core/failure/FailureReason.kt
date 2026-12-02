package com.drfxai.maximus.core.failure

import kotlinx.serialization.Serializable

/** Why a connection attempt ended without verified traffic. The UI shows [code]'s localized text plus [detail]. */
@Serializable
enum class FailureCode {
    ENGINE_MISSING,
    ENGINE_CRASHED,
    ENGINE_TIMEOUT,
    LANTERN_NO_ROUTE,
    PSIPHON_NO_TUNNEL,
    PORT_IN_USE,
    TUN_ACCESS_DENIED,
    WINTUN_MISSING,
    TUN_FAILED,
    NO_TRAFFIC,
    NODE_INVALID,
    NODE_UNREACHABLE,
    TLS_FAILED,
    DNS_FAILED,
    HELPER_UNAVAILABLE,
    /** The tunnel carried a trace but real pages (YouTube generate_204 + one more) did not load through it. */
    PREFLIGHT_FAILED,
    CANCELLED,
    UNKNOWN,
}

@Serializable
data class Failure(val code: FailureCode, val detail: String = "")

/**
 * Maps what a sidecar printed (its last lines, already redacted) and how it ended to a [Failure]. Pure.
 * Radiance prints only the stable categories of scripts/radiance/main.go; Psiphon prints JSON notices; sing-box
 * prints "FATAL[...]"/"ERROR[...]" lines.
 */
object FailureClassifier {
    fun classify(program: String, exitCode: Int?, lastLines: List<String>, timedOut: Boolean): Failure {
        val text = lastLines.joinToString("\n")
        val lower = text.lowercase()
        val crashLine = lastLines.lastOrNull { l -> l.contains("panic:") || l.contains("FATAL") || l.contains("fatal error") }
            ?.take(240).orEmpty()
        return when {
            lower.contains("wintun") && (lower.contains("not found") || lower.contains("load") || lower.contains("cannot find")) ->
                Failure(FailureCode.WINTUN_MISSING, crashLine)
            lower.contains("access is denied") || lower.contains("requires elevation") || lower.contains("operation not permitted") ->
                Failure(FailureCode.TUN_ACCESS_DENIED, crashLine)
            lower.contains("configure tun interface") || lower.contains("start inbound/tun") ->
                Failure(FailureCode.TUN_FAILED, crashLine.ifEmpty { lastLines.lastOrNull().orEmpty().take(240) })
            lower.contains("address already in use") || lower.contains("loopback port is already in use") ||
                lower.contains("only one usage of each socket address") -> Failure(FailureCode.PORT_IN_USE)
            program.startsWith("radiance") && lower.contains("radiance") && (lower.contains("could not") || lower.contains("timed out")) ->
                Failure(FailureCode.LANTERN_NO_ROUTE, lastLines.lastOrNull { it.contains("Radiance") }.orEmpty().take(240))
            // Shir o Khorshid is a Psiphon fork with the same notices (real-PC test, 2026-12-02: its timeout read as a bare
            // ENGINE_TIMEOUT with no detail, while Psiphon's said PSIPHON_NO_TUNNEL).
            (program.startsWith("psiphon") || program.startsWith("shirokhorshid")) && timedOut ->
                Failure(FailureCode.PSIPHON_NO_TUNNEL, PsiphonDialSummary.of(lastLines))
            timedOut -> Failure(FailureCode.ENGINE_TIMEOUT)
            exitCode != null && exitCode != 0 -> Failure(FailureCode.ENGINE_CRASHED, "exit $exitCode" + if (crashLine.isNotEmpty()) ": $crashLine" else "")
            else -> Failure(FailureCode.UNKNOWN, lastLines.lastOrNull().orEmpty().take(240))
        }
    }

    /** The verification step's own outcome, when the engine started but traffic did not pass. */
    fun fromVerification(error: Throwable?): Failure {
        val msg = (error?.message ?: "").lowercase()
        return when {
            error is javax.net.ssl.SSLException -> Failure(FailureCode.TLS_FAILED)
            error is java.net.UnknownHostException || msg.contains("resolve") -> Failure(FailureCode.DNS_FAILED)
            msg.contains("socks") -> Failure(FailureCode.NO_TRAFFIC, "SOCKS: " + (error?.message ?: "").take(160))
            else -> Failure(FailureCode.NO_TRAFFIC, (error?.message ?: "").take(160))
        }
    }
}

/**
 * What a Psiphon-family engine tried before its budget ran out, from its last notices: how many servers it dialed, by
 * protocol, and its last notice ("dialed 12 server(s) (OSSH×5, FRONTED-MEEK-OSSH×7), none answered; last notice:
 * ConnectingServer"). Android shows the same summary. Empty when no notice was seen. Pure.
 */
object PsiphonDialSummary {
    private val TYPE = Regex("\"noticeType\"\\s*:\\s*\"([A-Za-z]+)\"")
    private val PROTOCOL = Regex("\"protocol\"\\s*:\\s*\"([A-Z0-9-]{1,40})\"")

    fun of(lastLines: List<String>): String {
        val types = lastLines.mapNotNull { TYPE.find(it)?.groupValues?.get(1) }
        if (types.isEmpty()) return ""
        val dials = lastLines.filter { TYPE.find(it)?.groupValues?.get(1) == "ConnectingServer" }
        val byProtocol = dials.mapNotNull { PROTOCOL.find(it)?.groupValues?.get(1) }.groupingBy { it }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        val last = types.last()
        return buildString {
            if (dials.isNotEmpty()) {
                append("dialed ${dials.size} server(s)")
                if (byProtocol.isNotEmpty()) append(byProtocol.joinToString(", ", " (", ")") { "${it.key}×${it.value}" })
                append(", none answered in time; ")
            }
            append("last notice: $last")
        }.take(240)
    }
}
