package com.example.manager.core

/**
 * Background health checks of the user's saved servers and deployed panels. Only the decision logic
 * lives here (testable on the JVM); the Android worker runs the checks and posts the notifications.
 */
object MmHealth {
    /** One check: [key] is stable per server or panel ("srv:<id>", "cf:<account>/<script>"). */
    data class Check(val key: String, val label: String, val ok: Boolean, val reason: String = "")

    /** Failures in a row before an alert, so one dropped mobile connection does not raise one. */
    const val FAILS_TO_ALERT = 2

    data class Outcome(
        /** Consecutive failures per key after this round. */
        val fails: Map<String, Int>,
        /** Checks that just reached [FAILS_TO_ALERT]: alert now. */
        val alerts: List<Check>,
        /** Checks that were alerted and pass again: clear their notification. */
        val recovered: List<Check>
    )

    fun next(previous: Map<String, Int>, checks: List<Check>): Outcome {
        val fails = mutableMapOf<String, Int>()
        val alerts = mutableListOf<Check>()
        val recovered = mutableListOf<Check>()
        for (c in checks) {
            val before = previous[c.key] ?: 0
            if (c.ok) {
                if (before >= FAILS_TO_ALERT) recovered += c
            } else {
                val n = before + 1
                fails[c.key] = n
                if (n == FAILS_TO_ALERT) alerts += c
            }
        }
        return Outcome(fails, alerts, recovered)
    }

    private val UNIT = Regex("^[A-Za-z0-9@._-]{1,80}$")

    /** A read-only script: prints `MM_DOWN <unit>` for each unit of [units] that is not active, then `MM_OK`. */
    fun serverScript(units: Collection<String>): String {
        val safe = units.filter(UNIT::matches).distinct()
        if (safe.isEmpty()) return "echo MM_OK"
        return "for u in ${safe.joinToString(" ")}; do systemctl is-active --quiet \"\$u\" || echo \"MM_DOWN \$u\"; done; echo MM_OK"
    }

    /** Units the script reported down, or null when the script did not finish (treated as a failure). */
    fun downUnits(output: String): List<String>? {
        val lines = output.lines().map { it.trim() }
        if ("MM_OK" !in lines) return null
        return lines.filter { it.startsWith("MM_DOWN ") }.map { it.removePrefix("MM_DOWN ").trim() }
    }

    fun serverKey(server: MmServer) = "srv:${server.id}"
    fun panelKey(deploy: MmCloudflareDeploy) = "cf:${deploy.accountId}/${deploy.scriptName}"
}
