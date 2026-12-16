package com.example.vpn.smart

import android.content.Context
import com.example.data.model.VlessProfile
import com.example.xray.XrayLogManager

/**
 * The Android side of [BlockSignature] and [BlockAwareOrder]: what a saved config or engine is ([traits]), and the
 * evidence measured on the current network ([evidence]): the operator (mobile network code, else the ISP of the
 * link's public address found by [com.example.vpn.connectivity.FirewallProbe]), how the firewall probe's cut handshakes
 * ended, whether UDP passes ([com.example.vpn.lab.ExperimentPlanner.udpDead]), and the throughput checks' findings here
 * ([ThroughputBook]).
 */
object BlockAware {

    fun traits(profile: VlessProfile): BlockAwareOrder.Traits {
        val chain = runCatching { com.example.vpn.sidecar.ChainRunner.readChain(profile) }.getOrNull()
        val engineId = runCatching { com.example.vpn.sidecar.Sidecars.forProfile(profile)?.id }.getOrNull()
        val extras = runCatching { com.example.vpn.engine.ProfileExtras.read(profile) }.getOrNull()
        val base = BlockAwareOrder.traitsOf(
            engineId = engineId, protocol = profile.protocolType.name, transport = profile.transport,
            carrier = extras?.optString("carrier"), finalMask = profile.finalMask, echConfig = profile.echConfigList,
            fakeSni = runCatching { FakeSniRecovery.isCandidate(profile) }.getOrDefault(false)
        )
        if (chain == null) return base
        val hops = chain.hops.map { BlockAwareOrder.traitsOf(it.engineId, null, null) }
        return base.copy(udpHeavy = base.udpHeavy || hops.any { it.udpHeavy }, multiExit = hops.any { it.multiExit })
    }

    fun evidence(context: Context, cap: NetworkCapabilityProfile?, iranLike: Boolean): BlockSignature.Evidence {
        val identity = runCatching { NetworkIdentity.current(context) }.getOrNull()
        val coarse = runCatching { NetworkKey.current(context) }.getOrNull()
        val probe = com.example.vpn.connectivity.FirewallProbe.store?.latest
            ?.takeIf { identity != null && it.identity == identity && it.fresh(System.currentTimeMillis()) }
        val byCode = BlockSignature.operatorForNetworkKey(coarse)
        val byAddress = BlockSignature.Operator.of(probe?.operator)
        val (operator, source) = when {
            byCode != BlockSignature.Operator.OTHER -> byCode to BlockSignature.OperatorSource.NETWORK_CODE
            byAddress != BlockSignature.Operator.OTHER -> byAddress to BlockSignature.OperatorSource.ADDRESS
            else -> BlockSignature.Operator.OTHER to BlockSignature.OperatorSource.NONE
        }
        val counts = identity?.let { ThroughputBook.shared.counts(it) }
        return BlockSignature.Evidence(
            operator = operator, operatorSource = source,
            handshakeCuts = probe?.cuts?.values?.toList().orEmpty(),
            udpBlocked = cap?.let { com.example.vpn.lab.ExperimentPlanner.udpDead(it) },
            udpFlowCutoffs = counts?.udpCutoff ?: 0,
            earlyCutoffs = counts?.earlyCutoff ?: 0,
            silentTunnels = counts?.silent ?: 0,
            ipv6 = cap?.ipv6Available == true,
            iranLike = iranLike
        )
    }

    fun classify(context: Context, cap: NetworkCapabilityProfile?, iranLike: Boolean): BlockSignature.Classification =
        BlockSignature.classify(evidence(context, cap, iranLike))

    @Volatile private var lastLogged: String? = null

    /** Writes the classification to the app log when it changed since the last line ([tag] "SMART"). */
    fun log(c: BlockSignature.Classification, context: String) {
        val line = c.line()
        if (line == lastLogged) return
        lastLogged = line
        XrayLogManager.i("SMART", "$line ($context)")
    }

    /** One line naming what the ordering left out and moved, or null when it changed nothing. */
    fun <T> describe(r: BlockAwareOrder.Ordered<T>, name: (T) -> String): String? {
        if (r.dropped.isEmpty() && r.moved == 0) return null
        val reasons = r.dropped.groupBy({ it.second }, { name(it.first) })
        return buildString {
            append("block-aware order: ")
            if (r.dropped.isNotEmpty()) append("left out ").append(reasons.entries.joinToString("; ") { (why, names) ->
                "${names.size} (${why})" })
            if (r.moved > 0) {
                if (r.dropped.isNotEmpty()) append(", ")
                append("reordered ").append(r.moved)
            }
        }
    }
}
