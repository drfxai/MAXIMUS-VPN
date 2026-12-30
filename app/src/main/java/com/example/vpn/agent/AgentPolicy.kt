package com.example.vpn.agent

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The agent's tunable policy knobs. Every field has hard bounds ([clamp]); the self-upgrade ([PolicyUpgrader]) can only
 * move them inside those bounds.
 */
data class PolicyParams(
    val version: Int = 1,
    /** Half-life of evidence in the per-network posterior (filters change; old news fades). */
    val halfLifeMs: Long = 3L * 24 * 60 * 60 * 1000,
    /** 0 = rank by the posterior mean only, 1 = rank by a full Thompson sample. */
    val exploration: Double = 0.35,
    /** LinUCB confidence width. */
    val linAlpha: Double = 0.6,
    /** Pseudo-observations the cross-network (linear) estimate is worth in a network with little evidence. */
    val priorStrength: Double = 3.0,
    /** The most points the agent may add or take away on top of the Autopilot score. */
    val maxPoints: Double = 15.0
) {
    fun clamp(): PolicyParams = copy(
        halfLifeMs = halfLifeMs.coerceIn(MIN_HALF_LIFE_MS, MAX_HALF_LIFE_MS),
        exploration = exploration.coerceIn(0.0, 1.0),
        linAlpha = linAlpha.coerceIn(0.1, 2.0),
        priorStrength = priorStrength.coerceIn(0.5, 10.0),
        maxPoints = maxPoints.coerceIn(0.0, MAX_POINTS)
    )

    fun toJson(): JSONObject = JSONObject().put("v", version).put("h", halfLifeMs).put("e", exploration)
        .put("a", linAlpha).put("p", priorStrength).put("m", maxPoints)

    companion object {
        const val MIN_HALF_LIFE_MS = 6L * 60 * 60 * 1000
        const val MAX_HALF_LIFE_MS = 30L * 24 * 60 * 60 * 1000
        /** Hard ceiling: below [com.example.vpn.autopilot.AutopilotScore.MAX_BONUS] and far below the last-good bonus (+100). */
        const val MAX_POINTS = 20.0

        fun fromJson(o: JSONObject?): PolicyParams = if (o == null) PolicyParams() else PolicyParams(
            version = o.optInt("v", 1), halfLifeMs = o.optLong("h", PolicyParams().halfLifeMs),
            exploration = o.optDouble("e", 0.35), linAlpha = o.optDouble("a", 0.6),
            priorStrength = o.optDouble("p", 3.0), maxPoints = o.optDouble("m", 15.0)
        ).clamp()
    }
}

/** How good one outcome was, in 0..1. Pure. */
object AgentReward {
    /** The 50 KB/s quality floor (kept from #463; the agent never lowers it). */
    /** Throughput is recorded in kbit/s ([com.example.vpn.autopilot.ThroughputSampler]): 50 KB/s = 409 kbit/s. */
    const val FLOOR_KBPS = com.example.vpn.autopilot.QualityFloor.FLOOR_BYTES_PER_SECOND * 8 / 1000
    private const val GOOD_KBPS = 16_000L

    /**
     * A failure or a mid-session death is 0. A success is 0.6 plus up to 0.4 for throughput on a log scale from the floor
     * to 2 MB/s; a success under the quality floor is only 0.2 (it "works" but is not usable); slow time-to-traffic costs
     * up to 0.15.
     */
    fun of(ok: Boolean, kbps: Long? = null, timeToTrafficMs: Long? = null): Double {
        if (!ok) return 0.0
        var r = if (kbps == null) 0.7 else if (kbps < FLOOR_KBPS) 0.2 else
            0.6 + 0.4 * min(1.0, ln(kbps.toDouble() / FLOOR_KBPS) / ln(GOOD_KBPS.toDouble() / FLOOR_KBPS))
        if (timeToTrafficMs != null && timeToTrafficMs > 4_000) r -= min(0.15, (timeToTrafficMs - 4_000) / 40_000.0)
        return r.coerceIn(0.0, 1.0)
    }
}

/**
 * Discounted Beta posterior per (network, arm), with a kind-level backoff: the Thompson-sampling half of the policy.
 * Evidence fades with [PolicyParams.halfLifeMs]. Pure; deterministic given the [java.util.Random] it samples with.
 */
class ThompsonBook {
    data class Beta(val a: Double = 0.0, val b: Double = 0.0, val at: Long = 0L) {
        val n: Double get() = a + b
        fun faded(now: Long, halfLifeMs: Long): Beta {
            if (at <= 0L || now <= at) return this
            val f = 0.5.pow((now - at).toDouble() / halfLifeMs)
            return copy(a = a * f, b = b * f)
        }
    }

    private val cells = LinkedHashMap<String, Beta>()

    private fun cellKey(network: String, arm: String) = "$network|$arm"

    fun get(network: String, arm: String, now: Long, halfLifeMs: Long): Beta =
        (cells[cellKey(network, arm)] ?: Beta()).faded(now, halfLifeMs)

    /** Adds [reward] (0..1) with [weight] observations (a death weighs 2). */
    fun update(network: String, arm: String, reward: Double, weight: Double, now: Long, halfLifeMs: Long) {
        val k = cellKey(network, arm)
        val cur = (cells.remove(k) ?: Beta()).faded(now, halfLifeMs)
        cells[k] = Beta(cur.a + reward * weight, cur.b + (1 - reward) * weight, now)
        while (cells.size > MAX_CELLS) cells.remove(cells.keys.first())
    }

    fun networks(): Set<String> = cells.keys.map { it.substringBefore('|') }.toSet()

    /** Every arm with evidence on [network], with its faded posterior. */
    fun arms(network: String, now: Long, halfLifeMs: Long): Map<String, Beta> = cells.filterKeys { it.startsWith("$network|") }
        .mapKeys { it.key.substringAfter('|') }.mapValues { it.value.faded(now, halfLifeMs) }

    fun toJson(): JSONObject = JSONObject().also { o -> cells.forEach { (k, v) -> o.put(k, JSONArray().put(v.a).put(v.b).put(v.at)) } }

    fun load(o: JSONObject?) {
        cells.clear()
        o ?: return
        o.keys().forEach { k -> o.optJSONArray(k)?.let { a -> cells[k] = Beta(a.optDouble(0), a.optDouble(1), a.optLong(2)) } }
    }

    fun clear() = cells.clear()

    companion object {
        /** Cells are cheap (three numbers); this bounds memory, not knowledge (the journal keeps every raw event). */
        const val MAX_CELLS = 20_000

        /** A Beta(a, b) sample (a, b > 0) via two Gamma samples (Marsaglia–Tsang). */
        fun sampleBeta(a: Double, b: Double, rnd: java.util.Random): Double {
            val x = sampleGamma(a, rnd)
            val y = sampleGamma(b, rnd)
            return if (x + y <= 0.0) 0.5 else x / (x + y)
        }

        fun sampleGamma(shape: Double, rnd: java.util.Random): Double {
            if (shape < 1.0) return sampleGamma(shape + 1.0, rnd) * rnd.nextDouble().pow(1.0 / shape)
            val d = shape - 1.0 / 3.0
            val c = 1.0 / sqrt(9.0 * d)
            while (true) {
                var x: Double
                var v: Double
                do { x = rnd.nextGaussian(); v = 1.0 + c * x } while (v <= 0.0)
                v *= v * v
                val u = rnd.nextDouble()
                if (u < 1 - 0.0331 * x * x * x * x) return d * v
                if (ln(u) < 0.5 * x * x + d * (1 - v + ln(v))) return d * v
            }
        }
    }
}

/**
 * Disjoint LinUCB (Li et al. 2010) per arm: a ridge regression of the reward on the [AgentContext] features, so what one
 * network taught transfers to a new network with a similar fingerprint (same transport, same filtering signals, same
 * time of day). A⁻¹ is kept directly with Sherman–Morrison updates. Pure.
 */
class LinUcb(private val dim: Int = AgentContext.DIM) {
    private class ArmModel(dim: Int) {
        val aInv: Array<DoubleArray> = Array(dim) { i -> DoubleArray(dim) { j -> if (i == j) 1.0 else 0.0 } }
        val b: DoubleArray = DoubleArray(dim)
        var n: Int = 0
    }

    private val arms = LinkedHashMap<String, ArmModel>()

    private fun model(arm: String) = arms.getOrPut(arm) { ArmModel(dim) }.also {
        while (arms.size > MAX_ARMS) arms.remove(arms.keys.first())
    }

    fun observations(arm: String): Int = arms[arm]?.n ?: 0

    /** Predicted mean reward and confidence width for [arm] in context [x]. */
    fun predict(arm: String, x: DoubleArray): Pair<Double, Double> {
        val m = arms[arm] ?: return 0.5 to 1.0
        val ainvx = mul(m.aInv, x)
        val theta = mul(m.aInv, m.b)
        val mean = dot(theta, x)
        val width = sqrt(max(0.0, dot(x, ainvx)))
        return mean.coerceIn(-0.5, 1.5) to width
    }

    fun update(arm: String, x: DoubleArray, reward: Double) {
        val m = model(arm)
        val ax = mul(m.aInv, x)
        val denom = 1.0 + dot(x, ax)
        for (i in 0 until dim) for (j in 0 until dim) m.aInv[i][j] -= ax[i] * ax[j] / denom
        for (i in 0 until dim) m.b[i] += reward * x[i]
        m.n++
    }

    fun toJson(): JSONObject = JSONObject().also { o ->
        arms.forEach { (k, m) ->
            o.put(k, JSONObject().put("n", m.n).put("b", JSONArray(m.b.toList()))
                .put("A", JSONArray(m.aInv.map { JSONArray(it.toList()) })))
        }
    }

    fun load(o: JSONObject?) {
        arms.clear()
        o ?: return
        o.keys().forEach { k ->
            runCatching {
                val j = o.getJSONObject(k)
                val m = ArmModel(dim)
                val b = j.getJSONArray("b"); val a = j.getJSONArray("A")
                if (b.length() != dim || a.length() != dim) return@runCatching
                for (i in 0 until dim) { m.b[i] = b.getDouble(i); val row = a.getJSONArray(i); for (c in 0 until dim) m.aInv[i][c] = row.getDouble(c) }
                m.n = j.optInt("n")
                arms[k] = m
            }
        }
    }

    fun clear() = arms.clear()

    companion object {
        const val MAX_ARMS = 128
        private fun dot(a: DoubleArray, b: DoubleArray): Double { var s = 0.0; for (i in a.indices) s += a[i] * b[i]; return s }
        private fun mul(m: Array<DoubleArray>, v: DoubleArray) = DoubleArray(v.size) { i -> dot(m[i], v) }
    }
}

/**
 * The agent's path policy: a contextual bandit over [AgentArm]s.
 *
 * estimate(arm) = per-network Thompson posterior (arm, backed off to its kind) blended with the LinUCB cross-network
 * prediction worth [PolicyParams.priorStrength] observations; the ranking value mixes the posterior mean with a Thompson
 * sample by [PolicyParams.exploration]. [advice] maps it to score points in ±[PolicyParams.maxPoints], added on top of
 * [com.example.vpn.autopilot.AutopilotScore] (whose own clamp still holds), so the agent steers within the Autopilot's
 * limits and never overrules the last path that carried traffic minutes ago. Pure; seeded for tests.
 */
class AgentPolicy(var params: PolicyParams = PolicyParams(), private val rnd: java.util.Random = java.util.Random()) {
    val thompson = ThompsonBook()
    val linear = LinUcb()

    data class Estimate(val mean: Double, val sample: Double, val evidence: Double, val linMean: Double, val linWidth: Double)

    fun estimate(ctx: AgentContext, arm: AgentArm, now: Long, sample: Boolean = true): Estimate {
        val p = params
        val own = thompson.get(ctx.network, arm.key, now, p.halfLifeMs)
        val parent = if (arm.parent() != arm) thompson.get(ctx.network, arm.parent().key, now, p.halfLifeMs) else ThompsonBook.Beta()
        val (linMean, linWidth) = linear.predict(arm.key, ctx.features).let { (m, w) ->
            if (linear.observations(arm.key) == 0) linear.predict(arm.parent().key, ctx.features) else m to w
        }
        // Prior: the cross-network prediction, as priorStrength pseudo-observations, plus half the kind's own evidence here.
        val prior = linMean.coerceIn(0.02, 0.98)
        val a = 1.0 + p.priorStrength * prior + own.a + 0.5 * parent.a
        val b = 1.0 + p.priorStrength * (1 - prior) + own.b + 0.5 * parent.b
        val mean = a / (a + b)
        val s = if (sample && p.exploration > 0) ThompsonBook.sampleBeta(a, b, rnd) else mean
        return Estimate(mean, s, own.n + 0.5 * parent.n, linMean, linWidth)
    }

    /**
     * Score points for [arm] in [ctx]: (value − 0.5) × 2 × maxPoints. Where the measured conditions speak against the
     * arm ([conditionsPreference] < 0), the agent adds nothing positive until it has at least [MIN_EVIDENCE_AGAINST]
     * outcomes of its own here (no exploring into what the measurement rules out).
     */
    fun advice(ctx: AgentContext, arm: AgentArm, now: Long, conditionsPreference: Double = 0.0, quarantined: Boolean = false): Double {
        val p = params
        if (quarantined) return -p.maxPoints
        val e = estimate(ctx, arm, now)
        val value = e.mean + p.exploration * (e.sample - e.mean)
        var pts = (value - 0.5) * 2 * p.maxPoints
        if (conditionsPreference < 0 && e.evidence < MIN_EVIDENCE_AGAINST) pts = min(pts, 0.0)
        return pts.coerceIn(-p.maxPoints, p.maxPoints)
    }

    /** Learns one outcome of [arm] in [ctx] (both the arm and its kind; a death weighs [DEATH_WEIGHT]). */
    fun learn(ctx: AgentContext, arm: AgentArm, reward: Double, now: Long, death: Boolean = false, weight: Double = 1.0) {
        val w = weight.coerceIn(0.0, 4.0) * if (death) DEATH_WEIGHT else 1.0
        thompson.update(ctx.network, arm.key, reward, w, now, params.halfLifeMs)
        if (arm.parent() != arm) thompson.update(ctx.network, arm.parent().key, reward, w, now, params.halfLifeMs)
        linear.update(arm.key, ctx.features, reward)
        if (arm.parent() != arm) linear.update(arm.parent().key, ctx.features, reward)
    }

    /** The arm with the best posterior mean on [network] (null before any evidence there). */
    fun best(network: String, now: Long): Pair<String, Double>? = thompson.arms(network, now, params.halfLifeMs)
        .filter { it.value.n >= 1.0 }
        .maxWithOrNull(compareBy<Map.Entry<String, ThompsonBook.Beta>>({ (it.value.a + 1) / (it.value.n + 2) }, { it.key.length }))
        ?.let { it.key to (it.value.a + 1) / (it.value.n + 2) }

    fun toJson(): JSONObject = JSONObject().put("params", params.toJson()).put("ts", thompson.toJson()).put("lin", linear.toJson())

    fun load(o: JSONObject?) {
        params = PolicyParams.fromJson(o?.optJSONObject("params"))
        thompson.load(o?.optJSONObject("ts"))
        linear.load(o?.optJSONObject("lin"))
    }

    fun reset() { thompson.clear(); linear.clear() }

    companion object {
        const val DEATH_WEIGHT = 2.0
        const val MIN_EVIDENCE_AGAINST = 3.0

        /** Logistic squash used by tests and the status line. */
        fun squash(x: Double) = 1.0 / (1.0 + exp(-x))
    }
}
