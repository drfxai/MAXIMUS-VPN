package com.example.vpn.sidecar

import com.example.data.model.*
import com.example.vpn.engine.ProfileExtras
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Direct anti-DPI access. Never claims a foreign exit or silently enables a VPN fallback. */
object ServerlessSidecar : SidecarEngine {
    const val ID = "serverless"
    const val CONFIG_REVISION = "9b62ddf9e8bc83432d4b0bcf8be4c963bc8cb300"
    override val id = ID
    override val binary = ID
    val resolvers = listOf("auto", "cloudflare", "google")
    /**
     * "ttl" (patterniha/Xray-core v26.12.1 `ttl` dialMode) is the "oob" profile with every `oob.0,0` dialMode replaced by
     * [com.example.vpn.engine.PatternihaFields.TTL_DIAL_MODE]: a manual pick only, not in the automatic order
     * ([com.example.vpn.connections.ConnectionEngineRunner.serverlessOrder]) until a device test shows where it helps.
     *
     * "decoy" (v26.12.14 `Decoy222` dialMode, rootless SNI spoofing with a TTL measured per server) is the "oob" profile
     * with one more step in front of its OOB path ([decoyPreset]): a direct try, then the decoy ClientHello, then OOB as
     * before. Also a manual pick only.
     */
    val variants = listOf("auto", "fragA", "fragB", "oob", "ttl", "decoy")

    /** Extras key: the decoy SNI of the "decoy" variant (one of [com.example.vpn.engine.PatternihaFields.DECOY_SNIS]). */
    const val KEY_DECOY_SNI = "decoySni"
    const val DECOY_TAG = "tcp-decoy"

    /** The pinned upstream profile a variant is built from ("ttl" and "decoy" are derived from "oob"). */
    fun assetFor(variant: String): String = "serverless/Serverless-${if (variant == "ttl" || variant == "decoy") "oob" else variant}.jsonc"

    /** The saved decoy SNI when it is one the app offers, else the default. */
    fun decoySni(saved: String?): String = saved?.trim()?.lowercase()
        ?.takeIf { it in com.example.vpn.engine.PatternihaFields.DECOY_SNIS } ?: com.example.vpn.engine.PatternihaFields.DEFAULT_DECOY_SNI
    override fun handles(profile: VlessProfile) = ProfileExtras.read(profile).optString("engine") == ID
    override fun problem(profile: VlessProfile): String? = when {
        ProfileExtras.read(profile).optString("variant", "auto") !in variants -> "Unsupported serverless profile"
        ProfileExtras.read(profile).optString("family", "auto") !in AetherSidecar.families -> "Unsupported IP family"
        ProfileExtras.read(profile).optString("resolver", "auto") !in resolvers -> "Unsupported encrypted DNS resolver"
        ProfileExtras.read(profile).optString(KEY_DECOY_SNI).let { it.isNotEmpty() && it !in com.example.vpn.engine.PatternihaFields.DECOY_SNIS } -> "Unsupported decoy SNI"
        else -> AetherSettings.read(ProfileExtras.read(profile)).problem()
    }
    fun profile(variant: String = "auto", family: String = "auto", vpnFallback: Boolean = false, resolver: String = "auto", advanced: AetherSettings = AetherSettings(),
                decoySni: String = com.example.vpn.engine.PatternihaFields.DEFAULT_DECOY_SNI) : VlessProfile {
        require(variant in variants && family in AetherSidecar.families && resolver in resolvers && advanced.problem() == null)
        require(decoySni in com.example.vpn.engine.PatternihaFields.DECOY_SNIS)
        val extras = advanced.write(JSONObject()).put("engine", ID)
            .put("variant", variant).put("family", family).put("vpnFallback", vpnFallback).put("resolver", resolver)
        if (variant == "decoy") extras.put(KEY_DECOY_SNI, decoySni)
        return VlessProfile(id = "maximus-serverless", name = advanced.alias.ifBlank { "Direct Serverless" }, address = ID, port = 0, uuid = "",
            protocolType = ProtocolType.MIXED, extraSettings = extras.toString())
    }
    /** Adapt the upstream profiles to an authenticated Android sidecar with end-to-end TLS. */
    fun config(source: String, port: Int, user: String, password: String, family: String, resolver: String = "auto", advanced: AetherSettings = AetherSettings(),
        exitOutbound: JSONObject? = null, ttl: Boolean = false, decoySni: String? = null): JSONObject {
        require(port in 1..65535 && user.isNotBlank() && password.isNotBlank())
        require(family in AetherSidecar.families && resolver in resolvers)
        val root = JSONObject(source)
        if (ttl) ttlPreset(root)
        root.remove("__Credits__"); root.remove("remarks"); root.remove("version")
        val inbound = root.getJSONArray("inbounds").getJSONObject(0)
        inbound.put("listen", "127.0.0.1").put("port", port)
        // The outer tunnel restores names before SOCKS. Sniff here for routing without
        // replacing the destination explicitly requested by the authenticated client.
        inbound.getJSONObject("sniffing").put("routeOnly", true)
            .put("destOverride", JSONArray(listOf("tls", "http", "quic")))
        inbound.getJSONObject("settings").put("auth", "password")
            .put("accounts", JSONArray().put(JSONObject().put("user", user).put("pass", password)))
        val routing = root.getJSONObject("routing")
        val sourceOutbounds = root.getJSONArray("outbounds")
        val out = JSONArray()
        val removedTags = mutableSetOf("tls-repack-dns")
        val fallbackTags = mutableMapOf<String, String>()
        for (i in 0 until sourceOutbounds.length()) {
            val outbound = sourceOutbounds.getJSONObject(i)
            val tag = outbound.getString("tag")
            // The desktop profile can redirect selected destinations to shared edges.
            // Android uses the original destination and authenticates it end to end.
            if (tag == "tls-repack-dns" || outbound.optJSONObject("settings")?.has("redirect") == true) {
                removedTags.add(tag)
                continue
            }
            val fallbackTag = outbound.optJSONObject("streamSettings")?.optJSONObject("sockopt")
                ?.optJSONObject("fallback")?.optString("noResponseFallbackDialerProxy").orEmpty()
            if (fallbackTag.isNotEmpty()) fallbackTags[tag] = fallbackTag
            out.put(outbound)
        }
        root.put("outbounds", out)
        val maskedTcpTag = fallbackTags.values.single()

        val dns = root.getJSONObject("dns")
        dns.remove("skipHostsWhenFakeEnable")
        val upstream = JSONObject().put("tag", "no-filter-dns")
            .put("address", "https+one://cloudflare-dns.com/dns-query")
        // Pin bootstrap IPs to avoid needing another resolver to reach either DoH service.
        fun bootstrap(v4: List<String>, v6: List<String>) = JSONArray(when (family) {
            "ipv4" -> v4
            "ipv6" -> v6
            else -> v4 + v6
        })
        dns.put("hosts", JSONObject()
            .put("cloudflare-dns.com", bootstrap(com.example.vpn.BundledResolvers.known("1.1.1.1", "1.0.0.1"),
                listOf("2606:4700:4700::1111", "2606:4700:4700::1001")))
            .put("dns.google", bootstrap(com.example.vpn.BundledResolvers.known("8.8.8.8", "8.8.4.4"),
                listOf("2001:4860:4860::8888", "2001:4860:4860::8844"))))
        upstream.put("timeoutMs", 4_000)
        dns.put("servers", JSONArray().put(upstream).put(JSONObject().put("tag", "no-filter-dns-ip")
            .put("address", "https+one://dns.google/dns-query").put("finalQuery", true).put("timeoutMs", 4_000)))
        if (resolver == "google") {
            val servers = dns.getJSONArray("servers")
            val cloudflare = servers.getJSONObject(0).put("finalQuery", true)
            val google = servers.getJSONObject(1)
            google.remove("finalQuery")
            dns.put("servers", JSONArray().put(google).put(cloudflare))
        }
        dns.put("queryStrategy", when(family) { "ipv4" -> "UseIPv4"; "ipv6" -> "UseIPv6"; else -> "UseIP" })
        val rules = routing.getJSONArray("rules")
        val kept = JSONArray()
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            val tags = r.optJSONArray("inboundTag")
            if (tags?.optString(0) == "domestic-dns") continue
            if (tags?.optString(0) == "no-filter-dns") {
                tags.put("no-filter-dns-ip")
                r.put("outboundTag", maskedTcpTag)
            }
            val tag = r.getString("outboundTag")
            if (tag in removedTags) continue
            // v65 blocks DNS-over-TLS so desktop apps fall back to the profile's repacked DNS. Android keeps
            // its own authenticated DoH here instead, and a blocked port 853 would break Private DNS (strict).
            if (tag == "block" && r.optString("port") == "853" && !r.has("domain") && !r.has("ip")) continue
            // Use the masked path immediately for port-only matches and for selected exits.
            fallbackTags[tag]?.let { fallback ->
                if (r.optJSONArray("protocol") == null || exitOutbound != null) r.put("outboundTag", fallback)
            }
            for (key in listOf("domain", "ip")) r.optJSONArray(key)?.let { entries ->
                val clean = JSONArray()
                for (j in 0 until entries.length()) if (!entries.getString(j).startsWith("geo")) clean.put(entries.getString(j))
                r.put(key, clean)
            }
            if (listOf("domain", "ip").any { r.has(it) && r.getJSONArray(it).length() == 0 }) continue
            kept.put(r)
        }
        routing.put("rules", kept)
        for (i in 0 until out.length()) out.getJSONObject(i).optJSONObject("streamSettings")?.let { stream ->
            // Move a byte into fragB's empty TLS record while preserving the next split offset.
            stream.optJSONObject("finalmask")?.optJSONArray("tcp")?.let { masks ->
                for (j in 0 until masks.length()) {
                    val mask = masks.getJSONObject(j)
                    val config = mask.optJSONObject("settings")
                    val lengths = config?.optJSONArray("lengths")
                    if (mask.optString("type") == "fragment" && config?.optString("packets") == "tlshello" &&
                        lengths?.optString(0) == "0") {
                        val nextLength = lengths.optInt(1)
                        if (nextLength > 1) lengths.put(0, "1").put(1, (nextLength - 1).toString())
                    }
                }
            }
            stream.optJSONObject("sockopt")?.let { sock ->
                if (family != "auto") { sock.remove("happyEyeballs"); sock.put("domainStrategy", if (family == "ipv4") "ForceIPv4" else "ForceIPv6") }
            }
        }
        if (exitOutbound != null) {
            val exitTag = "serverless-exit"
            exitOutbound.put("tag", exitTag)
            for (i in 0 until out.length()) {
                val outbound = out.getJSONObject(i)
                if (outbound.optString("protocol") !in setOf("freedom", "direct")) continue
                val stream = outbound.optJSONObject("streamSettings") ?: JSONObject().also { outbound.put("streamSettings", it) }
                val sock = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
                sock.remove("fallback")
                sock.put("dialerProxy", exitTag)
            }
            out.put(exitOutbound)
        } else if (advanced.exitFinalMask.isNotBlank() || advanced.exitDialMode.isNotBlank()) {
            for (i in 0 until out.length()) {
                val outbound = out.getJSONObject(i)
                if (outbound.optString("protocol") !in setOf("freedom", "direct")) continue
                val stream = outbound.optJSONObject("streamSettings") ?: JSONObject().also { outbound.put("streamSettings", it) }
                if (advanced.exitFinalMask.isNotBlank()) stream.put("finalmask", JSONObject(advanced.exitFinalMask))
                if (advanced.exitDialMode.isNotBlank()) {
                    val sock = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
                    sock.put("dialMode", advanced.exitDialMode)
                }
            }
        }
        // The decoy step goes in front of the OOB path only without a saved-server exit: with an exit every direct
        // outbound dials through it and has no fallback, so a decoy that failed would have nothing to fall back to.
        if (decoySni != null && exitOutbound == null) decoyPreset(root, decoySni)
        return ForkConfigFormat.config(root)
    }

    /**
     * The "decoy" variant, on the Android form of the "oob" profile (redirect outbounds already removed), in place:
     * adds [DECOY_TAG], a direct outbound whose dialMode sends a decoy ClientHello with [sni] first
     * ([com.example.vpn.engine.PatternihaFields.decoyDialMode]), and puts it between each direct try and its OOB
     * fallback: try direct → (no answer) decoy → (failed dial or no answer) OOB, so a network where the decoy does not
     * work keeps the OOB behaviour, one wait later. Routes and the DNS rule that went straight to OOB go to the decoy
     * step too. The decoy keeps the merge mask but not OOB's fragment mask (the fork refuses a decoy under a mask that
     * splits the ClientHello). Returns [root].
     */
    fun decoyPreset(root: JSONObject, sni: String): JSONObject {
        val dialMode = com.example.vpn.engine.PatternihaFields.decoyDialMode(sni)
        val out = root.getJSONArray("outbounds")
        var oobTag: String? = null
        var oob: JSONObject? = null
        for (i in 0 until out.length()) {
            val o = out.getJSONObject(i)
            val fallback = o.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.optJSONObject("fallback") ?: continue
            val target = fallback.optString("noResponseFallbackDialerProxy")
            if (target.isEmpty() || target == DECOY_TAG) continue
            oobTag = target
            fallback.put("noResponseFallbackDialerProxy", DECOY_TAG)
        }
        val masked = oobTag ?: return root
        for (i in 0 until out.length()) if (out.getJSONObject(i).optString("tag") == masked) oob = out.getJSONObject(i)
        val decoy = JSONObject((oob ?: return root).toString()).put("tag", DECOY_TAG)
        val stream = decoy.getJSONObject("streamSettings")
        stream.optJSONObject("finalmask")?.optJSONArray("tcp")?.let { masks ->
            val kept = JSONArray()
            for (j in 0 until masks.length()) if (masks.getJSONObject(j).optString("type") != "fragment") kept.put(masks.getJSONObject(j))
            stream.getJSONObject("finalmask").put("tcp", kept)
        }
        val sock = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
        sock.put("dialMode", dialMode)
        sock.put("fallback", JSONObject().put("failedDialFallbackDialerProxy", masked).put("noResponseFallbackDialerProxy", masked)
            .put("maxBufferSize", 16_384).put("waitMs", DECOY_WAIT_MS).put("passPrimaryConnAddress", true))
        out.put(decoy)
        root.optJSONObject("routing")?.optJSONArray("rules")?.let { rules ->
            for (i in 0 until rules.length()) {
                val r = rules.getJSONObject(i)
                if (r.optString("outboundTag") == masked) r.put("outboundTag", DECOY_TAG)
            }
        }
        return root
    }

    /** How long the decoy step waits for an answer before OOB (the per-server TTL probe adds about one round trip). */
    const val DECOY_WAIT_MS = 2_500

    /**
     * Rewrites every `sockopt.dialMode` of the source profile's outbounds to the TTL preset, in
     * place. The fragmentation masks stay: the first fragment is the write that leaves with TTL 1. Returns [root].
     */
    fun ttlPreset(root: JSONObject): JSONObject {
        root.optJSONArray("outbounds")?.let { out ->
            for (i in 0 until out.length()) {
                val sock = out.optJSONObject(i)?.optJSONObject("streamSettings")?.optJSONObject("sockopt") ?: continue
                if (sock.has("dialMode")) sock.put("dialMode", com.example.vpn.engine.PatternihaFields.TTL_DIAL_MODE)
            }
        }
        return root
    }
    /** Extras key: sites the direct path cannot reach go through Lantern (Build 181, an explicit labelled pick only). */
    const val KEY_LANTERN_FALLBACK = "lanternFallback"
    const val LANTERN_TAG = "lantern-fallback"
    private const val CONFIG_FILE = "serverless.json"

    /**
     * Build 181 (3.4): patterniha Xray's sockopt.fallback (commit 62b18f6, in the pinned v26.11.24) re-dials the ORIGINAL
     * target through Lantern's SOCKS port when the direct dial fails, the site sends nothing back ([NO_RESPONSE_WAIT_MS]),
     * or the name resolves to no address. The profile's own first fallback (direct, then the masked TLS path) stays; the
     * masked path, and every TCP path without a fallback, fall back to Lantern. UDP, DNS and block are left alone. Pure
     * apart from changing [root] in place.
     */
    const val NO_RESPONSE_WAIT_MS = 2_500

    /**
     * Build 183 (Build 182 device test): Serverless + Lantern's HTTPS check timed out on both hosts, because a blocked site
     * waited 2 s (the masked try) plus 4 s (no answer) before Lantern was dialed, and the check gave up first. With
     * Lantern behind it, the masked try waits at most this long.
     */
    const val LANTERN_TRY_WAIT_MS = 1_500

    fun withLanternFallback(root: JSONObject, port: Int, user: String, pass: String): JSONObject {
        require(port in 1..65535 && user.isNotBlank() && pass.isNotBlank())
        val outbounds = root.getJSONArray("outbounds")
        for (i in 0 until outbounds.length()) {
            val o = outbounds.getJSONObject(i)
            if (o.optString("protocol") !in setOf("freedom", "direct") || !o.optString("tag").startsWith("tcp-")) continue
            val stream = o.optJSONObject("streamSettings") ?: JSONObject().also { o.put("streamSettings", it) }
            val sock = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
            if (sock.has("dialerProxy")) continue // a saved-server exit already carries this path
            val fallback = sock.optJSONObject("fallback")
            if (fallback != null) {
                // The decoy step's failed dial keeps going to OOB first ([decoyPreset]); OOB's own goes to Lantern.
                if (!fallback.has("failedDialFallbackDialerProxy")) fallback.put("failedDialFallbackDialerProxy", LANTERN_TAG)
                fallback.put("noIPFallbackDialerProxy", LANTERN_TAG)
                if (fallback.optInt("waitMs", 0) > LANTERN_TRY_WAIT_MS) fallback.put("waitMs", LANTERN_TRY_WAIT_MS)
            } else {
                sock.put("fallback", JSONObject().put("failedDialFallbackDialerProxy", LANTERN_TAG)
                    .put("noResponseFallbackDialerProxy", LANTERN_TAG).put("noIPFallbackDialerProxy", LANTERN_TAG)
                    .put("maxBufferSize", 16_384).put("waitMs", NO_RESPONSE_WAIT_MS))
            }
        }
        outbounds.put(JSONObject().put("tag", LANTERN_TAG).put("protocol", "socks").put("settings", JSONObject()
            .put("address", "127.0.0.1").put("port", port).put("user", user).put("pass", pass)))
        return root
    }

    /** "socks5://user:pass@127.0.0.1:port" (LanternRelayHop.upstream) as (port, user, pass). Pure. */
    internal fun parseUpstream(upstream: String): Triple<Int, String, String>? {
        val m = Regex("^socks5://([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)@127\\.0\\.0\\.1:(\\d{1,5})$").matchEntire(upstream) ?: return null
        val port = m.groupValues[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return Triple(port, m.groupValues[1], m.groupValues[2])
    }

    override fun startPrepared(profile: VlessProfile, settings: AppSettings, launch: SidecarLaunch, context: SidecarContext): RunningEngine? {
        val extras = ProfileExtras.read(profile)
        if (!extras.optBoolean(KEY_LANTERN_FALLBACK) || AetherSettings.read(extras).exitNode.isNotBlank()) return startInApp(launch, context)
        // Build 183: one Lantern hop for every carrier of this connect (Build 182 started a new one per carrier, 13 s each,
        // so the second carrier ran out of the 45 s budget).
        val lantern = try {
            SharedLanternHop.acquire { LanternRelayHop.start(settings, context, checkCloudflare = false) }
        } catch (e: Exception) {
            // Direct still works for what it reaches; say so instead of failing the whole pick.
            runCatching { com.example.xray.XrayLogManager.w("VPN",
                "Serverless + Lantern: Lantern did not start (${e.message?.take(120)}); sites that do not answer directly will fail.") }
            com.example.vpn.diagnostics.EngineStages.record(ID, "lantern-fallback", "Lantern did not start; direct only", error = true)
            return startInApp(launch, context)
        }
        try {
            val (port, user, pass) = parseUpstream(lantern.upstream) ?: error("Lantern upstream is malformed")
            val file = File(context.workDir, CONFIG_FILE)
            val root = withLanternFallback(JSONObject(file.readText()), port, user, pass)
            file.writeText(root.toString())
            file.setReadable(false, false); file.setReadable(true, true); file.setWritable(false, false); file.setWritable(true, true)
            com.example.vpn.diagnostics.EngineStages.record(ID, "lantern-fallback",
                "sites that fail or send nothing within ${NO_RESPONSE_WAIT_MS / 1000}s go through Lantern")
            val child = SidecarProcess.start(ID, launch, context.workDir, context.socksPort)
            return object : RunningEngine {
                override val isAlive get() = child.isAlive && lantern.running.isAlive
                override val startupFailure get() = child.startupFailure
                override fun awaitReady(timeoutMs: Long) = child.awaitReadyWhile(timeoutMs) { lantern.running.isAlive }
                override fun stop() { try { child.stop() } finally { SharedLanternHop.release(lantern) } }
            }
        } catch (e: Throwable) {
            SharedLanternHop.release(lantern)
            throw e
        }
    }

    override fun prepare(profile: VlessProfile, settings: AppSettings, context: SidecarContext): SidecarLaunch {
        require(context.upstreamSocks == null) { "Direct mode cannot silently skip a requested hop" }
        problem(profile)?.let { error(it) }
        val e = ProfileExtras.read(profile)
        val advanced = AetherSettings.read(e)
        val exit = BuiltinExitNode.selected(advanced, settings)
        val variant = e.optString("variant", "auto").let { if (it == "auto") "fragA" else it }
        val source = Sidecars.openAsset?.invoke(assetFor(variant))?.bufferedReader()?.use { it.readText() }
            ?: error("Pinned serverless configuration is missing")
        val file = File(context.workDir, CONFIG_FILE).apply {
            parentFile?.mkdirs(); writeText(config(source, context.socksPort, context.socksUser, context.socksPass, e.optString("family", "auto"), e.optString("resolver", "auto"), advanced, exit, ttl = variant == "ttl",
                decoySni = if (variant == "decoy") decoySni(e.optString(KEY_DECOY_SNI)) else null).toString())
            setReadable(false, false); setReadable(true, true); setWritable(false, false); setWritable(true, true)
        }
        return SidecarLaunch(listOf(context.executable.absolutePath, "run", "-c", file.absolutePath),
            readyTimeoutMs = 15_000, logOutput = false)
    }
}

/**
 * Build 183: the Lantern hop Serverless + Lantern's carriers share within one connect. A carrier that stops leaves the hop
 * running for [LINGER_MS] so the next carrier reuses it; with no user left after that, it stops.
 */
internal object SharedLanternHop {
    const val LINGER_MS = 20_000L
    private var hop: BuiltinExitNode.Started? = null
    private var users = 0
    private var generation = 0

    @Synchronized fun acquire(start: () -> BuiltinExitNode.Started): BuiltinExitNode.Started {
        hop?.let { if (it.running.isAlive) { users++; generation++; return it } else it.running.stop() }
        hop = null; users = 0
        return start().also { hop = it; users = 1; generation++ }
    }

    @Synchronized fun release(started: BuiltinExitNode.Started, lingerMs: Long = LINGER_MS) {
        if (started !== hop) { started.running.stop(); return }
        users = maxOf(0, users - 1)
        if (users > 0) return
        val seen = generation
        val stopNow = lingerMs <= 0
        if (stopNow) { started.running.stop(); hop = null; return }
        Thread({
            try { Thread.sleep(lingerMs) } catch (_: InterruptedException) {}
            synchronized(this) {
                if (hop === started && users == 0 && generation == seen) { started.running.stop(); hop = null }
            }
        }, "lantern-hop-linger").apply { isDaemon = true }.start()
    }

    /** Stops the shared hop now (tests, and the end of a connect). */
    @Synchronized fun stopAll() { hop?.running?.stop(); hop = null; users = 0; generation++ }
}
