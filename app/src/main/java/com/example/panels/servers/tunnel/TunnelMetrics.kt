package com.example.panels.servers.tunnel

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One server's own numbers from [TunnelOps.metrics]. */
data class ServerMetrics(
    val cpuPercent: Int,
    val cores: Int,
    val load: List<Double>,
    val memTotalKb: Long,
    val memAvailKb: Long,
    val diskTotalKb: Long,
    val diskFreeKb: Long,
    val uptimeSec: Long,
    val rxBytes: Long,
    val txBytes: Long,
    val time: Long
) {
    val memPercent: Int get() = if (memTotalKb > 0) (100 - memAvailKb * 100 / memTotalKb).toInt().coerceIn(0, 100) else 0
    val diskPercent: Int get() = if (diskTotalKb > 0) (100 - diskFreeKb * 100 / diskTotalKb).toInt().coerceIn(0, 100) else 0

    companion object {
        private fun longs(v: String?) = v.orEmpty().trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }

        fun fromResults(r: Map<String, String>): ServerMetrics? {
            val time = r["TIME"]?.trim()?.toLongOrNull() ?: return null
            val mem = longs(r["SYS_MEM"])
            val disk = longs(r["SYS_DISK"])
            val net = longs(r["SYS_NET"])
            return ServerMetrics(
                cpuPercent = r["SYS_CPU"]?.trim()?.toIntOrNull()?.coerceIn(0, 100) ?: 0,
                cores = r["SYS_CORES"]?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                load = r["SYS_LOAD"].orEmpty().trim().split(Regex("\\s+")).mapNotNull { it.toDoubleOrNull() }.take(3),
                memTotalKb = mem.getOrElse(0) { 0 }, memAvailKb = mem.getOrElse(1) { 0 },
                diskTotalKb = disk.getOrElse(0) { 0 }, diskFreeKb = disk.getOrElse(1) { 0 },
                uptimeSec = r["SYS_UPTIME"]?.trim()?.toLongOrNull() ?: 0,
                rxBytes = net.getOrElse(0) { 0 }, txBytes = net.getOrElse(1) { 0 },
                time = time
            )
        }
    }
}

/** What the quick read of the Iran server (and the server abroad) found; nothing crossed the tunnel but one probe. */
data class TunnelMetrics(
    val iran: ServerMetrics?,
    val abroad: ServerMetrics?,
    /** Unit -> active, failed, off... on the Iran server. */
    val services: Map<String, String>,
    val abroadServices: Map<String, String> = emptyMap(),
    val traffic: Map<String, TunnelStatus.Traffic>,
    val balancerPick: String?,
    /** One request through the balancer (the watchdog's door), in ms; null when it failed or there is no door. */
    val balancerMs: Long?,
    val watch: TunnelStatus.WatchState?,
    /** When the watchdog restarted the tunnel (epoch seconds, oldest first). */
    val watchEvents: List<Long>,
    /** When the port files last changed on the Iran server (epoch seconds); null when unknown. */
    val rotatedAt: Long?,
    /** "on <time>" when the balancer runs on the BackPack failover link. */
    val failover: String = "",
    val checkedAt: Long = System.currentTimeMillis()
) {
    val webActive: Boolean get() = services["maximus-tunnel-web"] == "active"

    companion object {
        private val TAG = Regex("t-[a-z0-9-]{1,40}")

        fun services(r: Map<String, String>): Map<String, String> =
            r.filterKeys { it.startsWith("SVC_") }.mapKeys { it.key.removePrefix("SVC_") }.mapValues { it.value.trim() }

        fun fromResults(iran: Map<String, String>, abroad: Map<String, String>?): TunnelMetrics = TunnelMetrics(
            iran = ServerMetrics.fromResults(iran),
            abroad = abroad?.let { ServerMetrics.fromResults(it) },
            services = services(iran),
            abroadServices = abroad?.let { services(it) }.orEmpty(),
            traffic = iran.filterKeys { it.startsWith("TRAFFIC_") }.mapNotNull { (k, v) ->
                val p = v.split(':')
                val up = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val down = p.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
                k.removePrefix("TRAFFIC_") to TunnelStatus.Traffic(up, down)
            }.toMap(),
            balancerPick = iran["BALANCER"]?.trim()?.takeIf { TAG.matches(it) },
            balancerMs = iran["WATCH_MS"]?.trim()?.toLongOrNull(),
            watch = iran["WATCH"]?.let { TunnelStatus.WatchState.parse(it, iran["WATCH_EVENTS"]?.trim()?.split(Regex("\\s+"))?.count { e -> e.isNotBlank() }?.toString()) },
            watchEvents = iran["WATCH_EVENTS"].orEmpty().trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() },
            rotatedAt = iran["ROTATED"]?.trim()?.toLongOrNull()?.takeIf { it > 0 },
            failover = iran["FAILOVER"].orEmpty().trim()
        )
    }
}

/** One result of [TunnelOps.speedTest]: [target] is "balancer" or a path tag. Speeds in bit/s. */
data class SpeedTestResult(
    val target: String,
    val idleMs: Long?,
    val loadedMs: Long?,
    val downBps: Long?,
    val upBps: Long?,
    val error: String? = null
) {
    val ok: Boolean get() = error == null && (downBps != null || upBps != null)

    companion object {
        /** Reads every ST_ result, the balancer first. */
        fun fromResults(r: Map<String, String>): List<SpeedTestResult> = r.filterKeys { it.startsWith("ST_") }.map { (k, v) ->
            val target = k.removePrefix("ST_")
            if (v.startsWith("fail:")) SpeedTestResult(target, null, null, null, null, v.removePrefix("fail:").ifBlank { "failed" })
            else {
                val f = v.split(',').mapNotNull { e -> e.split(':', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toLongOrNull() } }.toMap()
                SpeedTestResult(target, f["idle"], f["loaded"], f["down"], f["up"])
            }
        }.sortedBy { if (it.target == "balancer") "" else it.target }
    }
}

/** One backup archive on a server ([TunnelOps.listBackups]). */
data class ServerBackup(val name: String, val sizeBytes: Long, val time: Long) {
    companion object {
        fun fromResults(r: Map<String, String>): List<ServerBackup> = r.filterKeys { it.startsWith("BK_") }
            .mapNotNull { (_, v) ->
                val p = v.trim().split(' ')
                val name = p.getOrNull(0)?.takeIf { TunnelOps.validBackupName(it) } ?: return@mapNotNull null
                ServerBackup(name, p.getOrNull(1)?.toLongOrNull() ?: 0, p.getOrNull(2)?.toLongOrNull() ?: 0)
            }.sortedByDescending { it.time }
    }
}

/**
 * The dashboard's history of one tunnel, kept on the phone: a sample per quick read or status check
 * (balancer latency, each path's verified latency, traffic counters, both servers' load), at most
 * [MAX] samples. Throughput is derived from the counters of consecutive samples.
 */
data class TunnelHistory(val samples: List<Sample> = emptyList()) {
    data class Sample(
        val t: Long,
        val balancerMs: Long? = null,
        val paths: Map<String, Long?> = emptyMap(),
        val up: Long? = null,
        val down: Long? = null,
        val iranCpu: Int? = null,
        val iranMem: Int? = null,
        val abroadCpu: Int? = null,
        val abroadMem: Int? = null,
        val iranRx: Long? = null,
        val iranTx: Long? = null,
        val watchOk: Boolean? = null
    )

    fun add(s: Sample): TunnelHistory = TunnelHistory((samples + s).sortedBy { it.t }.takeLast(MAX))

    /** Bits per second through the tunnel between consecutive samples; null across a counter reset or gap. */
    fun throughput(): List<Pair<Long, Long?>> = samples.zipWithNext { a, b ->
        val dt = (b.t - a.t) / 1000.0
        val du = if (a.up != null && a.down != null && b.up != null && b.down != null) (b.up + b.down) - (a.up + a.down) else null
        b.t to if (du != null && du >= 0 && dt in 1.0..MAX_GAP_S) (du * 8 / dt).toLong() else null
    }

    /** The latest verified latency of each path, and its series (null where it failed or was not tested). */
    fun pathSeries(tag: String): List<Long?> = samples.filter { tag in it.paths }.map { it.paths[tag] }

    fun toJson(): String = JSONArray().apply {
        samples.forEach { s ->
            put(JSONObject().put("t", s.t)
                .apply {
                    s.balancerMs?.let { put("b", it) }; s.up?.let { put("u", it) }; s.down?.let { put("d", it) }
                    s.iranCpu?.let { put("ic", it) }; s.iranMem?.let { put("im", it) }
                    s.abroadCpu?.let { put("ac", it) }; s.abroadMem?.let { put("am", it) }
                    s.iranRx?.let { put("rx", it) }; s.iranTx?.let { put("tx", it) }
                    s.watchOk?.let { put("w", it) }
                    if (s.paths.isNotEmpty()) put("p", JSONObject().apply { s.paths.forEach { (k, v) -> put(k, v ?: -1) } })
                })
        }
    }.toString()

    companion object {
        const val MAX = 720
        /** Samples further apart than this are not joined into a throughput value. */
        const val MAX_GAP_S = 3600.0

        fun fromJson(text: String): TunnelHistory = runCatching {
            val a = JSONArray(text)
            TunnelHistory((0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                fun l(k: String) = if (o.has(k)) o.optLong(k) else null
                fun n(k: String) = if (o.has(k)) o.optInt(k) else null
                Sample(
                    t = o.optLong("t"), balancerMs = l("b"),
                    paths = o.optJSONObject("p")?.let { p -> p.keys().asSequence().associateWith { k -> p.optLong(k).takeIf { it >= 0 } } }.orEmpty(),
                    up = l("u"), down = l("d"), iranCpu = n("ic"), iranMem = n("im"), abroadCpu = n("ac"), abroadMem = n("am"),
                    iranRx = l("rx"), iranTx = l("tx"), watchOk = if (o.has("w")) o.optBoolean("w") else null
                )
            }.sortedBy { it.t }.takeLast(MAX))
        }.getOrDefault(TunnelHistory())

        fun of(m: TunnelMetrics): Sample = Sample(
            t = m.checkedAt, balancerMs = m.balancerMs,
            up = m.traffic.filterKeys { it.startsWith("t-") }.values.sumOf { it.up }.takeIf { m.traffic.isNotEmpty() },
            down = m.traffic.filterKeys { it.startsWith("t-") }.values.sumOf { it.down }.takeIf { m.traffic.isNotEmpty() },
            iranCpu = m.iran?.cpuPercent, iranMem = m.iran?.memPercent, abroadCpu = m.abroad?.cpuPercent, abroadMem = m.abroad?.memPercent,
            iranRx = m.iran?.rxBytes, iranTx = m.iran?.txBytes, watchOk = m.watch?.ok
        )

        fun of(s: TunnelStatus): Sample = Sample(
            t = s.checkedAt, paths = s.paths,
            up = s.traffic.filterKeys { it.startsWith("t-") }.values.sumOf { it.up }.takeIf { s.traffic.isNotEmpty() },
            down = s.traffic.filterKeys { it.startsWith("t-") }.values.sumOf { it.down }.takeIf { s.traffic.isNotEmpty() },
            watchOk = s.watch?.ok
        )
    }
}

/** One file per tunnel (by its Iran server id) under [dir]. */
class TunnelHistoryStore(private val dir: File) {
    private val ID = Regex("^[A-Za-z0-9-]{1,64}$")

    private fun file(iranId: String): File {
        require(ID.matches(iranId)) { "Invalid tunnel id" }
        return File(dir, "$iranId.json")
    }

    @Synchronized fun load(iranId: String): TunnelHistory =
        file(iranId).takeIf { it.isFile }?.let { TunnelHistory.fromJson(it.readText()) } ?: TunnelHistory()

    @Synchronized fun add(iranId: String, sample: TunnelHistory.Sample): TunnelHistory {
        val next = load(iranId).add(sample)
        dir.mkdirs()
        val f = file(iranId)
        val tmp = File(dir, "$iranId.json.tmp")
        tmp.writeText(next.toJson())
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        return next
    }

    /** Moves a tunnel's history to its new Iran server (server replaced). */
    @Synchronized fun move(fromIranId: String, toIranId: String) {
        val from = file(fromIranId)
        if (!from.isFile || fromIranId == toIranId) return
        val merged = TunnelHistory((load(toIranId).samples + load(fromIranId).samples).sortedBy { it.t }.takeLast(TunnelHistory.MAX))
        dir.mkdirs()
        file(toIranId).writeText(merged.toJson())
        from.delete()
    }

    @Synchronized fun delete(iranId: String) { file(iranId).delete() }
}
