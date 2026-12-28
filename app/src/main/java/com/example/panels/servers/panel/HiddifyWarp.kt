package com.example.panels.servers.panel

import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts

/**
 * The endpoint Hiddify's server-side WARP dials. HiddifyPanel has no setting or API for it, so it is
 * read and changed over SSH in Hiddify's own WARP files:
 *  - usque (MASQUE, Hiddify 14.5+): `data/services/warp/usque/config.json`, keys `endpoint_v4` and
 *    `endpoint_h2_v4` (the HTTP/2 fallback); unit `hiddify-warp`.
 *  - WireGuard (older releases): `data/services/warp/wireguard/wgcf-profile.conf`, `Endpoint = ip:port`;
 *    unit `wg-quick@warp`.
 *
 * Candidates are tried one at a time: the old file is kept, the endpoint is written, WARP restarts
 * and Cloudflare's trace through the `warp` interface must say `warp=on` (or `plus`) within 20 s.
 * The first candidate that works stays; when none does, the old file and endpoint come back.
 * Nothing is changed while WARP is off in Hiddify.
 */
object HiddifyWarp {
    enum class Engine { USQUE, WIREGUARD, NONE }

    data class State(val engine: Engine, val endpoint: String, val serviceActive: Boolean, val trace: String) {
        val working: Boolean get() = trace == "on" || trace == "plus"
    }

    data class Attempt(val ip: String, val ok: Boolean, val millis: Int)

    data class Outcome(val winner: String?, val attempts: List<Attempt>, val reverted: Boolean, val state: State)

    /** Cloudflare's published MASQUE endpoints (usque defaults). */
    val MASQUE_DEFAULTS = listOf("162.159.198.1", "162.159.198.2")
    /** WARP WireGuard endpoints (engage.cloudflareclient.com and its siblings). */
    val WIREGUARD_DEFAULTS = listOf("162.159.192.1", "162.159.193.1", "162.159.195.1", "188.114.96.1")
    const val MAX_CANDIDATES = 6

    private val IPV4 = Regex("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}")

    fun defaults(engine: Engine): List<String> = if (engine == Engine.WIREGUARD) WIREGUARD_DEFAULTS else MASQUE_DEFAULTS

    /** Public IPv4 addresses from free text (commas, spaces, lines; an `:port` is dropped), at most [MAX_CANDIDATES]. */
    fun candidates(text: String): List<String> = text.split(Regex("[\\s,;]+"))
        .map { it.trim().substringBefore(':') }
        .filter { it.matches(IPV4) && isPublic(it) }
        .distinct()
        .take(MAX_CANDIDATES)

    internal fun isPublic(ip: String): Boolean {
        val o = ip.split('.').map { it.toInt() }
        return when {
            o[0] == 0 || o[0] == 10 || o[0] == 127 || o[0] >= 224 -> false
            o[0] == 100 && o[1] in 64..127 -> false
            o[0] == 169 && o[1] == 254 -> false
            o[0] == 172 && o[1] in 16..31 -> false
            o[0] == 192 && o[1] == 168 -> false
            else -> true
        }
    }

    private const val DIR = HiddifyScripts.DIR

    private val DETECT = """
        U=$DIR/data/services/warp/usque/config.json
        W=$DIR/data/services/warp/wireguard/wgcf-profile.conf
        engine=none; unit=''; file=''
        if §SUDO test -f "§U"; then engine=usque; unit=hiddify-warp; file="§U"
        elif §SUDO test -f "§W"; then engine=wireguard; unit=wg-quick@warp; file="§W"; fi
        read_ep() {
          case "§engine" in
            usque) §SUDO python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("endpoint_v4") or "")' "§file" 2>/dev/null | head -n1 | tr -cd '0-9.' ;;
            wireguard) §SUDO sed -n 's/^[[:space:]]*Endpoint[[:space:]]*=[[:space:]]*//p' "§file" | head -n1 | tr -cd '0-9A-Za-z.:-' ;;
          esac
        }
        trace() { timeout 12 curl -s --interface warp --connect-timeout 4 --max-time 8 https://www.cloudflare.com/cdn-cgi/trace 2>/dev/null | sed -n 's/^warp=//p' | head -n1 | tr -cd 'a-z' || true; }
        report() {
          result ENGINE "§engine"
          result ENDPOINT "§(read_ep || true)"
          if [ -n "§unit" ]; then result SERVICE "§(systemctl is-active "§unit" 2>/dev/null || true)"; else result SERVICE none; fi
          t=§(trace); result TRACE "§{t:-off}"
        }
    """.trimIndent()

    /** Read-only: which WARP backend Hiddify runs, its endpoint and whether traffic goes through it. */
    fun readScript(): ToolScript = ToolScripts.script(
        """
        step 1
        if ! §SUDO test -d $DIR; then echo 'Hiddify is not installed' >&2; exit 53; fi
        @@DETECT@@
        report
        """,
        listOf("Read Hiddify WARP"), mapOf("DETECT" to DETECT), mutating = false
    )

    /** Tries [ips] in order (validated here again) and keeps the first that carries WARP traffic. */
    fun tryScript(ips: List<String>): ToolScript {
        val list = ips.filter { it.matches(IPV4) && isPublic(it) }.distinct().take(MAX_CANDIDATES)
        require(list.isNotEmpty()) { "Enter at least one public IPv4 endpoint" }
        return ToolScripts.script(
            """
            step 1
            if ! §SUDO test -d $DIR; then echo 'Hiddify is not installed' >&2; exit 53; fi
            @@DETECT@@
            if [ "§engine" = none ]; then echo 'WARP is not set up in Hiddify on this server' >&2; exit 60; fi
            if ! systemctl is-active --quiet "§unit"; then echo 'WARP is off in Hiddify. Turn it on in the panel first.' >&2; exit 61; fi
            bak="§file.maximus-bak"
            §SUDO cp -p -- "§file" "§bak"
            set_ep() {
              case "§engine" in
                usque) §SUDO python3 - "§file" "§1" <<'SET_EP'
            import json, os, sys
            path, ip = sys.argv[1], sys.argv[2]
            with open(path) as f:
                d = json.load(f)
            d["endpoint_v4"] = ip
            if d.get("endpoint_h2_v4"):
                d["endpoint_h2_v4"] = ip
            tmp = path + ".maximus-tmp"
            with open(tmp, "w") as f:
                json.dump(d, f, indent=2)
            os.chmod(tmp, os.stat(path).st_mode & 0o777)
            os.replace(tmp, path)
            SET_EP
                ;;
                wireguard)
                  port=§(§SUDO sed -n 's/^[[:space:]]*Endpoint[[:space:]]*=[[:space:]]*//p' "§bak" | head -n1 | sed 's/.*://' | tr -cd '0-9')
                  §SUDO sed -i -E "s/^[[:space:]]*Endpoint[[:space:]]*=.*/Endpoint = §1:§{port:-2408}/" "§file" ;;
              esac
            }
            works() {
              i=0
              while [ "§i" -lt 4 ]; do
                sleep 5; i=§((i + 1))
                case "§(trace)" in on|plus) return 0;; esac
              done
              return 1
            }
            step 2
            winner=''; n=0
            for ip in @@IPS@@; do
              n=§((n + 1))
              start=§(date +%s%N)
              set_ep "§ip"
              §SUDO systemctl restart "§unit" || true
              if works; then
                ms=§(( (§(date +%s%N) - start) / 1000000 ))
                result "TRY_§n" "§ip:ok:§ms"; winner="§ip"; break
              fi
              ms=§(( (§(date +%s%N) - start) / 1000000 ))
              result "TRY_§n" "§ip:fail:§ms"
            done
            step 3
            if [ -z "§winner" ]; then
              §SUDO cp -p -- "§bak" "§file"
              §SUDO systemctl restart "§unit" || true
              sleep 5
              result REVERTED 1
            else
              result WINNER "§winner"
            fi
            §SUDO rm -f -- "§bak"
            report
            """,
            listOf("Read Hiddify WARP", "Try endpoints", "Check WARP"),
            mapOf("DETECT" to DETECT, "IPS" to list.joinToString(" "))
        )
    }

    fun parseState(r: Map<String, String>): State = State(
        engine = when (r["ENGINE"]) { "usque" -> Engine.USQUE; "wireguard" -> Engine.WIREGUARD; else -> Engine.NONE },
        endpoint = r["ENDPOINT"].orEmpty().filter { it.isLetterOrDigit() || it == '.' || it == ':' || it == '-' }.take(64),
        serviceActive = r["SERVICE"] == "active",
        trace = r["TRACE"].orEmpty().filter { it in 'a'..'z' }.take(8).ifBlank { "off" }
    )

    fun parseOutcome(r: Map<String, String>): Outcome {
        val attempts = (1..MAX_CANDIDATES).mapNotNull { n ->
            val parts = r["TRY_$n"]?.split(':') ?: return@mapNotNull null
            if (parts.size != 3 || !parts[0].matches(IPV4)) return@mapNotNull null
            Attempt(parts[0], parts[1] == "ok", parts[2].toIntOrNull()?.coerceAtLeast(0) ?: 0)
        }
        val winner = r["WINNER"]?.takeIf { it.matches(IPV4) }
        return Outcome(winner, attempts, r["REVERTED"] == "1", parseState(r))
    }
}
