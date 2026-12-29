package com.example.manager.install

import com.example.manager.core.MmFacts
import com.example.manager.core.MmInstall
import com.example.manager.core.MmServer
import com.example.panels.servers.ServerBinaries
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.ToolScripts
import com.example.panels.servers.panel.HiddifyScripts

/**
 * One install, ready to run: its script, the secrets it carries (masked in the visible log) and
 * how its results become the saved [MmInstall].
 */
class MmPlan(
    val recipe: MmRecipe,
    val script: String,
    val secrets: List<String>,
    val timeoutMs: Long,
    val finish: (results: Map<String, String>, links: List<String>) -> MmInstall
)

object MmInstallPlans {
    /** The ports the app's own Install Center uses inside the server for dnstt (UDP 53 is redirected). */
    const val DNSTT_INNER_PORT = 5300
    const val DNSTT_SOCKS_PORT = 1088

    fun label(server: MmServer) = server.name.ifBlank { server.host }

    fun plan(recipe: MmRecipe, server: MmServer, facts: MmFacts, o: MmInstallOptions): MmPlan {
        val arch = MmInstallScripts.arch(facts.debArch)
        val host = server.host
        val label = label(server)
        val busy = facts.ports.map { it.port }.toSet()
        return when (recipe) {
            MmRecipe.SINGBOX -> {
                val spec = MmSingBoxSpec(
                    realityPort = o.realityPort.takeIf { it > 0 }, hysteria2Port = o.hysteria2Port, tuicPort = o.tuicPort, trojanPort = o.trojanPort,
                    uuid = MmSecrets.uuid(), reality = MmSecrets.realityKeys(), shortId = MmSecrets.hex(8), realitySni = o.realitySni,
                    hy2Password = MmSecrets.token(24), hy2Obfs = MmSecrets.token(16), tuicPassword = MmSecrets.token(24), trojanPassword = MmSecrets.token(24)
                )
                val config = MmServerConfigs.singBox(spec).toString()
                MmPlan(recipe, MmInstallScripts.singBoxInstall(arch, spec, config),
                    listOf(spec.uuid, spec.reality.privateKey, spec.hy2Password, spec.hy2Obfs, spec.tuicPassword, spec.trojanPassword), 15 * 60_000L
                ) { r, _ ->
                    MmInstall(kind = recipe.name, title = "sing-box ${r["VERSION"].orEmpty()}".trim(), units = recipe.units,
                        ports = spec.tcpPorts.map { "$it/tcp" } + spec.udpPorts.map { "$it/udp" },
                        secrets = mapOf("uuid" to spec.uuid, "realityPrivateKey" to spec.reality.privateKey, "realityPublicKey" to spec.reality.publicKey,
                            "shortId" to spec.shortId, "hy2Password" to spec.hy2Password, "hy2Obfs" to spec.hy2Obfs, "tuicPassword" to spec.tuicPassword,
                            "trojanPassword" to spec.trojanPassword, "certSha256" to r["CERT_SHA256"].orEmpty()),
                        links = MmServerConfigs.singBoxLinks(host, spec, r["CERT_SHA256"].orEmpty(), label))
                }
            }
            MmRecipe.XRAY -> {
                val uuid = MmSecrets.uuid(); val keys = MmSecrets.realityKeys(); val sid = MmSecrets.hex(8)
                val pq = o.pq(recipe)
                val config = MmServerConfigs.xrayReality(o.realityPort, uuid, keys, sid, o.realitySni, pq).toString()
                val binary = MmInstallScripts.Pinned("${ServerBinaries.BASE_URL}/xray-linux-$arch", ServerBinaries.sha("xray", arch))
                MmPlan(recipe, MmInstallScripts.xrayInstall(arch, o.realityPort, o.realitySni, config, binary, pq), listOf(uuid, keys.privateKey), 10 * 60_000L) { r, _ ->
                    val (encryption, verify) = pqResults(pq, r)
                    MmInstall(kind = recipe.name, title = "Xray ${r["VERSION"].orEmpty()}".trim(), units = recipe.units, ports = listOf("${o.realityPort}/tcp"),
                        secrets = mapOf("uuid" to uuid, "realityPrivateKey" to keys.privateKey, "realityPublicKey" to keys.publicKey, "shortId" to sid) +
                            pqSecrets(encryption, verify),
                        links = listOf(MmClientLinks.vlessReality(host, o.realityPort, uuid, keys.publicKey, sid, o.realitySni, "$label · Xray REALITY",
                            encryption = encryption, mldsa65Verify = verify)))
                }
            }
            MmRecipe.XUI -> {
                val panelPort = MmSecrets.port(20_000..40_000, busy + o.realityPort)
                val user = "mx" + MmSecrets.token(8).lowercase(); val pass = MmSecrets.token(20); val path = MmSecrets.token(14).lowercase()
                MmPlan(recipe, MmInstallScripts.xuiInstall(arch, panelPort, user, pass, path), listOf(pass, path), 15 * 60_000L) { r, _ ->
                    MmInstall(kind = recipe.name, title = "3X-UI ${r["VERSION"].orEmpty()}".trim(), units = recipe.units,
                        panelUrl = "http://127.0.0.1:$panelPort/$path/", secrets = mapOf("username" to user, "password" to pass, "panelPort" to "$panelPort", "webBasePath" to path))
                }
            }
            MmRecipe.MARZBAN -> {
                val user = "admin" + MmSecrets.token(4).lowercase(); val pass = MmSecrets.token(20)
                val keys = MmSecrets.realityKeys(); val sid = MmSecrets.hex(8)
                val xray = MmServerConfigs.marzbanXray(o.realityPort, keys, sid, o.realitySni).toString()
                MmPlan(recipe, MmInstallScripts.marzbanInstall(user, pass, xray, o.realityPort), listOf(pass, keys.privateKey), 30 * 60_000L) { r, links ->
                    MmInstall(kind = recipe.name, title = "Marzban ${r["VERSION"].orEmpty()}".trim(), units = recipe.units, ports = listOf("${o.realityPort}/tcp"),
                        panelUrl = "http://127.0.0.1:8000/dashboard/", secrets = mapOf("username" to user, "password" to pass, "realityPrivateKey" to keys.privateKey),
                        links = links)
                }
            }
            MmRecipe.HIDDIFY -> MmPlan(recipe, HiddifyScripts.install(update = false).text, emptyList(), 50 * 60_000L) { r, _ ->
                MmInstall(kind = recipe.name, title = "Hiddify Manager ${r["VERSION"].orEmpty()}".trim(), units = recipe.units, ports = listOf("80/tcp", "443/tcp"),
                    panelUrl = r["ADMIN_URL"].orEmpty(), secrets = mapOf("adminUrl" to r["ADMIN_URL"].orEmpty()))
            }
            MmRecipe.DNSTT -> {
                val domain = o.domain.trim().lowercase()
                // newKey = false: running the recipe again keeps the server's key, alphabet and SOCKS login, so links
                // already handed out keep working (the script still makes a key on a fresh install).
                MmPlan(recipe, ToolScripts.dnsttInstall(domain, arch, DNSTT_INNER_PORT, DNSTT_SOCKS_PORT, newKey = false).text, emptyList(), 15 * 60_000L) { r, _ ->
                    val pub = r["PUBKEY"].orEmpty()
                    val alphabet = r["ALPHABET"].orEmpty().takeIf { Regex("[a-z0-9]{32}").matches(it) && it.toSet().size == 32 }.orEmpty()
                    val login = com.example.panels.servers.ToolProfiles.dnsttSocksLogin(r)
                    val user = login[com.example.panels.servers.ToolProfiles.DNSTT_SOCKS_USER].orEmpty()
                    val pass = login[com.example.panels.servers.ToolProfiles.DNSTT_SOCKS_PASS].orEmpty()
                    MmInstall(kind = recipe.name, title = "dnstt · $domain", units = recipe.units, ports = listOf("53/udp"),
                        secrets = mapOf("pubkey" to pub, "domain" to domain) + (if (user.isEmpty()) emptyMap() else mapOf("socksUser" to user, "socksPass" to pass)),
                        links = if (pub.isNotBlank()) listOf(MmClientLinks.dnstt(pub, domain, "$label · DNS tunnel", alphabet = alphabet,
                            socksUser = user, socksPass = pass)) else emptyList(),
                        notes = "ns:$domain")
                }
            }
            MmRecipe.DOH -> {
                val domain = o.domain.trim().lowercase()
                MmPlan(recipe, MmInstallScripts.dohInstall(arch, domain, o.dohPort, o.dotPort, emptyList()), emptyList(), 15 * 60_000L) { r, _ ->
                    val doh = "https://$domain${if (o.dohPort == 443) "" else ":${o.dohPort}"}/dns-query"
                    val dot = o.dotPort?.let { "tls://$domain${if (it == 853) "" else ":$it"}" }.orEmpty()
                    MmInstall(kind = recipe.name, title = "DoH / DoT ${r["VERSION"].orEmpty()}".trim(), units = recipe.units,
                        ports = listOfNotNull("${o.dohPort}/tcp", o.dotPort?.let { "$it/tcp" }),
                        secrets = mapOf("doh" to doh, "dot" to dot), notes = listOf(doh, dot).filter { it.isNotBlank() }.joinToString("\n"))
                }
            }
        }
    }

    /**
     * The client halves the installer reported for [pq]: (encryption, mldsa65Verify). A server that was given a
     * key slot but reported no matching key has a config no link can reach, so that is an error, not a silent
     * fallback to a link without the key.
     */
    fun pqResults(pq: MmPq, results: Map<String, String>): Pair<String, String> {
        val encryption = if (!pq.vlessEncryption) "none" else results[MmPq.RESULT_ENCRYPTION].orEmpty().also {
            check(MmPq.ENCRYPTION.matches(it)) { "The server reported no VLESS Encryption key" }
        }
        val verify = if (!pq.mldsa65) "" else results[MmPq.RESULT_MLDSA65_VERIFY].orEmpty().also {
            check(MmPq.MLDSA65_VERIFY.matches(it)) { "The server reported no ML-DSA-65 key" }
        }
        return encryption to verify
    }

    /** What an install keeps of its post-quantum keys: only the client halves (the server halves stay on the server). */
    fun pqSecrets(encryption: String, mldsa65Verify: String): Map<String, String> = buildMap {
        if (encryption != "none") put("vlessEncryption", encryption)
        if (mldsa65Verify.isNotEmpty()) put("mldsa65Verify", mldsa65Verify)
    }

    fun uninstall(install: MmInstall): String? = when (MmRecipe.of(install.kind)) {
        MmRecipe.SINGBOX -> MmInstallScripts.singBoxUninstall(install.ports)
        MmRecipe.XRAY -> MmInstallScripts.xrayUninstall(install.ports)
        MmRecipe.XUI -> MmInstallScripts.xuiUninstall(install.ports)
        MmRecipe.MARZBAN -> MmInstallScripts.marzbanUninstall(install.ports)
        MmRecipe.HIDDIFY -> HiddifyScripts.uninstall(purge = false).text
        MmRecipe.DNSTT -> ToolScripts.uninstall(ServerToolCatalog.DNSTT).text
        MmRecipe.DOH -> MmInstallScripts.dohUninstall(install.ports)
        null -> null
    }
}
