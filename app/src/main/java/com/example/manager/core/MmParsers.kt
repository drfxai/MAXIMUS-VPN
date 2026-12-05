package com.example.manager.core

/** What the dashboard shows about a server, read by [MmCommands.facts]. */
data class MmFacts(
    val os: OsRelease = OsRelease(),
    val kernel: String = "",
    val arch: String = "",
    val hostname: String = "",
    val uptimeSec: Long = 0,
    val load1: Double = 0.0,
    val cpus: Int = 1,
    val cpuPercent: Int = 0,
    val mem: Memory = Memory(),
    val disk: Disk = Disk(),
    val net: List<NetRate> = emptyList(),
    val ports: List<ListenPort> = emptyList(),
    val services: List<Service> = emptyList(),
    val failed: List<Service> = emptyList(),
    val ufw: Ufw = Ufw(),
    val congestion: String = "",
    val qdisc: String = "",
    val swapOn: Boolean = false,
    val privilege: String = "none",
    val sshPorts: List<Int> = emptyList(),
    val passwordAuth: Boolean? = null,
    val rebootRequired: Boolean = false,
    val upgrades: Int? = null,
    val securityUpgrades: Int? = null
) {
    val bbr: Boolean get() = congestion == "bbr"
    /** `amd64` or `arm64` (the names release files use), or the raw machine name. */
    val debArch: String get() = when (arch) { "x86_64", "amd64" -> "amd64"; "aarch64", "arm64" -> "arm64"; else -> arch }
    fun portInUse(port: Int, udp: Boolean = false): Boolean = ports.any { it.port == port && it.udp == udp }
}

data class OsRelease(val id: String = "", val versionId: String = "", val pretty: String = "", val codename: String = "") {
    val isUbuntu: Boolean get() = id == "ubuntu"
    /** The Ubuntu LTS releases the installers are written for. */
    val supportedUbuntu: Boolean get() = isUbuntu && versionId in SUPPORTED
    companion object { val SUPPORTED = setOf("20.04", "22.04", "24.04") }
}

data class Memory(val totalKb: Long = 0, val availableKb: Long = 0, val swapTotalKb: Long = 0, val swapFreeKb: Long = 0) {
    val usedPercent: Int get() = if (totalKb > 0) (((totalKb - availableKb) * 100) / totalKb).toInt().coerceIn(0, 100) else 0
    val availableMb: Long get() = availableKb / 1024
    val totalMb: Long get() = totalKb / 1024
}

data class Disk(val totalBytes: Long = 0, val usedBytes: Long = 0, val freeBytes: Long = 0) {
    val usedPercent: Int get() = if (totalBytes > 0) ((usedBytes * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
    val freeMb: Long get() = freeBytes / (1024 * 1024)
}

data class NetRate(val iface: String, val rxBytes: Long, val txBytes: Long, val rxPerSec: Long, val txPerSec: Long)

data class ListenPort(val udp: Boolean, val address: String, val port: Int, val process: String) {
    val proto: String get() = if (udp) "udp" else "tcp"
    val public: Boolean get() = !(address.startsWith("127.") || address == "[::1]" || address == "::1" || address.startsWith("localhost"))
}

data class Service(val unit: String, val description: String)

data class Ufw(val installed: Boolean = false, val active: Boolean = false, val rules: List<String> = emptyList(), val defaults: String = "")

object MmParsers {
    fun sections(output: String): Map<String, String> {
        val map = linkedMapOf<String, StringBuilder>()
        var current: StringBuilder? = null
        for (line in output.lineSequence()) {
            if (line.startsWith("@@") && line.length in 3..20 && line.drop(2).all { it.isUpperCase() || it.isDigit() }) {
                current = StringBuilder().also { map[line.drop(2)] = it }
            } else current?.appendLine(line)
        }
        return map.mapValues { it.value.toString().trimEnd('\n') }
    }

    fun facts(output: String): MmFacts {
        val s = sections(output)
        val uname = s["UNAME"].orEmpty().trim().split(Regex("\\s+"))
        val sshd = s["SSHD"].orEmpty().lines().map { it.trim().lowercase() }
        val upgrades = s["UPGRADES"].orEmpty().trim().split(';').mapNotNull { it.trim().toIntOrNull() }
        return MmFacts(
            os = osRelease(s["OS"].orEmpty()),
            kernel = uname.getOrNull(1).orEmpty(),
            arch = uname.getOrNull(2).orEmpty(),
            hostname = s["HOSTNAME"].orEmpty().trim(),
            uptimeSec = uptime(s["UPTIME"].orEmpty()),
            load1 = s["LOAD"].orEmpty().trim().split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull() ?: 0.0,
            cpus = s["NPROC"].orEmpty().trim().toIntOrNull()?.coerceAtLeast(1) ?: 1,
            cpuPercent = cpuPercent(s["CPU1"].orEmpty(), s["CPU2"].orEmpty()),
            mem = memory(s["MEM"].orEmpty()),
            disk = disk(s["DISK"].orEmpty()),
            net = netRates(s["NET1"].orEmpty(), s["NET2"].orEmpty(), 1.0),
            ports = ports(s["PORTS"].orEmpty()),
            services = services(s["SERVICES"].orEmpty()),
            failed = services(s["FAILED"].orEmpty()),
            ufw = ufw(s["UFW"].orEmpty()),
            congestion = s["CC"].orEmpty().trim(),
            qdisc = s["QDISC"].orEmpty().trim(),
            swapOn = s["SWAP"].orEmpty().lines().drop(1).any { it.isNotBlank() },
            privilege = s["SUDO"].orEmpty().trim().ifBlank { "none" },
            sshPorts = sshd.filter { it.startsWith("port ") }.mapNotNull { it.removePrefix("port ").trim().toIntOrNull() },
            passwordAuth = sshd.firstOrNull { it.startsWith("passwordauthentication ") }?.endsWith("yes"),
            rebootRequired = s["REBOOT"].orEmpty().trim() == "yes",
            upgrades = upgrades.getOrNull(0),
            securityUpgrades = upgrades.getOrNull(1)
        )
    }

    fun osRelease(text: String): OsRelease {
        val kv = text.lines().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim().removeSurrounding("\"").removeSurrounding("'")
        }.toMap()
        return OsRelease(kv["ID"].orEmpty().lowercase(), kv["VERSION_ID"].orEmpty(), kv["PRETTY_NAME"].orEmpty(),
            kv["VERSION_CODENAME"].orEmpty().ifBlank { kv["UBUNTU_CODENAME"].orEmpty() })
    }

    fun uptime(text: String): Long = text.trim().split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull()?.toLong() ?: 0

    /** `/proc/meminfo` (kB values). */
    fun memory(text: String): Memory {
        val kv = text.lines().mapNotNull { line ->
            val parts = line.split(':', limit = 2)
            if (parts.size != 2) null else parts[0].trim() to (parts[1].trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L)
        }.toMap()
        val total = kv["MemTotal"] ?: 0
        val available = kv["MemAvailable"] ?: ((kv["MemFree"] ?: 0) + (kv["Buffers"] ?: 0) + (kv["Cached"] ?: 0))
        return Memory(total, available, kv["SwapTotal"] ?: 0, kv["SwapFree"] ?: 0)
    }

    /** `free -b` output, for servers where only `free` is available. */
    fun free(text: String): Memory {
        var mem = Memory()
        for (line in text.lines()) {
            val p = line.trim().split(Regex("\\s+"))
            when {
                p.firstOrNull() == "Mem:" && p.size >= 7 -> mem = mem.copy(totalKb = p[1].toLong() / 1024, availableKb = p[6].toLong() / 1024)
                p.firstOrNull() == "Mem:" && p.size >= 4 -> mem = mem.copy(totalKb = p[1].toLong() / 1024, availableKb = p[3].toLong() / 1024)
                p.firstOrNull() == "Swap:" && p.size >= 4 -> mem = mem.copy(swapTotalKb = p[1].toLong() / 1024, swapFreeKb = p[3].toLong() / 1024)
            }
        }
        return mem
    }

    /** `df -PB1 /`. */
    fun disk(text: String): Disk {
        val row = text.lines().drop(1).firstOrNull { it.isNotBlank() } ?: return Disk()
        val p = row.trim().split(Regex("\\s+"))
        if (p.size < 4) return Disk()
        return Disk(p[1].toLongOrNull() ?: 0, p[2].toLongOrNull() ?: 0, p[3].toLongOrNull() ?: 0)
    }

    /** Busy share between two `cpu ...` lines of /proc/stat. */
    fun cpuPercent(first: String, second: String): Int {
        fun parse(line: String): Pair<Long, Long>? {
            val p = line.trim().split(Regex("\\s+"))
            if (p.firstOrNull() != "cpu" || p.size < 5) return null
            val v = p.drop(1).mapNotNull { it.toLongOrNull() }
            val idle = v.getOrElse(3) { 0 } + v.getOrElse(4) { 0 }
            return v.take(8).sum() to idle
        }
        val a = parse(first) ?: return 0
        val b = parse(second) ?: return 0
        val total = b.first - a.first
        val idle = b.second - a.second
        return if (total <= 0) 0 else (((total - idle) * 100) / total).toInt().coerceIn(0, 100)
    }

    private fun netTotals(text: String): Map<String, Pair<Long, Long>> = text.lines().mapNotNull { line ->
        val i = line.indexOf(':')
        if (i <= 0 || line.contains('|')) return@mapNotNull null
        val name = line.substring(0, i).trim()
        val v = line.substring(i + 1).trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
        if (v.size < 9 || name == "lo") null else name to (v[0] to v[8])
    }.toMap()

    /** Per-interface totals and rates from two `/proc/net/dev` samples [seconds] apart. */
    fun netRates(first: String, second: String, seconds: Double): List<NetRate> {
        val a = netTotals(first)
        val b = netTotals(second)
        return b.map { (name, now) ->
            val before = a[name] ?: now
            NetRate(name, now.first, now.second,
                ((now.first - before.first).coerceAtLeast(0) / seconds).toLong(),
                ((now.second - before.second).coerceAtLeast(0) / seconds).toLong())
        }.filterNot { it.iface.startsWith("veth") || it.iface.startsWith("docker") || it.iface.startsWith("br-") }
            .sortedByDescending { it.rxBytes + it.txBytes }
    }

    private val PROCESS = Regex("users:\\(\\(\"([^\"]+)\"")

    /** `ss -Htulnp` (or without -p). */
    fun ports(text: String): List<ListenPort> = text.lines().mapNotNull { line ->
        val p = line.trim().split(Regex("\\s+"))
        if (p.size < 5) return@mapNotNull null
        val udp = p[0].startsWith("udp")
        if (!udp && p[1] != "LISTEN") return@mapNotNull null
        if (udp && p[1] != "UNCONN" && p[1] != "ESTAB") return@mapNotNull null
        val local = p[4]
        val idx = local.lastIndexOf(':')
        if (idx <= 0) return@mapNotNull null
        val port = local.substring(idx + 1).toIntOrNull() ?: return@mapNotNull null
        val address = local.substring(0, idx).substringBefore('%')
        ListenPort(udp, address, port, PROCESS.find(line)?.groupValues?.get(1).orEmpty())
    }.distinctBy { Triple(it.udp, it.port, it.address) }.sortedWith(compareBy({ it.port }, { it.udp }))

    /** `systemctl list-units --no-legend --plain` rows: UNIT LOAD ACTIVE SUB DESCRIPTION. */
    fun services(text: String): List<Service> = text.lines().mapNotNull { line ->
        val p = line.trim().removePrefix("●").trim().split(Regex("\\s+"), limit = 5)
        if (p.size < 4 || !p[0].endsWith(".service")) null else Service(p[0], p.getOrElse(4) { "" })
    }

    /** `ufw status verbose`. */
    fun ufw(text: String): Ufw {
        if (text.isBlank() || text.contains("not installed") || text.contains("command not found")) return Ufw()
        val lines = text.lines()
        val active = lines.any { it.trim().equals("Status: active", ignoreCase = true) }
        val defaults = lines.firstOrNull { it.startsWith("Default:") }?.removePrefix("Default:")?.trim().orEmpty()
        val start = lines.indexOfFirst { it.trimStart().startsWith("--") }
        val rules = if (start < 0) emptyList() else lines.drop(start + 1).map { it.trim().replace(Regex("\\s{2,}"), "  ") }.filter { it.isNotBlank() }
        return Ufw(true, active, rules, defaults)
    }
}
