package com.example.panels.servers.tunnel

import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts

/**
 * Server scripts for the BackPack engine, under the same rules as [ToolScripts] and [TunnelScripts]:
 * a pinned release checked against its SHA-256 (from BackPack's published SHA256SUMS) before anything is
 * installed, every value checked before it reaches a script, a failed first install undoes itself. When a
 * server cannot reach GitHub it exits with [ToolScripts.EXIT_DOWNLOAD] and the app sends the verified
 * archive to [ToolScripts.STAGE_DIR] (downloaded on the phone, or by the other server), as for Xray.
 */
object BackPackScripts {
    /** Pinned BackPack release (AGPL-3.0, https://github.com/AminMGMT/BackPack). */
    const val VERSION = "v2.2.0"
    const val BASE_URL = "https://github.com/AminMGMT/BackPack/releases/download/$VERSION"
    const val BIN = "/usr/local/bin/backpack"
    const val CONF_DIR = "/etc/backpack"
    /** Present when this app installed [BIN]; only then does the last uninstall remove the binary. */
    const val BIN_MARKER = "$CONF_DIR/.maximus-installed-bin"
    /** iptables comment on the rules this app adds where no ufw or firewalld runs. */
    const val FW_COMMENT = "maximus-backpack"
    /** Oldest BackPack an already installed binary may be to be kept (setup links and peer_auth need v2). */
    const val MIN_KEEP = "v2.1.0"
    const val MAX_PORTS = 16

    /** SHA-256 of each release archive, from SHA256SUMS of [VERSION] (also GitHub's asset digests). */
    val SHA256: Map<String, String> = mapOf(
        "backpack_linux_amd64.tar.gz" to "c47da5c9523e1b4bfb7ffeb36237e720e502a9ca28e1462f85fb65ceac8b4dd8",
        "backpack_linux_arm64.tar.gz" to "a608db0061947ae85f1f3ab16120b9d75c1fd7479356f930d37e31c8631bbaf2"
    )

    fun archive(arch: String): String = "backpack_linux_${ToolScripts.arch(arch)}.tar.gz"
    fun sha(arch: String): String = requireNotNull(SHA256[archive(arch)]) { "No BackPack build for $arch" }

    private val TOKEN = Regex("^[0-9a-f]{32,64}$")

    /** Checks every value of [spec] that reaches a script or a config file. */
    fun validate(spec: BackPackSpec) {
        require(TOKEN.matches(spec.token)) { "Invalid BackPack token" }
        ToolScripts.port(spec.tunnelPort, "BackPack tunnel")
        require(spec.tunnelPort != 22) { "The tunnel port cannot be 22" }
        require(spec.allPorts.isNotEmpty()) { "Add at least one port to forward" }
        require(spec.ports.size <= MAX_PORTS) { "At most $MAX_PORTS forwarded ports" }
        spec.ports.forEach { ToolScripts.port(it.listen, "forwarded"); ToolScripts.port(it.target, "target") }
        if (spec.exitPort != 0 || spec.exitTarget != 0) { ToolScripts.port(spec.exitPort, "exit"); ToolScripts.port(spec.exitTarget, "exit target") }
        val all = spec.allPorts
        require(all.map { it.listen }.distinct().size == all.size) { "Two forwarded ports use the same Iran port" }
        require(all.none { it.listen == 22 }) { "Port 22 cannot be forwarded" }
        // A UDP tunnel port (KCP) may share its number with a TCP forward; TCP may not.
        if (!spec.transport.udp) require(all.none { it.listen == spec.tunnelPort }) { "A forwarded port uses the tunnel port ${spec.tunnelPort}" }
    }

    // ---------------------------------------------------------------- shared parts

    /**
     * Installs [BIN] from the verified archive: a staged copy first, else GitHub. A BackPack already on the
     * server at [MIN_KEEP] or newer is kept (it may run the user's own tunnels); anything else is replaced.
     */
    private fun fetchBlock(arch: String) = """
        bp_fetch() {
          if §SUDO test -x $BIN; then
            have_v=§(§SUDO $BIN version 2>/dev/null | head -n 1 | tr -d '\r' || true)
            case "§have_v" in v[0-9]*)
              if [ "§(printf '%s\n%s\n' "$MIN_KEEP" "§have_v" | sort -V | head -n 1)" = "$MIN_KEEP" ]; then
                echo "Keeping BackPack §have_v already on this server"; return 0
              fi ;;
            esac
          fi
          name=${archive(arch)}
          fb=§(mktemp)
          if [ -f "${ToolScripts.STAGE_DIR}/§name" ]; then
            cp "${ToolScripts.STAGE_DIR}/§name" "§fb"; rm -f "${ToolScripts.STAGE_DIR}/§name"
          else
            if ! have curl && ! have wget; then pkg_install curl ca-certificates; fi
            if have curl; then curl -fsSL --proto '=https' --tlsv1.2 --retry 3 --connect-timeout 20 -o "§fb" "$BASE_URL/§name" || dl_failed "§name" "§fb"
            else wget --https-only -q -O "§fb" "$BASE_URL/§name" || dl_failed "§name" "§fb"; fi
          fi
          got=§(sha256sum "§fb" | awk '{print §1}')
          if [ "§got" != "${sha(arch)}" ]; then rm -f "§fb"; echo "Checksum mismatch for §name, refusing to install it" >&2; exit 30; fi
          xd=§(mktemp -d)
          if ! tar -xzf "§fb" -C "§xd" backpack; then rm -rf "§fb" "§xd"; echo "The BackPack archive has no backpack program" >&2; exit 30; fi
          §SUDO install -d -m 0700 $CONF_DIR
          §SUDO install -D -m 0755 "§xd/backpack" $BIN
          §SUDO touch $BIN_MARKER
          rm -rf "§fb" "§xd"
          echo "Installed BackPack $VERSION (checksum ok)"
        }
    """.trimIndent()

    /**
     * Opens (allow) or closes a port with the app's ufw/firewalld helpers; where neither runs, it adds or
     * removes a plain iptables ACCEPT rule tagged [FW_COMMENT], so a server with a DROP policy lets it in.
     */
    private val FW_BLOCK = """
        bp_fw() {
          if [ "§1" = allow ]; then fw_allow "§2" "§3"; else fw_close "§2" "§3"; fi
          have iptables || return 0
          if have ufw && §SUDO ufw status 2>/dev/null | grep -q 'Status: active'; then return 0; fi
          if have firewall-cmd && §SUDO firewall-cmd --state >/dev/null 2>&1; then return 0; fi
          if [ "§1" = allow ]; then
            §SUDO iptables -C INPUT -p "§3" --dport "§2" -m comment --comment $FW_COMMENT -j ACCEPT 2>/dev/null ||
              §SUDO iptables -I INPUT -p "§3" --dport "§2" -m comment --comment $FW_COMMENT -j ACCEPT 2>/dev/null || true
          else
            while §SUDO iptables -D INPUT -p "§3" --dport "§2" -m comment --comment $FW_COMMENT -j ACCEPT 2>/dev/null; do :; done
          fi
        }
    """.trimIndent()

    /**
     * TCP + PCK sends raw packets: Linux with root (BackPack runs as root from its unit) and iptables, which
     * BackPack uses for its RST-drop and NOTRACK rules (tagged backpack-pck-<port>); without iptables the
     * link connects and then drops under load, so it is installed here.
     */
    internal fun rawBlock(spec: BackPackSpec): String = if (!spec.transport.raw) ":" else """
        [ "§(uname -s)" = Linux ] || { echo 'TCP + PCK needs Linux' >&2; exit 22; }
        have iptables || pkg_install iptables
        have iptables || { echo 'TCP + PCK needs iptables; install it and try again' >&2; exit 22; }
    """.trimIndent()

    /** Waits until [unit] has stayed active for three seconds; prints its last log lines when it does not. */
    private fun waitBlock(unit: String) = """
        i=0; stable=0
        while [ "§stable" -lt 3 ]; do
          i=§((i + 1))
          if §SUDO systemctl is-active --quiet $unit; then stable=§((stable + 1)); else stable=0; fi
          if [ "§i" -ge 20 ] && [ "§stable" -lt 3 ]; then
            §SUDO journalctl -u $unit -n 15 --no-pager 2>/dev/null | tail -n 15 >&2 || true
            echo "$unit did not stay running" >&2; exit 40
          fi
          [ "§stable" -ge 3 ] || sleep 1
        done
    """.trimIndent()

    /** Removes one tunnel's unit, files and firewall openings; the binary goes with the last of this app's tunnels. */
    private fun removeBlock(name: String) = """
        u=backpack-$name
        §SUDO systemctl disable --now "§u" >/dev/null 2>&1 || true
        §SUDO rm -f "/etc/systemd/system/§u.service"
        §SUDO systemctl daemon-reload >/dev/null 2>&1 || true
        if §SUDO test -f $CONF_DIR/$name.maximus-fw; then
          §SUDO cat $CONF_DIR/$name.maximus-fw | while read -r proto port; do
            if [ -n "§port" ]; then bp_fw close "§port" "§proto"; fi
          done || true
        fi
        §SUDO sh -c 'rm -f $CONF_DIR/$name.toml $CONF_DIR/$name.* $CONF_DIR/.$name.*'
        if §SUDO test -f $BIN_MARKER && ! §SUDO sh -c 'ls $CONF_DIR/*.toml >/dev/null 2>&1'; then
          §SUDO rm -f $BIN $BIN_MARKER
          §SUDO rmdir $CONF_DIR 2>/dev/null || true
          echo "Removed the BackPack program (no tunnel left on this server)"
        fi
    """.trimIndent()

    // ---------------------------------------------------------------- install

    val IRAN_STEPS = listOf("Prepare the server", "Get BackPack", "Write the tunnel", "Open the ports", "Start and verify")
    val ABROAD_STEPS = listOf("Prepare the server", "Get BackPack", "Write the tunnel", "Start and verify")

    /** The firewall openings on the Iran server, one `proto port` line each. */
    internal fun openings(spec: BackPackSpec): List<String> =
        listOf("${if (spec.transport.udp) "udp" else "tcp"} ${spec.tunnelPort}") + spec.allPorts.map { "tcp ${it.listen}" }

    /**
     * The Iran side (BackPack server): writes the config and unit, opens the tunnel port and the forwarded
     * ports, starts it. A first install that fails removes what it added.
     */
    fun iranInstall(spec: BackPackSpec, arch: String): ToolScript {
        validate(spec)
        val name = spec.name
        val unit = "backpack-$name"
        val open = openings(spec)
        return ToolScripts.script(
            """
            step 1
            have tar || pkg_install tar
            have systemctl || { echo 'systemd is required' >&2; exit 22; }
            @@RAW@@
            FRESH=1
            if §SUDO test -f /etc/systemd/system/$unit.service; then FRESH=0; fi
            @@FETCH@@
            @@FW@@
            on_fail() {
              rc=§?
              if [ "§rc" -ne 0 ] && [ "§FRESH" = 1 ]; then
                echo "Setup failed; removing what it added" >&2
                @@REMOVE@@
              fi
            }
            trap on_fail EXIT
            step 2
            bp_fetch
            step 3
            §SUDO install -d -m 0700 $CONF_DIR
            write_file $CONF_DIR/$name.toml 0600 <<'EOF_BPCONF'
            @@CONF@@
            EOF_BPCONF
            if ! out=§(§SUDO $BIN check -c $CONF_DIR/$name.toml 2>&1); then echo "§out" >&2; echo 'BackPack refused the tunnel file' >&2; exit 33; fi
            write_file /etc/systemd/system/$unit.service 0644 <<'EOF_BPUNIT'
            @@UNIT@@
            EOF_BPUNIT
            step 4
            old=§(§SUDO cat $CONF_DIR/$name.maximus-fw 2>/dev/null || true)
            new='${open.joinToString(" ")}'
            @@OPEN@@
            printf '%s\n' ${open.joinToString(" ") { "'$it'" }} | write_file $CONF_DIR/$name.maximus-fw 0600
            printf '%s\n' "§old" | while read -r proto port; do
              [ -n "§port" ] || continue
              case " §new " in *" §proto §port "*) ;; *) bp_fw close "§port" "§proto" ;; esac
            done
            step 5
            §SUDO systemctl daemon-reload
            §SUDO systemctl enable "$unit" >/dev/null 2>&1
            §SUDO systemctl restart "$unit"
            @@WAIT@@
            result PORT ${spec.tunnelPort}
            """,
            IRAN_STEPS,
            mapOf("FETCH" to fetchBlock(arch), "FW" to FW_BLOCK, "REMOVE" to removeBlock(name),
                "OPEN" to open.joinToString("\n") { "bp_fw allow ${it.substringAfter(' ')} ${it.substringBefore(' ')}" },
                "CONF" to BackPackConfigs.server(spec).trimEnd(), "UNIT" to BackPackConfigs.unit(name).trimEnd(), "WAIT" to waitBlock(unit),
                "RAW" to rawBlock(spec))
        )
    }

    /** The side abroad (BackPack client): it dials [iranHost] and opens no port of its own. */
    fun abroadInstall(spec: BackPackSpec, arch: String, iranHost: String): ToolScript {
        validate(spec)
        require(ToolScripts.HOST.matches(iranHost) && !iranHost.startsWith("-")) { "Invalid address of the Iran server" }
        val name = spec.name
        val unit = "backpack-$name"
        return ToolScripts.script(
            """
            step 1
            have tar || pkg_install tar
            have systemctl || { echo 'systemd is required' >&2; exit 22; }
            @@RAW@@
            FRESH=1
            if §SUDO test -f /etc/systemd/system/$unit.service; then FRESH=0; fi
            @@FETCH@@
            @@FW@@
            on_fail() {
              rc=§?
              if [ "§rc" -ne 0 ] && [ "§FRESH" = 1 ]; then
                echo "Setup failed; removing what it added" >&2
                @@REMOVE@@
              fi
            }
            trap on_fail EXIT
            step 2
            bp_fetch
            step 3
            §SUDO install -d -m 0700 $CONF_DIR
            write_file $CONF_DIR/$name.toml 0600 <<'EOF_BPCONF'
            @@CONF@@
            EOF_BPCONF
            if ! out=§(§SUDO $BIN check -c $CONF_DIR/$name.toml 2>&1); then echo "§out" >&2; echo 'BackPack refused the tunnel file' >&2; exit 33; fi
            write_file /etc/systemd/system/$unit.service 0644 <<'EOF_BPUNIT'
            @@UNIT@@
            EOF_BPUNIT
            step 4
            §SUDO systemctl daemon-reload
            §SUDO systemctl enable "$unit" >/dev/null 2>&1
            §SUDO systemctl restart "$unit"
            @@WAIT@@
            result DONE 1
            """,
            ABROAD_STEPS,
            mapOf("FETCH" to fetchBlock(arch), "FW" to FW_BLOCK, "REMOVE" to removeBlock(name),
                "CONF" to BackPackConfigs.client(spec, iranHost).trimEnd(), "UNIT" to BackPackConfigs.unit(name).trimEnd(), "WAIT" to waitBlock(unit),
                "RAW" to rawBlock(spec))
        )
    }

    /**
     * Downloads the archive for [arch] into the staging folder of a server that reaches GitHub (the other
     * server), checked; the app then copies it to the one that cannot. Prints STAGED=<path>.
     */
    fun stage(arch: String): ToolScript {
        val name = archive(arch)
        return ToolScripts.script(
            """
            if ! have curl && ! have wget; then pkg_install curl ca-certificates; fi
            mkdir -p ${ToolScripts.STAGE_DIR}
            f=${ToolScripts.STAGE_DIR}/relay-$name
            if have curl; then curl -fsSL --proto '=https' --tlsv1.2 --retry 3 --connect-timeout 20 -o "§f" "$BASE_URL/$name" || dl_failed "$name" "§f"
            else wget --https-only -q -O "§f" "$BASE_URL/$name" || dl_failed "$name" "§f"; fi
            if [ "§(sha256sum "§f" | awk '{print §1}')" != "${sha(arch)}" ]; then rm -f "§f"; echo 'Checksum mismatch' >&2; exit 30; fi
            result STAGED "§f"
            """,
            emptyList(), mutating = false
        )
    }

    // ---------------------------------------------------------------- manage

    /** Read-only: whether the unit runs and BackPack's own verdict on the tunnel. */
    fun status(role: BackPackRole): ToolScript {
        val name = role.tunnelName
        return ToolScripts.script(
            """
            if §SUDO systemctl is-active --quiet backpack-$name; then result ACTIVE yes; else result ACTIVE no; fi
            out=§(§SUDO $BIN tunnel status $name --json 2>/dev/null | tr -d '\n' || true)
            state=§(printf '%s' "§out" | sed -n 's/.*"state": *"\([a-z_-]*\)".*/\1/p')
            peer=§(printf '%s' "§out" | sed -n 's/.*"peer": *"\([][0-9A-Fa-f.:]*\)".*/\1/p')
            result STATE "§{state:-unknown}"
            result PEER "§peer"
            """,
            emptyList(), mutating = false
        )
    }

    /** Removes [role]'s tunnel from one server: unit, config, firewall openings, and the binary with the last tunnel. */
    fun uninstall(role: BackPackRole): ToolScript = ToolScripts.script(
        """
        @@FW@@
        @@REMOVE@@
        result REMOVED 1
        """,
        emptyList(),
        mapOf("FW" to FW_BLOCK, "REMOVE" to removeBlock(role.tunnelName))
    )

    fun logs(role: BackPackRole, lines: Int = 40): ToolScript = ToolScripts.script(
        "§SUDO journalctl -u backpack-${role.tunnelName} -n ${lines.coerceIn(10, 200)} --no-pager 2>&1 | tail -n ${lines.coerceIn(10, 200)}",
        emptyList(), mutating = false
    )
}
