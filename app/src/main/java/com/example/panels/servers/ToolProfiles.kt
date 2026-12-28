package com.example.panels.servers

import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProtocolLinks
import com.example.vpn.sidecar.DnsttSidecar
import com.example.vpn.sidecar.SoarSidecar
import com.example.vpn.sidecar.CottenDnsSidecar
import org.json.JSONObject
import org.json.JSONArray
import java.util.Base64
import java.net.URLEncoder

/** The VPN profiles and share links for tools installed on the user's servers. */
object ToolProfiles {
    const val SOAR_PUBKEY = "soarPubkey"
    const val COTTEN_KEY = "cottenKey"
    const val MASTERDNS_KEY = "masterDnsKey"
    /** The 16-byte hexadecimal key the MasterDNS installer creates. */
    internal val MASTERDNS_KEY_PATTERN = Regex("[0-9a-f]{32}")
    private val fallbackDns = listOf("1.1.1.1", "8.8.8.8")

    fun soarProfile(server: ManagedServer, tool: InstalledTool): VlessProfile =
        SoarSidecar.profile(tool.settings[DNSTT_DOMAIN].orEmpty(), tool.settings[SOAR_PUBKEY].orEmpty(),
            fallbackDns, JSONObject(), "Soar · ${server.displayName}")

    fun cottenProfile(server: ManagedServer, tool: InstalledTool): VlessProfile =
        CottenDnsSidecar.profile(CottenDnsSidecar.Settings(
            domain = tool.settings[DNSTT_DOMAIN].orEmpty(),
            key = tool.settings[COTTEN_KEY].orEmpty(),
            resolvers = fallbackDns,
            mode = "legacy"
        ), "CottenDNS · ${server.displayName}")

    /** The phone's built-in MasterDNS client (CottenDNS engine in MasterDNS mode), AES-256-GCM. */
    fun masterDnsProfile(server: ManagedServer, tool: InstalledTool): VlessProfile =
        CottenDnsSidecar.profile(masterDnsSettings(tool), "MasterDNS · ${server.displayName}")

    internal fun masterDnsSettings(tool: InstalledTool): CottenDnsSidecar.Settings = CottenDnsSidecar.Settings(
        domain = tool.settings[DNSTT_DOMAIN].orEmpty(),
        key = tool.settings[MASTERDNS_KEY].orEmpty(),
        resolvers = fallbackDns,
        mode = "masterdns",
        method = DnsServerScripts.MASTERDNS_METHOD
    )

    /** A WhiteDNS v1 `masterdns://` link; the app's importer and WhiteDNS-compatible clients read it. */
    fun masterDnsLink(server: ManagedServer, tool: InstalledTool): String {
        val s = CottenDnsSidecar.validate(masterDnsSettings(tool))
        require(MASTERDNS_KEY_PATTERN.matches(s.key)) { "Invalid MasterDNS key" }
        return whiteLink("masterdns", JSONObject().put("engine", "masterdns")
            .put("id", server.id).put("name", "MasterDNS · ${server.displayName}")
            .put("resolvers", JSONArray(s.resolvers.map { it.removeSuffix(":53") }))
            .put("server", JSONObject().put("domain", s.domain).put("encryption_key", s.key)
                .put("encryption_method", s.method)))
    }

    /**
     * The fields a stand-alone MasterDnsVPN client_config.toml needs for this server, for people
     * who connect from a computer. The resolver list goes in its own client_resolvers.txt.
     */
    fun masterDnsClientConfig(tool: InstalledTool): String {
        val s = CottenDnsSidecar.validate(masterDnsSettings(tool))
        return listOf(
            "DOMAINS = [\"${s.domain}\"]",
            "DATA_ENCRYPTION_METHOD = ${s.method}",
            "ENCRYPTION_KEY = \"${s.key}\""
        ).joinToString("\n", postfix = "\n")
    }

    private fun whiteLink(engine: String, profile: JSONObject): String {
        val root = JSONObject().put("schema", "whitedns.profile").put("version", 1).put("profile", profile)
        val text = Base64.getUrlEncoder().withoutPadding().encodeToString(root.toString().toByteArray(Charsets.UTF_8))
        return "$engine://$text"
    }

    fun soarLink(server: ManagedServer, tool: InstalledTool): String {
        val domain = tool.settings[DNSTT_DOMAIN].orEmpty()
        val key = tool.settings[SOAR_PUBKEY].orEmpty()
        SoarSidecar.profile(domain, key, fallbackDns, JSONObject(), "Validate")
        return whiteLink("soar", JSONObject().put("id", server.id).put("name", "Soar · ${server.displayName}")
            .put("resolvers", JSONArray(fallbackDns))
            .put("server", JSONObject().put("domain", domain).put("public_key", key)))
    }

    fun cottenLink(server: ManagedServer, tool: InstalledTool): String {
        val domain = tool.settings[DNSTT_DOMAIN].orEmpty()
        val key = tool.settings[COTTEN_KEY].orEmpty()
        CottenDnsSidecar.validate(CottenDnsSidecar.Settings(domain, key, fallbackDns, mode = "legacy"))
        return whiteLink("cottendns", JSONObject().put("engine", "cottendns")
            .put("id", server.id).put("name", "CottenDNS · ${server.displayName}")
            .put("resolvers", JSONArray(fallbackDns))
            .put("server", JSONObject().put("domain", domain).put("encryption_key", key).put("encryption_method", 5)))
    }

    const val DNSTT_DOMAIN = "domain"
    const val DNSTT_BASE = "baseDomain"
    const val DNSTT_LABEL = "label"
    /** "1" when the tunnel has its own name server host, ns-<label>.<domain>. */
    const val DNSTT_OWN_NS = "ownNameServer"
    const val DNSTT_PUBKEY = "pubkey"
    const val DNSTT_PORT = "dnsPort"
    /** The server's query name alphabet (32 of a-z0-9), when its dnstt-server reports one. */
    const val DNSTT_ALPHABET = "alphabet"
    /** Backup base domains as typed, and the backup tunnel names under them, comma-separated. */
    const val DNSTT_BACKUP_BASES = "backupBases"
    const val DNSTT_BACKUPS = "backupDomains"
    const val SOCKS_PORT = "socksPort"
    /** The login of the server's SOCKS helper (server-tools-v6); absent on servers installed before it. */
    const val DNSTT_SOCKS_USER = "socksUser"
    const val DNSTT_SOCKS_PASS = "socksPass"
    const val HY_AUTH = "auth"
    const val HY_OBFS = "obfs"
    const val HY_PIN = "certSha256"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /**
     * The SOCKS login an install script reported (SOCKS_USER/SOCKS_PASS, server-tools-v6), as tool settings; empty for an
     * older script. Links then carry it, and a server in legacy mode still accepts its older links without one.
     */
    fun dnsttSocksLogin(result: Map<String, String>): Map<String, String> {
        val user = result["SOCKS_USER"].orEmpty()
        val pass = result["SOCKS_PASS"].orEmpty()
        return if (SOCKS_USER_RE.matches(user) && SOCKS_PASS_RE.matches(pass)) mapOf(DNSTT_SOCKS_USER to user, DNSTT_SOCKS_PASS to pass)
        else emptyMap()
    }
    private val SOCKS_USER_RE = Regex("u[0-9a-f]{12}")
    private val SOCKS_PASS_RE = Regex("[0-9a-f]{40}")

    fun backupBases(tool: InstalledTool): List<String> = split(tool.settings[DNSTT_BACKUP_BASES])
    fun backupDomains(tool: InstalledTool): List<String> = split(tool.settings[DNSTT_BACKUPS])
    private fun split(v: String?) = v.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun dnsttProfile(server: ManagedServer, tool: InstalledTool): VlessProfile =
        DnsttSidecar.profile(
            pubkey = tool.settings[DNSTT_PUBKEY].orEmpty(),
            domain = tool.settings[DNSTT_DOMAIN].orEmpty(),
            name = "DNS tunnel · ${server.displayName}",
            backupDomains = backupDomains(tool),
            alphabet = tool.settings[DNSTT_ALPHABET].orEmpty(),
            moreResolvers = DnsttSidecar.INSTALLER_RESOLVERS.drop(1),
            socksUser = tool.settings[DNSTT_SOCKS_USER].orEmpty(),
            socksPass = tool.settings[DNSTT_SOCKS_PASS].orEmpty()
        )

    fun dnsttLink(server: ManagedServer, tool: InstalledTool): String =
        "dnstt://${tool.settings[DNSTT_PUBKEY]}@${tool.settings[DNSTT_DOMAIN]}?${DnsttSidecar.installerResolverQuery()}" +
            backupDomains(tool).takeIf { it.isNotEmpty() }?.let { "&domains=${enc(it.joinToString(","))}" }.orEmpty() +
            tool.settings[DNSTT_ALPHABET].orEmpty().takeIf { it.isNotEmpty() }?.let { "&alphabet=$it" }.orEmpty() +
            DnsttSidecar.socksLoginQuery(tool.settings[DNSTT_SOCKS_USER].orEmpty(), tool.settings[DNSTT_SOCKS_PASS].orEmpty()) +
            "#${enc("DNS tunnel · ${server.displayName}")}"

    fun hysteriaLink(server: ManagedServer, tool: InstalledTool): String {
        val host = server.host
        val authority = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val s = tool.settings
        val query = listOf(
            "sni=${enc(host)}", "alpn=h3",
            "obfs=salamander", "obfs-password=${enc(s[HY_OBFS].orEmpty())}",
            "pinSHA256=${enc(s[HY_PIN].orEmpty())}"
        ).joinToString("&")
        return "hysteria2://${enc(s[HY_AUTH].orEmpty())}@$authority:${tool.port}/?$query#${enc("Hysteria2 · ${server.displayName}")}"
    }

    fun hysteriaProfile(server: ManagedServer, tool: InstalledTool): VlessProfile =
        ProtocolLinks.parseHysteria2(hysteriaLink(server, tool)).copy(name = "Hysteria2 · ${server.displayName}")
}
