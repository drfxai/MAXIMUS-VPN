package com.example.vpn.connections

import org.json.JSONArray
import org.json.JSONObject

/**
 * Build 183: sites hosted on Cloudflare through the user's Cloudflare relay. A Worker cannot connect() to Cloudflare's own
 * addresses ([CloudflareRanges]), so those sites fail through the relay. When the relay carries the connection, Xray
 * sends TCP to a Cloudflare address through a second, verified engine instead: Lantern first (its hop checks a verified
 * TLS handshake with Cloudflare before it carries anything), else the user's own saved server that carried verified
 * traffic on this network. Everything else stays on the relay.
 *
 * Chain rule: Smart Connect does this by itself. A manual pick adds it only through the separately labelled pick
 * "Cloudflare relay + Lantern (for Cloudflare sites)"; the plain "Cloudflare relay" pick never starts a second engine
 * and fails those sites at once (the relay screen suggests the other pick or Smart).
 *
 * Fail fast: until the second engine is ready, or when there is none, Cloudflare addresses fail at once (a closed
 * loopback port or a blackhole), never a hang. Logs name engines and reasons only, never an address.
 */
object CloudflareSplit {
    const val TAG = "cf-sites"
    const val STAGE = "split route"
    const val ENGINE_LABEL = "cloudflare-relay"

    enum class Second { LANTERN, OWN_SERVER, NONE }

    /** OFF: not a relay connection. SPLIT: Cloudflare addresses go to [Plan.second]. BLOCK: plain relay pick, they fail at once. */
    enum class Mode { OFF, SPLIT, BLOCK }

    data class Plan(val mode: Mode, val second: Second = Second.NONE)

    fun isRelay(id: String?): Boolean = id == BuiltinConnections.ConfigFreeMethod.CLOUDFLARE_RELAY.id || isSplitPick(id)

    fun isSplitPick(id: String?): Boolean = id == BuiltinConnections.ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.id

    /**
     * The routing for a connection to [pickId]. [smart]: Smart Connect chose it (not the user's manual pick).
     * [lanternAvailable]: this build carries Lantern for this phone. [ownServerVerified]: a saved server of the user's
     * carried verified traffic on this network. Pure.
     */
    fun decide(pickId: String?, smart: Boolean, lanternAvailable: Boolean, ownServerVerified: Boolean): Plan = when {
        !isRelay(pickId) -> Plan(Mode.OFF)
        !smart && !isSplitPick(pickId) -> Plan(Mode.BLOCK)
        lanternAvailable -> Plan(Mode.SPLIT, Second.LANTERN)
        ownServerVerified -> Plan(Mode.SPLIT, Second.OWN_SERVER)
        else -> Plan(Mode.SPLIT, Second.NONE)
    }

    /** The diagnostics line under the relay entry. Pure. */
    fun routeLabel(plan: Plan): String? = when (plan.mode) {
        Mode.OFF -> null
        Mode.BLOCK -> "Cloudflare sites: not through this pick (use \"Cloudflare relay + Lantern\" or Smart Connect)"
        Mode.SPLIT -> when (plan.second) {
            Second.LANTERN -> "Cloudflare sites via Lantern"
            Second.OWN_SERVER -> "Cloudflare sites via your own server"
            Second.NONE -> "Cloudflare sites: no second engine here, they fail at once"
        }
    }

    /**
     * Adds the split to a final Xray [root] config for [plan]. [second]: the outbound that carries Cloudflare addresses
     * (its tag is set to [TAG]); null means none is usable, so they go to a blackhole (fail fast). With a usable second
     * engine, routing resolves names for the Cloudflare rule (IPOnDemand, Xray's private resolver reached through the
     * second engine, FakeDNS skipped) so a site name that lands on Cloudflare is split too; without one, routing stays as it was and only
     * Cloudflare address literals are matched (the relay itself closes the others at once). Returns [root]. Pure.
     */
    fun apply(root: JSONObject, plan: Plan, second: JSONObject?): JSONObject {
        if (plan.mode == Mode.OFF) return root
        val outbounds = root.optJSONArray("outbounds") ?: JSONArray().also { root.put("outbounds", it) }
        require((0 until outbounds.length()).none { outbounds.optJSONObject(it)?.optString("tag") == TAG }) { "split already applied" }
        val usable = plan.mode == Mode.SPLIT && plan.second != Second.NONE && second != null
        outbounds.put(if (usable) JSONObject(second.toString()).put("tag", TAG)
            else JSONObject().put("tag", TAG).put("protocol", "blackhole")
                .put("settings", JSONObject().put("response", JSONObject().put("type", "none"))))
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val old = routing.optJSONArray("rules") ?: JSONArray()
        val rule = JSONObject().put("type", "field").put("ip", JSONArray(CloudflareRanges.ALL)).put("outboundTag", TAG)
        if (usable) rule.put("network", "tcp")
        val at = insertAt(old)
        val rules = JSONArray()
        for (i in 0 until old.length()) {
            if (i == at) rules.put(rule)
            rules.put(old.get(i))
        }
        if (at >= old.length()) rules.put(rule)
        routing.put("rules", rules)
        if (usable) {
            routing.put("domainStrategy", "IPOnDemand")
            // Xray's own lookups (now one per new site name, for this rule) go through the second engine: over the
            // Worker, DNS-over-HTTPS often outlasts Xray's lookup timeout (see XrayConfigBuilder.applyFakeDns), and a
            // second engine that is not ready refuses at once, so a lookup fails fast and the site stays on the relay.
            for (i in 0 until rules.length()) {
                val r = rules.optJSONObject(i) ?: continue
                val inbound = r.optJSONArray("inboundTag")
                if (inbound != null && (0 until inbound.length()).any { inbound.optString(it) == "private-dns-query" }) r.put("outboundTag", TAG)
            }
        }
        return root
    }

    /**
     * Where the Cloudflare rule goes: after the leading rules that must stay first (private DNS, the IPv6 and QUIC
     * blocks, and anything bound to an inbound such as the hotspot share, which keeps its own source checks). Pure.
     */
    internal fun insertAt(rules: JSONArray): Int {
        for (i in 0 until rules.length()) {
            val r = rules.optJSONObject(i) ?: return i
            val first = r.has("inboundTag") || r.optString("outboundTag") in setOf("private-dns-out", "private-ipv6-block") ||
                (r.optString("outboundTag") == "block" && r.optString("network") == "udp" && r.optString("port") == "443")
            if (!first) return i
        }
        return rules.length()
    }

    /** A SOCKS5 outbound to a loopback port with its login (the Lantern hop). Pure. */
    fun socksOutbound(port: Int, user: String, pass: String): JSONObject = JSONObject().put("protocol", "socks")
        .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", "127.0.0.1").put("port", port)
            .put("users", JSONArray().put(JSONObject().put("user", user).put("pass", pass))))))

    // ---- the session (RayVpnService sets it before the engine starts; XrayEngine reads it) ---------------------------

    class Session(val plan: Plan, val second: JSONObject?)

    @Volatile var session: Session? = null
        private set
    private var lantern: com.example.vpn.sidecar.BuiltinExitNode.Started? = null
    private var generation = 0

    /** The split for the Xray config that is about to start, or [root] unchanged. */
    fun applyActive(root: JSONObject): JSONObject {
        val s = session ?: return root
        return apply(root, s.plan, s.second)
    }

    /**
     * Sets the session for [plan]. Lantern: its loopback port and login are fixed now and it starts in the background
     * ([startLantern] blocks until it is ready and verified, or throws); until then the port is closed, so Cloudflare
     * addresses fail at once. [ownServer]: the outbound of the verified saved server. [log] gets fixed text only.
     */
    @Synchronized
    fun begin(plan: Plan, ownServer: () -> JSONObject?, freePort: () -> Int, token: (Int) -> String,
              startLantern: (Int, String, String) -> com.example.vpn.sidecar.BuiltinExitNode.Started, log: (String, Boolean) -> Unit) {
        stopLocked()
        if (plan.mode == Mode.OFF) return
        val gen = generation
        when {
            plan.mode == Mode.SPLIT && plan.second == Second.LANTERN -> {
                val port = freePort(); val user = token(9); val pass = token(18)
                session = Session(plan, socksOutbound(port, user, pass))
                log("Cloudflare sites: starting Lantern for them; until it is ready they fail at once", false)
                Thread({
                    val started = try { startLantern(port, user, pass) } catch (e: Throwable) {
                        val reason = (e as? com.example.vpn.sidecar.BuiltinExitNode.ExitNodeFailure)?.message
                            ?.takeIf { it in com.example.vpn.sidecar.LanternRelayHop.REASONS } ?: e.javaClass.simpleName
                        log("Cloudflare sites: Lantern did not start ($reason); they fail at once on this connection", true)
                        null
                    }
                    if (started != null) synchronized(this) {
                        if (generation == gen) { lantern = started; log("Cloudflare sites via Lantern: ready and verified", false) }
                        else started.running.stop()
                    }
                }, "cf-split-lantern").apply { isDaemon = true }.start()
            }
            plan.mode == Mode.SPLIT && plan.second == Second.OWN_SERVER -> {
                val out = runCatching { ownServer() }.getOrNull()
                session = Session(if (out == null) plan.copy(second = Second.NONE) else plan, out)
                if (out != null) log("Cloudflare sites: they go through your own server (verified on this network)", false)
                else log("Cloudflare sites: your own server could not be prepared; they fail at once", true)
            }
            plan.mode == Mode.SPLIT -> {
                session = Session(plan, null)
                log("Cloudflare sites: neither Lantern nor a verified server of yours is available here; they fail at once", true)
            }
            else -> {
                session = Session(plan, null)
                log("Cloudflare relay (your pick): sites hosted on Cloudflare cannot open through it; pick " +
                    "\"Cloudflare relay + Lantern\" or use Smart Connect for them", false)
            }
        }
    }

    /** Ends the session and stops its Lantern hop. */
    @Synchronized fun stop() = stopLocked()

    private fun stopLocked() {
        generation++
        session = null
        lantern?.running?.let { runCatching { it.stop() } }
        lantern = null
    }
}
