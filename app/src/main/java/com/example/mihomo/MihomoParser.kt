package com.example.mihomo

import com.example.data.model.DnsConfiguration
import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.ProxyGroup
import com.example.data.model.ProxyNode
import com.example.data.model.VlessProfile
import com.example.xray.XrayLogManager
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.util.UUID

object MihomoParser {
    private const val MAX_YAML_CODE_POINTS = 2_000_000

    private fun intValue(value: Any?, default: Int): Int = when (value) {
        is Number -> value.toInt()
        else -> value?.toString()?.trim()?.toIntOrNull() ?: default
    }

    private fun booleanValue(value: Any?, default: Boolean): Boolean = when (value) {
        is Boolean -> value
        else -> value?.toString()?.trim()?.toBooleanStrictOrNull() ?: default
    }

    /** Double-quoted with only the escapes every YAML parser accepts (tabs, control characters and lone surrogates too). */
    private fun yamlQuote(value: String): String = com.example.vpn.sidecar.MihomoYaml.quote(value)

    /**
     * Safely parses a Mihomo/Clash Meta YAML string into a structured MihomoConfig.
     */
    fun parseYaml(yamlContent: String): MihomoConfig {
        if (yamlContent.isBlank()) return MihomoConfig()
        if (yamlContent.length > MAX_YAML_CODE_POINTS) {
            XrayLogManager.appendLog("Mihomo YAML rejected: input exceeds 2,000,000 characters", "MIHOMO")
            return MihomoConfig()
        }

        val options = LoaderOptions().apply {
            codePointLimit = MAX_YAML_CODE_POINTS
            nestingDepthLimit = 50
            maxAliasesForCollections = 50
        }
        val yaml = Yaml(SafeConstructor(options))
        val rootMap = try {
            yaml.load<Any>(yamlContent) as? Map<*, *> ?: emptyMap<Any, Any>()
        } catch (e: Exception) {
            XrayLogManager.appendLog("Mihomo YAML parsing error: ${e.message}", "MIHOMO")
            return MihomoConfig(rawYaml = yamlContent)
        }

        val mixedPort = intValue(rootMap["mixed-port"], 10808)
        val socksPort = intValue(rootMap["socks-port"], 10809)
        val port = intValue(rootMap["port"], 0)
        val redirPort = intValue(rootMap["redir-port"], 0)
        val tproxyPort = intValue(rootMap["tproxy-port"], 0)
        val allowLan = booleanValue(rootMap["allow-lan"], false)
        val mode = rootMap["mode"]?.toString() ?: "rule"
        val logLevel = rootMap["log-level"]?.toString() ?: "info"
        val ipv6 = booleanValue(rootMap["ipv6"], true)
        val externalController = rootMap["external-controller"]?.toString() ?: "127.0.0.1:9090"
        val secret = rootMap["secret"]?.toString() ?: ""

        // Parse Proxies
        val proxiesList = (rootMap["proxies"] as? List<*>)?.mapNotNull { item ->
            (item as? Map<*, *>)?.let { parseProxyNode(it) }
        } ?: emptyList()

        // Parse Proxy Groups
        val proxyGroupsList = (rootMap["proxy-groups"] as? List<*>)?.mapNotNull { item ->
            (item as? Map<*, *>)?.let { parseProxyGroup(it) }
        } ?: emptyList()

        // Parse Rules
        val rulesList = (rootMap["rules"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()

        // Parse DNS
        val dnsMap = rootMap["dns"] as? Map<*, *>
        val dnsConfig = if (dnsMap != null) parseDns(dnsMap) else DnsConfiguration()

        // Parse TUN
        val tunMap = rootMap["tun"] as? Map<*, *>
        val tunConfig = if (tunMap != null) parseTun(tunMap) else MihomoTunConfig()

        return MihomoConfig(
            mixedPort = mixedPort,
            socksPort = socksPort,
            port = port,
            redirPort = redirPort,
            tproxyPort = tproxyPort,
            allowLan = allowLan,
            mode = mode,
            logLevel = logLevel,
            ipv6 = ipv6,
            externalController = externalController,
            secret = secret,
            proxies = proxiesList,
            proxyGroups = proxyGroupsList,
            rules = rulesList,
            dns = dnsConfig,
            tun = tunConfig,
            rawYaml = yamlContent
        )
    }

    private fun parseProxyNode(map: Map<*, *>): ProxyNode? {
        val name = map["name"]?.toString()?.trim() ?: return null
        val typeStr = map["type"]?.toString()?.lowercase()?.trim() ?: return null
        val server = map["server"]?.toString()?.trim() ?: return null
        val port = intValue(map["port"], -1)
        if (port !in 1..65535) return null

        val protocolType = when (typeStr) {
            "vless" -> ProtocolType.VLESS
            "hysteria2", "hy2" -> ProtocolType.HYSTERIA2
            "ss", "shadowsocks" -> ProtocolType.SHADOWSOCKS
            "trojan" -> ProtocolType.TROJAN
            "vmess" -> ProtocolType.VMESS
            "tuic" -> ProtocolType.TUIC
            "http" -> ProtocolType.HTTP
            "socks5", "socks" -> ProtocolType.SOCKS5
            else -> return null
        }

        val uuid = map["uuid"]?.toString() ?: map["password"]?.toString() ?: map["auth"]?.toString() ?: ""
        val password = map["password"]?.toString() ?: map["auth"]?.toString() ?: uuid
        // Shadowsocks and VMess name it cipher; VLESS (VLESS Encryption) names it encryption.
        val cipher = map["cipher"]?.toString() ?: map["encryption"]?.toString() ?: "none"

        val network = when (map["network"]?.toString()?.lowercase()) {
            "websocket" -> "ws"
            null, "" -> "tcp"
            else -> map["network"]?.toString()?.lowercase() ?: "tcp"
        }
        val tls = booleanValue(map["tls"], map["reality-opts"] != null)
        val sni = map["servername"]?.toString() ?: map["sni"]?.toString() ?: map["host"]?.toString() ?: ""

        val flow = map["flow"]?.toString() ?: ""
        val fingerprint = map["client-fingerprint"]?.toString() ?: map["fingerprint"]?.toString() ?: "chrome"

        // REALITY options
        val realityMap = map["reality-opts"] as? Map<*, *>
        val reality = realityMap != null || map["public-key"] != null || map["publicKey"] != null
        val publicKey = realityMap?.get("public-key")?.toString() ?: realityMap?.get("publicKey")?.toString() ?: map["public-key"]?.toString() ?: ""
        val shortId = realityMap?.get("short-id")?.toString() ?: realityMap?.get("shortId")?.toString() ?: map["short-id"]?.toString() ?: ""
        val spiderX = realityMap?.get("spider-x")?.toString() ?: realityMap?.get("spiderX")?.toString() ?: map["spider-x"]?.toString() ?: ""

        // WS options
        val wsMap = map["ws-opts"] as? Map<*, *>
        val wsHeaders = wsMap?.get("headers") as? Map<*, *>
        val host = wsHeaders?.get("Host")?.toString() ?: wsHeaders?.get("host")?.toString() ?: map["host"]?.toString() ?: sni
        val path = wsMap?.get("path")?.toString() ?: map["path"]?.toString() ?: ""

        // gRPC options
        val grpcMap = map["grpc-opts"] as? Map<*, *>
        val serviceName = grpcMap?.get("grpc-service-name")?.toString() ?: map["service-name"]?.toString() ?: ""

        // ALPN
        val alpnList = when (val alpnValue = map["alpn"]) {
            is List<*> -> alpnValue.mapNotNull { it?.toString() }
            null -> emptyList()
            else -> listOf(alpnValue.toString())
        }

        val udp = booleanValue(map["udp"], true)
        val hysteriaMask = if (protocolType == ProtocolType.HYSTERIA2) hysteria2Mask(map) else ""

        return ProxyNode(
            id = UUID.randomUUID().toString(),
            name = name,
            type = protocolType,
            server = server,
            port = port,
            uuid = uuid,
            password = password,
            cipher = cipher,
            network = network,
            tls = tls,
            reality = reality,
            sni = sni,
            host = host,
            path = path,
            serviceName = serviceName,
            flow = flow,
            fingerprint = fingerprint,
            publicKey = publicKey,
            shortId = shortId,
            spiderX = spiderX,
            alpn = alpnList,
            udp = udp,
            finalMask = hysteriaMask,
            skipCertVerify = booleanValue(map["skip-cert-verify"], false),
            // For Hysteria2, Mihomo's "fingerprint" is the certificate's SHA-256, not a uTLS name.
            certPin = if (protocolType == ProtocolType.HYSTERIA2) {
                com.example.vpn.engine.ProtocolLinks.normalizePin(map["fingerprint"]?.toString())
            } else ""
        )
    }

    /** Mihomo's obfs, ports, hop-interval, up and down as an Xray finalmask. */
    private fun hysteria2Mask(map: Map<*, *>): String {
        val mask = org.json.JSONObject()
        val udp = org.json.JSONArray()
        val obfsPassword = map["obfs-password"]?.toString().orEmpty()
        if (map["obfs"]?.toString().equals("salamander", ignoreCase = true) && obfsPassword.isNotBlank()) {
            udp.put(org.json.JSONObject().put("type", "salamander").put("settings", org.json.JSONObject().put("password", obfsPassword)))
        }
        map["ports"]?.toString()?.takeIf { it.isNotBlank() }?.let { ports ->
            runCatching { com.example.vpn.engine.ProtocolLinks.hopMask(ports, map["hop-interval"]?.toString()) }
                .getOrNull()?.let { udp.put(it) }
        }
        if (udp.length() > 0) mask.put("udp", udp)
        com.example.vpn.engine.ProtocolLinks.bandwidth(map["up"]?.toString())?.let { up ->
            mask.put("quicParams", org.json.JSONObject().put("congestion", "brutal").put("brutalUp", up).apply {
                com.example.vpn.engine.ProtocolLinks.bandwidth(map["down"]?.toString())?.let { put("brutalDown", it) }
            })
        }
        return if (mask.length() > 0) mask.toString() else ""
    }

    private fun parseProxyGroup(map: Map<*, *>): ProxyGroup? {
        val name = map["name"]?.toString()?.trim() ?: return null
        val type = map["type"]?.toString()?.lowercase()?.trim() ?: "select"
        val proxies = (map["proxies"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
        val url = map["url"]?.toString() ?: "http://www.gstatic.com/generate_204"
        val interval = intValue(map["interval"], 300)
        val tolerance = intValue(map["tolerance"], 150)
        val lazy = booleanValue(map["lazy"], true)

        return ProxyGroup(
            name = name,
            type = type,
            proxies = proxies,
            url = url,
            intervalSeconds = interval,
            toleranceMs = tolerance,
            selectedProxy = proxies.firstOrNull(),
            lazy = lazy
        )
    }

    private fun parseDns(map: Map<*, *>): DnsConfiguration {
        val enable = booleanValue(map["enable"], true)
        val defaultNs = (map["default-nameserver"] as? List<*>)?.firstOrNull()?.toString()
            ?: map["default-nameserver"]?.toString()
            ?: "8.8.8.8"

        val nameservers = (map["nameserver"] as? List<*>)?.mapNotNull { it?.toString() }
            ?: listOf("https://8.8.8.8/dns-query", "https://1.1.1.1/dns-query", "8.8.8.8", "1.1.1.1")

        val enhancedMode = map["enhanced-mode"]?.toString() ?: "redir-host"
        val fakeIp = enhancedMode.equals("fake-ip", ignoreCase = true)
        val domainStrategy = if (map["use-hosts"] as? Boolean == false) "UseIP" else "IPIfNonMatch"

        return DnsConfiguration(
            servers = nameservers,
            dohEnabled = nameservers.any { it.startsWith("https://") },
            defaultNameserver = defaultNs,
            domainStrategy = domainStrategy,
            fakeIpEnabled = fakeIp,
            hijackDns = true
        )
    }

    private fun parseTun(map: Map<*, *>): MihomoTunConfig {
        val enable = booleanValue(map["enable"], true)
        val stack = map["stack"]?.toString() ?: "system"
        val dnsHijack = (map["dns-hijack"] as? List<*>)?.mapNotNull { it?.toString() } ?: listOf("any:53", "tcp://any:53")
        val autoRoute = booleanValue(map["auto-route"], true)
        val autoDetectInterface = booleanValue(map["auto-detect-interface"], true)
        val mtu = intValue(map["mtu"], 1500)
        val strictRoute = booleanValue(map["strict-route"], true)

        return MihomoTunConfig(
            enable = enable,
            stack = stack,
            dnsHijack = dnsHijack,
            autoRoute = autoRoute,
            autoDetectInterface = autoDetectInterface,
            mtu = mtu,
            strictRoute = strictRoute
        )
    }

    /**
     * Converts Mihomo/Clash YAML into one profile per proxy. Proxies the bundled Xray core speaks run
     * there; the ones it cannot (TUIC, AnyTLS, Mieru, Snell, SSH, Hysteria v1, AmneziaWG with a changed
     * packet format) become Mihomo engine profiles. Proxy groups and rules are not kept: each profile
     * is one server, and the app does the server choice itself.
     */
    fun toVlessProfiles(yamlContent: String, sourceUrl: String? = null): List<VlessProfile> {
        val config = parseYaml(yamlContent)
        val result = mutableListOf<VlessProfile>()
        for (node in config.proxies) {
            if (node.type == ProtocolType.TUIC) continue
            result.add(proxyNodeToVlessProfile(node, sourceUrl))
        }
        val raw = rawProxies(yamlContent)
        result.addAll(wireGuardProfiles(raw, sourceUrl))
        raw.filter { it["type"]?.toString()?.trim()?.lowercase() in MIHOMO_ONLY }
            .forEach { map ->
                val profile = com.example.vpn.sidecar.MihomoSidecar.profile(map, sourceUrl = sourceUrl)
                val problem = com.example.vpn.sidecar.MihomoSidecar.problem(profile)
                if (problem == null) result.add(profile)
                else XrayLogManager.appendLog("Skipped proxy '${map["name"]}': $problem", "MIHOMO")
            }
        return result
    }

    /** Clash proxy types only the Mihomo engine carries. */
    private val MIHOMO_ONLY = setOf("tuic", "anytls", "mieru", "snell", "ssh", "hysteria")

    private fun rawProxies(yamlContent: String): List<Map<*, *>> {
        if (yamlContent.length > MAX_YAML_CODE_POINTS) return emptyList()
        val options = LoaderOptions().apply {
            codePointLimit = MAX_YAML_CODE_POINTS
            nestingDepthLimit = 50
            maxAliasesForCollections = 50
        }
        val root = runCatching { Yaml(SafeConstructor(options)).load<Any>(yamlContent) as? Map<*, *> }.getOrNull() ?: return emptyList()
        return (root["proxies"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
    }

    /** `type: wireguard` proxies: on Xray when the packet format is standard, otherwise on Mihomo. */
    private fun wireGuardProfiles(raw: List<Map<*, *>>, sourceUrl: String?): List<VlessProfile> =
        raw.filter { it["type"]?.toString()?.trim().equals("wireguard", ignoreCase = true) }
            .mapNotNull { map ->
                try {
                    com.example.vpn.engine.WireGuardConf.fromMihomo(map).copy(subscriptionUrl = sourceUrl)
                } catch (e: IllegalArgumentException) {
                    XrayLogManager.appendLog("Skipped WireGuard proxy '${map["name"]}': ${e.message}", "MIHOMO")
                    null
                }
            }

    fun proxyNodeToVlessProfile(node: ProxyNode, sourceUrl: String? = null): VlessProfile {
        if (node.type == ProtocolType.HYSTERIA2) {
            // Runs on the bundled Xray core, which needs Xray's field layout.
            return VlessProfile(
                id = node.id,
                name = node.name,
                address = node.server,
                port = node.port,
                uuid = node.password.ifBlank { node.uuid },
                transport = "hysteria",
                security = "tls",
                sni = node.sni.ifBlank { node.server },
                alpn = node.alpn.joinToString(",").ifBlank { "h3" },
                allowInsecure = node.skipCertVerify,
                pinnedPeerCertSha256 = node.certPin,
                finalMask = node.finalMask,
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.HYSTERIA2,
                engineType = EngineType.XRAY,
                subscriptionUrl = sourceUrl,
                nodeCount = 1
            )
        }
        return VlessProfile(
            id = node.id,
            name = node.name,
            address = node.server,
            port = node.port,
            uuid = node.uuid,
            encryption = node.cipher,
            transport = node.network,
            security = if (node.reality) "reality" else if (node.tls) "tls" else "none",
            sni = node.sni,
            host = node.host,
            path = node.path,
            serviceName = node.serviceName,
            flow = node.flow,
            fingerprint = node.fingerprint,
            publicKey = node.publicKey,
            shortId = node.shortId,
            spiderX = node.spiderX,
            alpn = node.alpn.joinToString(","),
            headerType = "",
            profileType = ProfileType.VLESS,
            protocolType = node.type,
            engineType = EngineType.XRAY,
            rawConfig = "",
            subscriptionUrl = sourceUrl,
            nodeCount = 1
        )
    }

    /**
     * Builds a clean, standard Mihomo Meta YAML configuration from a profile.
     */
    fun buildMihomoYaml(profile: VlessProfile, dnsServers: List<String> = listOf("https://8.8.8.8/dns-query", "8.8.8.8")): String {
        val proxyType = when (profile.protocolType) {
            ProtocolType.HYSTERIA2 -> "hysteria2"
            ProtocolType.SHADOWSOCKS -> "ss"
            ProtocolType.TROJAN -> "trojan"
            ProtocolType.VMESS -> "vmess"
            ProtocolType.TUIC -> "tuic"
            ProtocolType.HTTP -> "http"
            ProtocolType.SOCKS5 -> "socks5"
            else -> "vless"
        }

        val sb = StringBuilder()
        sb.appendLine("mixed-port: 10808")
        sb.appendLine("socks-port: 10809")
        sb.appendLine("allow-lan: false")
        sb.appendLine("mode: rule")
        sb.appendLine("log-level: info")
        sb.appendLine("ipv6: true")
        sb.appendLine("external-controller: 127.0.0.1:9090")
        sb.appendLine()

        // DNS
        sb.appendLine("dns:")
        sb.appendLine("  enable: true")
        sb.appendLine("  ipv6: true")
        sb.appendLine("  default-nameserver:")
        sb.appendLine("    - 8.8.8.8")
        sb.appendLine("    - 1.1.1.1")
        sb.appendLine("  enhanced-mode: fake-ip")
        sb.appendLine("  fake-ip-range: 198.18.0.1/16")
        sb.appendLine("  nameserver:")
        for (dns in dnsServers) {
            sb.appendLine("    - ${yamlQuote(dns)}")
        }
        sb.appendLine()

        // Proxies
        sb.appendLine("proxies:")
        sb.appendLine("  - name: ${yamlQuote(profile.name)}")
        sb.appendLine("    type: $proxyType")
        sb.appendLine("    server: ${yamlQuote(profile.address)}")
        sb.appendLine("    port: ${profile.port}")
        when (proxyType) {
            "vless" -> {
                sb.appendLine("    uuid: ${yamlQuote(profile.uuid)}")
                sb.appendLine("    network: ${yamlQuote(profile.transport.ifBlank { "tcp" })}")
            }
            "vmess" -> {
                sb.appendLine("    uuid: ${yamlQuote(profile.uuid)}")
                sb.appendLine("    alterId: 0")
                sb.appendLine("    cipher: auto")
                sb.appendLine("    network: ${yamlQuote(profile.transport.ifBlank { "tcp" })}")
            }
            "trojan" -> {
                sb.appendLine("    password: ${yamlQuote(profile.uuid)}")
                sb.appendLine("    network: ${yamlQuote(profile.transport.ifBlank { "tcp" })}")
            }
            "hysteria2" -> {
                sb.appendLine("    password: ${yamlQuote(profile.uuid)}")
            }
            "tuic" -> {
                sb.appendLine("    uuid: ${yamlQuote(profile.uuid)}")
                sb.appendLine("    password: ${yamlQuote(profile.uuid)}")
            }
            "ss" -> {
                sb.appendLine("    password: ${yamlQuote(profile.uuid)}")
                val cipher = if (profile.encryption.isNotBlank() && profile.encryption != "none") profile.encryption else "aes-128-gcm"
                sb.appendLine("    cipher: ${yamlQuote(cipher)}")
            }
            "socks5", "http" -> {
                if (profile.uuid.contains(":")) {
                    sb.appendLine("    username: ${yamlQuote(profile.uuid.substringBefore(":"))}")
                    sb.appendLine("    password: ${yamlQuote(profile.uuid.substringAfter(":"))}")
                } else if (profile.uuid.isNotBlank()) {
                    sb.appendLine("    password: ${yamlQuote(profile.uuid)}")
                }
            }
            else -> {
                sb.appendLine("    uuid: ${yamlQuote(profile.uuid)}")
                sb.appendLine("    network: ${yamlQuote(profile.transport.ifBlank { "tcp" })}")
            }
        }
        sb.appendLine("    udp: true")

        val hasTls = profile.security.equals("tls", ignoreCase = true) || profile.security.equals("reality", ignoreCase = true)
        sb.appendLine("    tls: $hasTls")

        if (profile.sni.isNotBlank()) {
            sb.appendLine("    servername: ${yamlQuote(profile.sni)}")
        }
        // Build 181 Phase 5 (B): a config's own base64 ECHConfigList (Mihomo v1.19 ech-opts).
        if (hasTls && !profile.security.equals("reality", ignoreCase = true) &&
            com.example.vpn.smartsni.SmartEch.validConfigList(profile.echConfigList)) {
            sb.appendLine("    ech-opts:")
            sb.appendLine("      enable: true")
            sb.appendLine("      config: ${yamlQuote(profile.echConfigList.trim())}")
        }
        val isReality = profile.security.equals("reality", ignoreCase = true)
        if (isReality) {
            // Xray REALITY servers v26.9.8+ need an X25519MLKEM768 key share; Mihomo sends it only with the
            // Chrome fingerprint and support-x25519mlkem768 (XTLS/Xray-core#7259).
            sb.appendLine("    client-fingerprint: \"chrome\"")
        } else if (profile.fingerprint.isNotBlank()) {
            sb.appendLine("    client-fingerprint: ${yamlQuote(profile.fingerprint)}")
        }
        if (profile.flow.isNotBlank()) {
            sb.appendLine("    flow: ${yamlQuote(profile.flow)}")
        }

        // REALITY
        if (profile.security.equals("reality", ignoreCase = true) && profile.publicKey.isNotBlank()) {
            sb.appendLine("    reality-opts:")
            sb.appendLine("      public-key: ${yamlQuote(profile.publicKey)}")
            if (profile.shortId.isNotBlank()) {
                sb.appendLine("      short-id: ${yamlQuote(profile.shortId)}")
            }
            if (profile.spiderX.isNotBlank()) {
                sb.appendLine("      spider-x: ${yamlQuote(profile.spiderX)}")
            }
            sb.appendLine("      support-x25519mlkem768: true")
        }

        // Transport opts
        when (profile.transport.lowercase()) {
            "ws", "websocket" -> {
                sb.appendLine("    ws-opts:")
                if (profile.path.isNotBlank()) {
                    sb.appendLine("      path: ${yamlQuote(profile.path)}")
                }
                if (profile.host.isNotBlank() || profile.sni.isNotBlank()) {
                    val h = if (profile.host.isNotBlank()) profile.host else profile.sni
                    sb.appendLine("      headers:")
                    sb.appendLine("        Host: ${yamlQuote(h)}")
                }
            }
            "grpc" -> {
                if (profile.serviceName.isNotBlank()) {
                    sb.appendLine("    grpc-opts:")
                    sb.appendLine("      grpc-service-name: ${yamlQuote(profile.serviceName)}")
                }
            }
        }

        if (profile.alpn.isNotBlank()) {
            sb.appendLine("    alpn:")
            for (item in profile.alpn.split(",")) {
                if (item.isNotBlank()) {
                    sb.appendLine("      - ${yamlQuote(item.trim())}")
                }
            }
        }

        sb.appendLine()

        // Proxy Groups
        sb.appendLine("proxy-groups:")
        sb.appendLine("  - name: PROXY")
        sb.appendLine("    type: select")
        sb.appendLine("    proxies:")
        sb.appendLine("      - ${yamlQuote(profile.name)}")
        sb.appendLine("      - DIRECT")
        sb.appendLine()

        // Rules
        sb.appendLine("rules:")
        sb.appendLine("  - GEOIP,LAN,DIRECT")
        sb.appendLine("  - GEOIP,CN,DIRECT")
        sb.appendLine("  - MATCH,PROXY")

        return sb.toString()
    }
}
