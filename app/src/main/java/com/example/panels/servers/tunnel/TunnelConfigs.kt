package com.example.panels.servers.tunnel

import com.example.core.AppResult
import com.example.data.model.VlessProfile
import com.example.panels.servers.ManagedServer
import com.example.vless.VlessParser
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * The Xray and Hysteria2 configuration files of both tunnel servers. Xray reads a directory of
 * JSON files (`run -confdir`) and appends their inbounds and outbounds, so every rotating port is
 * its own small file made from a template with `@PORT@` and `@TAG@`; the rotate script on the
 * server fills them in. Nothing here turns off certificate checks: REALITY authenticates with the
 * server's public key, and Hysteria2 trusts only the exit's own certificate.
 */
object TunnelConfigs {
    const val PORT = "@PORT@"
    const val TAG = "@TAG@"
    /** The camouflage site of one rotating way; the rotate script fills it in when [TunnelSpec.rotatesSni] (see [TunnelSni]). */
    const val SNI = "@SNI@"
    const val PROBE_URL = "https://www.gstatic.com/generate_204"
    /** A second, independent target that also names the address the request arrived from (its `ip=` line). */
    const val TRACE_URL = "https://www.cloudflare.com/cdn-cgi/trace"
    /** Inbound tag of the Iran server's loopback test port into the reverse link (see [TunnelSpec.rvProbePort]). */
    const val REVERSE_PROBE_IN = "probe-rv"

    /** Addresses an exit must never open for a client (the server itself and private networks). */
    val PRIVATE_NETS = listOf(
        "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "100.64.0.0/10",
        "0.0.0.0/8", "::1/128", "fc00::/7", "fe80::/10"
    )

    /** Reserved ranges freedom's own default policy also blocks; never a real destination abroad. */
    val RESERVED_NETS = listOf("192.0.0.0/24", "192.0.2.0/24", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3", "ff00::/8")

    private fun JSONObject.text(): String = toString(2).replace("\"$PORT\"", PORT)

    /** Server-side REALITY settings; the private key is filled in on the server, which created it. */
    private fun reality(target: String, shortId: String) = JSONObject()
        .put("target", "$target:443").put("serverNames", JSONArray().put(target))
        .put("privateKey", TunnelScripts.KEY_PLACEHOLDER).put("shortIds", JSONArray().put(shortId))

    private fun blockPrivate() = JSONObject().put("ip", JSONArray(PRIVATE_NETS)).put("outboundTag", "block")

    // ------------------------------------------------------------------ link tuning (TunnelSpec.tuning)

    /** Mux streams per warm connection of [TunnelTransport.MUX] (Backhaul's `mux_con` default is 8 too). */
    const val MUX_CONCURRENCY = 8
    /** UDP sessions (XUDP) per warm connection of [TunnelTransport.MUX]. */
    const val MUX_XUDP = 16
    /** Per-connection buffer in KB; Xray's default on 64-bit x86 is 512 KB, too much for a 1 GB server with many users. */
    const val BUFFER_KB = 64
    /** TCP keepalive idle and interval in seconds (rathole's defaults are 20 and 8). */
    const val KEEPALIVE_IDLE = 20
    const val KEEPALIVE_INTERVAL = 8
    /** Unacknowledged data older than this ends the connection, so a dead path fails fast (milliseconds). */
    const val USER_TIMEOUT_MS = 15_000

    /**
     * Socket options of every link across the border: keepalive so middleboxes keep the flow and a
     * dead peer is found, a user timeout so a black-holed path fails in seconds, BBR where the kernel
     * has it (Xray leaves the system default when it does not). Linux only; ignored elsewhere.
     */
    fun sockopt(): JSONObject = JSONObject()
        .put("tcpKeepAliveIdle", KEEPALIVE_IDLE).put("tcpKeepAliveInterval", KEEPALIVE_INTERVAL)
        .put("tcpUserTimeout", USER_TIMEOUT_MS).put("tcpcongestion", "bbr")

    /** Small buffers for 1 GB servers and per-path traffic counters (read by the status check). */
    private fun JSONObject.tuned(spec: TunnelSpec): JSONObject {
        if (!spec.tuning) return this
        put("policy", JSONObject()
            .put("levels", JSONObject().put("0", JSONObject().put("bufferSize", BUFFER_KB).put("handshake", 4).put("connIdle", 300)))
            .put("system", JSONObject().put("statsInboundUplink", true).put("statsInboundDownlink", true)
                .put("statsOutboundUplink", true).put("statsOutboundDownlink", true)))
        put("stats", JSONObject())
        return this
    }

    // ------------------------------------------------------------------ server abroad (exit)

    /** Log, the outbounds and the routing of the exit; the inbounds come from the templates. */
    fun abroadBase(spec: TunnelSpec? = null): String = JSONObject()
        .put("log", JSONObject().put("loglevel", "warning"))
        .let { if (spec != null) it.tuned(spec) else it }
        .put("outbounds", JSONArray()
            .put(JSONObject().put("tag", "direct").put("protocol", "freedom")
                // Resolve through Xray's own DNS, whose cached answer the routing check above already used.
                // finalRules: since Xray 26.5 freedom blocks EVERY target of traffic that arrives over a VLESS
                // reverse link unless a rule allows it ("blocked target ... blackholing connection"), which left
                // the Reverse way linked but unable to carry a request. Allow the public internet, keep private
                // and reserved ranges blocked for every way.
                .put("settings", JSONObject().also { if (spec?.hardened != true) it.put("domainStrategy", "UseIP") }.put("finalRules", JSONArray()
                    .put(JSONObject().put("action", "block").put("ip", JSONArray(PRIVATE_NETS + RESERVED_NETS)))
                    .put(JSONObject().put("action", "allow"))))
                // Xray 26.11 moved freedom's domainStrategy into sockopt (the old place still works, with a warning).
                .also { if (spec?.hardened == true) it.put("streamSettings", JSONObject().put("sockopt", JSONObject().put("domainStrategy", "UseIP"))) })
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole")))
        // IPOnDemand resolves a name as soon as the first IP rule is checked, so a name pointing at 127.0.0.1,
        // a private network or the cloud metadata address is blocked too. (IPIfNonMatch never resolved here:
        // the catch-all network rule always matched first.) "localhost" is blocked by name as well.
        // The last rule names "direct" because the reverse link's outbound (a later file) would otherwise become the default.
        .put("routing", JSONObject().put("domainStrategy", "IPOnDemand").put("rules", JSONArray()
            .put(JSONObject().put("domain", JSONArray().put("full:localhost").put("domain:localhost")).put("outboundTag", "block"))
            .put(blockPrivate())
            .put(JSONObject().put("network", "tcp,udp").put("outboundTag", "direct"))))
        .text()

    /** File name of [abroadReverse] on the server abroad. */
    const val REVERSE_FILE = "40-rv.json"
    /** Tag of the traffic that arrives back over the reverse link on the server abroad. */
    const val REVERSE_IN = "rv-in"

    /**
     * The reverse link: the server abroad keeps connections open to the Iran server's phone port
     * (VLESS + REALITY, checked against the Iran server's public key), and the Iran server sends
     * traffic back through them. What arrives goes through the same routing as every other path,
     * so private networks stay blocked.
     */
    fun abroadReverse(spec: TunnelSpec, iranHost: String): String {
        require(spec.entryPublicKey.isNotEmpty()) { "Set up the Iran server first" }
        val outbound = JSONObject().put("tag", "rv-link").put("protocol", "vless")
            .put("settings", JSONObject().put("address", iranHost).put("port", spec.entryPort)
                .put("id", spec.reverseUuid).put("flow", "xtls-rprx-vision").put("encryption", "none")
                .put("reverse", JSONObject().put("tag", REVERSE_IN)))
            .put("streamSettings", JSONObject().put("network", "raw").put("security", "reality").put("realitySettings", JSONObject()
                .put("serverName", spec.entrySni).put("fingerprint", "chrome")
                .put("publicKey", spec.entryPublicKey).put("shortId", spec.entryShortId))
                .also { if (spec.tuning) it.put("sockopt", sockopt()) })
        return JSONObject().put("outbounds", JSONArray().put(outbound)).toString(2)
    }

    /** The exit's camouflage site in a template: a placeholder when the sites rotate, else the fixed site. */
    private fun exitSni(spec: TunnelSpec) = if (spec.rotatesSni) SNI else spec.exitSni

    // ------------------------------------------------------------------ hardened link (TunnelSpec.hardened)

    /**
     * Seconds between the hardened link's health probes of every path (30 s before). One failed probe
     * takes a path out of the balancer until a probe passes again, so a path that connects but stops
     * carrying data is dropped within about this long.
     */
    const val PROBE_INTERVAL_S = 10

    /** XHTTP padding (Xray's default range, written out so both sides agree on it). */
    const val XHTTP_PADDING = "100-1000"
    /**
     * XHTTP connection recycling: a link carries at most this many requests and lives at most this
     * many seconds before new requests open a fresh one, so no single TCP flow across the border
     * lives for hours (Xray's defaults are 600-900 requests and 1800-3000 s), and HTTP/2 PINGs keep
     * an idle link visibly alive every [XHTTP_KEEPALIVE_S] seconds.
     */
    const val XHTTP_MAX_REQUESTS = "300-600"
    const val XHTTP_MAX_SECS = "300-900"
    const val XHTTP_MAX_CONCURRENCY = "16-32"
    const val XHTTP_KEEPALIVE_S = 20

    private fun xhttpSettings(spec: TunnelSpec, client: Boolean): JSONObject {
        val x = JSONObject().put("path", spec.xhttpPath).put("mode", "auto")
        if (!spec.hardened) return x
        x.put("xPaddingBytes", XHTTP_PADDING)
        if (client) x.put("xmux", JSONObject().put("maxConcurrency", XHTTP_MAX_CONCURRENCY).put("hMaxRequestTimes", XHTTP_MAX_REQUESTS)
            .put("hMaxReusableSecs", XHTTP_MAX_SECS).put("hKeepAlivePeriod", XHTTP_KEEPALIVE_S))
        return x
    }

    /** One exit inbound for [t] (REALITY or XHTTP); the port and tag are filled in on the server. */
    fun abroadTemplate(spec: TunnelSpec, t: TunnelTransport): String {
        require(t in TunnelTransport.ROTATING)
        val client = JSONObject().put("id", spec.linkUuid)
        if (t == TunnelTransport.REALITY) client.put("flow", "xtls-rprx-vision")
        val stream = JSONObject().put("security", "reality")
            .put("realitySettings", reality(exitSni(spec), spec.exitShortId))
        if (t == TunnelTransport.XHTTP) stream.put("network", "xhttp").put("xhttpSettings", xhttpSettings(spec, client = false))
        else stream.put("network", "raw")
        if (spec.tuning) stream.put("sockopt", JSONObject().put("tcpKeepAliveIdle", KEEPALIVE_IDLE).put("tcpKeepAliveInterval", KEEPALIVE_INTERVAL)
            .put("tcpUserTimeout", USER_TIMEOUT_MS))
        val inbound = JSONObject().put("tag", TAG).put("port", PORT).put("protocol", "vless")
            .put("settings", JSONObject().put("clients", JSONArray().put(client)).put("decryption", "none"))
            .put("streamSettings", stream)
            .put("sniffing", JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")).put("routeOnly", true))
        return JSONObject().put("inbounds", JSONArray().put(inbound)).text()
    }

    /** The exit's Hysteria2 server (own service and certificate, separate from the Hysteria2 tool). */
    fun abroadHysteria(spec: TunnelSpec, dir: String): String = (listOf(
        "listen: :${spec.hyPort}",
        "tls:", "  cert: $dir/cert.pem", "  key: $dir/key.pem",
        "auth:", "  type: password", "  password: ${spec.hyAuth}",
        "obfs:", "  type: salamander", "  salamander:", "    password: ${spec.hyObfs}",
        "acl:", "  inline:"
    ) + PRIVATE_NETS.map { "    - reject($it)" } + "    - direct(all)").joinToString("\n", postfix = "\n")

    // ------------------------------------------------------------------ Iran server (entry)

    /**
     * The Iran server's own part: the phone's REALITY inbound, the health observatory and the
     * balancer that sends everything to the fastest working path abroad. Nothing ever leaves the
     * Iran server directly; see [iranDefaultBlock].
     */
    fun iranBase(spec: TunnelSpec): String {
        val clients = JSONArray().put(JSONObject().put("id", spec.entryUuid).put("flow", "xtls-rprx-vision"))
        // The server abroad signs in on the same port; Xray turns its connections into the outbound
        // "t-rv" for the balancer and refuses any other use of this id.
        if (TunnelTransport.REVERSE in spec.transports) clients.put(JSONObject().put("id", spec.reverseUuid).put("flow", "xtls-rprx-vision")
            .put("reverse", JSONObject().put("tag", TunnelTransport.REVERSE.tagPrefix)))
        val inbound = JSONObject().put("tag", "entry").put("port", spec.entryPort).put("protocol", "vless")
            .put("settings", JSONObject().put("clients", clients).put("decryption", "none"))
            .put("streamSettings", JSONObject().put("network", "raw").put("security", "reality")
                .put("realitySettings", reality(spec.entrySni, spec.entryShortId)))
            .put("sniffing", JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")).put("routeOnly", true))
        val inbounds = JSONArray().put(inbound)
        val rules = JSONArray().put(blockPrivate())
        // A loopback-only test port that can use nothing but the reverse link, so the status check
        // proves a request really crosses it (an open connection alone does not).
        if (TunnelTransport.REVERSE in spec.transports && spec.rvProbePort > 0) {
            inbounds.put(JSONObject().put("tag", REVERSE_PROBE_IN).put("listen", "127.0.0.1").put("port", spec.rvProbePort)
                .put("protocol", "socks").put("settings", JSONObject().put("auth", "noauth").put("udp", false)))
            rules.put(JSONObject().put("inboundTag", JSONArray().put(REVERSE_PROBE_IN)).put("outboundTag", TunnelTransport.REVERSE.tagPrefix))
        }
        // The watchdog's loopback door into the balancer: its request takes the same way a phone's does.
        val viaBalancer = JSONArray().put("entry")
        if (spec.watchdog && spec.watchPort > 0) {
            inbounds.put(JSONObject().put("tag", WATCH_IN).put("listen", "127.0.0.1").put("port", spec.watchPort)
                .put("protocol", "socks").put("settings", JSONObject().put("auth", "noauth").put("udp", false)))
            viaBalancer.put(WATCH_IN)
        }
        // Forwarded ports: whatever arrives crosses the tunnel to one fixed address abroad.
        spec.forwards.forEach { f ->
            inbounds.put(JSONObject().put("tag", f.tag).put("port", f.portText).put("protocol", "dokodemo-door")
                .put("settings", JSONObject().put("address", f.targetHost).put("port", f.targetPort)
                    .put("network", if (f.network == "both") "tcp,udp" else f.network)))
            viaBalancer.put(f.tag)
        }
        rules.put(JSONObject().put("inboundTag", viaBalancer).put("balancerTag", "abroad"))
        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .tuned(spec)
            .put("inbounds", inbounds)
            .put("observatory", JSONObject().put("subjectSelector", JSONArray().put("t-")).put("probeUrl", PROBE_URL)
                .put("probeInterval", if (spec.hardened) "${PROBE_INTERVAL_S}s" else "30s").put("enableConcurrency", true))
            .put("routing", JSONObject().put("domainStrategy", "AsIs")
                .put("balancers", JSONArray().put(JSONObject().put("tag", "abroad")
                    .put("selector", JSONArray(balancerSelector(spec)))
                    .put("strategy", JSONObject().put("type", "leastPing"))
                    .put("fallbackTag", if (spec.failoverActive) BP_TAG else fallbackTag(spec))))
                .put("rules", rules))
            .text()
    }

    /**
     * The paths the balancer picks from. A hardened link keeps Hysteria2 out of the race and makes it
     * the fallback instead: from Iranian data centres UDP flows are throttled or cut after a few packets
     * (2026 field reports, and 2-3 Mbps on the test pair while the TCP ways carried 30+), yet its
     * probes often answer fastest, so leastPing kept choosing it. It still takes over when every TCP
     * way fails its probe.
     */
    fun balancerSelector(spec: TunnelSpec): List<String> =
        if (spec.hysteriaIsFallback)
            TunnelTransport.entries.filter { it in spec.transports && it != TunnelTransport.HYSTERIA2 }.map { it.tagPrefix }
        else listOf("t-")


    /** Inbound tag of the watchdog's loopback port (see [TunnelSpec.watchPort]). */
    const val WATCH_IN = "watch"

    /** File name of [iranDefaultBlock]. Xray puts the outbounds of later files first, so this one sorts last. */
    const val IRAN_BLOCK_FILE = "90-default-block.json"

    /** A blackhole that becomes the Iran server's default outbound: traffic no rule claims is dropped, never sent from Iran. */
    fun iranDefaultBlock(): String = JSONObject()
        .put("outbounds", JSONArray().put(JSONObject().put("tag", "block").put("protocol", "blackhole"))).toString(2)

    /**
     * The tag the balancer uses before the first health probe finishes. A rotating way's tag names
     * its port; the rotate script moves it to each new period's port.
     */
    fun fallbackTag(spec: TunnelSpec, nowMs: Long = System.currentTimeMillis()): String = when (val t = spec.balancerFallback) {
        TunnelTransport.HYSTERIA2, TunnelTransport.REVERSE -> t.tagPrefix
        else -> pathTag(t, TunnelPorts.current(spec, t, nowMs).first())
    }

    // ------------------------------------------------------------------ BackPack failover (TunnelSpec.failoverActive)

    /**
     * Outbound tag of the BackPack standby link on the Iran server. It does not start with "t-", so the
     * observatory and the leastPing race leave it alone: it carries traffic only as the balancer's fallback,
     * when every way across fails its probe.
     */
    const val BP_TAG = "fo-bp"
    const val BP_EXIT_TAG = "bp-exit"
    /** On the server abroad: the REALITY exit BackPack forwards to (127.0.0.1:[TunnelSpec.bpExitPort]). */
    const val BP_EXIT_FILE = "40-bp-exit.json"
    /** On the Iran server: the outbound into the BackPack link. */
    const val BP_FAILOVER_FILE = "70-bp-failover.json"

    /**
     * The exit abroad for BackPack links: VLESS + REALITY (Vision) on loopback, so what crosses BackPack's
     * own link stays REALITY-encrypted end to end (BackPack's TCP/TCP Mux carry the bytes as they are).
     */
    fun abroadBpExit(spec: TunnelSpec): String {
        require(spec.bpExitPort > 0)
        val stream = JSONObject().put("network", "raw").put("security", "reality")
            .put("realitySettings", reality(spec.exitSni, spec.exitShortId))
        if (spec.tuning) stream.put("sockopt", JSONObject().put("tcpKeepAliveIdle", KEEPALIVE_IDLE).put("tcpKeepAliveInterval", KEEPALIVE_INTERVAL))
        val inbound = JSONObject().put("tag", BP_EXIT_TAG).put("listen", "127.0.0.1").put("port", spec.bpExitPort).put("protocol", "vless")
            .put("settings", JSONObject().put("clients", JSONArray().put(JSONObject().put("id", spec.linkUuid).put("flow", "xtls-rprx-vision")))
                .put("decryption", "none"))
            .put("streamSettings", stream)
            .put("sniffing", JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")).put("routeOnly", true))
        return JSONObject().put("inbounds", JSONArray().put(inbound)).toString(2)
    }

    /** The Iran server's outbound into the BackPack link: BackPack's Iran port reaches [abroadBpExit]. */
    fun iranBpFailover(spec: TunnelSpec): String {
        require(spec.failoverActive)
        val user = JSONObject().put("id", spec.linkUuid).put("encryption", "none").put("flow", "xtls-rprx-vision")
        val stream = JSONObject().put("network", "raw").put("security", "reality").put("realitySettings", JSONObject()
            .put("serverName", spec.exitSni).put("fingerprint", "chrome")
            .put("publicKey", spec.exitPublicKey).put("shortId", spec.exitShortId))
        // Flat outbound settings: Xray 26.12.x refuses settings.vnext (Xray-core #7505); 26.11.x reads both.
        val outbound = JSONObject().put("tag", BP_TAG).put("protocol", "vless")
            .put("settings", flatUser(JSONObject().put("address", "127.0.0.1").put("port", spec.bpFailoverPort), user))
            .put("streamSettings", stream)
        return JSONObject().put("outbounds", JSONArray().put(outbound)).toString(2)
    }

    /**
     * The phone's profile for a BackPack link that carries the tunnel's exit: REALITY straight to the exit
     * abroad, entered on the Iran server's [port] (BackPack's forwarded port), so it works while the
     * Maximus ways are blocked. Shares the tunnel's exit keys.
     */
    fun backPackLink(spec: TunnelSpec, iran: ManagedServer, port: Int, role: BackPackRole): String {
        require(port in 1..65535 && spec.exitPublicKey.isNotEmpty())
        val host = iran.host.let { if (it.contains(':') && !it.startsWith("[")) "[$it]" else it }
        val q = listOf(
            "type=tcp", "encryption=none", "security=reality", "flow=xtls-rprx-vision",
            "sni=${enc(spec.exitSni)}", "fp=chrome", "pbk=${enc(spec.exitPublicKey)}", "sid=${spec.exitShortId}"
        ).joinToString("&")
        return "vless://${spec.linkUuid}@$host:$port?$q#${enc(backPackName(iran, role))}"
    }

    fun backPackName(iran: ManagedServer, role: BackPackRole) =
        "BackPack ${if (role == BackPackRole.MAIN) "main" else "backup"} · ${iran.displayName}"

    fun backPackProfile(spec: TunnelSpec, iran: ManagedServer, port: Int, role: BackPackRole): VlessProfile =
        when (val r = VlessParser.parse(backPackLink(spec, iran, port, role))) {
            is AppResult.Success -> r.data.copy(name = backPackName(iran, role))
            is AppResult.Error -> error(r.userFriendlyMessage)
        }

    /** Tag (and file name stem) of a rotating way on one port, e.g. "t-reality-31234". */
    fun pathTag(t: TunnelTransport, port: Int) = "${t.tagPrefix}-$port"

    /** File name of [api] on both servers. */
    const val API_FILE = "05-api.json"

    /** Xray's API on loopback only: rotations add and remove ports through it instead of restarting. */
    fun api(spec: TunnelSpec): String = JSONObject().put("api", JSONObject().put("tag", "api")
        .put("listen", "127.0.0.1:${spec.apiPort}").put("services", JSONArray().put("HandlerService")
            .also { if (spec.tuning) it.put("StatsService") }
            // The hardened link's status reads which path the balancer picks (xray api bi).
            .also { if (spec.hardened) it.put("RoutingService") })).toString(2)

    /** One Iran-server outbound to the exit over [t]; port and tag are filled in on the server. */
    fun iranTemplate(spec: TunnelSpec, abroadHost: String, t: TunnelTransport): String {
        require(t in TunnelTransport.ROTATING)
        val user = JSONObject().put("id", spec.linkUuid).put("encryption", "none")
        if (t == TunnelTransport.REALITY) user.put("flow", "xtls-rprx-vision")
        val stream = JSONObject().put("security", "reality").put("realitySettings", JSONObject()
            .put("serverName", exitSni(spec)).put("fingerprint", "chrome")
            .put("publicKey", spec.exitPublicKey).put("shortId", spec.exitShortId))
        // XHTTP pools and reuses its HTTP/2 connections (xmux); the hardened link recycles them sooner.
        if (t == TunnelTransport.XHTTP) stream.put("network", "xhttp").put("xhttpSettings", xhttpSettings(spec, client = true))
        else stream.put("network", "raw")
        if (spec.tuning) stream.put("sockopt", sockopt())
        val outbound = JSONObject().put("tag", TAG).put("protocol", "vless")
            .put("settings", flatUser(JSONObject().put("address", abroadHost).put("port", PORT), user))
            .put("streamSettings", stream)
        // Xray 26.9 to 26.11 read the outbound's top-level "mux" (checked in infra/conf/xray.go of v26.11.9;
        // update this together with the pinned Xray).
        if (t == TunnelTransport.MUX) outbound.put("mux", JSONObject().put("enabled", true).put("concurrency", MUX_CONCURRENCY)
            .put("xudpConcurrency", MUX_XUDP).put("xudpProxyUDP443", "reject"))
        return JSONObject().put("outbounds", JSONArray().put(outbound)).text()
    }

    /** The Iran server's outbound into its local Hysteria2 client. */
    fun iranHysteriaOutbound(spec: TunnelSpec): String = JSONObject().put("outbounds", JSONArray().put(JSONObject()
        .put("tag", TunnelTransport.HYSTERIA2.tagPrefix).put("protocol", "socks")
        .put("settings", JSONObject().put("address", "127.0.0.1").put("port", spec.hyLocalPort))))
        .toString(2)

    /**
     * Xray 26.12.x (server-tools-v7) only takes the flat outbound form: address, port and the user's fields directly
     * in `settings` (Xray-core #7505 removed `settings.vnext` / `settings.servers`). Xray 26.11.x reads it too.
     */
    private fun flatUser(server: JSONObject, user: JSONObject): JSONObject {
        for (key in user.keys()) server.put(key, user.get(key))
        return server
    }

    /** The Iran server's Hysteria2 client; it verifies the exit against that exit's own certificate. */
    fun iranHysteriaClient(spec: TunnelSpec, abroadHost: String, dir: String): String {
        val authority = if (abroadHost.contains(':')) "[$abroadHost]" else abroadHost
        return """
            server: ${spec.spoof?.let { "127.0.0.1:${it.localPort}" } ?: "$authority:${spec.hyPort}"}
            auth: ${spec.hyAuth}
            obfs:
              type: salamander
              salamander:
                password: ${spec.hyObfs}
            tls:
              sni: $abroadHost
              ca: $dir/abroad-cert.pem
            socks5:
              listen: 127.0.0.1:${spec.hyLocalPort}
        """.trimIndent()
    }

    // ------------------------------------------------------------------ phone

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun name(iran: ManagedServer, abroad: ManagedServer) = "Maximus Tunnel · ${iran.displayName} → ${abroad.displayName}"

    /** The phone's link to the Iran server (VLESS + REALITY + Vision). */
    fun entryLink(spec: TunnelSpec, iran: ManagedServer, abroad: ManagedServer): String {
        val host = iran.host.let { if (it.contains(':') && !it.startsWith("[")) "[$it]" else it }
        val q = listOf(
            "type=tcp", "encryption=none", "security=reality", "flow=xtls-rprx-vision",
            "sni=${enc(spec.entrySni)}", "fp=chrome", "pbk=${enc(spec.entryPublicKey)}", "sid=${spec.entryShortId}"
        ).joinToString("&")
        return "vless://${spec.entryUuid}@$host:${spec.entryPort}?$q#${enc(name(iran, abroad))}"
    }

    fun entryProfile(spec: TunnelSpec, iran: ManagedServer, abroad: ManagedServer): VlessProfile =
        when (val r = VlessParser.parse(entryLink(spec, iran, abroad))) {
            is AppResult.Success -> r.data.copy(name = name(iran, abroad))
            is AppResult.Error -> error(r.userFriendlyMessage)
        }
}
