package com.example.manager.core

/**
 * Shell scripts for the dashboard. Every value placed in a script is checked against a strict
 * pattern first; nothing the user typed is ever spliced into a command unchecked.
 */
object MmCommands {
    private val UNIT = Regex("^[A-Za-z0-9@._:-]{1,96}$")
    private val ACTIONS = setOf("start", "stop", "restart", "reload", "enable", "disable", "status")

    fun unit(name: String): String = name.trim().also { require(UNIT.matches(it) && !it.startsWith("-")) { "Invalid service name" } }

    fun port(p: Int): Int = p.also { require(it in 1..65535) { "Invalid port $it" } }

    /** A single-quoted shell word. */
    fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    /**
     * Puts `SUDO` in front of [script]: empty for root, `sudo -n` with passwordless sudo, or
     * `sudo -A` with an askpass helper that reads the account password from the script's own
     * environment (never from a file or the command line) for accounts added with a password.
     */
    fun withSudo(script: String, server: MmServer): String {
        val pw = if (server.auth == MmAuth.PASSWORD && server.username != "root") server.password else ""
        return buildString {
            appendLine("MM_SUDO_PW=${quote(pw)}; export MM_SUDO_PW")
            appendLine(
                """
                SUDO=""
                if [ "$(id -u)" -ne 0 ]; then
                  if sudo -n true 2>/dev/null; then SUDO="sudo -n"
                  elif [ -n "${'$'}MM_SUDO_PW" ]; then
                    MM_ASKPASS="${'$'}{HOME:-/tmp}/.cache/maximus-askpass"
                    ( umask 077; mkdir -p "$(dirname "${'$'}MM_ASKPASS")" && printf '#!/bin/sh\nprintf "%%s\\n" "${'$'}MM_SUDO_PW"\n' > "${'$'}MM_ASKPASS" && chmod 700 "${'$'}MM_ASKPASS" )
                    SUDO_ASKPASS="${'$'}MM_ASKPASS"; export SUDO_ASKPASS
                    if sudo -A true 2>/dev/null; then SUDO="sudo -A"; else SUDO="sudo -n"; fi
                  else SUDO="sudo -n"; fi
                fi
                """.trimIndent()
            )
            appendLine(script)
        }
    }

    /**
     * One read-only pass over the server's state, in `@@SECTION` blocks that [MmParsers.facts] reads.
     *
     * The optional probes (ports, services, firewall, sshd, pending upgrades) are each bounded with
     * `timeout` where the server has it, so one slow tool (apt-check reading a large package cache on a
     * busy machine, a stuck systemd, sshd -T) leaves its section empty instead of making the whole pass
     * miss its deadline. Nothing reads the script's stdin: every probe takes `</dev/null`. apt-check
     * prints `N;M` with no newline, so a newline follows it and `@@END` stays on its own line.
     */
    fun facts(): String = """
        sec() { echo "@@$1"; }
        lim() { mm_t=$1; shift; if command -v timeout >/dev/null 2>&1; then timeout -k 2 "${'$'}mm_t" "$@"; else "$@"; fi; }
        sec OS; cat /etc/os-release 2>/dev/null
        sec UNAME; uname -srm
        sec HOSTNAME; hostname 2>/dev/null
        sec UPTIME; cat /proc/uptime
        sec LOAD; cat /proc/loadavg
        sec NPROC; nproc 2>/dev/null || getconf _NPROCESSORS_ONLN
        sec MEM; cat /proc/meminfo
        sec DISK; df -PB1 / 2>/dev/null
        sec CPU1; head -n 1 /proc/stat
        sec NET1; cat /proc/net/dev
        sleep 1
        sec CPU2; head -n 1 /proc/stat
        sec NET2; cat /proc/net/dev
        sec PORTS; lim 10 ${'$'}SUDO ss -Htulnp </dev/null 2>/dev/null || lim 10 ss -Htuln </dev/null 2>/dev/null
        sec SERVICES; lim 10 systemctl list-units --type=service --state=running --no-legend --plain --no-pager </dev/null 2>/dev/null
        sec FAILED; lim 10 systemctl list-units --type=service --state=failed --no-legend --plain --no-pager </dev/null 2>/dev/null
        sec UFW; if command -v ufw >/dev/null 2>&1; then lim 10 ${'$'}SUDO ufw status verbose </dev/null 2>&1; else echo 'ufw: not installed'; fi
        sec CC; sysctl -n net.ipv4.tcp_congestion_control 2>/dev/null
        sec QDISC; sysctl -n net.core.default_qdisc 2>/dev/null
        sec SWAP; cat /proc/swaps
        sec SUDO; if [ "$(id -u)" -eq 0 ]; then echo root; elif lim 10 sudo -n true </dev/null 2>/dev/null; then echo sudo; elif [ -n "${'$'}SUDO" ] && lim 10 ${'$'}SUDO true </dev/null 2>/dev/null; then echo sudo-password; else echo none; fi
        sec SSHD; lim 10 ${'$'}SUDO sshd -T </dev/null 2>/dev/null | grep -Ei '^(port|passwordauthentication|permitrootlogin) '
        sec REBOOT; [ -f /var/run/reboot-required ] && echo yes || echo no
        sec UPGRADES; if [ -x /usr/lib/update-notifier/apt-check ]; then lim 20 /usr/lib/update-notifier/apt-check </dev/null 2>&1; echo; else echo; fi
        sec END
    """.trimIndent()

    fun service(unit: String, action: String): String {
        require(action in ACTIONS) { "Invalid action" }
        val u = unit(unit)
        return if (action == "status") "systemctl status --no-pager -l ${quote(u)} 2>&1 | head -n 40"
        else "${'$'}SUDO systemctl $action ${quote(u)} && echo 'Done: $action $u'"
    }

    /** Reboots a few seconds after the command returns, so the phone sees the answer first. */
    fun reboot(): String = "${'$'}SUDO sh -c 'nohup sh -c \"sleep 2; systemctl reboot\" >/dev/null 2>&1 &' && echo 'Rebooting in 2 seconds'"

    fun aptUpgrade(): String = """
        export DEBIAN_FRONTEND=noninteractive
        O='-o DPkg::Lock::Timeout=180 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold'
        echo 'Updating package lists…'
        ${'$'}SUDO env DEBIAN_FRONTEND=noninteractive apt-get ${'$'}O update || exit 1
        echo 'Upgrading packages…'
        ${'$'}SUDO env DEBIAN_FRONTEND=noninteractive apt-get ${'$'}O -y upgrade || exit 1
        ${'$'}SUDO env DEBIAN_FRONTEND=noninteractive apt-get ${'$'}O -y autoremove || true
        [ -f /var/run/reboot-required ] && echo 'A reboot is needed to finish the update.'
        echo 'Packages are up to date.'
    """.trimIndent()

    fun enableBbr(): String = """
        ${'$'}SUDO modprobe tcp_bbr 2>/dev/null || true
        if ! grep -qw bbr /proc/sys/net/ipv4/tcp_available_congestion_control 2>/dev/null; then echo 'This kernel has no BBR' >&2; exit 1; fi
        printf 'net.core.default_qdisc=fq\nnet.ipv4.tcp_congestion_control=bbr\n' | ${'$'}SUDO tee /etc/sysctl.d/90-maximus-bbr.conf >/dev/null || exit 1
        ${'$'}SUDO sysctl -q -p /etc/sysctl.d/90-maximus-bbr.conf || exit 1
        [ "$(sysctl -n net.ipv4.tcp_congestion_control)" = bbr ] && echo 'BBR is on.' || { echo 'BBR did not turn on' >&2; exit 1; }
    """.trimIndent()

    fun swap(sizeMb: Int): String {
        require(sizeMb in 256..16_384) { "Swap size must be 256 MB to 16 GB" }
        return """
            if [ -n "$(tail -n +2 /proc/swaps)" ]; then echo 'Swap is already on:'; cat /proc/swaps; exit 0; fi
            free_kb=$(df -Pk / | awk 'NR==2 {print ${'$'}4}')
            if [ "${'$'}free_kb" -lt ${(sizeMb + 512) * 1024} ]; then echo 'Not enough free disk for this swap size' >&2; exit 1; fi
            ${'$'}SUDO fallocate -l ${sizeMb}M /swapfile.maximus 2>/dev/null || ${'$'}SUDO dd if=/dev/zero of=/swapfile.maximus bs=1M count=$sizeMb status=none || exit 1
            ${'$'}SUDO chmod 600 /swapfile.maximus && ${'$'}SUDO mkswap /swapfile.maximus >/dev/null && ${'$'}SUDO swapon /swapfile.maximus || exit 1
            grep -q '^/swapfile.maximus ' /etc/fstab || echo '/swapfile.maximus none swap sw 0 0' | ${'$'}SUDO tee -a /etc/fstab >/dev/null
            printf 'vm.swappiness=10\n' | ${'$'}SUDO tee /etc/sysctl.d/90-maximus-swap.conf >/dev/null && ${'$'}SUDO sysctl -q -p /etc/sysctl.d/90-maximus-swap.conf
            echo 'Swap of $sizeMb MB is on.'
        """.trimIndent()
    }

    enum class Proto(val suffix: String) { TCP("/tcp"), UDP("/udp"), BOTH("") }

    fun ufwRule(allow: Boolean, port: Int, proto: Proto, delete: Boolean = false): String {
        val rule = "${port(port)}${proto.suffix}"
        val verb = if (allow) "allow" else "deny"
        return """
            command -v ufw >/dev/null 2>&1 || { echo 'ufw is not installed' >&2; exit 1; }
            ${'$'}SUDO ufw ${if (delete) "delete " else ""}$verb $rule
        """.trimIndent()
    }

    /** Turns the firewall on, always allowing the current SSH port first so the session survives. */
    fun ufwEnable(sshPort: Int): String = """
        if ! command -v ufw >/dev/null 2>&1; then
          ${'$'}SUDO env DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=180 install -y ufw || exit 1
        fi
        ${'$'}SUDO ufw allow ${port(sshPort)}/tcp || exit 1
        ${'$'}SUDO ufw --force enable && ${'$'}SUDO ufw status verbose
    """.trimIndent()

    fun ufwDisable(): String = "${'$'}SUDO ufw disable"

    // ---------------------------------------------------------------- SSH port change

    const val SSHD_DROPIN = "/etc/ssh/sshd_config.d/00-maximus-port.conf"
    const val SSHD_BACKUP = "/etc/ssh/sshd_config.maximus-backup"

    private fun applySshd(): String = """
        ${'$'}SUDO sshd -t || { echo 'The new SSH settings are invalid' >&2; exit 2; }
        ${'$'}SUDO systemctl daemon-reload
        if systemctl is-active --quiet ssh.socket; then ${'$'}SUDO systemctl restart ssh.socket || exit 3
        else ${'$'}SUDO systemctl reload ssh 2>/dev/null || ${'$'}SUDO systemctl reload sshd 2>/dev/null || ${'$'}SUDO systemctl restart ssh || exit 3; fi
        sleep 1
    """.trimIndent()

    /**
     * Step 1 of a port change: SSH listens on both [oldPort] and [newPort]; this session stays open.
     * The phone then signs in on [newPort] with the pinned key before [sshPortFinalize] removes the
     * old port. If that sign-in fails, [sshPortRevert] puts everything back.
     */
    fun sshPortStage(oldPort: Int, newPort: Int): String {
        port(oldPort); port(newPort)
        require(oldPort != newPort) { "The new port is the current port" }
        return """
            if ss -Htln "sport = :$newPort" 2>/dev/null | grep -q .; then echo 'Port $newPort is already in use' >&2; exit 4; fi
            [ -f $SSHD_BACKUP ] || ${'$'}SUDO cp -p /etc/ssh/sshd_config $SSHD_BACKUP || exit 1
            ${'$'}SUDO sed -i -E 's/^[[:space:]]*Port[[:space:]]+/#maximus# Port /' /etc/ssh/sshd_config || exit 1
            printf 'Port $oldPort\nPort $newPort\n' | ${'$'}SUDO tee $SSHD_DROPIN >/dev/null || exit 1
            if command -v ufw >/dev/null 2>&1 && ${'$'}SUDO ufw status | grep -q '^Status: active'; then ${'$'}SUDO ufw allow $newPort/tcp; fi
            ${applySshd()}
            if ss -Htln "sport = :$newPort" | grep -q .; then echo 'SSH now listens on $oldPort and $newPort'; else echo 'SSH did not open port $newPort' >&2; exit 5; fi
        """.trimIndent()
    }

    fun sshPortFinalize(oldPort: Int, newPort: Int): String {
        port(oldPort); port(newPort)
        return """
            printf 'Port $newPort\n' | ${'$'}SUDO tee $SSHD_DROPIN >/dev/null || exit 1
            ${applySshd()}
            if command -v ufw >/dev/null 2>&1 && ${'$'}SUDO ufw status | grep -q '^Status: active'; then ${'$'}SUDO ufw delete allow $oldPort/tcp >/dev/null 2>&1 || true; fi
            echo 'SSH now listens only on $newPort'
        """.trimIndent()
    }

    fun sshPortRevert(newPort: Int): String {
        port(newPort)
        return """
            if [ -f $SSHD_BACKUP ]; then ${'$'}SUDO cp -p $SSHD_BACKUP /etc/ssh/sshd_config; fi
            ${'$'}SUDO rm -f $SSHD_DROPIN
            ${applySshd()}
            echo 'SSH port change undone'
        """.trimIndent()
    }

    // ---------------------------------------------------------------- logs

    fun journal(unit: String?, lines: Int, follow: Boolean): String {
        require(lines in 1..2000)
        val u = unit?.takeIf { it.isNotBlank() }?.let { " -u ${quote(unit(it))}" }.orEmpty()
        return "${'$'}SUDO journalctl --no-pager -o short-iso -n $lines$u${if (follow) " -f" else ""} 2>&1"
    }
}
