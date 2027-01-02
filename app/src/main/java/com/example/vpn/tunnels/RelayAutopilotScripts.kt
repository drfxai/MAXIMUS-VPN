package com.example.vpn.tunnels

import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts

/**
 * Owner-only control of maximus-autopilot on the owner's Iran relay, over the same pinned SSH session the Panels tab's
 * server management uses ([com.example.panels.servers.SshShell]). Every value is checked against a strict pattern before
 * it reaches a script; a unit is restarted only when the autopilot's own state names it for one of its paths.
 *
 * Files (see scripts/tunnel-autopilot/maximus-autopilot): `state.json` (read only), `pin` (one tag: preferred while it
 * is alive), `park` (one tag per line: held like a tier park, never the only live path), `bulk` (tags to bulk-test next).
 */
object RelayAutopilotScripts {
    const val RUN = "/run/maximus-autopilot"
    const val UNIT = "maximus-autopilot"
    private val TAG = Regex("^m-[a-z0-9][a-z0-9-]{0,39}$")
    private val UNIT_NAME = Regex("^[a-z0-9][a-z0-9@._-]{0,63}$")
    const val MAX_LOG_LINES = 400

    fun validTag(tag: String): Boolean = TAG.matches(tag)
    fun validUnit(unit: String): Boolean = UNIT_NAME.matches(unit) && !unit.contains("..")

    private fun tag(t: String): String = t.also { require(validTag(it)) { "Invalid path tag" } }

    /**
     * A read that changes nothing: the state file, the owner's park file and the autopilot's last [lines] journal lines,
     * each base64 so no line of them is mistaken for a progress line. AP=missing when the autopilot is not installed.
     */
    fun read(lines: Int = 60): ToolScript {
        require(lines in 10..MAX_LOG_LINES)
        return ToolScripts.script(
            """
            step 1
            if ! §SUDO test -d $RUN; then result AP missing; exit 0; fi
            result AP "§(systemctl is-active $UNIT 2>/dev/null || true)"
            result AP_STATE "§(§SUDO cat $RUN/state.json 2>/dev/null | base64 | tr -d '\n' || true)"
            result AP_PARK "§(§SUDO cat $RUN/park 2>/dev/null | base64 | tr -d '\n' || true)"
            result AP_LOG "§(§SUDO journalctl -u $UNIT -n $lines --no-pager -o short-iso 2>/dev/null | base64 | tr -d '\n' || true)"
            """,
            listOf("Read the autopilot"), mutating = false
        )
    }

    /** The last [lines] journal lines of one path's [unit] (base64, AP_UNIT_LOG). */
    fun unitLog(unit: String, lines: Int = 80): ToolScript {
        require(validUnit(unit) && lines in 10..MAX_LOG_LINES) { "Invalid unit" }
        return ToolScripts.script(
            """
            step 1
            result AP_UNIT_LOG "§(§SUDO journalctl -u '$unit' -n $lines --no-pager -o short-iso 2>/dev/null | base64 | tr -d '\n' || true)"
            """,
            listOf("Read the unit log"), mutating = false
        )
    }

    /** Prefer [tag] while it is alive; null removes the pin. */
    fun pin(tag: String?): ToolScript = ToolScripts.script(
        if (tag == null) "step 1\n§SUDO rm -f $RUN/pin\nresult PIN none"
        else "step 1\n§SUDO test -d $RUN || { echo 'The autopilot does not run on this server' >&2; exit 3; }\n" +
            "printf '%s\\n' '${tag(tag)}' | §SUDO tee $RUN/pin.tmp >/dev/null && §SUDO mv -f $RUN/pin.tmp $RUN/pin\nresult PIN '$tag'",
        listOf("Pin"), mutating = false
    )

    /** Park [tag] ([park] true) or release it. The autopilot keeps the only live path in use whatever the file says. */
    fun park(tag: String, park: Boolean): ToolScript {
        val t = tag(tag)
        val body = if (park) """
            step 1
            §SUDO test -d $RUN || { echo 'The autopilot does not run on this server' >&2; exit 3; }
            { §SUDO cat $RUN/park 2>/dev/null || true; printf '%s\n' '$t'; } | sort -u | §SUDO tee $RUN/park.tmp >/dev/null
            §SUDO mv -f $RUN/park.tmp $RUN/park
            result PARK '$t'
        """ else """
            step 1
            if §SUDO test -f $RUN/park; then
              { §SUDO grep -vx '$t' $RUN/park || true; } | §SUDO tee $RUN/park.tmp >/dev/null
              §SUDO mv -f $RUN/park.tmp $RUN/park
            fi
            result UNPARK '$t'
        """
        return ToolScripts.script(body, listOf(if (park) "Park" else "Unpark"), mutating = false)
    }

    /** Ask the autopilot to bulk-test [tags] next (one after another, in its own bulk thread). */
    fun bulk(tags: List<String>): ToolScript {
        require(tags.isNotEmpty() && tags.size <= 32)
        val list = tags.map(::tag).distinct().joinToString(" ")
        return ToolScripts.script(
            """
            step 1
            §SUDO test -d $RUN || { echo 'The autopilot does not run on this server' >&2; exit 3; }
            for t in $list; do printf '%s\n' "§t"; done | §SUDO tee -a $RUN/bulk >/dev/null
            result BULK queued
            """,
            listOf("Queue bulk tests"), mutating = false
        )
    }

    /** start / stop / restart one path's systemd [unit]; the caller passes only a unit the state names. */
    fun unit(unit: String, verb: String): ToolScript {
        require(validUnit(unit)) { "Invalid unit" }
        require(verb in setOf("start", "stop", "restart")) { "Invalid action" }
        return ToolScripts.script(
            """
            step 1
            §SUDO systemctl reset-failed '$unit' 2>/dev/null || true
            §SUDO systemctl $verb '$unit'
            result UNIT "§(systemctl is-active '$unit' 2>/dev/null || true)"
            """,
            listOf("${verb.replaceFirstChar { it.uppercase() }} $unit")
        )
    }

    /** Decodes one base64 result ([read]); empty on anything that is not base64. */
    fun decode(value: String?): String =
        if (value.isNullOrBlank()) "" else runCatching { String(java.util.Base64.getMimeDecoder().decode(value.trim()), Charsets.UTF_8) }
            .getOrDefault("")
}
