package com.example.panels.servers.tunnel

import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts
import java.security.MessageDigest

/**
 * Day-to-day operations of a running Maximus Tunnel, for the dashboard: a quick read of both servers
 * (load, memory, traffic, watchdog, rotation) that sends nothing through the tunnel, a speed test
 * through the tunnel, logs by source, and backups of the tunnel's files on each server. Under the same
 * rules as [TunnelScripts]: every value is checked before it reaches a script, reads take no lock.
 */
object TunnelOps {
    /** Server-side backups live next to root's home, one archive each. */
    const val BACKUP_GLOB = "/root/maximus-backup-"
    const val MAX_SERVER_BACKUPS = 10
    private val BACKUP_NAME = Regex("^maximus-backup-[0-9]{8}-[0-9]{6}(-[a-z]{1,12})?\\.tar\\.gz$")

    /** What a server backup holds: the tunnel's own files on that server and nothing else. */
    val BACKUP_PATHS = listOf(
        "etc/maximus/tunnel", "etc/maximus/tunnel-web", "etc/backpack",
        "etc/systemd/system/maximus-tunnel.service", "etc/systemd/system/maximus-tunnel-hy.service",
        "etc/systemd/system/maximus-tunnel-rotate.service", "etc/systemd/system/maximus-tunnel-rotate.timer",
        "etc/systemd/system/maximus-tunnel-watch.service", "etc/systemd/system/maximus-tunnel-watch.timer",
        "etc/systemd/system/maximus-tunnel-web.service",
        "etc/systemd/system/backpack-maximus-bp.service", "etc/systemd/system/backpack-maximus-bp-backup.service",
        "usr/local/lib/maximus/tunnel-rotate", "usr/local/lib/maximus/tunnel-watch"
    )

    fun validBackupName(name: String): Boolean = BACKUP_NAME.matches(name)

    // ---------------------------------------------------------------- quick metrics (read-only)

    /**
     * The server's own numbers: TIME, SYS_CPU (percent over one second), SYS_CORES, SYS_LOAD,
     * SYS_MEM (total and available kB), SYS_DISK (total and free kB of /), SYS_UPTIME (s),
     * SYS_NET (rx and tx bytes of every real interface).
     */
    private val SYSTEM_BLOCK = """
        result TIME "§(date +%s)"
        c1=§(awk '/^cpu /{print §2+§3+§4+§5+§6+§7+§8+§9, §5+§6}' /proc/stat)
        sleep 1
        c2=§(awk '/^cpu /{print §2+§3+§4+§5+§6+§7+§8+§9, §5+§6}' /proc/stat)
        result SYS_CPU "§(echo "§c1 §c2" | awk '{t = §3 - §1; i = §4 - §2; if (t > 0) printf "%d", (t - i) * 100 / t; else print 0}')"
        result SYS_CORES "§(nproc 2>/dev/null || echo 1)"
        result SYS_LOAD "§(cut -d' ' -f1-3 /proc/loadavg)"
        result SYS_MEM "§(awk '/^MemTotal:/{t = §2} /^MemAvailable:/{a = §2} END {print t, a}' /proc/meminfo)"
        result SYS_DISK "§(df -Pk / 2>/dev/null | awk 'NR == 2 {print §2, §4}')"
        result SYS_UPTIME "§(cut -d. -f1 /proc/uptime)"
        result SYS_NET "§(awk -F'[: ]+' 'NR > 2 { n = §2; if (n == "") n = §1; if (n != "lo" && n !~ /^(docker|veth|br-)/) { rx += §3; tx += §11 } } END {printf "%.0f %.0f", rx, tx}' /proc/net/dev)"
    """.trimIndent()

    /**
     * A read of one tunnel server that sends nothing through the tunnel: [SYSTEM_BLOCK], the units,
     * and on the Iran server the traffic counters, the balancer's pick, one request through the
     * balancer (WATCH_MS), the watchdog's state and restart times, when the ports last moved, and
     * the web panel and BackPack units.
     */
    fun metrics(role: String): ToolScript {
        require(role == TunnelSpec.ROLE_IRAN || role == TunnelSpec.ROLE_ABROAD)
        val iran = role == TunnelSpec.ROLE_IRAN
        return ToolScripts.script(
            """
            step 1
            @@SYSTEM@@
            for u in maximus-tunnel maximus-tunnel-hy maximus-spoof maximus-tunnel-web backpack-maximus-bp backpack-maximus-bp-backup; do
              st=§(systemctl is-active §u 2>/dev/null || true)
              if [ "§st" != active ] && ! systemctl is-enabled --quiet §u 2>/dev/null; then st=off; fi
              result "SVC_§u" "§st"
            done
            D=${TunnelScripts.DIR}
            if §SUDO test -f "§D/ports"; then result ROTATED "§(§SUDO stat -c %Y "§D/ports" 2>/dev/null || echo 0)"; fi
            if [ ${if (iran) 1 else 0} = 1 ]; then
              API=§(§SUDO sed -n 's/^API=//p' "§D/rotate.env" 2>/dev/null || true)
              if [ -n "§API" ] && §SUDO grep -q StatsService "§D/conf.d/${TunnelConfigs.API_FILE}" 2>/dev/null; then
                ${TunnelScripts.BIN}/xray api statsquery --server="127.0.0.1:§API" 2>/dev/null | awk -F'"' '
                  /"name"/ { n = §4; v[n] = 0; o[++k] = n }
                  /"value"/ { x = §3; gsub(/[^0-9]/, "", x); v[n] = x }
                  END { for (i = 1; i <= k; i++) { split(o[i], a, ">>>"); t[a[2]] = 1; if (a[4] == "uplink") u[a[2]] = v[o[i]]; else d[a[2]] = v[o[i]] }
                        for (g in t) if (g ~ /^(t-|fw-)/) printf "%s %d %d\n", g, u[g], d[g] }' | while read -r g up dn; do
                  result "TRAFFIC_§g" "§up:§dn"
                done
              fi
              if [ -n "§API" ] && §SUDO grep -q RoutingService "§D/conf.d/${TunnelConfigs.API_FILE}" 2>/dev/null; then
                result BALANCER "§(${TunnelScripts.BIN}/xray api bi --server="127.0.0.1:§API" abroad 2>/dev/null | grep -o 't-[a-z0-9-]*' | head -n1 || true)"
              fi
              WP=§(§SUDO sed -n 's/^PORT=//p' "§D/watch.env" 2>/dev/null || true)
              if [ -n "§WP" ]; then
                r=§(curl -s -o /dev/null -w '%{http_code} %{time_total}' --max-time 10 -x "socks5h://127.0.0.1:§WP" ${TunnelConfigs.PROBE_URL} 2>/dev/null || true)
                if [ "§(echo "§r" | awk '{print §1}')" = 204 ]; then result WATCH_MS "§(echo "§r" | awk '{printf "%d", §2 * 1000}')"; else result WATCH_MS fail; fi
              fi
            fi
            if §SUDO test -f "§D/watch.env"; then
              result WATCH "§(cat /run/maximus-tunnel-watch/last 2>/dev/null || echo waiting)"
              result WATCH_EVENTS "§(tr '\n' ' ' < /run/maximus-tunnel-watch/restarts 2>/dev/null || true)"
              result FAILOVER "§(cat /run/maximus-tunnel-watch/failover 2>/dev/null || true)"
            fi
            """,
            listOf("Read the server"), mapOf("SYSTEM" to SYSTEM_BLOCK), mutating = false
        )
    }

    // ---------------------------------------------------------------- speed test

    /** Bytes the speed test downloads through each tested path (uploads are half). */
    val SPEED_SIZES = listOf(5_000_000, 10_000_000, 25_000_000)
    const val SPEED_DOWN_URL = "https://speed.cloudflare.com/__down?bytes="
    const val SPEED_UP_URL = "https://speed.cloudflare.com/__up"

    val SPEED_STEPS = listOf("Through the balancer", "Each path")

    /**
     * A speed test from the Iran server, Kariz-style: latency idle (median of five requests),
     * download, latency while the download runs (median), upload. Through the balancer's loopback
     * SOCKS door (the watchdog's port) and, with [perPath], through each path alone with a short-lived
     * Xray that uses only that path (as the status check does). Results: ST_<tag or balancer> =
     * `idle:<ms>,loaded:<ms>,down:<bit/s>,up:<bit/s>` (a dash for what failed) or `fail:<reason>`.
     */
    fun speedTest(perPath: Boolean, bytes: Int): ToolScript {
        require(bytes in SPEED_SIZES) { "Invalid speed test size" }
        return ToolScripts.script(
            """
            step 1
            have curl || pkg_install curl ca-certificates
            D=${TunnelScripts.DIR}
            lat() {
              r=§(curl -s -o /dev/null -w '%{http_code} %{time_total}' --max-time 8 -x "socks5h://127.0.0.1:§1" ${TunnelConfigs.PROBE_URL} 2>/dev/null || true)
              if [ "§(echo "§r" | awk '{print §1}')" = 204 ]; then echo "§r" | awk '{printf "%d\n", §2 * 1000}'; fi
            }
            median() { sort -n | awk '{a[NR] = §1} END { if (NR) print a[int((NR + 1) / 2)]; else print "-" }'; }
            measure() {
              idle=§(for i in 1 2 3 4 5; do lat "§1"; done | median)
              if [ "§idle" = - ]; then result "ST_§2" "fail:no-answer"; return 0; fi
              lf=§(mktemp)
              ( while :; do lat "§1" >> "§lf" || true; sleep 0.5; done ) &
              lp=§!
              d=§(curl -s -o /dev/null -w '%{speed_download} %{size_download}' --max-time 25 -x "socks5h://127.0.0.1:§1" "${SPEED_DOWN_URL}$bytes" 2>/dev/null || true)
              kill "§lp" 2>/dev/null || true; wait "§lp" 2>/dev/null || true
              loaded=§(median < "§lf"); rm -f "§lf"
              down=§(echo "§d" | awk '{ if (§2 > 0) printf "%d", §1 * 8; else print "-" }')
              up=§(head -c ${bytes / 2} /dev/zero | curl -s -o /dev/null -w '%{speed_upload}' --max-time 25 -x "socks5h://127.0.0.1:§1" \
                -H 'Content-Type: application/octet-stream' --data-binary @- ${SPEED_UP_URL} 2>/dev/null || true)
              up=§(echo "§up" | awk '{ if (§1 > 0) printf "%d", §1 * 8; else print "-" }')
              [ -n "§down" ] || down=-
              [ -n "§up" ] || up=-
              result "ST_§2" "idle:§idle,loaded:§loaded,down:§down,up:§up"
            }
            WP=§(§SUDO sed -n 's/^PORT=//p' "§D/watch.env" 2>/dev/null || true)
            if [ -n "§WP" ]; then measure "§WP" balancer; else result ST_balancer "fail:no-watchdog"; fi
            step 2
            if [ ${if (perPath) 1 else 0} = 1 ]; then
              work=§(mktemp -d)
              pid=""
              trap 'if [ -n "§pid" ]; then kill "§pid" 2>/dev/null || true; fi; rm -rf "§work"' EXIT
              i=0
              for f in §(§SUDO sh -c 'ls §D/conf.d/2*-t-*.json §D/conf.d/30-t-hy2.json §D/conf.d/35-t-*.json 2>/dev/null' || true); do
                tag=§(basename "§f" .json | sed 's/^[0-9]*-//')
                i=§((i + 1))
                port=§((39500 + (§§ % 200) * 2 + i))
                rm -rf "§work/c"; mkdir -p "§work/c"
                printf '{"inbounds":[{"listen":"127.0.0.1","port":%s,"protocol":"socks","settings":{"udp":false}}]}\n' "§port" > "§work/c/00-in.json"
                §SUDO cat "§f" > "§work/c/10-out.json"
                ${TunnelScripts.BIN}/xray run -confdir "§work/c" >/dev/null 2>&1 &
                pid=§!
                n=0
                if have ss; then
                  while [ §n -lt 25 ] && ! ss -Hlnt "sport = :§port" 2>/dev/null | grep -q .; do sleep 0.2; n=§((n + 1)); done
                else sleep 1; fi
                measure "§port" "§tag"
                kill "§pid" 2>/dev/null || true; wait "§pid" 2>/dev/null || true; pid=""
              done
            fi
            """,
            SPEED_STEPS, mutating = false
        )
    }

    // ---------------------------------------------------------------- logs

    /** Where logs come from: each maps to fixed journal units. */
    enum class LogSource(val id: String, val units: List<String>) {
        TUNNEL("tunnel", listOf("maximus-tunnel", "maximus-tunnel-hy", "maximus-spoof")),
        WATCHDOG("watchdog", listOf("maximus-tunnel-watch")),
        ROTATION("rotation", listOf("maximus-tunnel-rotate")),
        WEB("web", listOf("maximus-tunnel-web")),
        BACKPACK("backpack", listOf("backpack-maximus-bp", "backpack-maximus-bp-backup"));

        companion object { fun byId(id: String?) = entries.firstOrNull { it.id == id } }
    }

    fun logs(source: LogSource, lines: Int = 120): ToolScript {
        require(lines in 10..500)
        return ToolScripts.script(
            "step 1\n§SUDO journalctl ${source.units.joinToString(" ") { "-u $it" }} -n $lines --no-pager -o short-iso 2>&1 | tail -n $lines",
            listOf("Read logs"), mutating = false
        )
    }

    // ---------------------------------------------------------------- server backups

    /** Lists the server's backups: BK_<n> = `name size mtime`. */
    fun listBackups(): ToolScript = ToolScripts.script(
        """
        step 1
        n=0
        for f in §(§SUDO sh -c 'ls -1t ${BACKUP_GLOB}*.tar.gz 2>/dev/null' || true); do
          n=§((n + 1))
          result "BK_§n" "§(basename "§f") §(§SUDO stat -c '%s %Y' "§f")"
        done
        result BACKUPS "§n"
        """,
        listOf("List backups"), mutating = false
    )

    /**
     * Saves the tunnel's files on this server ([BACKUP_PATHS] that exist) to /root, readable by root
     * only, and keeps the newest [MAX_SERVER_BACKUPS]. Result: BACKUP=<name>.
     */
    fun createBackup(tag: String = ""): ToolScript {
        require(tag.isEmpty() || tag.matches(Regex("[a-z]{1,12}"))) { "Invalid backup tag" }
        val suffix = if (tag.isEmpty()) "" else "-$tag"
        return ToolScripts.script(
            """
            step 1
            name="maximus-backup-§(date -u +%Y%m%d-%H%M%S)$suffix.tar.gz"
            list=""
            for p in ${BACKUP_PATHS.joinToString(" ")}; do
              if §SUDO test -e "/§p"; then list="§list §p"; fi
            done
            [ -n "§list" ] || { echo 'Nothing of the tunnel to back up on this server' >&2; exit 60; }
            # shellcheck disable=SC2086
            ( umask 077; §SUDO tar -czf "/root/§name" -C / §list )
            §SUDO chmod 600 "/root/§name"
            §SUDO sh -c 'ls -1t ${BACKUP_GLOB}*.tar.gz 2>/dev/null | tail -n +${MAX_SERVER_BACKUPS + 1} | xargs -r rm -f'
            result BACKUP "§name"
            """,
            listOf("Back up the tunnel")
        )
    }

    fun deleteBackup(name: String): ToolScript {
        require(validBackupName(name)) { "Invalid backup name" }
        return ToolScripts.script(
            "step 1\n§SUDO rm -f \"/root/$name\"\nresult DELETED \"$name\"",
            listOf("Delete the backup")
        )
    }

    /**
     * Puts a server backup back: every member must be one of [BACKUP_PATHS] (no other path, no
     * `..`), the current files are saved as a `-before` backup first, then the tunnel's units are
     * stopped, the files replaced and the units that are enabled started again.
     */
    fun restoreBackup(name: String): ToolScript {
        require(validBackupName(name)) { "Invalid backup name" }
        return ToolScripts.script(
            """
            step 1
            f="/root/$name"
            §SUDO test -f "§f" || { echo 'That backup is not on this server' >&2; exit 61; }
            bad=§(§SUDO tar -tzf "§f" | grep -Ev '^(${BACKUP_PATHS.joinToString("|") { it.replace(".", "\\.") }})(/.*)?$' || true)
            case "§(§SUDO tar -tzf "§f")" in *..*) bad="§bad .." ;; esac
            [ -z "§bad" ] || { echo "The backup holds files outside the tunnel; refusing to restore it" >&2; exit 62; }
            step 2
            list=""
            for p in ${BACKUP_PATHS.joinToString(" ")}; do if §SUDO test -e "/§p"; then list="§list §p"; fi; done
            if [ -n "§list" ]; then
              ( umask 077; §SUDO tar -czf "/root/maximus-backup-§(date -u +%Y%m%d-%H%M%S)-before.tar.gz" -C / §list )
            fi
            units="maximus-tunnel maximus-tunnel-hy maximus-tunnel-web backpack-maximus-bp backpack-maximus-bp-backup"
            §SUDO systemctl stop §units maximus-tunnel-rotate.timer maximus-tunnel-watch.timer >/dev/null 2>&1 || true
            §SUDO rm -rf ${TunnelScripts.DIR}
            §SUDO tar -xzf "§f" -C /
            §SUDO systemctl daemon-reload
            for u in §units maximus-tunnel-rotate.timer maximus-tunnel-watch.timer; do
              if systemctl is-enabled --quiet "§u" 2>/dev/null; then §SUDO systemctl restart "§u" >/dev/null 2>&1 || true; fi
            done
            result RESTORED "$name"
            """,
            listOf("Check the backup", "Put it back")
        )
    }
}

/**
 * The tunnel's web panel on the Iran server (python3 standard library only, see
 * assets/tunnel-web/panel.py). Bound to 127.0.0.1 unless public; the sign-in token is made on the
 * phone and only its SHA-256 reaches the server; public mode serves HTTPS with a certificate the
 * server makes for itself (its SHA-256 fingerprint is returned to the app).
 */
object TunnelWeb {
    const val LIB = "/usr/local/lib/maximus/tunnel-web"
    const val CONF_DIR = "/etc/maximus/tunnel-web"
    const val STATE_DIR = "/var/lib/maximus-tunnel-web"
    const val UNIT = "maximus-tunnel-web"
    /** The panel's files, in the app's assets under tunnel-web/. */
    val FILES = listOf("panel.py", "index.html", "app.js", "app.css")
    private val TOKEN = Regex("^[0-9a-f]{32,64}$")

    fun tokenHash(token: String): String {
        require(TOKEN.matches(token)) { "Invalid web panel token" }
        return MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** The URL the panel answers on: loopback (through an SSH forward) or public HTTPS. */
    fun url(spec: TunnelSpec, iranHost: String): String = if (spec.webPublic)
        "https://${if (iranHost.contains(':')) "[$iranHost]" else iranHost}:${spec.webPort}/"
    else "http://127.0.0.1:${spec.webPort}/"

    /** The command that opens the loopback panel from a computer. */
    fun sshCommand(spec: TunnelSpec, iranHost: String, sshPort: Int, user: String): String =
        "ssh -N -L ${spec.webPort}:127.0.0.1:${spec.webPort} -p $sshPort $user@$iranHost"

    private fun unit(): String = listOf(
        "[Unit]", "Description=Maximus Tunnel web panel", "After=network-online.target maximus-tunnel.service", "",
        "[Service]", "Type=simple",
        "Environment=MX_WEB_CONF=$CONF_DIR/panel.env",
        "ExecStart=/usr/bin/env python3 $LIB/panel.py",
        "Restart=always", "RestartSec=5",
        // Root, because its actions restart the tunnel's units and read the root-only tunnel files;
        // what it may do is the fixed list in panel.py.
        "NoNewPrivileges=yes", "PrivateTmp=yes", "ProtectHome=yes", "ProtectSystem=full",
        "ProtectKernelTunables=yes", "ProtectKernelModules=yes", "ProtectControlGroups=yes",
        "RestrictSUIDSGID=yes", "LockPersonality=yes", "MemoryMax=128M", "TasksMax=64",
        "", "[Install]", "WantedBy=multi-user.target"
    ).joinToString("\n")

    /**
     * The shell block that installs or updates the panel for [spec] with [files] (name -> contents of
     * [FILES]), or removes it when the panel is off. Used inside the Iran install and on its own.
     */
    fun block(spec: TunnelSpec, iranHost: String, files: Map<String, String>?): String {
        if (!spec.webPanel || files == null) return if (!spec.webPanel) removeBlock(spec.webPort.takeIf { it > 0 }) else ":"
        ToolScripts.port(spec.webPort, "web panel")
        require(ToolScripts.HOST.matches(iranHost)) { "Invalid address of the Iran server" }
        val hash = tokenHash(spec.webToken)
        require(FILES.all { files.containsKey(it) }) { "The web panel files are missing" }
        val hosts = (listOf("127.0.0.1", "localhost") + if (spec.webPublic) listOf(iranHost.lowercase()) else emptyList()).joinToString(" ")
        val isIp = iranHost.matches(Regex("[0-9.]+")) || iranHost.contains(':')
        val env = listOf(
            "BIND=${if (spec.webPublic) (if (iranHost.contains(':')) "::" else "0.0.0.0") else "127.0.0.1"}",
            "PORT=${spec.webPort}", "TLS=${if (spec.webPublic) 1 else 0}",
            "CERT=$CONF_DIR/cert.pem", "KEY=$CONF_DIR/key.pem",
            "TOKEN_SHA256=$hash", "ALLOWED_HOSTS=$hosts",
            "TUNNEL_DIR=${TunnelScripts.DIR}", "XRAY=${TunnelScripts.BIN}/xray", "WATCH=${TunnelScripts.WATCH}",
            "STATE_DIR=$STATE_DIR"
        )
        val writes = FILES.joinToString("\n") { name ->
            val body = files.getValue(name)
            val end = "EOF_MXWEB_" + name.replace('.', '_').uppercase()
            require(body.lines().none { it.trim() == end } && !body.contains('§')) { "The web panel file $name cannot be sent" }
            "write_file $LIB/$name 0644 <<'$end'\n$body\n$end"
        }
        return listOf(
            "have python3 || pkg_install python3",
            "python3 -c 'import ssl, http.server, json, hashlib, hmac, secrets' || { echo 'python3 on this server lacks ssl' >&2; exit 50; }",
            "§SUDO mkdir -p $LIB $CONF_DIR",
            "§SUDO chmod 700 $CONF_DIR",
            writes,
            if (spec.webPublic) """
                if ! §SUDO test -s $CONF_DIR/cert.pem; then
                  §SUDO openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 825 \
                    -keyout $CONF_DIR/key.pem -out $CONF_DIR/cert.pem -subj "/CN=maximus-tunnel-web" \
                    -addext "subjectAltName=${if (isIp) "IP" else "DNS"}:$iranHost" >/dev/null 2>&1
                  §SUDO chmod 600 $CONF_DIR/key.pem
                fi
                result WEB_FP "§(§SUDO openssl x509 -in $CONF_DIR/cert.pem -noout -fingerprint -sha256 | cut -d= -f2)"
                fw_allow ${spec.webPort} tcp
            """.trimIndent() else "fw_close ${spec.webPort} tcp",
            "write_file $CONF_DIR/panel.env 0600 <<'EOF_MXWEB_ENV'\n${env.joinToString("\n")}\nEOF_MXWEB_ENV",
            "write_file /etc/systemd/system/$UNIT.service 0644 <<'EOF_MXWEB_UNIT'\n${unit()}\nEOF_MXWEB_UNIT",
            "§SUDO systemctl daemon-reload",
            "§SUDO systemctl enable $UNIT >/dev/null 2>&1",
            "§SUDO systemctl restart $UNIT",
            "wait_active $UNIT",
            "result WEB active"
        ).joinToString("\n")
    }

    private fun removeBlock(port: Int?): String = listOfNotNull(
        "if §SUDO test -f /etc/systemd/system/$UNIT.service; then",
        "  §SUDO systemctl disable --now $UNIT >/dev/null 2>&1 || true",
        "  §SUDO rm -f /etc/systemd/system/$UNIT.service",
        "  §SUDO systemctl daemon-reload >/dev/null 2>&1 || true",
        "fi",
        port?.let { "fw_close $it tcp" },
        "§SUDO rm -rf $LIB $CONF_DIR $STATE_DIR",
        "result WEB off"
    ).joinToString("\n")

    /** Installs, updates or removes the panel on its own (the app's web panel switch and token rotation). */
    fun apply(spec: TunnelSpec, iranHost: String, files: Map<String, String>?): ToolScript =
        ToolScripts.script("step 1\n@@WEB@@", listOf("Set up the web panel"), mapOf("WEB" to block(spec, iranHost, files)))
}
