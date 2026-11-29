package com.example.vpn.connections

import com.example.data.model.VlessProfile
import com.example.panels.cloudflare.relay.CloudflareRelay
import com.example.vpn.cleanip.SmartIpScan

/**
 * Build 181 Phase 7: the user's Cloudflare relay as the VPN side sees it (loaded from the encrypted store at app start
 * and after every change in Panels). The labelled pick "Cloudflare relay" and Smart Connect's tier entry read it here.
 * Clean-IP scanner (Phase 5 C): the best Cloudflare edge kept for this network is dialled, with the relay's own name as
 * SNI and Host (verified TLS); a failed connect drops that edge so the next one rescans. Smart ECH (Phase 5 B) applies
 * by itself: the relay is a Cloudflare-fronted Xray config (workers.dev or a zone on Cloudflare).
 */
object CloudflareRelayRuntime {
    @Volatile var relay: CloudflareRelay.Relay? = null
    @Volatile var quota: CloudflareRelay.Quota? = null
    /** Counts one relay connection on this phone (the quota estimate when the key cannot read analytics). */
    @Volatile var onSession: () -> CloudflareRelay.Quota? = { null }

    fun available(): Boolean = relay != null

    /** Smart Connect may use the relay: there is one, the user left "Used by Smart Connect" on, and the quota allows. */
    fun smartReady(now: Long = System.currentTimeMillis()): Boolean =
        relay?.smartUse == true && CloudflareRelay.smartAllowed(quota, now)

    fun cleanIp(network: String?): String? = runCatching {
        SmartIpScan.remembered(network).firstOrNull { it.kind == SmartIpScan.Kind.CDN }?.ip
    }.getOrNull()

    fun profile(network: String?): VlessProfile? {
        val r = relay ?: return null
        val ip = cleanIp(network)
        if (ip == null) scanSoon(network)
        return withStep(CloudflareRelay.profile(r, ip), step(network))
    }

    /**
     * Build 183 (Build 182 device test, Irancell, cf=0): the relay's TLS to the scanned clean edge failed after ~11 s
     * (TLS_HANDSHAKE_FAILED) on both attempts: the relay's own name (SNI) is what the filter drops, whichever edge is
     * dialled. Each failed attempt on a network moves to the next way of carrying the same verified TLS: the Irancell
     * ClientHello split ([com.example.vpn.connectivity.IranHelloSplit.DEEP_MASK]) and Cloudflare's other HTTPS ports.
     * The SNI stays the relay's own name: certificate verification is never relaxed, and another name would get another
     * site's certificate. Pure data.
     */
    data class Step(val port: Int, val split: Boolean) {
        fun describe(): String = "port $port" + if (split) " with the ClientHello split" else ""
    }

    val STEPS = listOf(Step(443, false), Step(443, true), Step(2053, true), Step(8443, true), Step(2096, true))

    private val steps = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun step(network: String?): Step = STEPS[(network?.let { steps[it] } ?: 0).mod(STEPS.size)]

    /** Moves [network] to the next step; true when the ladder wrapped around (every step failed here). */
    fun advance(network: String?): Boolean {
        if (network.isNullOrBlank()) return false
        val next = (steps[network] ?: 0) + 1
        steps[network] = next.mod(STEPS.size)
        return next >= STEPS.size
    }

    fun resetSteps() = steps.clear()

    /** [p] dialled the way [step] says. Pure. */
    fun withStep(p: VlessProfile, step: Step): VlessProfile =
        p.copy(port = step.port, finalMask = if (step.split) com.example.vpn.connectivity.IranHelloSplit.DEEP_MASK else p.finalMask)

    @Volatile private var scanning = false

    /**
     * No clean Cloudflare edge kept for this network: one background CDN scan (the Phase 5 scanner, bounded, verified
     * TLS probes), so the next relay connect dials a scanned edge. This one uses the relay's own name meanwhile.
     */
    private fun scanSoon(network: String?, force: Boolean = false) {
        if (scanning || network.isNullOrBlank()) return
        // Build 183: a dropped edge forces the rescan; before, other remembered edges made it "nothing to do".
        if (!force && !SmartIpScan.needsScan(network, SmartIpScan.Kind.CDN)) return
        scanning = true
        Thread {
            try {
                SmartIpScan.scan(network, com.example.vpn.smartsni.SmartSni.pick(network), kinds = setOf(SmartIpScan.Kind.CDN))
            } catch (e: Throwable) {
            } finally {
                scanning = false
            }
        }.apply { isDaemon = true; name = "cf-relay-edge-scan" }.start()
    }

    fun handles(profile: VlessProfile): Boolean = CloudflareSplit.isRelay(profile.id)

    /** After the traffic check of a relay attempt: count it, and drop the clean edge it used when it failed. */
    /**
     * Build 183: the first sentence a failed relay pick shows on Home (the header shows only the first sentence). Pure.
     */
    fun failureMessage(stage: String, seconds: Long, lanternPick: Boolean = false): String =
        // V1.0.5 (Build 184 device test): the plain relay's TLS failed on ports 443, 2053, 8443 and 2096 with the ClientHello
        // split. That is the network filtering Cloudflare TLS: the first sentence (Home's header) names the pick that
        // reaches the relay through Lantern.
        if (stage == TLS_FAILED && !lanternPick)
            "Cloudflare relay: Cloudflare TLS looks filtered on this network ($stage, ${seconds}s); pick \"Cloudflare relay + Lantern\" " +
                "or use Smart Connect. That pick reaches your relay through Lantern when Cloudflare TLS is filtered here. " +
                "The next plain relay attempt tries the next of ${STEPS.size} ways (Cloudflare's ports 443, 2053, 8443 and 2096, " +
                "with the ClientHello split) and freshly scanned clean addresses. " +
                "You picked this connection yourself, so no other connection was started."
        else "Cloudflare relay carried no traffic here ($stage, ${seconds}s): use Smart Connect, which tries the relay with the other paths. " +
            "The next relay attempt tries the next of ${STEPS.size} ways and freshly scanned clean addresses. " +
            "You picked this connection yourself, so no other connection was started."

    /** The traffic check's stage name for a failed TLS handshake ([com.example.vpn.diagnostics.FailureStage]). */
    const val TLS_FAILED = "TLS_HANDSHAKE_FAILED"

    /** V1.0.5: a relay attempt already failed on [network] (its way moved on): Cloudflare TLS is likely filtered here. */
    fun failedHere(network: String?): Boolean = network != null && (steps[network] ?: 0) > 0

    fun onResult(network: String?, profile: VlessProfile, verified: Boolean, log: (String) -> Unit) {
        runCatching { onSession()?.let { q -> if (quota == null || quota?.estimate == true) quota = q } }
        val r = relay ?: return
        if (!verified) {
            val wrapped = advance(network)
            if (profile.address != r.host) {
                SmartIpScan.drop(network, profile.address)
                // Build 183: the rescan now really runs (forced), so the next connect dials a freshly scanned edge.
                scanSoon(network, force = true)
                log("Cloudflare relay: the clean edge did not carry traffic here; it is dropped and clean addresses are rescanned now")
            }
            log("Cloudflare relay: next attempt here uses " + step(network).describe() +
                if (wrapped) " (every way was tried here once; starting over)" else "")
        } else if (verified) {
            log("Cloudflare relay: verified" + if (profile.address != r.host) " through a scanned clean edge" else "")
        }
    }
}
