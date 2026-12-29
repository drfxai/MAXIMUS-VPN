package com.example.manager.install

import com.example.manager.core.MmFacts

/** Everything Maximus Manager can install. */
enum class MmRecipe(
    val group: Group,
    val title: String,
    val minRamMb: Long,
    val minDiskMb: Long,
    val needsDomain: Boolean = false,
    /** The script needs root or passwordless sudo (it is the app's Install Center script). */
    val needsPasswordlessSudo: Boolean = false,
    /** Needs a server with nothing else on 80/443. */
    val ownServer: Boolean = false,
    val canUninstall: Boolean = true
) {
    SINGBOX(Group.PROTOCOL, "sing-box", 256, 300),
    XRAY(Group.PROTOCOL, "Xray (VLESS REALITY)", 256, 200),
    XUI(Group.PANEL, "3X-UI", 512, 800),
    MARZBAN(Group.PANEL, "Marzban", 1000, 3000),
    HIDDIFY(Group.PANEL, "Hiddify Manager", 1000, 5000, needsPasswordlessSudo = true, ownServer = true),
    DNSTT(Group.DNS, "DNS tunnel (dnstt)", 256, 200, needsDomain = true, needsPasswordlessSudo = true),
    DOH(Group.DNS, "DoH / DoT resolver", 256, 300, needsDomain = true);

    enum class Group { PROTOCOL, PANEL, DNS }

    /**
     * VLESS Encryption and ML-DSA-65 are offered where Maximus Manager writes the Xray inbound and its links
     * (Xray, 3X-UI). sing-box implements neither; Marzban v0.8.4 builds its links itself without them.
     */
    val supportsPq: Boolean get() = this == XRAY || this == XUI

    /** systemd units to watch after install. */
    val units: List<String> get() = when (this) {
        SINGBOX -> listOf(MmInstallScripts.SINGBOX_UNIT)
        XRAY -> listOf(MmInstallScripts.XRAY_UNIT)
        XUI -> listOf("x-ui")
        MARZBAN -> listOf("docker")
        HIDDIFY -> listOf("hiddify-panel")
        DNSTT -> listOf("maximus-dnstt", "maximus-socks")
        DOH -> listOf(MmInstallScripts.DOH_UNIT)
    }

    companion object {
        fun of(kind: String): MmRecipe? = values().firstOrNull { it.name == kind }
    }
}

/** What the user chose for an install. */
data class MmInstallOptions(
    val realityPort: Int = 443,
    val realitySni: String = "www.microsoft.com",
    val hysteria2Port: Int? = null,
    val tuicPort: Int? = null,
    val trojanPort: Int? = null,
    val domain: String = "",
    val dohPort: Int = 443,
    val dotPort: Int? = 853,
    /** VLESS Encryption (ML-KEM-768 + X25519) on the Xray and 3X-UI REALITY inbound; on by default. */
    val vlessEncryption: Boolean = true,
    /** REALITY's ML-DSA-65 signature on the Xray and 3X-UI REALITY inbound; off by default (adds 2.6 KB to links). */
    val mldsa65: Boolean = false
) {
    /** The post-quantum options [recipe] actually gets: only the Xray-based installs that write their own links. */
    fun pq(recipe: MmRecipe): MmPq = if (recipe.supportsPq) MmPq(vlessEncryption, mldsa65) else MmPq.OFF

    /** Ports the install will listen on publicly. */
    fun ports(recipe: MmRecipe): Pair<List<Int>, List<Int>> = when (recipe) {
        MmRecipe.SINGBOX -> listOfNotNull(realityPort.takeIf { it > 0 }, trojanPort) to listOfNotNull(hysteria2Port, tuicPort)
        MmRecipe.XRAY, MmRecipe.XUI, MmRecipe.MARZBAN -> listOf(realityPort) to emptyList()
        MmRecipe.HIDDIFY -> listOf(80, 443) to emptyList()
        MmRecipe.DNSTT -> emptyList<Int>() to listOf(53)
        MmRecipe.DOH -> listOfNotNull(dohPort, dotPort, 80) to emptyList()
    }
}

/** A preflight check line. */
data class MmCheck(val level: Level, val code: String, val detail: String = "") {
    enum class Level { OK, WARN, FAIL }
}

object MmPreflight {
    /** Checks [recipe] against the server's [facts]. Any FAIL blocks the install. */
    fun check(recipe: MmRecipe, facts: MmFacts, options: MmInstallOptions): List<MmCheck> = buildList {
        val os = facts.os
        add(when {
            os.supportedUbuntu -> MmCheck(MmCheck.Level.OK, "os", os.pretty)
            os.isUbuntu -> MmCheck(MmCheck.Level.WARN, "os_untested", os.pretty)
            else -> MmCheck(MmCheck.Level.FAIL, "os_unsupported", os.pretty.ifBlank { os.id })
        })
        add(if (facts.debArch == "amd64" || facts.debArch == "arm64") MmCheck(MmCheck.Level.OK, "arch", facts.debArch)
            else MmCheck(MmCheck.Level.FAIL, "arch_unsupported", facts.arch))
        add(when (facts.privilege) {
            "root" -> MmCheck(MmCheck.Level.OK, "root")
            "sudo" -> MmCheck(MmCheck.Level.OK, "sudo")
            "sudo-password" -> if (recipe.needsPasswordlessSudo) MmCheck(MmCheck.Level.FAIL, "sudo_password_unsupported") else MmCheck(MmCheck.Level.OK, "sudo")
            else -> MmCheck(MmCheck.Level.FAIL, "no_root")
        })
        val ram = facts.mem.totalMb
        add(when {
            ram == 0L -> MmCheck(MmCheck.Level.WARN, "ram_unknown")
            ram < recipe.minRamMb && !facts.swapOn -> MmCheck(MmCheck.Level.FAIL, "ram_low", "$ram/${recipe.minRamMb}")
            ram < recipe.minRamMb -> MmCheck(MmCheck.Level.WARN, "ram_low_swap", "$ram/${recipe.minRamMb}")
            else -> MmCheck(MmCheck.Level.OK, "ram", "$ram")
        })
        val disk = facts.disk.freeMb
        add(if (disk in 1 until recipe.minDiskMb) MmCheck(MmCheck.Level.FAIL, "disk_low", "$disk/${recipe.minDiskMb}") else MmCheck(MmCheck.Level.OK, "disk", "$disk"))
        if (recipe.needsDomain) add(if (MmInstallScripts.DOMAIN.matches(options.domain)) MmCheck(MmCheck.Level.OK, "domain", options.domain)
            else MmCheck(MmCheck.Level.FAIL, "domain_missing"))
        val (tcp, udp) = options.ports(recipe)
        val own = alreadyInstalledPorts(recipe, facts)
        tcp.distinct().forEach { p ->
            if (p == 80 && recipe == MmRecipe.DOH) return@forEach
            if (facts.portInUse(p) && p !in own) add(MmCheck(MmCheck.Level.FAIL, "port_busy", "$p/tcp ${facts.ports.firstOrNull { it.port == p && !it.udp }?.process.orEmpty()}".trim()))
        }
        udp.distinct().forEach { p ->
            if (recipe == MmRecipe.DNSTT && p == 53) {
                // dnstt redirects UDP 53 to its own port; only another public DNS server on 53 blocks it.
                val other = facts.ports.firstOrNull { it.udp && it.port == 53 && it.public }
                if (other != null) add(MmCheck(MmCheck.Level.FAIL, "port_busy", "53/udp ${other.process}".trim()))
            } else if (facts.portInUse(p, udp = true)) add(MmCheck(MmCheck.Level.FAIL, "port_busy", "$p/udp"))
        }
        if (recipe == MmRecipe.HIDDIFY && (facts.portInUse(80) || facts.portInUse(443))) add(MmCheck(MmCheck.Level.FAIL, "own_server"))
        if (recipe == MmRecipe.HIDDIFY && os.versionId != "22.04" && os.isUbuntu) add(MmCheck(MmCheck.Level.WARN, "hiddify_2204"))
        if (facts.ufw.active) add(MmCheck(MmCheck.Level.OK, "ufw_will_open"))
        else add(MmCheck(MmCheck.Level.WARN, "cloud_firewall"))
    }

    /** Ports the same recipe already holds (reinstalling over itself is allowed). */
    private fun alreadyInstalledPorts(recipe: MmRecipe, facts: MmFacts): Set<Int> {
        val proc = when (recipe) {
            MmRecipe.SINGBOX -> "maximus-mm-sing"; MmRecipe.XRAY -> "maximus-mm-xra"; MmRecipe.DOH -> "maximus-mm-dns"; else -> return emptySet()
        }
        return facts.ports.filter { it.process.startsWith(proc) }.map { it.port }.toSet()
    }

    fun blocked(checks: List<MmCheck>) = checks.any { it.level == MmCheck.Level.FAIL }
}

/** Reads an installer's output: `##STEP n` and `##RESULT KEY=VALUE` lines are kept out of the log. */
class MmInstallParser {
    var step: Int = 0
        private set
    val results = linkedMapOf<String, String>()
    val links = mutableListOf<String>()

    /** Returns the line to show, or null for protocol lines. */
    fun feed(line: String): String? {
        when {
            line.startsWith(MmInstallScripts.STEP) -> { step = line.removePrefix(MmInstallScripts.STEP).trim().toIntOrNull() ?: step; return null }
            line.startsWith(MmInstallScripts.RESULT) -> {
                val kv = line.removePrefix(MmInstallScripts.RESULT)
                val i = kv.indexOf('=')
                if (i > 0) {
                    val k = kv.substring(0, i).trim(); val v = kv.substring(i + 1).trim()
                    if (k == "LINK") { if (v.isNotBlank()) links += v } else results[k] = v
                }
                return null
            }
        }
        return line
    }
}
