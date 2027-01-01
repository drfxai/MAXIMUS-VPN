package com.example.xray

import com.example.data.model.AppSettings
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.RoutingMode
import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject

object XrayConfigBuilder {

    const val DEFAULT_SOCKS_PORT = 10808
    const val DEFAULT_DOKODEMO_PORT = 10809
    const val SO_MARK_VPN = 255
    const val DNS_TIMEOUT_MS = 10000
    /** Per-server limit inside the default DoH chain, so a dead first server costs seconds, not the full [DNS_TIMEOUT_MS]. */
    const val CHAIN_DNS_TIMEOUT_MS = 4000

    /**
     * Removes SO_MARK from every outbound. Setting it needs root (CAP_NET_ADMIN); an app gets EPERM and
     * Xray then fails every dial on that outbound. Android apps keep sockets off the VPN with
     * VpnService.protect (the dialer controller) instead.
     */
    fun stripSocketMarks(config: JSONObject): JSONObject {
        val outbounds = config.optJSONArray("outbounds") ?: return config
        (0 until outbounds.length()).forEach { index ->
            outbounds.optJSONObject(index)?.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.remove("mark")
        }
        return config
    }

    const val SHARE_SOCKS_TAG = "share-socks"
    const val SHARE_HTTP_TAG = "share-http"

    /** Private IPv4 ranges a hotspot client can legitimately come from; anything else is dropped. */
    private val HOTSPOT_SOURCE_RANGES = listOf(
        "192.168.0.0/16", "172.16.0.0/12", "10.0.0.0/8", "100.64.0.0/10"
    )

    /** True when hotspot sharing is on and has credentials, so it is safe to open the proxy. */
    fun hotspotShareActive(settings: AppSettings): Boolean =
        settings.hotspotShareEnabled &&
            settings.hotspotShareUser.isNotBlank() &&
            settings.hotspotSharePassword.isNotBlank() &&
            settings.hotspotSharePort in 1024..65534

    /**
     * Adds a password-protected SOCKS5 inbound and an HTTP-proxy inbound bound to the LAN, so devices
     * on this phone's hotspot can route through the tunnel. The two inbounds share one credential.
     * Nothing is added unless [hotspotShareActive] holds, so an unauthenticated proxy is never opened.
     */
    private fun addHotspotShareInbounds(inbounds: JSONArray, settings: AppSettings) {
        if (!hotspotShareActive(settings)) return
        val account = JSONArray().put(
            JSONObject().put("user", settings.hotspotShareUser).put("pass", settings.hotspotSharePassword)
        )
        val sniffing = JSONObject()
            .put("enabled", true)
            .put("destOverride", JSONArray().put("http").put("tls"))
        inbounds.put(JSONObject().apply {
            put("tag", SHARE_SOCKS_TAG)
            put("listen", "0.0.0.0")
            put("port", settings.hotspotSharePort)
            put("protocol", "socks")
            put("settings", JSONObject()
                .put("auth", "password")
                .put("accounts", account)
                .put("udp", true))
            put("sniffing", sniffing)
        })
        inbounds.put(JSONObject().apply {
            put("tag", SHARE_HTTP_TAG)
            put("listen", "0.0.0.0")
            put("port", settings.hotspotSharePort + 1)
            put("protocol", "http")
            put("settings", JSONObject().put("accounts", account))
            put("sniffing", sniffing)
        })
    }

    /**
     * Routes the shared proxy's traffic out through the tunnel, but only from private LAN sources.
     * A first rule sends private-source traffic on the share inbounds to the proxy outbound; a second
     * rule blocks anything else arriving on them, so the proxy is unreachable from the upstream network.
     */
    /**
     * "Iran direct" presets, following the Chocolate4U/Iran-v2ray-rules template: ads blocked (optional),
     * LAN and private addresses direct, Iranian domains (.ir TLD and geosite:category-ir) direct, Iranian
     * IPs (geoip:ir) direct, everything else through the proxy. The geo categories come from the bundled
     * GeoFiles (see GeoAssets); XrayEngine points Xray's asset location at them.
     */
    internal fun addIranDirectRules(rulesArray: JSONArray, blockAds: Boolean, directTag: String = "direct",
                                    blockTag: String = "block", finalProxyTag: String? = "proxy") {
        if (blockAds) {
            rulesArray.put(JSONObject().apply {
                put("type", "field")
                put("outboundTag", blockTag)
                put("domain", JSONArray().put(GeoAssets.GEOSITE_ADS))
            })
        }
        rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("outboundTag", directTag)
            put("ip", JSONArray().apply {
                put(GeoAssets.GEOIP_PRIVATE)
                put("100.64.0.0/10")
            })
        })
        rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("outboundTag", directTag)
            put("domain", JSONArray().apply {
                put("domain:local")
                put("full:localhost")
                put("domain:lan")
                put("domain:ir")
                put(GeoAssets.GEOSITE_CATEGORY_IR)
            })
        })
        rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("outboundTag", directTag)
            put("ip", JSONArray().put(GeoAssets.GEOIP_IR))
        })
        if (finalProxyTag != null) rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("outboundTag", finalProxyTag)
            put("network", "tcp,udp")
        })
    }

    /** Tags [applyIranMode] adds to a config that has no direct / blackhole outbound of its own. */
    const val IRAN_DIRECT_TAG = "iran-direct"
    const val IRAN_BLOCK_TAG = "iran-ads-block"

    /**
     * "Iran mode" for a ready-made Xray config: the sidecar engines (Psiphon, Tor, Lantern, Aether/WARP, Shir o
     * Khorshid, MASQUE, DNS tunnels, ...) reach Xray as a one-outbound XRAY_JSON profile, and imported Xray JSON
     * configs keep their own rules. Iranian domains and IPs (plus LAN) are sent direct ahead of the config's rules;
     * everything else still falls through to the config's first outbound (the proxy). No-op unless the user picked
     * Iran mode and the operating mode honours the user's routing (GOD MODE / GHOST RIDER proxy everything).
     */
    fun applyIranMode(root: JSONObject, settings: AppSettings) {
        if (!settings.routingMode.usesGeoFiles) return
        if (!com.example.vpn.safety.OperatingModePolicy.of(settings.operationalMode).userRouting) return
        val outbounds = root.optJSONArray("outbounds") ?: return
        val list = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it) }
        // A plain freedom outbound only: one with a redirect or fragment is a transport trick, not "direct".
        val directTag = list.firstOrNull {
            it.optString("protocol") == "freedom" && it.optString("tag").isNotBlank() &&
                it.optJSONObject("settings")?.let { st -> st.has("redirect") || st.has("fragment") } != true
        }?.optString("tag") ?: IRAN_DIRECT_TAG.also {
            outbounds.put(JSONObject().put("tag", it).put("protocol", "freedom")
                .put("settings", JSONObject().put("domainStrategy", "UseIP"))
                .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("mark", SO_MARK_VPN))))
        }
        val blockAds = settings.routingMode == RoutingMode.IRAN_DIRECT_BLOCK_ADS
        val blockTag = if (!blockAds) IRAN_BLOCK_TAG else list.firstOrNull {
            it.optString("protocol") == "blackhole" && it.optString("tag").isNotBlank()
        }?.optString("tag") ?: IRAN_BLOCK_TAG.also {
            outbounds.put(JSONObject().put("tag", it).put("protocol", "blackhole"))
        }
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val rules = JSONArray()
        addIranDirectRules(rules, blockAds, directTag = directTag, blockTag = blockTag, finalProxyTag = null)
        routing.optJSONArray("rules")?.let { old -> (0 until old.length()).forEach { rules.put(old.get(it)) } }
        routing.put("rules", rules)
        if (!routing.has("domainStrategy")) routing.put("domainStrategy", "IPIfNonMatch")
    }

    private fun addHotspotShareRouting(rulesArray: JSONArray, settings: AppSettings) {
        if (!hotspotShareActive(settings)) return
        val tags = JSONArray().put(SHARE_SOCKS_TAG).put(SHARE_HTTP_TAG)
        val sources = JSONArray().apply { HOTSPOT_SOURCE_RANGES.forEach { put(it) } }
        rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", tags)
            put("source", sources)
            put("outboundTag", "proxy")
        })
        rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().put(SHARE_SOCKS_TAG).put(SHARE_HTTP_TAG))
            put("outboundTag", "block")
        })
    }

    /**
     * Builds a complete, valid Xray-core JSON configuration object from a VlessProfile and AppSettings.
     * If the profile has a raw JSON config, it sanitizes and preserves it directly.
     */
    fun buildJson(profile: VlessProfile, settings: AppSettings): String {
        if (profile.profileType == ProfileType.XRAY_JSON && profile.rawConfig.isNotBlank()) {
            val sanitized = XrayConfigParser.sanitizeForExecution(profile.rawConfig, settings)
            // "رفع تحریم سریع" with Psiphon's own exit as the last resort: AI routing, other traffic, the verify port.
            com.example.vpn.antisanction.AntiSanctionXray.overlayOf(profile)?.let { overlay ->
                return JSONObject(sanitized).also { com.example.vpn.antisanction.AntiSanctionXray.apply(it, overlay) }.toString(2)
            }
            val endQuic = com.example.vpn.sidecar.EngineUdp.quicEndedLocally(profile)
            val resolverOverTcp = com.example.vpn.sidecar.EngineUdp.resolverOverTcp(profile)
            val fakeDns = com.example.vpn.sidecar.AetherSidecar.handles(profile) ||
                com.example.vpn.sidecar.ServerlessSidecar.handles(profile) ||
                com.example.vpn.sidecar.EngineUdp.remoteDns(profile)
            if (fakeDns || endQuic || resolverOverTcp) {
                val root = JSONObject(sanitized)
                // An engine that answers SOCKS CONNECT only (Psiphon, Tor) can carry neither QUIC nor DNS over UDP, and
                // QUIC through Aether stalls (its UDP relay resolves each datagram's name): QUIC is ended locally so
                // apps fall back to TCP at once, and Xray's own resolver is asked over TCP where UDP gains nothing.
                if (endQuic) com.example.vpn.sidecar.EngineUdp.applyQuicBlock(root)
                if (resolverOverTcp) com.example.vpn.sidecar.EngineUdp.dnsOverTcp(root)
                // Hand the restored domain to the sidecar, as the successful local probe does.
                // App DNS must not depend on a second resolver reachable through this path.
                if (fakeDns) applyFakeDns(root, settings)
                return root.toString(2)
            }
            return sanitized
        }

        val root = JSONObject()

        // 1. Logging
        val logObj = JSONObject().apply {
            put("loglevel", settings.logLevel.lowercase())
            put("access", "")
            put("error", "")
        }
        root.put("log", logObj)

        // 3. Inbounds (Local SOCKS & Dokodemo-Door for TUN forwarder)
        val inbounds = JSONArray()

        // Hotspot sharing: a password-protected SOCKS5 + HTTP proxy on the LAN so other devices on
        // this phone's hotspot can reach the internet through the tunnel. Added only when the user
        // has turned it on AND credentials exist; an unauthenticated proxy is never opened.
        addHotspotShareInbounds(inbounds, settings)

        root.put("inbounds", inbounds)

        // 4. Outbounds (Proxy Outbound based on Protocol, Direct Freedom, Block Blackhole)
        val outbounds = JSONArray()

        val proxyOutbound = buildOutboundForProfile(profile)
        outbounds.put(proxyOutbound)


        // Freedom (Direct) Outbound with socket protection mark
        val directOutbound = JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
            put("settings", JSONObject().apply {
                put("domainStrategy", "UseIP")
            })
            put("streamSettings", JSONObject().apply {
                put("sockopt", JSONObject().apply {
                    put("mark", SO_MARK_VPN)
                })
            })
        }
        outbounds.put(directOutbound)

        // Blackhole (Block) Outbound
        val blockOutbound = JSONObject().apply {
            put("tag", "block")
            put("protocol", "blackhole")
            put("settings", JSONObject().apply {
                put("response", JSONObject().apply { put("type", "none") })
            })
        }
        outbounds.put(blockOutbound)

        root.put("outbounds", outbounds)

        // 5. Routing
        val routingObj = JSONObject()
        routingObj.put("domainStrategy", "IPIfNonMatch")
        val rulesArray = JSONArray()

        // Block QUIC (HTTP/3 over UDP 443). Many servers - Cloudflare Worker panels such as BPB in
        // particular - cannot relay it, and YouTube/Chrome then stall instead of using TCP. Dropping
        // it makes them fall back to HTTPS over TCP immediately. DNS (UDP 53) is unaffected.
        rulesArray.put(JSONObject().apply {
            put("type", "field")
            put("network", "udp")
            put("port", "443")
            put("outboundTag", "block")
        })

        // Hotspot sharing: send the shared proxy's traffic out through the tunnel, but only from
        // private LAN sources (the hotspot clients). Anything arriving on these inbounds from a
        // non-private address is dropped, so the proxy cannot be reached from the upstream network.
        addHotspotShareRouting(rulesArray, settings)

        when (settings.routingMode) {
            RoutingMode.IRAN_DIRECT, RoutingMode.IRAN_DIRECT_BLOCK_ADS -> {
                addIranDirectRules(rulesArray, blockAds = settings.routingMode == RoutingMode.IRAN_DIRECT_BLOCK_ADS)
            }
            RoutingMode.GLOBAL -> {
                rulesArray.put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "proxy")
                    put("network", "tcp,udp")
                })
            }
            RoutingMode.RULE_BYPASS_LAN -> {
                rulesArray.put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    put("ip", JSONArray().apply {
                        put("10.0.0.0/8")
                        put("100.64.0.0/10")
                        put("127.0.0.0/8")
                        put("169.254.0.0/16")
                        put("172.16.0.0/12")
                        put("192.168.0.0/16")
                        put("fc00::/7")
                        put("fe80::/10")
                        put("::1/128")
                    })
                })
                rulesArray.put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    put("domain", JSONArray().apply {
                        // Exact suffixes: plain words are keyword matches in Xray ("lan" would
                        // also match "planet.com") and domains are restored by FakeDNS.
                        put("domain:local")
                        put("full:localhost")
                        put("domain:lan")
                    })
                })
                rulesArray.put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "proxy")
                    put("network", "tcp,udp")
                })
            }
            RoutingMode.BYPASS_SELECTED -> {
                if (settings.customBypassRules.isNotBlank()) {
                    val customDomains = JSONArray()
                    settings.customBypassRules.split(",")
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .forEach { customDomains.put(it) }

                    if (customDomains.length() > 0) {
                        rulesArray.put(JSONObject().apply {
                            put("type", "field")
                            put("outboundTag", "direct")
                            put("domain", customDomains)
                        })
                    }
                }
                rulesArray.put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    put("ip", JSONArray().apply {
                        put("10.0.0.0/8")
                        put("100.64.0.0/10")
                        put("127.0.0.0/8")
                        put("169.254.0.0/16")
                        put("172.16.0.0/12")
                        put("192.168.0.0/16")
                    })
                })
                rulesArray.put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "proxy")
                    put("network", "tcp,udp")
                })
            }
        }

        routingObj.put("rules", rulesArray)
        root.put("routing", routingObj)

        // 6. Policy & Stats
        root.put("stats", JSONObject())
        root.put("policy", JSONObject().apply {
            put("system", JSONObject().apply {
                put("statsInboundUplink", true)
                put("statsInboundDownlink", true)
                put("statsOutboundUplink", true)
                put("statsOutboundDownlink", true)
            })
        })

        // "رفع تحریم سریع": the exit dials through its entry hop (dialerProxy), AI names go to it, other traffic direct.
        com.example.vpn.antisanction.AntiSanctionXray.overlayOf(profile)?.let { com.example.vpn.antisanction.AntiSanctionXray.apply(root, it) }
        // Uplink Shield (MSS clamp) and TLS record slicing: only the proxy outbound's TCP dial changes.
        applyDialShaping(root, profile)
        applyPrivateDns(root, settings)
        applyFakeDns(root, settings)
        return root.toString(2)
    }

    /**
     * Points the proxy outbound's dial at a record-slicing bridge when [profile] asks for one (the bridge also
     * applies the Uplink Shield MSS), else sets Xray's own `sockopt.tcpMaxSeg` when the shield is on for it.
     * See [com.example.vpn.stealth.recordslice.RecordSliceConfig] and [com.example.vpn.stealth.recordslice.UplinkShield].
     */
    internal fun applyDialShaping(root: JSONObject, profile: VlessProfile) {
        val mss = com.example.vpn.stealth.recordslice.UplinkShield.effectiveMss(profile)
        val spec = com.example.vpn.stealth.recordslice.RecordSliceConfig.spec(profile, mss)
        if (spec != null) {
            val port = com.example.vpn.stealth.recordslice.RecordSliceBridges.portFor(profile.address, profile.port, spec)
            com.example.vpn.stealth.recordslice.RecordSliceConfig.apply(root, port)
        } else if (mss != null) {
            com.example.vpn.stealth.recordslice.UplinkShield.applyNative(root, mss)
        }
    }

    /**
     * FakeDNS: apps get an instant placeholder address from 198.18.0.0/15 (fc00::/18 for IPv6) and
     * the TUN inbound restores the real domain (see XrayEngine), so the server resolves names
     * itself. Browsing then no longer depends on a DNS-over-HTTPS round trip through the proxy,
     * which often exceeds Xray's lookup timeout on Cloudflare Worker (BPB) paths and left every
     * website unreachable while IP-based apps kept working. Xray's own lookups skip FakeDNS and
     * still use the private resolver.
     */
    internal fun applyFakeDns(root: JSONObject, settings: AppSettings) {
        val pools = JSONArray().put(JSONObject().put("ipPool", "198.18.0.0/15").put("poolSize", 65535))
        if (settings.ipv6Enabled) pools.put(JSONObject().put("ipPool", "fc00::/18").put("poolSize", 65535))
        root.put("fakedns", pools)
        val dns = root.getJSONObject("dns")
        // Keep every configured resolver (the default DoH chain has several, [DohChain]) behind FakeDNS, in order.
        val configured = dns.getJSONArray("servers")
        val servers = JSONArray().put("fakedns")
        for (i in 0 until configured.length()) {
            when (val entry = configured.get(i)) {
                "fakedns" -> {}
                com.example.vpn.safety.DohChain.SYSTEM -> servers.put(entry)
                is String -> servers.put(JSONObject().put("address", entry).put("timeoutMs", DNS_TIMEOUT_MS))
                is JSONObject -> servers.put(JSONObject(entry.toString()).apply { if (!has("timeoutMs")) put("timeoutMs", DNS_TIMEOUT_MS) })
                else -> servers.put(entry)
            }
        }
        dns.put("servers", servers)
        if (!settings.ipv6Enabled) dns.put("queryStrategy", "UseIPv4")
        // Routing must see the restored domain, not resolve it again (that would bring back the
        // slow lookup, and a placeholder address would match the 198.18.0.0/15 bypass rule).
        root.getJSONObject("routing").put("domainStrategy", "AsIs")
    }

    internal fun applyPrivateDns(root: JSONObject, settings: AppSettings) {
        // The default DoH chain (2027-01-01): Google DoH by name with its 8.8.4.4 bootstrap pinned in `hosts` (never
        // looked up over plain DNS), Cloudflare DoH, then the system resolver when the user allows it. Any other choice
        // keeps the single literal resolver below, without fallback.
        val chain = com.example.vpn.safety.DohChain.applies(settings.dnsServer, settings.dnsFallbackChain)
        val resolver = com.example.vpn.safety.DnsResolvers.literal(settings.dnsServer)
        val host = if (resolver.startsWith("https://")) java.net.URI(resolver).host.orEmpty() else resolver
        require(com.example.vpn.tunnel.ProxyDnsTransport.isLiteralAddress(host)) {
            "Resolver bootstrap requires a literal IP; plaintext or system fallback is never substituted"
        }
        require(com.example.vpn.safety.DohChain.bootstrapAddresses().all(com.example.vpn.tunnel.ProxyDnsTransport::isLiteralAddress))
        val outbounds = root.getJSONArray("outbounds")
        val proxy = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it) }
            .firstOrNull { it.optString("protocol") in setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria", "wireguard", "socks", "http") }
            ?: error("A supported proxy outbound is required for private DNS")
        if (proxy.optString("tag").isBlank()) proxy.put("tag", "private-dns-proxy")
        val proxyTag = proxy.getString("tag")
        require(proxyTag != "private-dns-out")
        root.put("dns", if (chain) JSONObject()
            .put("hosts", com.example.vpn.safety.DohChain.hostsJson())
            .put("servers", com.example.vpn.safety.DohChain.xrayServers(settings.dnsSystemFallback, CHAIN_DNS_TIMEOUT_MS))
            .put("tag", "private-dns-query").put("disableFallback", false)
        else JSONObject().put("servers", JSONArray().put(resolver))
            .put("tag", "private-dns-query").put("disableFallback", true))
        require((0 until outbounds.length()).none { outbounds.optJSONObject(it)?.optString("tag") == "private-dns-out" })
        outbounds.put(JSONObject().put("tag", "private-dns-out").put("protocol", "dns")
            .put("settings", JSONObject().put("nonIPQuery", "drop")))
        if (!settings.ipv6Enabled) {
            require((0 until outbounds.length()).none { outbounds.optJSONObject(it)?.optString("tag") == "private-ipv6-block" })
            outbounds.put(JSONObject().put("tag", "private-ipv6-block").put("protocol", "blackhole"))
        }
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val rules = JSONArray()
        rules.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("private-dns-query"))
            .put("outboundTag", proxyTag))
        rules.put(JSONObject().put("type", "field").put("port", "53").put("outboundTag", "private-dns-out"))
        if (!settings.ipv6Enabled) rules.put(JSONObject().put("type", "field")
            .put("ip", JSONArray().put("::/0")).put("outboundTag", "private-ipv6-block"))
        routing.optJSONArray("rules")?.let { old -> (0 until old.length()).forEach { rules.put(old.get(it)) } }
        routing.put("rules", rules)
    }

    /** Build 183: [profile]'s outbound alone (tag "proxy"), for the Cloudflare split's own-server route. */
    internal fun outboundFor(profile: VlessProfile): JSONObject = buildOutboundForProfile(profile)

    private fun buildOutboundForProfile(profile: VlessProfile): JSONObject {
        val proxyOutbound = JSONObject()
        proxyOutbound.put("tag", "proxy")
        if (profile.targetStrategy.isNotBlank() && !profile.targetStrategy.equals("AsIs", ignoreCase = true)) {
            proxyOutbound.put("targetStrategy", profile.targetStrategy)
        }

        val isTlsOrReality = profile.security.equals("tls", ignoreCase = true) ||
                profile.security.equals("reality", ignoreCase = true)
        val normalizedTransport = when (profile.transport.trim().lowercase()) {
            "h2" -> "http"
            "websocket" -> "ws"
            "splithttp" -> "xhttp"
            else -> profile.transport.trim().lowercase().ifBlank { "tcp" }
        }
        val isTcpTransport = normalizedTransport == "tcp"
        val extras = com.example.vpn.engine.ProfileExtras.read(profile)

        if (profile.protocolType == ProtocolType.WIREGUARD) {
            return buildWireGuardOutbound(proxyOutbound, profile, extras)
        }
        if (profile.protocolType == ProtocolType.HYSTERIA2) {
            return buildHysteria2Outbound(proxyOutbound, profile)
        }

        when (profile.protocolType) {
            ProtocolType.SHADOWSOCKS -> {
                proxyOutbound.put("protocol", "shadowsocks")
                val serversArr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("method", if (profile.encryption.isNotBlank() && profile.encryption != "none") profile.encryption else "aes-128-gcm")
                        put("password", profile.uuid)
                        put("ota", false)
                    })
                }
                proxyOutbound.put("settings", JSONObject().apply { put("servers", serversArr) })
            }
            ProtocolType.TROJAN -> {
                proxyOutbound.put("protocol", "trojan")
                val serversArr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("password", profile.uuid)
                    })
                }
                proxyOutbound.put("settings", JSONObject().apply { put("servers", serversArr) })
            }
            ProtocolType.VMESS -> {
                proxyOutbound.put("protocol", "vmess")
                val userObj = JSONObject().apply {
                    put("id", profile.uuid)
                    put("alterId", 0)
                    put("security", if (profile.encryption.isNotBlank()) profile.encryption else "auto")
                }
                val vnextArr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("users", JSONArray().apply { put(userObj) })
                    })
                }
                proxyOutbound.put("settings", JSONObject().apply { put("vnext", vnextArr) })
            }
            else -> {
                // Default: VLESS
                proxyOutbound.put("protocol", "vless")
                val userObj = JSONObject().apply {
                    put("id", profile.uuid)
                    put("encryption", if (profile.encryption.isNotBlank()) profile.encryption else "none")
                    // Vision needs TCP + TLS/REALITY, or VLESS Encryption on any transport (Xray-core#5067).
                    val vlessEncryption = com.example.vpn.engine.RuntimeCapabilities.usesVlessEncryption(profile.encryption)
                    if (profile.flow.isNotBlank() && ((isTlsOrReality && isTcpTransport) || vlessEncryption)) {
                        put("flow", profile.flow)
                    }
                    put("level", 0)
                }
                val vnextArr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("users", JSONArray().apply { put(userObj) })
                    })
                }
                proxyOutbound.put("settings", JSONObject().apply { put("vnext", vnextArr) })
            }
        }

        // Stream Settings (Transport & Security)
        val streamSettings = JSONObject().apply {
            put("network", normalizedTransport)

            val sec = profile.security.lowercase()
            put("security", if (sec.isNotBlank()) sec else "none")

            // TLS / REALITY Settings
            if (sec == "tls") {
                val tlsObj = JSONObject().apply {
                    // Hiddify's mixed-case SNI (mc=1, or the per-network ladder step): new letters on every build.
                    if (profile.sni.isNotBlank()) put("serverName",
                        if (com.example.vpn.stealth.TlsTricks.mixedCaseOn(profile)) com.example.vpn.stealth.TlsTricks.mixedCase(profile.sni) else profile.sni)
                    if (profile.fingerprint.isNotBlank()) {
                        // Xray's "unsafe" fingerprint means "use Go's standard TLS instead of a uTLS
                        // browser imitation" (needed for custom cipher suites). Certificates are still
                        // verified: Xray removed allowInsecure, so a self-signed server is trusted only
                        // through its pinned SHA-256 below.
                        put("fingerprint", profile.fingerprint.lowercase())
                    }
                    if (profile.pinnedPeerCertSha256.isNotBlank()) {
                        put("pinnedPeerCertSha256", profile.pinnedPeerCertSha256.trim())
                    }
                    if (profile.verifyPeerCertByName.isNotBlank()) {
                        put("verifyPeerCertByName", profile.verifyPeerCertByName.trim())
                    }
                    if (profile.echConfigList.isNotBlank()) {
                        // Autopilot v2: a DoH resolver that did not answer on this network is swapped for one that did
                        // (EchDoh; a base64 list, a resolver given by name or one that answered is written as saved).
                        put("echConfigList", com.example.vpn.autopilot.EchDoh.effective(profile.echConfigList.trim()))
                    }
                    if (profile.echSockopt.isNotBlank()) {
                        put("echSockopt", runCatching { JSONObject(profile.echSockopt) }.getOrElse {
                            throw IllegalArgumentException("The profile's echSockopt is not valid JSON")
                        })
                    }
                    if (profile.cipherSuites.isNotBlank()) {
                        put("cipherSuites", profile.cipherSuites)
                    }
                    if (profile.alpn.isNotBlank()) {
                        val alpnArray = JSONArray()
                        profile.alpn.split(",").forEach { alpnArray.put(it.trim()) }
                        put("alpn", alpnArray)
                    }
                }
                put("tlsSettings", tlsObj)
            } else if (sec == "reality") {
                val realityObj = JSONObject().apply {
                    put("show", false)
                    // REALITY servers on Xray v26.9.8+ only accept a ClientHello with an X25519MLKEM768 key share,
                    // so edge/ios/qq/random/android/360 (and Go TLS, which REALITY refuses) are sent as a
                    // post-quantum browser instead; the saved choice is kept and the swap is logged once.
                    val realityFp = RealityFingerprint.forRealityLogged(profile.fingerprint, profile.name)
                    if (realityFp.isNotBlank()) put("fingerprint", realityFp)
                    if (profile.cipherSuites.isNotBlank()) {
                        put("cipherSuites", profile.cipherSuites)
                    }
                    if (profile.sni.isNotBlank()) put("serverName", profile.sni)
                    if (profile.publicKey.isNotBlank()) put("publicKey", profile.publicKey)
                    if (profile.shortId.isNotBlank()) put("shortId", profile.shortId)
                    if (profile.spiderX.isNotBlank()) put("spiderX", profile.spiderX)
                    extras.optString(com.example.vpn.engine.ProfileExtras.MLDSA65_VERIFY).takeIf { it.isNotBlank() }?.let {
                        put("mldsa65Verify", it)
                    }
                }
                put("realitySettings", realityObj)
            }

            // Final mask (for example TLS ClientHello fragmentation), stored as raw JSON. REALITY gets at most a
            // "1-3" fragment and ECH none (FragmentPolicy), whatever set the mask.
            val finalMask = com.example.vpn.smart.FragmentPolicy.apply(profile.finalMask, profile.security, profile.echConfigList)
            if (finalMask.isNotBlank()) {
                val mask = runCatching { JSONObject(finalMask) }.getOrElse {
                    throw IllegalArgumentException("The profile's finalMask is not valid JSON")
                }
                put("finalmask", mask)
            }

            // Transport Specific Settings
            when (normalizedTransport) {
                "ws" -> {
                    val wsObj = JSONObject().apply {
                        put("path", if (profile.path.isNotBlank()) profile.path else "/")
                        val headers = JSONObject()
                        if (profile.host.isNotBlank()) headers.put("Host", profile.host)
                        put("headers", headers)
                    }
                    put("wsSettings", wsObj)
                }
                "grpc" -> {
                    val grpcObj = JSONObject().apply {
                        put("serviceName", if (profile.serviceName.isNotBlank()) profile.serviceName else "")
                        put("multiMode", true)
                    }
                    put("grpcSettings", grpcObj)
                }
                "http", "h2" -> {
                    val httpObj = JSONObject().apply {
                        put("path", if (profile.path.isNotBlank()) profile.path else "/")
                        if (profile.host.isNotBlank()) {
                            put("host", JSONArray().apply { put(profile.host) })
                        }
                    }
                    put("httpSettings", httpObj)
                }
                "xhttp", "splithttp" -> {
                    val xhttpObj = JSONObject().apply {
                        put("path", if (profile.path.isNotBlank()) profile.path else "/")
                        if (profile.host.isNotBlank()) put("host", profile.host)
                        put("mode", extras.optString(com.example.vpn.engine.ProfileExtras.XHTTP_MODE).ifBlank { "auto" })
                        // XHTTP speed profile for this network: fills only the keys the link does not set.
                        // A split download (downloadSettings) gets the VPN socket mark so its own dialer stays out of the tunnel.
                        put("extra", XhttpSplit.prepareForXray(
                            XhttpProfiles.apply(extras.optJSONObject(com.example.vpn.engine.ProfileExtras.XHTTP_EXTRA)), SO_MARK_VPN, profile.name))
                    }
                    put("xhttpSettings", xhttpObj)
                }
                "httpupgrade" -> {
                    put("httpupgradeSettings", JSONObject().apply {
                        put("path", if (profile.path.isNotBlank()) profile.path else "/")
                        if (profile.host.isNotBlank()) put("host", profile.host)
                    })
                }
                "tcp" -> {
                    if (profile.headerType.equals("http", ignoreCase = true)) {
                        val tcpObj = JSONObject().apply {
                            put("header", JSONObject().apply {
                                put("type", "http")
                                put("request", JSONObject().apply {
                                    put("path", JSONArray().apply { put(if (profile.path.isNotBlank()) profile.path else "/") })
                                    if (profile.host.isNotBlank()) {
                                        put("headers", JSONObject().apply {
                                            put("Host", JSONArray().apply { put(profile.host) })
                                        })
                                    }
                                })
                            })
                        }
                        put("tcpSettings", tcpObj)
                    }
                }
            }

            put("sockopt", JSONObject().apply {
                put("mark", SO_MARK_VPN)
                // Issue #463: short TCP keepalive so carrier NAT keeps an idle tunnel's mapping (KeepalivePolicy).
                put("tcpKeepAliveIdle", com.example.vpn.netaware.KeepalivePolicy.TCP_IDLE_S)
                put("tcpKeepAliveInterval", com.example.vpn.netaware.KeepalivePolicy.TCP_INTERVAL_S)
            })

            // patterniha link fields stock Xray v26.11.9 also has: tut, esr, cp (dialMode needs the fork).
            com.example.vpn.engine.PatternihaFields.applyStock(this, profile)
        }

        proxyOutbound.put("streamSettings", streamSettings)
        return proxyOutbound
    }

    /** Hysteria2 runs on QUIC; salamander obfs, port hopping and brutal bandwidth live in finalmask. */
    private fun buildHysteria2Outbound(outbound: JSONObject, profile: VlessProfile): JSONObject {
        outbound.put("protocol", "hysteria")
        outbound.put("settings", JSONObject().apply {
            put("version", 2)
            put("address", profile.address)
            put("port", profile.port)
        })
        outbound.put("streamSettings", JSONObject().apply {
            put("network", "hysteria")
            put("hysteriaSettings", JSONObject().put("version", 2).put("auth", profile.uuid))
            put("security", "tls")
            put("tlsSettings", JSONObject().apply {
                put("serverName", profile.sni.ifBlank { profile.address })
                put("alpn", JSONArray().apply {
                    profile.alpn.ifBlank { "h3" }.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) }
                })
                if (profile.pinnedPeerCertSha256.isNotBlank()) put("pinnedPeerCertSha256", profile.pinnedPeerCertSha256.trim())
                if (profile.verifyPeerCertByName.isNotBlank()) put("verifyPeerCertByName", profile.verifyPeerCertByName.trim())
            })
            putFinalMask(this, profile)
            put("sockopt", JSONObject().put("mark", SO_MARK_VPN))
        })
        return outbound
    }

    private fun buildWireGuardOutbound(outbound: JSONObject, profile: VlessProfile, extras: JSONObject): JSONObject {
        val host = if (profile.address.contains(':') && !profile.address.startsWith("[")) "[${profile.address}]" else profile.address
        outbound.put("protocol", "wireguard")
        outbound.put("settings", JSONObject().apply {
            put("secretKey", profile.uuid)
            put("address", JSONArray().apply {
                extras.optString(com.example.vpn.engine.ProfileExtras.WG_ADDRESS).split(",")
                    .map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) }
            })
            put("peers", JSONArray().put(JSONObject().apply {
                put("publicKey", profile.publicKey)
                put("endpoint", "$host:${profile.port}")
                extras.optString(com.example.vpn.engine.ProfileExtras.WG_PRESHARED_KEY).takeIf { it.isNotBlank() }?.let { put("preSharedKey", it) }
                extras.optInt(com.example.vpn.engine.ProfileExtras.WG_KEEPALIVE, 0).takeIf { it > 0 }?.let { put("keepAlive", it) }
            }))
            put("mtu", extras.optInt(com.example.vpn.engine.ProfileExtras.WG_MTU, 1280))
            wireGuardReserved(extras.optString(com.example.vpn.engine.ProfileExtras.WG_RESERVED))?.let { put("reserved", it) }
            // Android apps cannot create a kernel TUN for WireGuard; use the userspace one.
            put("noKernelTun", true)
        })
        outbound.put("streamSettings", JSONObject().apply {
            putFinalMask(this, profile)
            put("sockopt", JSONObject().put("mark", SO_MARK_VPN))
        })
        return outbound
    }

    /** "1,2,3" or base64 of three bytes (both are used in links) to a JSON byte array. */
    internal fun wireGuardReserved(raw: String): JSONArray? {
        if (raw.isBlank()) return null
        val bytes = if (raw.contains(',') || raw.trim().all { it.isDigit() }) {
            raw.split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { b -> b in 0..255 } }
        } else {
            runCatching { java.util.Base64.getDecoder().decode(raw.trim()).map { it.toInt() and 0xff } }.getOrNull()
        }
        return bytes?.takeIf { it.isNotEmpty() }?.let { list -> JSONArray().apply { list.forEach { put(it) } } }
    }

    private fun putFinalMask(stream: JSONObject, profile: VlessProfile) {
        val finalMask = com.example.vpn.smart.FragmentPolicy.apply(profile.finalMask, profile.security, profile.echConfigList)
        if (finalMask.isBlank()) return
        stream.put("finalmask", runCatching { JSONObject(finalMask) }.getOrElse {
            throw IllegalArgumentException("The profile's finalMask is not valid JSON")
        })
    }
}

