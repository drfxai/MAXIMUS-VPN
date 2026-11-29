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
    /** The relay's outbound in the Xray config (XrayConfigBuilder's main outbound). */
    const val RELAY_TAG = "proxy"
    /** V1.0.5: how long the relay-over-Lantern pick waits for its Lantern hop (Radiance start plus its Cloudflare check). */
    const val LANTERN_WAIT_MS = 60_000L

    enum class Second { LANTERN, OWN_SERVER, NONE }

    /** OFF: not a relay connection. SPLIT: Cloudflare addresses go to [Plan.second]. BLOCK: plain relay pick, they fail at once. */
    enum class Mode { OFF, SPLIT, BLOCK }

    /**
     * [relayOverLantern] (V1.0.5): the explicit "Cloudflare relay + Lantern" pick on a network that filters Cloudflare TLS
     * (Build 184 device test, Irancell, cf=0: the relay's own TLS failed on ports 443, 2053, 8443 and 2096): the relay
     * itself is dialled through the Lantern hop as well, so the pick no longer needs a direct TLS handshake with Cloudflare.
     */
    data class Plan(val mode: Mode, val second: Second = Second.NONE, val relayOverLantern: Boolean = false)

    fun isRelay(id: String?): Boolean = id == BuiltinConnections.ConfigFreeMethod.CLOUDFLARE_RELAY.id || isSplitPick(id)

    fun isSplitPick(id: String?): Boolean = id == BuiltinConnections.ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.id

    /**
     * The routing for a connection to [pickId]. [smart]: Smart Connect chose it (not the user's manual pick).
     * [lanternAvailable]: this build carries Lantern for this phone. [ownServerVerified]: a saved server of the user's
     * carried verified traffic on this network. Pure.
     */
    fun decide(pickId: String?, smart: Boolean, lanternAvailable: Boolean, ownServerVerified: Boolean,
               cloudflareFiltered: Boolean = false): Plan = when {
        !isRelay(pickId) -> Plan(Mode.OFF)
        !smart && !isSplitPick(pickId) -> Plan(Mode.BLOCK)
        // V1.0.5: [cloudflareFiltered]: Cloudflare TLS is filtered on this network (cf=0 known, or the relay's TLS failed
        // here). The user's own split pick then reaches the relay through Lantern too; Smart Connect keeps the plain relay.
        lanternAvailable && cloudflareFiltered && !smart && isSplitPick(pickId) -> Plan(Mode.SPLIT, Second.LANTERN, relayOverLantern = true)
        lanternAvailable -> Plan(Mode.SPLIT, Second.LANTERN)
        ownServerVerified -> Plan(Mode.SPLIT, Second.OWN_SERVER)
        else -> Plan(Mode.SPLIT, Second.NONE)
    }

    /** The diagnostics line under the relay entry. Pure. */
    fun routeLabel(plan: Plan): String? = when (plan.mode) {
        Mode.OFF -> null
        Mode.BLOCK -> "Cloudflare sites: not through this pick (use \"Cloudflare relay + Lantern\" or Smart Connect)"
        Mode.SPLIT -> when (plan.second) {
            Second.LANTERN -> if (plan.relayOverLantern) "Cloudflare TLS is filtered here: your relay and Cloudflare sites go through Lantern"
                else "Cloudflare sites via Lantern"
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
        if (usable && plan.relayOverLantern) {
            // V1.0.5: the relay's own connection rides the same Lantern hop (sockopt.dialerProxy), so its TLS to the
            // Cloudflare edge leaves the phone inside Lantern. The ClientHello split is for a direct dial only.
            for (i in 0 until outbounds.length()) {
                val o = outbounds.optJSONObject(i) ?: continue
                if (o.optString("tag") != RELAY_TAG) continue
                val stream = o.optJSONObject("streamSettings") ?: JSONObject().also { o.put("streamSettings", it) }
                stream.remove("finalmask")
                val sock = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
                sock.put("dialerProxy", TAG)
            }
        }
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
    /** V1.0.5: why this generation's Lantern hop did not start (fixed text), for [awaitLantern]. */
    @Volatile private var lanternFailure: Pair<Int, String>? = null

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
                        // V1.0.5 (Build 184 device test): a hop the connection stopped (its relay restarted) logged "could
                        // not reach Cloudflare", which named the wrong cause.
                        if (current(gen)) {
                            lanternFailure = gen to reason
                            log(lanternFailureText(reason, plan.relayOverLantern), true)
                        } else log(STOPPED_TEXT, false)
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

    @Synchronized private fun current(gen: Int): Boolean = generation == gen

    /** The hop of the session in progress stopped with it (a restart, Stop): not a Lantern failure. */
    const val STOPPED_TEXT = "Cloudflare sites: the Lantern start ended with this connection attempt"

    /** The log line for a Lantern hop that failed: fixed text only. Pure. */
    fun lanternFailureText(reason: String, relayOverLantern: Boolean): String =
        if (relayOverLantern) "Cloudflare relay + Lantern: Lantern did not start ($reason); the relay cannot be reached here without it"
        else "Cloudflare sites: Lantern did not start ($reason); they fail at once on this connection"

    /**
     * V1.0.5: the relay-over-Lantern pick's Lantern hop did not start ([reason]: a fixed [com.example.vpn.sidecar.LanternRelayHop]
     * reason): the pick fails with this message instead of dialling Cloudflare directly where it is filtered.
     */
    class RelayHopUnavailable(val reason: String) : IllegalStateException(
        "Cloudflare relay + Lantern: Lantern did not start here ($reason); the relay cannot be reached without it. " +
            "This network filters Cloudflare TLS: connect with Lantern / Radiance or Psiphon over Lantern, or use Smart Connect.")

    /** What [awaitLantern] saw. */
    sealed interface Wait {
        data object Ready : Wait
        data class Failed(val reason: String) : Wait
        data object TimedOut : Wait
        data object Cancelled : Wait
    }

    /**
     * V1.0.5: for [Plan.relayOverLantern], the relay carries nothing until the Lantern hop is ready, so the connect waits
     * for it (at most [timeoutMs], polling; [cancelled] is the user's Stop or a newer attempt). Never holds the lock while
     * waiting, so [stop] is never blocked. [sleep] and [clock] are replaced in tests.
     */
    fun awaitLantern(timeoutMs: Long, cancelled: () -> Boolean, sleep: (Long) -> Unit = { Thread.sleep(it) },
                     clock: () -> Long = { System.currentTimeMillis() }): Wait {
        val gen = synchronized(this) { generation }
        val start = clock()
        while (true) {
            if (cancelled()) return Wait.Cancelled
            synchronized(this) {
                if (generation != gen) return Wait.Cancelled
                if (lantern != null) return Wait.Ready
            }
            lanternFailure?.takeIf { it.first == gen }?.let { return Wait.Failed(it.second) }
            if (clock() - start >= timeoutMs) return Wait.TimedOut
            sleep(200)
        }
    }

    /** Test hook: the hop of the current generation is ready ([started]) or failed ([reason]). */
    @Synchronized internal fun markForTest(started: com.example.vpn.sidecar.BuiltinExitNode.Started?, reason: String?) {
        if (started != null) lantern = started
        if (reason != null) lanternFailure = generation to reason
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
