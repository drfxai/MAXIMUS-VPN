package com.example.vpn.antisanction

import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import org.json.JSONArray
import org.json.JSONObject

/**
 * What "رفع تحریم سریع" adds to the Xray config the app already builds for a server (XrayConfigBuilder.buildJson), so
 * DNS, FakeDNS, IPv6, socket protection, Iran mode and every other rule of a normal session still apply:
 *
 *  - **Carrier** (the MASQUE HTTP/2 or Psiphon-over-Lantern entry): the FreeSocks VLESS outbound dials through it with
 *    Xray's `sockopt.dialerProxy`, the same thing as v2rayNG's "previous proxy". With no carrier it dials directly.
 *  - **AI routing**: the AI services ([AiServices]) go to the exit; with [Overlay.aiBlocked] they go to the blackhole
 *    instead (the AI kill switch: never direct, never WARP).
 *  - **Other traffic**: with [Overlay.restDirect] everything else leaves through the phone's own network as if no VPN
 *    were on, so the free 50 GB is spent on AI only; otherwise it keeps the session's own routing (Global / Iran mode).
 *  - **Verify port**: a loopback SOCKS5 inbound with a per-connection login, routed to the exit, through which the app
 *    runs its traffic check and the ChatGPT / Claude trace (the app itself is outside its VPN in this mode).
 *
 * The overlay rides in the profile's extras under [KEY]; [apply] is pure, so the generated config is unit-tested.
 */
object AntiSanctionXray {
    const val KEY = "antiSanction"
    const val CARRIER_TAG = "asc-carrier"
    const val VERIFY_TAG = "asc-verify"
    const val PROXY_TAG = "proxy"
    const val DIRECT_TAG = "direct"
    const val BLOCK_TAG = "block"
    /** Marker on the AI rule; XrayEngine turns sniffing on for configs that carry it. */
    const val AI_RULE_TAG = "asc-ai"

    data class Socks(val port: Int, val user: String? = null, val pass: String? = null) {
        init { require(port in 1..65535) { "invalid loopback port" } }
    }

    data class Overlay(
        /** The local SOCKS5 port of the entry hop the exit dials through; null dials the exit directly. */
        val carrier: Socks? = null,
        /** Loopback inbound for the app's own checks; null in probe configs (libXray pingBatch). */
        val verify: Socks? = null,
        /** Add the AI rules and the other-traffic rule (a session); false for a probe config. */
        val session: Boolean = false,
        val restDirect: Boolean = true,
        /** AI kill switch: AI names go to the blackhole. */
        val aiBlocked: Boolean = false
    )

    fun write(o: Overlay): JSONObject = JSONObject().apply {
        o.carrier?.let { put("carrier", socksJson(it)) }
        o.verify?.let { put("verify", socksJson(it)) }
        put("session", o.session)
        put("restDirect", o.restDirect)
        put("aiBlocked", o.aiBlocked)
    }

    fun read(o: JSONObject?): Overlay? = o?.let {
        Overlay(
            carrier = it.optJSONObject("carrier")?.let(::socksOf),
            verify = it.optJSONObject("verify")?.let(::socksOf),
            session = it.optBoolean("session", false),
            restDirect = it.optBoolean("restDirect", true),
            aiBlocked = it.optBoolean("aiBlocked", false)
        )
    }

    private fun socksJson(s: Socks) = JSONObject().put("port", s.port).apply {
        if (s.user != null && s.pass != null) put("user", s.user).put("pass", s.pass)
    }

    private fun socksOf(j: JSONObject): Socks? = runCatching {
        Socks(j.getInt("port"), j.optString("user").takeIf { it.isNotEmpty() }, j.optString("pass").takeIf { it.isNotEmpty() })
    }.getOrNull()

    fun with(profile: VlessProfile, overlay: Overlay): VlessProfile = ProfileExtras.with(profile, KEY, write(overlay))

    fun overlayOf(profile: VlessProfile): Overlay? = read(ProfileExtras.read(profile).optJSONObject(KEY))

    /** Applies [o] to a config built for the exit profile (its proxy outbound is tagged [PROXY_TAG]). */
    fun apply(root: JSONObject, o: Overlay) {
        val outbounds = root.optJSONArray("outbounds") ?: JSONArray().also { root.put("outbounds", it) }
        val proxy = list(outbounds).firstOrNull { it.optString("tag") == PROXY_TAG }
            ?: error("The exit outbound is missing")
        o.carrier?.let { addCarrier(outbounds, proxy, it) }
        if (!o.session) return
        ensureOutbound(outbounds, DIRECT_TAG) {
            JSONObject().put("tag", DIRECT_TAG).put("protocol", "freedom")
                .put("settings", JSONObject().put("domainStrategy", "UseIP"))
        }
        ensureOutbound(outbounds, BLOCK_TAG) { JSONObject().put("tag", BLOCK_TAG).put("protocol", "blackhole") }
        o.verify?.let { addVerifyInbound(root, it) }
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val old = routing.optJSONArray("rules") ?: JSONArray()
        val rules = JSONArray()
        // The app's own checks always measure the exit itself (even with the AI kill switch on they must not go direct).
        if (o.verify != null) rules.put(JSONObject().put("type", "field").put("ruleTag", "$AI_RULE_TAG-verify")
            .put("inboundTag", JSONArray().put(VERIFY_TAG)).put("outboundTag", if (o.aiBlocked) BLOCK_TAG else PROXY_TAG))
        // QUIC to an AI service is ended here so the app falls back to TCP at once (the exit path is TCP-only through a
        // carrier); every other AI flow, UDP included, goes to the exit, never around it.
        rules.put(JSONObject().put("type", "field").put("ruleTag", "$AI_RULE_TAG-quic")
            .put("domain", AiServices.xrayDomains()).put("network", "udp").put("port", "443").put("outboundTag", BLOCK_TAG))
        rules.put(JSONObject().put("type", "field").put("ruleTag", AI_RULE_TAG)
            .put("domain", AiServices.xrayDomains()).put("outboundTag", if (o.aiBlocked) BLOCK_TAG else PROXY_TAG))
        for (i in 0 until old.length()) {
            val rule = old.optJSONObject(i) ?: continue
            // Other traffic direct: the catch-all rules that send everything to the exit now send it to the phone's own
            // network. Rules for named domains, addresses, ports or inbounds keep their target.
            if (o.restDirect && isCatchAll(rule) && rule.optString("outboundTag") == PROXY_TAG) {
                rules.put(JSONObject(rule.toString()).put("outboundTag", DIRECT_TAG))
            } else rules.put(rule)
        }
        if (o.restDirect && list(rules).none { isCatchAll(it) }) {
            rules.put(JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", DIRECT_TAG))
        }
        routing.put("rules", rules)
    }

    /** A rule that matches every connection (only `network` and maybe `type` / `ruleTag`). */
    internal fun isCatchAll(rule: JSONObject): Boolean {
        val keys = rule.keys().asSequence().toSet() - setOf("type", "outboundTag", "ruleTag", "balancerTag")
        return keys == setOf("network")
    }

    private fun addCarrier(outbounds: JSONArray, proxy: JSONObject, c: Socks) {
        require(list(outbounds).none { it.optString("tag") == CARRIER_TAG }) { "carrier already present" }
        val server = JSONObject().put("address", "127.0.0.1").put("port", c.port)
        if (c.user != null && c.pass != null) server.put("users", JSONArray().put(JSONObject().put("user", c.user).put("pass", c.pass)))
        outbounds.put(JSONObject().put("tag", CARRIER_TAG).put("protocol", "socks")
            .put("settings", JSONObject().put("servers", JSONArray().put(server))))
        val stream = proxy.optJSONObject("streamSettings") ?: JSONObject().also { proxy.put("streamSettings", it) }
        val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
        sockopt.put("dialerProxy", CARRIER_TAG)
    }

    private fun addVerifyInbound(root: JSONObject, v: Socks) {
        val inbounds = root.optJSONArray("inbounds") ?: JSONArray().also { root.put("inbounds", it) }
        require(v.user != null && v.pass != null) { "the verify port needs a login" }
        inbounds.put(JSONObject().put("tag", VERIFY_TAG).put("listen", "127.0.0.1").put("port", v.port).put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "password").put("udp", false)
                .put("accounts", JSONArray().put(JSONObject().put("user", v.user).put("pass", v.pass)))))
    }

    private fun ensureOutbound(outbounds: JSONArray, tag: String, make: () -> JSONObject) {
        if (list(outbounds).none { it.optString("tag") == tag }) outbounds.put(make())
    }

    private fun list(a: JSONArray): List<JSONObject> = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}
