package com.example.vpn.agent

import com.example.vpn.netaware.ConnectBudget
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The operating parameters the agent tunes from what it observes, each inside hard bounds. Fixed, never tuned:
 * the 50 KB/s quality floor ([com.example.vpn.autopilot.QualityFloor]), the < 15 s failover target and the #468 strike
 * rules, the pinned-pick behaviour.
 *
 * @property raceWidth how many configs the first wave races in parallel at Connect ([ConnectBudget.MIN_RACE_WIDTH]..
 *   [ConnectBudget.MAX_RACE_WIDTH]).
 * @property standbyRefreshMs how often the warm standby is re-proved while connected ([MIN_STANDBY_MS]..[MAX_STANDBY_MS]).
 */
data class AgentTunables(
    val raceWidth: Int = ConnectBudget.RACE_WIDTH,
    val standbyRefreshMs: Long = DEFAULT_STANDBY_MS
) {
    fun clamp(): AgentTunables = copy(
        raceWidth = raceWidth.coerceIn(ConnectBudget.MIN_RACE_WIDTH, ConnectBudget.MAX_RACE_WIDTH),
        standbyRefreshMs = standbyRefreshMs.coerceIn(MIN_STANDBY_MS, MAX_STANDBY_MS)
    )

    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("w", raceWidth).put("s", standbyRefreshMs)

    companion object {
        const val DEFAULT_STANDBY_MS = 60_000L
        const val MIN_STANDBY_MS = 30_000L
        const val MAX_STANDBY_MS = 120_000L

        fun fromJson(o: org.json.JSONObject?): AgentTunables = if (o == null) AgentTunables() else
            AgentTunables(o.optInt("w", ConnectBudget.RACE_WIDTH), o.optLong("s", DEFAULT_STANDBY_MS)).clamp()
    }
}

/**
 * Moves [AgentTunables] per network from recent outcomes. Pure. One step per call at most (no jumps), always clamped.
 *
 * - race width: share of connect attempts that failed here recently: < 30 % → narrow (saves data and battery), ≥ 60 % →
 *   widest; in between the default.
 * - standby refresh: mid-session deaths per hour here: ≥ 1/h → re-prove every 30 s, ≥ 0.3/h → 45 s, none in a day with
 *   ≥ 5 good sessions → 90 s; otherwise 60 s.
 */
object ParameterTuner {
    data class Observed(val attempts: Int, val failures: Int, val deathsLastDay: Int, val hoursObserved: Double, val successesLastDay: Int)

    fun tune(current: AgentTunables, o: Observed): AgentTunables {
        val c = current.clamp()
        val wantWidth = when {
            o.attempts < MIN_ATTEMPTS -> c.raceWidth
            o.failures.toDouble() / o.attempts >= 0.6 -> ConnectBudget.MAX_RACE_WIDTH
            o.failures.toDouble() / o.attempts < 0.3 -> ConnectBudget.MIN_RACE_WIDTH
            else -> ConnectBudget.RACE_WIDTH
        }
        val width = c.raceWidth + Integer.signum(wantWidth - c.raceWidth)
        val perHour = if (o.hoursObserved <= 0.0) 0.0 else o.deathsLastDay / o.hoursObserved
        val wantStandby = when {
            perHour >= 1.0 -> 30_000L
            perHour >= 0.3 -> 45_000L
            o.deathsLastDay == 0 && o.successesLastDay >= 5 -> 90_000L
            else -> AgentTunables.DEFAULT_STANDBY_MS
        }
        // One step of at most 15 s toward the target.
        val delta = (wantStandby - c.standbyRefreshMs).coerceIn(-STANDBY_STEP_MS, STANDBY_STEP_MS)
        return AgentTunables(width, c.standbyRefreshMs + delta).clamp()
    }

    const val MIN_ATTEMPTS = 6
    const val STANDBY_STEP_MS = 15_000L
}

/**
 * The agent's self-upgrade: every so often it replays its own recent journal through candidate [PolicyParams] (offline,
 * on the phone) and adopts a candidate only when it predicts outcomes clearly better (Brier score, [ADOPT_MARGIN]). After an
 * upgrade it watches live predictions; if they get worse than the replay promised ([ROLLBACK_MARGIN]) over
 * [GUARD_OUTCOMES] outcomes, it rolls back. Every version change is journalled (never deleted). Pure.
 */
class PolicyUpgrader {
    data class Sample(val network: String, val arm: AgentArm, val features: DoubleArray, val reward: Double, val at: Long, val death: Boolean)
    data class Decision(val params: PolicyParams, val brier: Double, val baseline: Double, val reason: String)

    private var guard: Guard? = null
    private data class Guard(val previous: PolicyParams, val promised: Double, var n: Int = 0, var sq: Double = 0.0)

    /** Brier score of [params] replayed over [samples] (chronological): predict the mean, then learn. */
    fun replay(params: PolicyParams, samples: List<Sample>): Double {
        if (samples.isEmpty()) return Double.NaN
        val policy = AgentPolicy(params.copy(exploration = 0.0), java.util.Random(7))
        var sq = 0.0
        samples.forEach { s ->
            val ctx = AgentContext(s.network, s.features, 0)
            val m = policy.estimate(ctx, s.arm, s.at, sample = false).mean
            sq += (m - s.reward) * (m - s.reward)
            policy.learn(ctx, s.arm, s.reward, s.at, s.death)
        }
        return sq / samples.size
    }

    fun candidates(p: PolicyParams): List<PolicyParams> = listOf(
        p.copy(halfLifeMs = p.halfLifeMs / 2), p.copy(halfLifeMs = p.halfLifeMs * 2),
        p.copy(priorStrength = p.priorStrength / 2), p.copy(priorStrength = p.priorStrength * 2),
        p.copy(halfLifeMs = p.halfLifeMs / 2, priorStrength = p.priorStrength * 2),
        p.copy(halfLifeMs = p.halfLifeMs * 2, priorStrength = p.priorStrength / 2)
    ).map { it.clamp() }.filter { it != p }.distinct()

    /** Exploration fades as evidence grows: 0.5 / sqrt(1 + outcomes / 50), within 0.1..0.5. */
    fun exploration(outcomes: Int): Double = (0.5 / sqrt(1.0 + outcomes / 50.0)).coerceIn(0.1, 0.5)

    /** A better version of [current] learned from [samples], or null (keep). */
    fun propose(current: PolicyParams, samples: List<Sample>): Decision? {
        if (samples.size < MIN_SAMPLES) return null
        val base = replay(current, samples)
        val best = candidates(current).map { it to replay(it, samples) }.filter { !it.second.isNaN() }.minByOrNull { it.second }
        val explore = exploration(samples.size)
        if (best != null && best.second < base * (1 - ADOPT_MARGIN)) {
            val next = best.first.copy(version = current.version + 1, exploration = explore).clamp()
            guard = Guard(current, best.second)
            return Decision(next, best.second, base, "replay Brier ${fmt(base)} → ${fmt(best.second)} over ${samples.size} outcomes")
        }
        if (abs(explore - current.exploration) >= 0.05)
            return Decision(current.copy(version = current.version + 1, exploration = explore).clamp(), base, base,
                "exploration ${fmt(current.exploration)} → ${fmt(explore)} (${samples.size} outcomes)")
        return null
    }

    /**
     * One live outcome after an upgrade: predicted [mean] vs actual [reward]. Returns the parameters to roll back to when
     * the live Brier score over [GUARD_OUTCOMES] is worse than promised by more than [ROLLBACK_MARGIN]; null otherwise.
     */
    fun observe(mean: Double, reward: Double, current: PolicyParams): PolicyParams? {
        val g = guard ?: return null
        g.n++
        g.sq += (mean - reward) * (mean - reward)
        if (g.n < GUARD_OUTCOMES) return null
        guard = null
        val live = g.sq / g.n
        return if (live > g.promised * (1 + ROLLBACK_MARGIN) + 0.01) g.previous.copy(version = current.version + 1) else null
    }

    val guarding: Boolean get() = guard != null

    companion object {
        const val MIN_SAMPLES = 50
        const val ADOPT_MARGIN = 0.02
        const val ROLLBACK_MARGIN = 0.10
        const val GUARD_OUTCOMES = 40
        private fun fmt(d: Double) = "%.3f".format(java.util.Locale.US, d)
    }
}
