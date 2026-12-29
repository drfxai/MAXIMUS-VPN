package com.example.panels.servers.tunnel

import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts
import org.json.JSONObject

/**
 * Server-down alerts for Maximus Tunnel pairs, without Android: what to check, and when a run of failed
 * checks becomes an alert. A target alerts once per outage, after [THRESHOLD] failed checks in a row, and
 * says "back online" once when a check passes again after that alert. A target that could not be checked
 * (its Iran server did not answer, so nothing behind it could be tried) keeps its count unchanged.
 */
object TunnelAlertLogic {
    const val THRESHOLD = 3

    enum class Kind { IRAN, ABROAD, PANEL }

    /** One thing to reach: a server (by SSH) or a panel (by its port), named for the alert. */
    data class Target(val key: String, val kind: Kind, val label: String, val host: String, val port: Int)

    /** [ok] null: not checked this time. */
    data class Check(val target: Target, val ok: Boolean?)

    data class Entry(val fails: Int = 0, val alerted: Boolean = false, val label: String = "", val kind: Kind = Kind.IRAN)

    data class Outcome(val state: Map<String, Entry>, val down: List<Target>, val up: List<Target>)

    fun next(previous: Map<String, Entry>, checks: List<Check>, threshold: Int = THRESHOLD): Outcome {
        val state = mutableMapOf<String, Entry>()
        val down = mutableListOf<Target>()
        val up = mutableListOf<Target>()
        for (c in checks) {
            val old = previous[c.target.key] ?: Entry()
            val e = when (c.ok) {
                null -> old
                true -> {
                    if (old.alerted) up += c.target
                    Entry(0, false)
                }
                false -> {
                    val n = old.fails + 1
                    val alert = !old.alerted && n >= threshold
                    if (alert) down += c.target
                    Entry(n, old.alerted || alert)
                }
            }
            state[c.target.key] = e.copy(label = c.target.label, kind = c.target.kind)
        }
        // Targets that are gone (tunnel removed) are forgotten.
        return Outcome(state, down, up)
    }

    fun encode(state: Map<String, Entry>): String = JSONObject().apply {
        state.forEach { (k, e) -> put(k, JSONObject().put("f", e.fails).put("a", e.alerted).put("l", e.label).put("k", e.kind.name)) }
    }.toString()

    fun decode(text: String?): Map<String, Entry> = runCatching {
        val o = JSONObject(text ?: "{}")
        o.keys().asSequence().associateWith { k ->
            val e = o.getJSONObject(k)
            Entry(e.optInt("f"), e.optBoolean("a"), e.optString("l"), runCatching { Kind.valueOf(e.optString("k")) }.getOrDefault(Kind.IRAN))
        }
    }.getOrDefault(emptyMap())

    /**
     * What to check for every tunnel pair among [servers]: the Iran server (SSH from the phone), the server
     * abroad and each panel (x-ui, Hiddify) on either server, tried from the Iran server so a filtered route
     * from the phone abroad does not count as an outage.
     */
    fun targets(servers: List<ManagedServer>): Map<ManagedServer, List<Target>> = servers
        .filter { it.location == ServerLocation.IRAN && it.canSignIn }
        .mapNotNull { iran ->
            val spec = iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.let { TunnelSpec.fromSettings(it.settings) } ?: return@mapNotNull null
            val abroad = servers.firstOrNull { it.id == spec.abroadId } ?: return@mapNotNull null
            val list = mutableListOf(Target("srv:${iran.id}", Kind.IRAN, iran.displayName, iran.host, iran.sshPort))
            list += Target("srv:${abroad.id}", Kind.ABROAD, abroad.displayName, abroad.host, abroad.sshPort)
            for (s in listOf(iran, abroad)) {
                s.tools.filter { it.id == ServerToolCatalog.XUI || it.id == ServerToolCatalog.HIDDIFY }.forEach { t ->
                    val port = t.port ?: return@forEach
                    val host = if (s.id == iran.id) "127.0.0.1" else s.host
                    list += Target("panel:${s.id}:${t.id}", Kind.PANEL, "${s.displayName} · ${panelName(t.id)}", host, port)
                }
            }
            iran to list.filter { ToolScripts.HOST.matches(it.host) && !it.host.startsWith("-") && it.port in 1..65535 }
        }.toMap()

    private fun panelName(id: String) = if (id == ServerToolCatalog.XUI) "x-ui" else "Hiddify"

    /** Run on the Iran server: a TCP connect to each target behind it; prints `R <index> ok|no`. Changes nothing. */
    fun probeScript(targets: List<Target>): ToolScript {
        require(targets.size <= 32)
        val lines = targets.mapIndexed { i, t ->
            require(ToolScripts.HOST.matches(t.host) && !t.host.startsWith("-") && t.port in 1..65535)
            "probe $i '${t.host}' ${t.port}"
        }
        return ToolScripts.script(
            """
            probe() {
              if have timeout && have bash; then
                if timeout 6 bash -c "exec 3<>/dev/tcp/§2/§3" 2>/dev/null; then echo "R §1 ok"; else echo "R §1 no"; fi
              elif have nc; then
                if nc -z -w 6 "§2" "§3" 2>/dev/null; then echo "R §1 ok"; else echo "R §1 no"; fi
              else
                echo "R §1 unknown"
              fi
            }
            @@PROBES@@
            """,
            emptyList(), mapOf("PROBES" to lines.joinToString("\n").ifBlank { ":" }), mutating = false
        )
    }

    /** Reads [probeScript]'s output: index -> reached (null when it could not be tried). */
    fun parseProbes(output: String): Map<Int, Boolean?> = output.lineSequence().mapNotNull { line ->
        val p = line.trim().split(' ')
        if (p.size == 3 && p[0] == "R") p[1].toIntOrNull()?.let { it to when (p[2]) { "ok" -> true; "no" -> false; else -> null } } else null
    }.toMap()
}
