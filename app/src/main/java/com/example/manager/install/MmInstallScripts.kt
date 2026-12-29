package com.example.manager.install

import com.example.manager.core.MmCommands
import com.example.panels.ThreeXUiRelease

/**
 * The installers' shell scripts. They report progress with `##STEP n` lines and results with
 * `##RESULT KEY=VALUE` lines (the same protocol as the app's Install Center scripts, so those can
 * be reused as they are), which [MmInstallRunner] reads and keeps out of the visible log.
 *
 * Rules:
 * - Programs come from the projects' own releases and are checked against SHA-256 values pinned
 *   here before they are installed. Upstream install commands (Marzban, Hiddify) run only as the
 *   projects publish them, pinned to a commit or tag with the script's checksum checked first.
 * - Every value placed in a script is checked against a strict pattern; secrets go in through
 *   quoted heredocs (no shell expansion) and land in root-owned files that only the service reads.
 * - Services run under the locked `maximus-mm` system user with systemd hardening, except the
 *   panels (3X-UI, Marzban, Hiddify), which run as their projects ship them.
 */
object MmInstallScripts {
    const val STEP = "##STEP "
    const val RESULT = "##RESULT "
    const val USER = "maximus-mm"

    val DOMAIN = Regex("^(?=.{4,200}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}$")
    private val ARCHES = setOf("amd64", "arm64")
    private val SAFE = Regex("^[A-Za-z0-9._@:/+=-]{1,200}$")

    fun arch(a: String): String = a.also { require(it in ARCHES) { "This processor ($a) is not supported; amd64 or arm64 only" } }
    fun port(p: Int): Int = MmCommands.port(p)
    fun safe(v: String): String = v.also { require(SAFE.matches(it)) { "Invalid value" } }

    // ---------------------------------------------------------------- pinned downloads

    data class Pinned(val url: String, val sha256: String)

    const val SINGBOX_VERSION = "1.14.7"
    private val SINGBOX = mapOf(
        "amd64" to "f75e976ec0159c7d4734708d66247303a3f5c923614aa37c5764bfd82e57b97a",
        "arm64" to "281d1ac13395622b14c79db146403fdae6d16b1eb7ac421dfbc29e55a6e0d54a"
    )
    fun singBoxRelease(a: String) = Pinned(
        "https://github.com/SagerNet/sing-box/releases/download/v$SINGBOX_VERSION/sing-box-$SINGBOX_VERSION-linux-${arch(a)}.tar.gz",
        SINGBOX.getValue(a)
    )

    /** Shared with Panels, see [ThreeXUiRelease]. */
    const val XUI_VERSION = ThreeXUiRelease.VERSION
    private val XUI = ThreeXUiRelease.ARCHIVE_SHA256
    fun xuiRelease(a: String) = Pinned("https://github.com/MHSanaei/3x-ui/releases/download/$XUI_VERSION/x-ui-linux-${arch(a)}.tar.gz", XUI.getValue(a))

    const val DNSPROXY_VERSION = "v0.86.0"
    private val DNSPROXY = mapOf(
        "amd64" to "17ac43f76ebfcedf547c663f6f31aa70e68b8eb6fc41d2fc37d3bfe21a2ced66",
        "arm64" to "eda840d39da0c2777ea2431d3d73407e813e3fc0e411bfe256a9fb4b97d08247"
    )
    fun dnsproxyRelease(a: String) = Pinned(
        "https://github.com/AdguardTeam/dnsproxy/releases/download/$DNSPROXY_VERSION/dnsproxy-linux-${arch(a)}-$DNSPROXY_VERSION.tar.gz",
        DNSPROXY.getValue(a)
    )

    /** Marzban's official installer at a fixed commit of Gozargah/Marzban-scripts. */
    const val MARZBAN_VERSION = "v0.8.4"
    val MARZBAN_SCRIPT = Pinned(
        "https://raw.githubusercontent.com/Gozargah/Marzban-scripts/24a772d297c7518dae7650b8f106419e73813cda/marzban.sh",
        "1bc6f669a54e98a648100f2ffd6995ea76341afe9b94499b1d61957133eda45d"
    )

    // ---------------------------------------------------------------- prelude

    private val PRELUDE = """
        set -u
        step() { echo "${STEP}§1"; }
        result() { echo "${RESULT}§1=§2"; }
        have() { command -v "§1" >/dev/null 2>&1; }
        die() { echo "§2" >&2; exit "§1"; }
        if [ "§(id -u)" -ne 0 ] && ! §SUDO true 2>/dev/null; then die 20 'This account has no root or sudo rights'; fi
        apt_get() { §SUDO env DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=300 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "§@"; }
        pkg() { apt_get install -y --no-install-recommends "§@" >/dev/null 2>&1 || { apt_get update >/dev/null 2>&1; apt_get install -y --no-install-recommends "§@" >/dev/null; } || die 21 "Could not install §*"; }
        fetch() {
          curl -fsSL --proto '=https' --tlsv1.2 --retry 3 --connect-timeout 20 -o "§2" "§1" || die 31 "Download failed: §1"
          [ "§(sha256sum "§2" | awk '{print §1}')" = "§3" ] || die 30 "The download does not match its pinned SHA-256; refusing to install it"
        }
        http_up() { c=§(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "§1" 2>/dev/null); [ -n "§c" ] && [ "§c" != 000 ]; }
        tcp_free() { ! ss -Htln "sport = :§1" 2>/dev/null | grep -q .; }
        udp_free() { ! ss -Huln "sport = :§1" 2>/dev/null | grep -q .; }
        fw_open() { if have ufw && §SUDO ufw status 2>/dev/null | grep -q '^Status: active'; then §SUDO ufw allow "§1" >/dev/null; fi; }
        fw_close() { if have ufw; then §SUDO ufw delete allow "§1" >/dev/null 2>&1 || true; fi; }
        put() { tmp=§(mktemp); cat > "§tmp"; §SUDO install -D -m "§2" "§tmp" "§1"; rc=§?; rm -f "§tmp"; [ §rc -eq 0 ] || die 22 "Could not write §1"; }
        ensure_user() { id $USER >/dev/null 2>&1 || §SUDO useradd --system --no-create-home --shell /usr/sbin/nologin $USER || die 22 'Could not create the service user'; }
        wait_active() { i=0; while ! systemctl is-active --quiet "§1"; do i=§((i + 1)); [ §i -ge 30 ] && { §SUDO journalctl -u "§1" -n 20 --no-pager >&2; die 40 "§1 did not start"; }; sleep 1; done; }
        have curl || pkg curl ca-certificates
        have ss || pkg iproute2
    """.trimIndent()

    internal fun script(body: String, inserts: Map<String, String> = emptyMap()): String {
        var text = PRELUDE + "\n" + body.trimIndent()
        inserts.forEach { (k, v) -> text = text.replace("@@$k@@", v) }
        return text.replace('§', '$')
    }

    /** A systemd unit for a manager service (no `$` allowed in its lines). */
    internal fun unit(description: String, execStart: String, bindLowPorts: Boolean): String {
        require(!execStart.contains('$') && !execStart.contains('§'))
        val caps = if (bindLowPorts) listOf("AmbientCapabilities=CAP_NET_BIND_SERVICE", "CapabilityBoundingSet=CAP_NET_BIND_SERVICE") else listOf("CapabilityBoundingSet=")
        return (listOf("[Unit]", "Description=$description", "After=network-online.target", "Wants=network-online.target", "",
            "[Service]", "User=$USER", "Group=$USER", "ExecStart=$execStart", "Restart=on-failure", "RestartSec=3", "LimitNOFILE=1048576") +
            caps + listOf("NoNewPrivileges=yes", "ProtectSystem=strict", "ProtectHome=yes", "PrivateTmp=yes", "PrivateDevices=yes",
            "ProtectKernelTunables=yes", "ProtectKernelModules=yes", "ProtectControlGroups=yes", "RestrictSUIDSGID=yes", "LockPersonality=yes",
            "", "[Install]", "WantedBy=multi-user.target")).joinToString("\n")
    }

    /** `ufw allow` words for [spec] ("443/tcp"). */
    private fun portWords(tcp: List<Int>, udp: List<Int>) = tcp.map { "${port(it)}/tcp" } + udp.map { "${port(it)}/udp" }

    private fun requireFree(tcp: List<Int>, udp: List<Int>) = (tcp.map { "tcp_free $it || die 51 'TCP port $it is in use'" } +
        udp.map { "udp_free $it || die 51 'UDP port $it is in use'" }).joinToString("\n")

    private fun heredoc(path: String, mode: String, content: String): String {
        require(!content.lines().any { it == "MM_EOF" })
        return "put $path $mode <<'MM_EOF'\n$content\nMM_EOF"
    }

    /** Checks the REALITY target answers TLS 1.3 from the server, before anything is installed. */
    private fun realityTargetCheck(sni: String) = """
        have openssl || pkg openssl
        if ! echo | timeout 10 openssl s_client -connect $sni:443 -servername $sni -tls1_3 >/dev/null 2>&1; then
          die 52 'The REALITY site $sni does not answer TLS 1.3 from this server; choose another'
        fi
    """.trimIndent()

    // ---------------------------------------------------------------- sing-box

    const val SINGBOX_UNIT = "maximus-mm-singbox"

    fun singBoxInstall(arch: String, spec: MmSingBoxSpec, configJson: String): String {
        val rel = singBoxRelease(arch)
        val dir = MmServerConfigs.SINGBOX_DIR
        val unit = unit("Maximus Manager sing-box server", "/usr/local/bin/maximus-mm-sing-box run -c $dir/config.json", bindLowPorts = true)
        return script(
            """
            step 1
            FRESH=1; systemctl cat $SINGBOX_UNIT >/dev/null 2>&1 && FRESH=0
            if [ "§FRESH" = 1 ]; then
            @@FREE@@
            fi
            @@REALITY@@
            step 2
            work=§(mktemp -d); trap 'rm -rf "§work"' EXIT
            fetch '${rel.url}' "§work/sb.tgz" ${rel.sha256}
            tar -xzf "§work/sb.tgz" -C "§work" || die 32 'Could not unpack sing-box'
            §SUDO install -m 0755 "§work"/sing-box-*/sing-box /usr/local/bin/maximus-mm-sing-box || die 22 'Could not install sing-box'
            step 3
            ensure_user
            §SUDO install -d -m 0750 -o root -g $USER $dir
            if ${spec.needsCert} && ! §SUDO test -s $dir/cert.pem; then
              have openssl || pkg openssl
              §SUDO openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 -subj '/CN=${spec.certName}' \
                -addext 'subjectAltName=DNS:${spec.certName}' -keyout $dir/key.pem -out $dir/cert.pem >/dev/null 2>&1 || die 23 'Could not create the certificate'
              §SUDO chgrp $USER $dir/key.pem $dir/cert.pem; §SUDO chmod 0640 $dir/key.pem $dir/cert.pem
            fi
            if §SUDO test -s $dir/cert.pem; then result CERT_SHA256 "§(§SUDO openssl x509 -in $dir/cert.pem -outform der | sha256sum | awk '{print §1}')"; fi
            step 4
            @@CONFIG@@
            §SUDO chgrp $USER $dir/config.json
            §SUDO /usr/local/bin/maximus-mm-sing-box check -c $dir/config.json || die 41 'sing-box rejected the configuration'
            step 5
            @@UNIT@@
            §SUDO systemctl daemon-reload
            §SUDO systemctl enable $SINGBOX_UNIT >/dev/null 2>&1
            §SUDO systemctl restart $SINGBOX_UNIT
            wait_active $SINGBOX_UNIT
            step 6
            @@FW@@
            result VERSION ${SINGBOX_VERSION}
            """,
            mapOf(
                "FREE" to requireFree(spec.tcpPorts, spec.udpPorts),
                "REALITY" to (if (spec.realityPort != null) realityTargetCheck(spec.realitySni) else ""),
                "CONFIG" to heredoc("$dir/config.json", "0640", configJson),
                "UNIT" to heredoc("/etc/systemd/system/$SINGBOX_UNIT.service", "0644", unit),
                "FW" to portWords(spec.tcpPorts, spec.udpPorts).joinToString("\n") { "fw_open $it" }
            )
        )
    }

    fun singBoxUninstall(ports: List<String>): String = script(
        """
        §SUDO systemctl disable --now $SINGBOX_UNIT >/dev/null 2>&1 || true
        §SUDO rm -f /etc/systemd/system/$SINGBOX_UNIT.service /usr/local/bin/maximus-mm-sing-box
        §SUDO rm -rf ${MmServerConfigs.SINGBOX_DIR}
        §SUDO systemctl daemon-reload
        @@FW@@
        echo 'sing-box removed'
        """,
        mapOf("FW" to ports.map { safePortWord(it) }.joinToString("\n") { "fw_close $it" })
    )

    private val PORT_WORD = Regex("^[0-9]{1,5}/(tcp|udp)$")
    private fun safePortWord(w: String) = w.also { require(PORT_WORD.matches(it)) }

    // ---------------------------------------------------------------- Xray

    const val XRAY_UNIT = "maximus-mm-xray"

    private val SED_SAFE = Regex("^[A-Za-z0-9_.-]+$")

    /**
     * Fills the post-quantum slots of an Xray config at [config] with keys made by the Xray at [bin]
     * (`xray vlessenc`, `xray mldsa65`) and reports the client halves as `VLESS_ENCRYPTION` and `MLDSA65_VERIFY`.
     * VLESS Encryption uses the X25519-authenticated pair (the key exchange is the ML-KEM-768 + X25519 hybrid
     * either way; the ML-KEM-768-authenticated client key would add 1.5 KB to every link). The server halves
     * stay in the root-owned config. Values are checked against base64url/dot patterns before `sed` sees them.
     */
    fun xrayPqFill(bin: String, config: String, sni: String, pq: MmPq): String {
        require(SAFE.matches(bin) && SAFE.matches(config) && DOMAIN.matches(sni))
        require(SED_SAFE.matches(MmPq.DECRYPTION_SLOT) && SED_SAFE.matches(MmPq.MLDSA65_SEED_SLOT))
        if (!pq.any) return ""
        val enc = if (!pq.vlessEncryption) "" else """
            pq_out=§(§SUDO $bin vlessenc 2>/dev/null) || die 45 'This Xray cannot make VLESS Encryption keys (Xray ${MmPq.MIN_XRAY} or newer is needed)'
            pq_x=§(printf '%s\n' "§pq_out" | sed -n '/^Authentication: X25519/,/^Authentication: ML-KEM/p')
            pq_dec=§(printf '%s\n' "§pq_x" | sed -n 's/^"decryption": "\(mlkem768x25519plus\.[A-Za-z0-9_.-]*\)"§/\1/p' | head -n 1)
            pq_enc=§(printf '%s\n' "§pq_x" | sed -n 's/^"encryption": "\(mlkem768x25519plus\.[A-Za-z0-9_.-]*\)"§/\1/p' | head -n 1)
            [ -n "§pq_dec" ] && [ -n "§pq_enc" ] || die 45 'Xray printed no VLESS Encryption keys'
            §SUDO sed -i "s|${MmPq.DECRYPTION_SLOT}|§pq_dec|" $config || die 22 'Could not write the VLESS Encryption key'
            result ${MmPq.RESULT_ENCRYPTION} "§pq_enc"
        """.trimIndent()
        val dsa = if (!pq.mldsa65) "" else """
            pq_out=§(§SUDO $bin mldsa65 2>/dev/null) || die 45 'This Xray cannot make ML-DSA-65 keys (Xray 25.7.26 or newer is needed)'
            pq_seed=§(printf '%s\n' "§pq_out" | sed -n 's/^Seed: \([A-Za-z0-9_-]*\)§/\1/p' | head -n 1)
            pq_verify=§(printf '%s\n' "§pq_out" | sed -n 's/^Verify: \([A-Za-z0-9_-]*\)§/\1/p' | head -n 1)
            [ -n "§pq_seed" ] && [ -n "§pq_verify" ] || die 45 'Xray printed no ML-DSA-65 keys'
            §SUDO sed -i "s|${MmPq.MLDSA65_SEED_SLOT}|§pq_seed|" $config || die 22 'Could not write the ML-DSA-65 key'
            result ${MmPq.RESULT_MLDSA65_VERIFY} "§pq_verify"
            # Xray recommends a REALITY site whose certificate chain is 3500+ bytes with ML-DSA-65 (the signature
            # makes REALITY's reply longer than a short real chain). It still works; say so instead of failing.
            if command -v openssl >/dev/null 2>&1; then
              pq_chain=§(echo | timeout 10 openssl s_client -connect $sni:443 -servername $sni -tls1_3 -showcerts 2>/dev/null | sed -n '/BEGIN CERTIFICATE/,/END CERTIFICATE/p' | grep -v CERTIFICATE | tr -d '\n' | wc -c)
              pq_chain=§(( §{pq_chain:-0} * 3 / 4 ))
              if [ "§pq_chain" -lt 3500 ]; then echo "Note: $sni sends a short certificate chain (about §pq_chain bytes); with ML-DSA-65 Xray recommends a site whose chain is 3500+ bytes."; fi
            fi
        """.trimIndent()
        return listOf(enc, dsa).filter { it.isNotEmpty() }.joinToString("\n") +
            "\nif §SUDO grep -q MM_PQ_ $config; then die 45 'A post-quantum key slot was left empty'; fi"
    }

    /** The Xray build the app's Install Center already pins (reproducible, MAXIMUS server-tools release). */
    fun xrayInstall(arch: String, port: Int, sni: String, configJson: String, binary: Pinned, pq: MmPq = MmPq.OFF): String {
        val dir = MmServerConfigs.XRAY_DIR
        val unit = unit("Maximus Manager Xray server", "/usr/local/bin/maximus-mm-xray run -c $dir/config.json", bindLowPorts = true)
        arch(arch)
        return script(
            """
            step 1
            systemctl cat $XRAY_UNIT >/dev/null 2>&1 || { tcp_free $port || die 51 'TCP port $port is in use'; }
            @@REALITY@@
            step 2
            work=§(mktemp -d); trap 'rm -rf "§work"' EXIT
            fetch '${binary.url}' "§work/xray" ${binary.sha256}
            §SUDO install -m 0755 "§work/xray" /usr/local/bin/maximus-mm-xray || die 22 'Could not install Xray'
            step 3
            ensure_user
            §SUDO install -d -m 0750 -o root -g $USER $dir
            @@CONFIG@@
            @@PQ@@
            §SUDO chgrp $USER $dir/config.json
            §SUDO /usr/local/bin/maximus-mm-xray run -test -c $dir/config.json >/dev/null || die 41 'Xray rejected the configuration'
            step 4
            @@UNIT@@
            §SUDO systemctl daemon-reload
            §SUDO systemctl enable $XRAY_UNIT >/dev/null 2>&1
            §SUDO systemctl restart $XRAY_UNIT
            wait_active $XRAY_UNIT
            fw_open ${port(port)}/tcp
            result VERSION "§(/usr/local/bin/maximus-mm-xray version 2>/dev/null | head -n1 | awk '{print §2}')"
            """,
            mapOf(
                "REALITY" to realityTargetCheck(sni),
                "CONFIG" to heredoc("$dir/config.json", "0640", configJson),
                "PQ" to xrayPqFill("/usr/local/bin/maximus-mm-xray", "$dir/config.json", sni, pq),
                "UNIT" to heredoc("/etc/systemd/system/$XRAY_UNIT.service", "0644", unit)
            )
        )
    }

    fun xrayUninstall(ports: List<String>): String = script(
        """
        §SUDO systemctl disable --now $XRAY_UNIT >/dev/null 2>&1 || true
        §SUDO rm -f /etc/systemd/system/$XRAY_UNIT.service /usr/local/bin/maximus-mm-xray
        §SUDO rm -rf ${MmServerConfigs.XRAY_DIR}
        §SUDO systemctl daemon-reload
        @@FW@@
        echo 'Xray removed'
        """,
        mapOf("FW" to ports.map { safePortWord(it) }.joinToString("\n") { "fw_close $it" })
    )

    // ---------------------------------------------------------------- 3X-UI

    /**
     * 3X-UI from its pinned release archive, installed the way its own installer lays it out, with
     * a random login and path. The panel listens on the server's loopback only: the phone opens it
     * through the SSH session, so it is never exposed to the internet.
     */
    fun xuiInstall(arch: String, panelPort: Int, user: String, password: String, basePath: String): String {
        val rel = xuiRelease(arch)
        port(panelPort); safe(user); safe(password); safe(basePath)
        return script(
            """
            step 1
            if §SUDO test -e /usr/local/x-ui; then die 50 '3X-UI is already on this server'; fi
            tcp_free $panelPort || die 51 'TCP port $panelPort is in use'
            step 2
            work=§(mktemp -d); trap 'rm -rf "§work"' EXIT
            fetch '${rel.url}' "§work/x-ui.tgz" ${rel.sha256}
            tar -xzf "§work/x-ui.tgz" -C "§work" || die 32 'Could not unpack 3X-UI'
            step 3
            §SUDO mv "§work/x-ui" /usr/local/x-ui || die 22 'Could not install 3X-UI'
            §SUDO chmod +x /usr/local/x-ui/x-ui /usr/local/x-ui/x-ui.sh /usr/local/x-ui/bin/xray-linux-* 2>/dev/null
            §SUDO install -m 0755 /usr/local/x-ui/x-ui.sh /usr/bin/x-ui
            §SUDO install -d -m 0700 /etc/x-ui /var/log/x-ui
            §SUDO install -m 0644 /usr/local/x-ui/x-ui.service.debian /etc/systemd/system/x-ui.service || die 22 'Could not install the 3X-UI service'
            step 4
            cd /usr/local/x-ui
            §SUDO ./x-ui migrate >/dev/null 2>&1 || true
            §SUDO ./x-ui setting -username '$user' -password '$password' -port $panelPort -webBasePath '$basePath' >/dev/null || die 42 'Could not set the 3X-UI login'
            §SUDO ./x-ui setting -listenIP 127.0.0.1 >/dev/null 2>&1 || true
            §SUDO systemctl daemon-reload
            §SUDO systemctl enable x-ui >/dev/null 2>&1
            §SUDO systemctl restart x-ui
            wait_active x-ui
            i=0; until ss -Htln "sport = :$panelPort" | grep -q .; do i=§((i + 1)); [ §i -ge 30 ] && die 40 '3X-UI did not open its port'; sleep 1; done
            result VERSION $XUI_VERSION
            """
        )
    }

    fun xuiUninstall(ports: List<String>): String = script(
        """
        §SUDO systemctl disable --now x-ui >/dev/null 2>&1 || true
        §SUDO rm -f /etc/systemd/system/x-ui.service /usr/bin/x-ui
        §SUDO rm -rf /usr/local/x-ui /etc/x-ui /var/log/x-ui
        §SUDO systemctl daemon-reload
        @@FW@@
        echo '3X-UI removed'
        """,
        mapOf("FW" to ports.map { safePortWord(it) }.joinToString("\n") { "fw_close $it" })
    )

    // ---------------------------------------------------------------- Marzban

    /**
     * Marzban with its official installer (Docker), pinned to [MARZBAN_VERSION]. The installer ends
     * by following the logs forever, so it runs in its own session and is stopped once the panel
     * answers. The dashboard then listens on the server's loopback only (opened through SSH), the
     * admin login comes from the phone, and one VLESS + REALITY inbound and user are created.
     * Results: LINK (one per line of the user's links).
     */
    fun marzbanInstall(user: String, password: String, xrayConfigJson: String, inboundPort: Int): String {
        safe(user); safe(password); port(inboundPort)
        return script(
            """
            step 1
            if §SUDO test -d /opt/marzban; then die 50 'Marzban is already on this server'; fi
            tcp_free 8000 || die 51 'TCP port 8000 (Marzban) is in use'
            tcp_free $inboundPort || die 51 'TCP port $inboundPort is in use'
            have python3 || pkg python3
            step 2
            work=§(mktemp -d); trap 'rm -rf "§work"' EXIT
            fetch '${MARZBAN_SCRIPT.url}' "§work/marzban.sh" ${MARZBAN_SCRIPT.sha256}
            step 3
            echo 'Running the Marzban installer (it installs Docker when needed; this takes a few minutes)…'
            §SUDO setsid bash "§work/marzban.sh" install --version $MARZBAN_VERSION </dev/null > "§work/install.log" 2>&1 &
            pid=§!
            i=0
            until http_up http://127.0.0.1:8000/api/admin/token; do
              i=§((i + 1))
              if ! kill -0 §pid 2>/dev/null && [ §i -gt 5 ] && ! §SUDO test -d /opt/marzban; then tail -n 30 "§work/install.log" >&2; die 54 'The Marzban installer stopped'; fi
              [ §i -ge 600 ] && { tail -n 30 "§work/install.log" >&2; die 40 'Marzban did not start in 20 minutes'; }
              [ §((i % 30)) -eq 0 ] && tail -n 1 "§work/install.log" | cut -c1-160
              sleep 2
            done
            §SUDO pkill -f 'docker compose.*logs -f' 2>/dev/null; §SUDO pkill -f 'docker-compose.*logs -f' 2>/dev/null
            §SUDO pkill -f 'marzban.sh install' 2>/dev/null || true
            step 4
            env=/opt/marzban/.env
            §SUDO sed -i -E '/^#? *(UVICORN_HOST|SUDO_USERNAME|SUDO_PASSWORD) *=/d' §env
            printf 'UVICORN_HOST = "127.0.0.1"\nSUDO_USERNAME = "%s"\nSUDO_PASSWORD = "%s"\n' '$user' '$password' | §SUDO tee -a §env >/dev/null
            §SUDO chmod 600 §env
            @@XRAY@@
            §SUDO marzban restart -n >/dev/null 2>&1 || (cd /opt/marzban && §SUDO docker compose restart >/dev/null 2>&1)
            i=0; until http_up http://127.0.0.1:8000/api/admin/token; do i=§((i + 1)); [ §i -ge 90 ] && die 40 'Marzban did not come back'; sleep 2; done
            fw_open $inboundPort/tcp
            step 5
            MM_U='$user' MM_P='$password' python3 - <<'PYEOF'
            import json, os, urllib.parse, urllib.request
            base = "http://127.0.0.1:8000"
            data = urllib.parse.urlencode({"username": os.environ["MM_U"], "password": os.environ["MM_P"]}).encode()
            tok = json.load(urllib.request.urlopen(urllib.request.Request(base + "/api/admin/token", data=data), timeout=20))["access_token"]
            body = json.dumps({"username": "maximus", "proxies": {"vless": {"flow": "xtls-rprx-vision"}},
                               "inbounds": {"vless": ["${MmServerConfigs.MARZBAN_INBOUND}"]}, "expire": 0, "data_limit": 0, "status": "active"}).encode()
            req = urllib.request.Request(base + "/api/user", data=body, headers={"Authorization": "Bearer " + tok, "Content-Type": "application/json"})
            try:
                user = json.load(urllib.request.urlopen(req, timeout=20))
            except urllib.error.HTTPError as e:
                if e.code != 409:
                    raise
                user = json.load(urllib.request.urlopen(urllib.request.Request(base + "/api/user/maximus", headers={"Authorization": "Bearer " + tok}), timeout=20))
            for link in user.get("links", []):
                print("${RESULT}LINK=" + link)
            PYEOF
            [ §? -eq 0 ] || die 43 'Marzban is running, but its first user could not be created'
            result VERSION $MARZBAN_VERSION
            """,
            mapOf("XRAY" to heredoc("/var/lib/marzban/xray_config.json", "0644", xrayConfigJson))
        )
    }

    fun marzbanUninstall(ports: List<String>): String = script(
        """
        if have marzban; then (cd /opt/marzban 2>/dev/null && §SUDO docker compose down >/dev/null 2>&1) || true; fi
        §SUDO rm -rf /opt/marzban /var/lib/marzban /usr/local/bin/marzban
        @@FW@@
        echo 'Marzban removed (Docker itself is kept)'
        """,
        mapOf("FW" to ports.map { safePortWord(it) }.joinToString("\n") { "fw_close $it" })
    )

    // ---------------------------------------------------------------- DoH / DoT

    const val DOH_UNIT = "maximus-mm-doh"
    const val DOH_DIR = "/etc/maximus-manager/doh"

    /**
     * A DNS-over-HTTPS and DNS-over-TLS resolver: AdGuard's dnsproxy (pinned release) with a
     * Let's Encrypt certificate for [domain] (its A record must point at this server; port 80 must
     * be free for the certificate check). Plain DNS stays off, so it is not an open resolver.
     */
    fun dohInstall(arch: String, domain: String, dohPort: Int, dotPort: Int?, upstreams: List<String>): String {
        require(DOMAIN.matches(domain)) { "Invalid domain" }
        port(dohPort); dotPort?.let(::port)
        val ups = upstreams.ifEmpty { listOf("https://1.1.1.1/dns-query", "https://dns.google/dns-query") }.onEach { require(Regex("^(https|tls|quic)://[A-Za-z0-9.:/_-]{3,120}$").matches(it)) }
        val rel = dnsproxyRelease(arch)
        val exec = (listOf("/usr/local/bin/maximus-mm-dnsproxy", "--listen=0.0.0.0", "--port=0", "--https-port=$dohPort") +
            (dotPort?.let { listOf("--tls-port=$it") } ?: emptyList()) +
            listOf("--tls-crt=$DOH_DIR/fullchain.pem", "--tls-key=$DOH_DIR/privkey.pem", "--cache", "--cache-size=4194304") +
            ups.map { "--upstream=$it" } + listOf("--upstream-mode=parallel")).joinToString(" ")
        val unit = unit("Maximus Manager DNS-over-HTTPS resolver", exec, bindLowPorts = true)
        val hook = """
            #!/bin/sh
            # Copies the renewed certificate where the resolver reads it, then restarts it.
            install -D -m 0640 -g $USER /etc/letsencrypt/live/$domain/fullchain.pem $DOH_DIR/fullchain.pem
            install -D -m 0640 -g $USER /etc/letsencrypt/live/$domain/privkey.pem $DOH_DIR/privkey.pem
            systemctl restart $DOH_UNIT >/dev/null 2>&1 || true
        """.trimIndent()
        return script(
            """
            step 1
            tcp_free $dohPort || systemctl is-active --quiet $DOH_UNIT || die 51 'TCP port $dohPort is in use'
            ${dotPort?.let { "tcp_free $it || systemctl is-active --quiet $DOH_UNIT || die 51 'TCP port $it is in use'" } ?: ""}
            step 2
            work=§(mktemp -d); trap 'rm -rf "§work"' EXIT
            fetch '${rel.url}' "§work/dnsproxy.tgz" ${rel.sha256}
            tar -xzf "§work/dnsproxy.tgz" -C "§work" || die 32 'Could not unpack dnsproxy'
            §SUDO install -m 0755 "§work"/linux-*/dnsproxy /usr/local/bin/maximus-mm-dnsproxy || die 22 'Could not install dnsproxy'
            step 3
            have certbot || pkg certbot
            if ! §SUDO test -s /etc/letsencrypt/live/$domain/fullchain.pem; then
              tcp_free 80 || die 51 'Port 80 must be free for the certificate check'
              fw_open 80/tcp
              §SUDO certbot certonly --standalone --non-interactive --agree-tos --register-unsafely-without-email \
                --preferred-challenges http -d $domain || die 44 'Let'"'"'s Encrypt could not verify $domain (its A record must point at this server and port 80 must be reachable)'
            fi
            ensure_user
            @@HOOK@@
            §SUDO sh /etc/letsencrypt/renewal-hooks/deploy/maximus-mm-doh.sh
            step 4
            @@UNIT@@
            §SUDO systemctl daemon-reload
            §SUDO systemctl enable $DOH_UNIT >/dev/null 2>&1
            §SUDO systemctl restart $DOH_UNIT
            wait_active $DOH_UNIT
            fw_open $dohPort/tcp
            ${dotPort?.let { "fw_open $it/tcp" } ?: ""}
            result VERSION $DNSPROXY_VERSION
            """,
            mapOf(
                "HOOK" to heredoc("/etc/letsencrypt/renewal-hooks/deploy/maximus-mm-doh.sh", "0755", hook),
                "UNIT" to heredoc("/etc/systemd/system/$DOH_UNIT.service", "0644", unit)
            )
        )
    }

    fun dohUninstall(ports: List<String>): String = script(
        """
        §SUDO systemctl disable --now $DOH_UNIT >/dev/null 2>&1 || true
        §SUDO rm -f /etc/systemd/system/$DOH_UNIT.service /usr/local/bin/maximus-mm-dnsproxy /etc/letsencrypt/renewal-hooks/deploy/maximus-mm-doh.sh
        §SUDO rm -rf $DOH_DIR
        §SUDO systemctl daemon-reload
        @@FW@@
        echo 'DNS resolver removed (the Let'"'"'s Encrypt certificate is kept)'
        """,
        mapOf("FW" to ports.map { safePortWord(it) }.joinToString("\n") { "fw_close $it" })
    )
}
