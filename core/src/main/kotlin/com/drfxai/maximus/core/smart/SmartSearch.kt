package com.drfxai.maximus.core.smart

import com.drfxai.maximus.core.engine.EngineBudgets
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.TunnelState

/**
 * The Smart Connect sheet for the desktop (the Android SmartConnectSheet): what the helper's Smart Connect session
 * planned, what it tried and how each try went. Everything comes from the helper's real status (its plan and its
 * attempts); nothing is estimated. Pure, so every state is unit tested.
 */
object SmartSearch {
    enum class Mode { SEARCHING, CONNECTED }

    /** The badges of the Android sheet (StageBadge). */
    enum class Badge { TESTING, VERIFIED, FAILED, WAITING, NOT_REACHED }

    /**
     * One row: [label] is the small box text (its 1-based place), [title] the method, [seconds] how long its try took
     * (null while it runs or when it was not tried), [budgetSeconds] the time it may take, [failureCode] why it failed.
     */
    data class Row(
        val label: String,
        val candidate: String,
        val title: String,
        val badge: Badge,
        val current: Boolean,
        val seconds: Long?,
        val budgetSeconds: Int?,
        val failureCode: String?,
    )

    data class Totals(val tested: Int, val verified: Int, val failed: Int)

    /** The view the status supports, or null when this session has no Smart Connect search to show. */
    fun mode(s: HelperStatus?): Mode? {
        if (s == null || !s.smart) return null
        return when {
            s.state == TunnelState.CONNECTED && s.attempts.any { it.ok } -> Mode.CONNECTED
            s.state == TunnelState.CONNECTING && (s.plan.isNotEmpty() || s.attempts.isNotEmpty()) -> Mode.SEARCHING
            else -> null
        }
    }

    fun totals(s: HelperStatus): Totals {
        val running = if (s.state == TunnelState.CONNECTING && s.current != null && s.attempts.none { it.candidate == s.current && it.ok }) 1 else 0
        return Totals(tested = s.attempts.size + running, verified = s.attempts.count { it.ok }, failed = s.attempts.count { !it.ok })
    }

    /**
     * Rows in the order things happened: the tries so far, then the one running now, then what the plan still holds
     * (waiting while searching, not reached once connected). A fallback the helper added (Psiphon over Lantern after
     * Psiphon) shows where it ran.
     */
    fun rows(s: HelperStatus): List<Row> {
        val out = ArrayList<Row>()
        val seen = HashSet<String>()
        fun budget(key: String): Int? = engineOf(key)?.let { EngineBudgets.seconds(it) }
        s.attempts.forEach { a ->
            if (!seen.add(a.candidate)) return@forEach
            out += Row("", a.candidate, a.label, if (a.ok) Badge.VERIFIED else Badge.FAILED, false, a.seconds, budget(a.candidate), a.failure?.code?.name)
        }
        val searching = s.state == TunnelState.CONNECTING
        val cur = s.current
        if (searching && cur != null && seen.add(cur)) {
            out += Row("", cur, s.currentLabel ?: s.plan.firstOrNull { it.candidate == cur }?.label ?: cur, Badge.TESTING, true, null, budget(cur), null)
        }
        s.plan.forEach { p ->
            if (!seen.add(p.candidate)) return@forEach
            out += Row("", p.candidate, p.label, if (searching) Badge.WAITING else Badge.NOT_REACHED, false, null, budget(p.candidate), null)
        }
        return out.mapIndexed { i, r -> r.copy(label = (i + 1).toString()) }
    }

    /** 0..1: how far down the plan the search is (the Android sheet's meter); null without a plan. */
    fun position(s: HelperStatus): Float? {
        val rows = rows(s)
        if (rows.isEmpty()) return null
        val done = rows.count { it.badge == Badge.VERIFIED || it.badge == Badge.FAILED }
        val running = if (rows.any { it.badge == Badge.TESTING }) 0.5f else 0f
        return ((done + running) / rows.size).coerceIn(0f, 1f)
    }

    /** The method that carried verified traffic, once connected. */
    fun found(s: HelperStatus): Row? = rows(s).firstOrNull { it.badge == Badge.VERIFIED }

    private fun engineOf(key: String): EngineId? =
        EngineId.fromKey(key) ?: EngineId.entries.firstOrNull { it.isChain && key.startsWith(it.key + ":") } ?: if (key.startsWith("node:") || key.startsWith(EngineId.NODE.key)) EngineId.NODE else null
}
