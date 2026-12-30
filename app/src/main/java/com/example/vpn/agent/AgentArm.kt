package com.example.vpn.agent

import com.example.data.model.VlessProfile
import com.example.vpn.autopilot.NetworkConditions
import com.example.vpn.autopilot.PathKind
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * One arm of the agent's bandit: a path kind ([PathKind.code]) plus the settings it runs with that change how a filter
 * sees it (transport, TLS fragment, mux, fake-SNI pool). Coarse enough to generalise across the configs of a subscription
 * (two ECH-over-CDN configs with fragment on share an arm), fine enough to learn "REALITY dies here, but REALITY with
 * fragment lives". Pure.
 */
data class AgentArm(
    val kind: String,
    val transport: String? = null,
    val fragment: Boolean = false,
    val mux: Boolean = false,
    val sniPool: Boolean = false
) {
    /** Stable text key: `ech-cdn/xhttp+frag`; the kind alone when nothing else is set. */
    val key: String
        get() = buildString {
            append(kind)
            transport?.takeIf { it.isNotBlank() }?.let { append('/').append(it) }
            if (fragment) append("+frag")
            if (mux) append("+mux")
            if (sniPool) append("+sni")
        }

    /** The kind-only arm this one backs off to when it has no evidence of its own. */
    fun parent(): AgentArm = AgentArm(kind)

    companion object {
        fun parse(key: String): AgentArm {
            val flags = key.split('+')
            val head = flags.first()
            val kind = head.substringBefore('/')
            val transport = head.substringAfter('/', "").ifEmpty { null }
            return AgentArm(kind, transport, "frag" in flags, "mux" in flags, "sni" in flags)
        }

        /** The arm of [profile] whose kind the caller already decided ([PathKind.of]). */
        fun of(profile: VlessProfile, kind: PathKind): AgentArm = AgentArm(
            kind = kind.code,
            transport = profile.transport.lowercase().trim().ifEmpty { null }
                .takeIf { kind != PathKind.ENGINE && kind != PathKind.DNS_TUNNEL },
            fragment = profile.finalMask.contains("fragment", ignoreCase = true) ||
                profile.extraSettings.contains("\"fragment\"", ignoreCase = true),
            mux = profile.extraSettings.contains("\"mux\"", ignoreCase = true),
            sniPool = profile.fakeSniPool.isNotBlank()
        )
    }
}

/**
 * The context the policy conditions on: the network fingerprint (kept as a key for the per-network posterior), plus a
 * small feature vector for the linear model that generalises to networks never seen before. Pure.
 */
data class AgentContext(
    val network: String,
    val features: DoubleArray,
    /** 0..5: four-hour buckets of the local day (night 0-4, early 4-8, morning 8-12, noon 12-16, evening 16-20, late 20-24). */
    val hourBucket: Int,
    val severity: NetworkConditions.Severity = NetworkConditions.Severity.UNKNOWN
) {
    override fun equals(other: Any?): Boolean = other is AgentContext && other.network == network &&
        other.features.contentEquals(features) && other.hourBucket == hourBucket && other.severity == severity
    override fun hashCode(): Int = network.hashCode() * 31 + features.contentHashCode()

    companion object {
        const val DIM = 14

        /** Features of [network] under [conditions] (null: not measured) at [now]. */
        fun of(network: String, conditions: NetworkConditions?, now: Long, zone: TimeZone = TimeZone.getDefault()): AgentContext {
            val cal = Calendar.getInstance(zone).apply { timeInMillis = now }
            val hour = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0
            val c = conditions
            fun tri(t: NetworkConditions.Tri?, yes: Double = 1.0) = when (t) {
                NetworkConditions.Tri.YES -> yes; NetworkConditions.Tri.NO -> 1.0 - yes; else -> 0.5
            }
            val transport = c?.transport ?: when {
                network.startsWith("cell:") -> "cellular"; network.startsWith("wifi:") -> "wifi"; else -> "other"
            }
            val intlRatio = c?.let { x ->
                val tried = x.internationalTried ?: 0
                if (tried > 0) (x.internationalOk ?: 0).toDouble() / tried else 0.5
            } ?: 0.5
            val dohFraction = c?.let { x -> if (x.dohMeasured) min(1.0, x.dohReachable.size / 4.0) else 0.5 } ?: 0.5
            val f = doubleArrayOf(
                1.0,
                if (transport == "cellular") 1.0 else 0.0,
                if (transport == "wifi") 1.0 else 0.0,
                tri(c?.udp, yes = 0.0),          // 1 = UDP blocked
                tri(c?.cloudflare),              // 1 = Cloudflare answers
                tri(c?.sniFiltered),             // 1 = SNI filtered
                tri(c?.dnsPoisoned),             // 1 = DNS poisoned
                if (c?.whitelist == true) 1.0 else 0.0,
                intlRatio,
                when (c?.throttled) { true -> 1.0; false -> 0.0; null -> 0.5 },
                dohFraction,
                sin(2 * PI * hour / 24.0),
                cos(2 * PI * hour / 24.0),
                c?.internationalRttMs?.let { min(1.0, it / 1000.0) } ?: 0.5
            )
            return AgentContext(network, f, (hour / 4).toInt().coerceIn(0, 5), c?.severity ?: NetworkConditions.Severity.UNKNOWN)
        }
    }
}
