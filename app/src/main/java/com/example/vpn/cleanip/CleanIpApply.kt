package com.example.vpn.cleanip

import com.example.data.model.VlessProfile
import java.util.Locale

/**
 * Clean-IP scanner v2: one-tap apply and export. Pure.
 *
 * A clean edge is checked against one origin (the config's TLS name, Host and port), so it may stand in only for
 * configs that reach that same origin through the same CDN: [matching] finds them among the saved configs (a
 * subscription usually carries several, for example one per user, path or transport). [assign] spreads the verified
 * edges over them in /24-diverse order, so one blocked /24 never takes every copy down at once.
 */
object CleanIpApply {
    /** The origin a fronted config reaches: TLS name, Host and port (case-insensitive names). */
    data class Origin(val tlsName: String, val host: String, val port: Int)

    fun originOf(p: VlessProfile): Origin? {
        val name = CdnEdgeScanner.tlsName(p)?.lowercase(Locale.ROOT) ?: return null
        return Origin(name, p.host.trim().ifBlank { name }.lowercase(Locale.ROOT), p.port)
    }

    /**
     * Saved configs that may take an edge verified for [scanned]: CDN-fronted over verified TLS
     * ([CdnEdgeScanner.fronted]), same [Origin], not themselves a clean-IP copy ([isCopy]). [scanned] is included when
     * it is among [all]. Order of [all] is kept.
     */
    fun matching(all: List<VlessProfile>, scanned: VlessProfile?, isCopy: (VlessProfile) -> Boolean = { false }): List<VlessProfile> {
        val origin = scanned?.let(::originOf) ?: return emptyList()
        return all.filter { CdnEdgeScanner.fronted(it) && !isCopy(it) && originOf(it) == origin }
    }

    /** Each target with the edge it takes: [ips] (best first) in /24-diverse order, round-robin. */
    fun assign(targets: List<VlessProfile>, ips: List<String>): List<Pair<VlessProfile, String>> {
        val order = CdnRanges.diverse(ips.filter { CdnRanges.isIp(it) })
        if (order.isEmpty()) return emptyList()
        return targets.mapIndexed { i, p -> p to order[i % order.size] }
    }
}

/** Export of scan results, in the shapes other tools take. Pure. */
object CleanIpExport {
    data class Row(
        val ip: String,
        val latencyMs: Long,
        val jitterMs: Long,
        val lossPercent: Double,
        val speedKbps: Long,
        val colo: String?,
        val grade: String,
        val verified: Boolean
    )

    /** One address per line (IPv6 as is), the list most scanners and panels import. */
    fun plain(ips: List<String>): String = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")

    const val CSV_HEADER = "ip,latency_ms,jitter_ms,loss_percent,speed_kbps,colo,grade,verified"

    /** CSV with [CSV_HEADER], in the given order (XIU2's result.csv carries the same measures). */
    fun csv(rows: List<Row>): String = buildString {
        append(CSV_HEADER)
        rows.forEach { r ->
            append('\n')
            append(listOf(
                r.ip, r.latencyMs.toString(), r.jitterMs.toString(), String.format(Locale.US, "%.0f", r.lossPercent),
                r.speedKbps.toString(), r.colo.orEmpty(), r.grade, if (r.verified) "yes" else "no"
            ).joinToString(",") { field(it) })
        }
    }

    private fun field(v: String): String = if (v.any { it == ',' || it == '"' || it == '\n' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
}
