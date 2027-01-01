package com.example.panels.servers.tunnel

import com.example.panels.servers.ServerBinaries
import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts

/**
 * Shell scripts for Maximus Tunnel, in the same style and under the same rules as [ToolScripts]:
 * pinned programs only, values checked before they reach a script, a failed first install undoes
 * itself, services run as the locked `maximus` user. REALITY private keys and the Hysteria2
 * certificate key are created on the servers and never leave them; the app only learns the public
 * halves.
 */
object TunnelScripts {
    const val DIR = "/etc/maximus/tunnel"
    const val BIN = "/usr/local/lib/maximus/tunnel"
    const val ROTATE = "/usr/local/lib/maximus/tunnel-rotate"
    const val KEY_PLACEHOLDER = "@PRIVATE_KEY@"
    const val WATCH = "/usr/local/lib/maximus/tunnel-watch"
    const val SYSCTL_FILE = "/etc/sysctl.d/90-maximus-tunnel.conf"
    const val MODULES_FILE = "/etc/modules-load.d/maximus-tunnel.conf"
    /** The Iran server's congestion control and queue before tuning, put back when the tunnel is removed. */
    const val SYSCTL_PREV = "/etc/maximus/tunnel-sysctl.prev"
    /** Failed watchdog checks in a row before the tunnel's services restart (frp's healthCheck.maxFailed default). */
    const val WATCH_FAILS = 3
    /** Most camouflage sites the links to the server abroad take turns with. */
    const val MAX_EXIT_SNIS = 6
    /** The hardened watchdog downloads this many bytes through the tunnel every [WATCH_DATA_EVERY] checks ("connected but no data"). */
    const val WATCH_DATA_BYTES = 262_144
    const val WATCH_DATA_EVERY = 10
    /** Seconds between watchdog checks. */
    const val WATCH_INTERVAL_S = 30
    /** Most forwarded ports or ranges one tunnel opens. */
    const val MAX_FORWARDS = 16

    val UNITS = listOf("maximus-tunnel", "maximus-tunnel-hy")

    /** Sites the REALITY handshake can imitate, tried in order from each server (TLS 1.3 and HTTP/2 needed). */
    val ABROAD_SNI = listOf("dl.google.com", "www.samsung.com", "www.amazon.com", "www.nvidia.com", "www.mozilla.org",
        "www.microsoft.com", "www.apple.com", "www.cloudflare.com")

    /**
     * Targets Xray itself warns about for REALITY (infra/conf/transport_security.go, v26.11.9: names with
     * apple, icloud or microsoft and .ru/.ir/.cn sites "increase the likelihood of your server's IP being
     * blocked"); a hardened link leaves them out of its rotating sites when at least two others answer.
     */
    fun discouragedTarget(sni: String): Boolean = sni.lowercase().let { s ->
        s.endsWith(".ru") || s.endsWith(".ir") || s.endsWith(".cn") || "apple" in s || "icloud" in s || "microsoft" in s
    }
    val IRAN_SNI = listOf("www.digikala.com", "www.aparat.com", "www.divar.ir", "snapp.ir", "www.speedtest.net", "www.microsoft.com", "www.apple.com")

    private val SNI = Regex("^(?=.{4,200}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}$")
    private val HEX = Regex("^[0-9a-f]{8,64}$")
    private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val KEY = Regex("^[A-Za-z0-9_-]{43}$")
    private val PATH = Regex("^/[A-Za-z0-9]{4,32}$")
    private val CERT = Regex("^-----BEGIN CERTIFICATE-----\\n[A-Za-z0-9+/=\\n]{100,4000}\\n-----END CERTIFICATE-----$")

    /** Checks every value of [spec] that ends up in a script or a config file. */
    fun validate(spec: TunnelSpec) {
        spec.spoof?.let { s ->
            s.validate()
            require(spec.transports == setOf(TunnelTransport.HYSTERIA2)) { "Spoof carrier requires Hysteria2 as its authenticated inner tunnel" }
            require(s.localPort !in listOf(spec.entryPort, spec.hyPort, spec.hyLocalPort, spec.rvProbePort, spec.apiPort) && s.port !in spec.avoidPorts && s.port !in listOf(spec.entryPort, spec.hyPort, spec.hyLocalPort, spec.rvProbePort, spec.apiPort)) { "Carrier port conflicts with an existing service" }
        }
        require(spec.transports.isNotEmpty()) { "Pick at least one way to reach the server abroad" }
        require(spec.rotationHours in TunnelSpec.ROTATION_CHOICES) { "Invalid rotation period" }
        require(HEX.matches(spec.seed) && spec.seed.length >= 32) { "Invalid rotation seed" }
        require(UUID.matches(spec.entryUuid) && UUID.matches(spec.linkUuid)) { "Invalid tunnel id" }
        require(SNI.matches(spec.entrySni) && SNI.matches(spec.exitSni)) { "Invalid camouflage site" }
        require(spec.exitSnis.size <= MAX_EXIT_SNIS && spec.exitSnis.all { SNI.matches(it) } && spec.exitSnis.distinct().size == spec.exitSnis.size) { "Invalid camouflage site list" }
        require(HEX.matches(spec.entryShortId) && spec.entryShortId.length <= 16 && HEX.matches(spec.exitShortId) && spec.exitShortId.length <= 16) { "Invalid short id" }
        require(PATH.matches(spec.xhttpPath)) { "Invalid XHTTP path" }
        require(ToolScripts.SECRET.matches(spec.hyAuth) && ToolScripts.SECRET.matches(spec.hyObfs)) { "Invalid Hysteria2 secret" }
        require(spec.exitPublicKey.isEmpty() || KEY.matches(spec.exitPublicKey)) { "Invalid key from the server abroad" }
        require(spec.entryPublicKey.isEmpty() || KEY.matches(spec.entryPublicKey)) { "Invalid key from the Iran server" }
        listOf(spec.entryPort, spec.hyPort, spec.hyLocalPort).forEach { ToolScripts.port(it, "tunnel") }
        if (spec.rvProbePort != 0) ToolScripts.port(spec.rvProbePort, "reverse test")
        if (spec.apiPort != 0) ToolScripts.port(spec.apiPort, "Xray API")
        spec.fixedPorts.values.forEach { ToolScripts.port(it, "tunnel") }
        spec.avoidPorts.forEach { ToolScripts.port(it, "avoided") }
        if (TunnelTransport.REVERSE in spec.transports) require(UUID.matches(spec.reverseUuid) && spec.reverseUuid != spec.entryUuid) { "Invalid reverse id" }
        if (spec.rotationHours == 0) require(TunnelTransport.ROTATING.filter { it in spec.transports }.all { it in spec.fixedPorts }) { "Missing a fixed port" }
        if (spec.watchdog) ToolScripts.port(spec.watchPort, "watchdog")
        if (spec.webPanel) {
            ToolScripts.port(spec.webPort, "web panel")
            TunnelWeb.tokenHash(spec.webToken)
            require(spec.webCertSha256.isEmpty() || spec.webCertSha256.matches(Regex("^[0-9A-Fa-f:]{64,95}$"))) { "Invalid web panel certificate" }
        }
        if (spec.bpExitPort != 0) ToolScripts.port(spec.bpExitPort, "BackPack exit")
        if (spec.bpFailoverPort != 0) ToolScripts.port(spec.bpFailoverPort, "BackPack failover")
        require(spec.forwards.size <= MAX_FORWARDS) { "At most $MAX_FORWARDS forwarded ports" }
        val own = setOf(spec.entryPort, spec.hyLocalPort, spec.rvProbePort, spec.apiPort, spec.watchPort,
            if (spec.webPanel) spec.webPort else 0, spec.bpFailoverPort).filter { it > 0 }
        val taken = mutableSetOf<Int>()
        spec.forwards.forEach { f ->
            require(f.network in PortForward.NETWORKS) { "Invalid forward network ${f.network}" }
            require(f.from in 1..65535 && f.to in f.from..65535 && f.to - f.from < PortForward.MAX_RANGE) { "Invalid forwarded port range ${f.portText}" }
            ToolScripts.port(f.targetPort, "forward target")
            require(ToolScripts.HOST.matches(f.targetHost) && !f.targetHost.startsWith("-")) { "Invalid forward target ${f.targetHost}" }
            require(f.ports.none { it in own || it == 22 || it in STATUS_TEST_PORTS }) { "Forwarded port ${f.portText} is used by the tunnel itself" }
            require(f.ports.none { it in taken }) { "Forwarded ports ${f.portText} overlap another forward" }
            taken += f.ports
        }
    }

    /** Ports the status check borrows on the Iran server for its short-lived test proxies. */
    internal val STATUS_TEST_PORTS = 39_000..40_999

    // ---------------------------------------------------------------- check (read-only)

    val CHECK_STEPS = listOf("Read the clock", "Look for camouflage sites", "Check GitHub", "Try the other server")

    /**
     * Changes nothing: the server's clock, which [sites] answer with TLS 1.3 + HTTP/2, whether GitHub
     * is reachable, and whether a TCP connection to the other server ([peerHost]:[peerPort], its SSH
     * port) opens. REACH is ok, no or unknown (no tool to test with).
     */
    fun check(sites: List<String>, peerHost: String, peerPort: Int): ToolScript {
        require(sites.all { SNI.matches(it) })
        require(ToolScripts.HOST.matches(peerHost)) { "Invalid address of the other server" }
        ToolScripts.port(peerPort, "SSH")
        return ToolScripts.script(
            """
            step 1
            result TIME "§(date +%s)"
            have curl || pkg_install curl ca-certificates
            have openssl || pkg_install openssl
            step 2
            ok=""
            for h in ${sites.joinToString(" ")}; do
              v=§(curl -sS -o /dev/null --max-time 6 --tlsv1.3 --http2 -w '%{http_version}' "https://§h/" 2>/dev/null || true)
              if [ "§v" = 2 ]; then ok="§ok,§h"; fi
            done
            result SNI "§{ok#,}"
            step 3
            if curl -fsSIL -o /dev/null --max-time 15 "§MX_BASE/SHA256SUMS" 2>/dev/null; then result GITHUB ok; else result GITHUB no; fi
            step 4
            reach=unknown
            if have bash && have timeout; then
              if timeout 8 bash -c 'exec 3<>"/dev/tcp/§1/§2"' _ "$peerHost" $peerPort 2>/dev/null; then reach=ok; else reach=no; fi
            elif have nc; then
              if nc -z -w 8 "$peerHost" $peerPort 2>/dev/null; then reach=ok; else reach=no; fi
            fi
            result REACH "§reach"
            """,
            CHECK_STEPS
        )
    }

    // ---------------------------------------------------------------- shared parts

    /**
     * Writes the rotating Xray files for this period and the previous one from the templates and,
     * when they changed, applies them to the running Xray through its loopback API (new ports
     * first, then the expired ones) or, failing that, restarts it. Abroad it also opens the new
     * ports and closes the old ones.
     * Ports come from the shared seed and the clock (see [TunnelPorts]).
     */
    private val ROTATE_SCRIPT = """
        #!/bin/sh
        # Maximus Tunnel: writes this period's Xray port files (see TunnelPorts in the app).
        set -eu
        D=$DIR
        # One run at a time: the timer, a reseed and an install all call this script.
        if command -v flock >/dev/null 2>&1; then exec 9>"§D/.rotate.lock"; flock 9; fi
        . "§D/rotate.env"
        umask 027
        port_for() {
          n=0
          while :; do
            if [ "§n" -eq 0 ]; then m="§1:§2"; else m="§1:§2:§n"; fi
            h=§(printf '%s' "§m" | openssl dgst -sha256 -hmac "§SEED" | awk '{print §NF}' | cut -c1-8)
            p=§((20000 + 0x§h % 40000))
            case " §AVOID §3 " in *" §p "*) n=§((n + 1)) ;; *) echo "§p"; return 0 ;; esac
          done
        }
        # The camouflage site of way number §1 (0-based, in NAMES order) in period §2: consecutive
        # entries of SNIS from an offset that moves every period (see TunnelSni in the app). Empty
        # without SNIS; the templates then carry the one fixed site and no @SNI@.
        sni_at() {
          [ -n "§{SNIS:-}" ] || return 0
          sc=§(echo §SNIS | wc -w)
          sh=§(printf 'sni:%s' "§2" | openssl dgst -sha256 -hmac "§SEED" | awk '{print §NF}' | cut -c1-8)
          echo §SNIS | awk -v i=§(( (0x§sh + §1) % sc + 1 )) '{print §i}'
        }
        # Every transport's port for one period, each avoiding the ones picked before it (P_<name>).
        ports_at() {
          taken=""
          for t in §NAMES; do q=§(port_for "§t" "§1" "§taken"); eval "P_§t=§q"; taken="§taken §q"; done
        }
        fw() {
          if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q 'Status: active'; then
            if [ "§1" = allow ]; then ufw allow "§2/tcp" >/dev/null; else ufw delete allow "§2/tcp" >/dev/null 2>&1 || true; fi
          fi
          if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
            if [ "§1" = allow ]; then firewall-cmd --permanent --add-port="§2/tcp" >/dev/null
            else firewall-cmd --permanent --remove-port="§2/tcp" >/dev/null 2>&1 || true; fi
            firewall-cmd --reload >/dev/null 2>&1 || true
          fi
        }
        new=§(mktemp -d)
        trap 'rm -rf "§new"' EXIT
        ports=""
        now=§(date +%s)
        if [ "§HOURS" -gt 0 ]; then
          e=§((now / (HOURS * 3600)))
          ports_at §((e - 1)); for t in §NAMES; do eval "PP_§t=\§P_§t"; done
          ports_at "§e"
        fi
        nowall=""
        for t in §NAMES; do
          if [ "§HOURS" -gt 0 ]; then eval "nowall=\"§nowall \§P_§t\""; else eval "nowall=\"§nowall \§FIXED_§t\""; fi
        done
        k=0
        for t in §NAMES; do
          if [ "§HOURS" -gt 0 ]; then
            eval "pn=\§P_§t; pp=\§PP_§t"
            sn=§(sni_at §k §e); sp=§(sni_at §k §((e - 1)))
          else
            eval "pn=\§FIXED_§t"; pp="§pn"
            sn=§(sni_at §k 0); sp="§sn"
          fi
          k=§((k + 1))
          # Files and tags are named by port, so a port that stays open keeps its inbound or
          # outbound untouched across a rotation (its open connections live on); each port keeps
          # the camouflage site of the period it opened in.
          sed -e "s/@PORT@/§pn/" -e "s/@TAG@/t-§t-§pn/" -e "s/@SNI@/§sn/g" "§D/tpl/§t.json" > "§new/20-t-§t-§pn.json"
          ports="§ports §pn"
          [ -z "§{FALLBACK:-}" ] || [ "§t" != "§FALLBACK" ] || fb="t-§t-§pn"
          # The previous period's port stays open too, unless another transport listens on it now.
          if [ "§pp" != "§pn" ] && case " §nowall " in *" §pp "*) false ;; *) true ;; esac; then
            sed -e "s/@PORT@/§pp/" -e "s/@TAG@/t-§t-§pp/" -e "s/@SNI@/§sp/g" "§D/tpl/§t.json" > "§new/20-t-§t-§pp.json"
            ports="§ports §pp"
          fi
        done
        old=§(cat "§D/ports" 2>/dev/null || true)
        if [ "§ROLE" = abroad ]; then for p in §ports; do fw allow "§p"; done; fi
        # The balancer's first choice before any health probe: this period's port of the fallback way.
        set_fallback() {
          [ -n "§{fb:-}" ] || return 0
          sed -i "s/\"fallbackTag\": *\"t-§FALLBACK-[^\"]*\"/\"fallbackTag\": \"§fb\"/" "§1"
        }
        changed=0
        for f in "§new"/*.json; do cmp -s "§f" "§D/conf.d/§(basename "§f")" || changed=1; done
        for f in "§D"/conf.d/2*-t-*.json; do [ -e "§f" ] || continue; [ -e "§new/§(basename "§f")" ] || changed=1; done
        if [ "§changed" = 1 ]; then
          # Check the whole new set with Xray before it replaces the running one.
          chk=§(mktemp -d)
          for f in "§D"/conf.d/*.json; do case "§(basename "§f")" in 2*-t-*) ;; *) cp "§f" "§chk/" ;; esac; done
          cp "§new"/*.json "§chk/"
          set_fallback "§chk/00-base.json" 2>/dev/null || true
          if ! XRAY_LOCATION_ASSET="§D" $BIN/xray run -test -confdir "§chk" >/dev/null 2>&1; then
            rm -rf "§chk"; echo "Xray rejected the new port files; keeping the current ones" >&2; exit 32
          fi
          rm -rf "§chk"
          # Keep the running set until the new one is up, so a failed start puts it back.
          prev=§(mktemp -d)
          for f in "§D"/conf.d/2*-t-*.json; do if [ -e "§f" ]; then cp -p "§f" "§prev/"; fi; done
          cp -p "§D/ports" "§prev/.ports" 2>/dev/null || true
          cp -p "§D/conf.d/00-base.json" "§prev/.base" 2>/dev/null || true
          # Without a restart when the running Xray takes the change through its API: new ports are
          # added first, then the expired ones removed (make before break). A kept port's file must be
          # unchanged; older setups (files named now/prev) and any API failure take the restart path.
          live=0
          if [ -n "§{API:-}" ] && [ "§{1:-}" != --no-restart ] && systemctl is-active --quiet maximus-tunnel; then
            live=1
            for f in "§D"/conf.d/2*-t-*.json; do
              [ -e "§f" ] || continue
              b=§(basename "§f")
              case "§b" in *-now.json|*-prev.json) live=0 ;; esac
              if [ -e "§new/§b" ] && ! cmp -s "§f" "§new/§b"; then live=0; fi
            done
          fi
          if [ "§live" = 1 ]; then
            if [ "§ROLE" = abroad ]; then add=adi; del=rmi; else add=ado; del=rmo; fi
            for f in "§new"/*.json; do
              [ -e "§D/conf.d/§(basename "§f")" ] && continue
              $BIN/xray api "§add" --server="127.0.0.1:§API" "§f" >/dev/null 2>&1 || { live=0; break; }
            done
            if [ "§live" = 1 ]; then
              for f in "§D"/conf.d/2*-t-*.json; do
                [ -e "§f" ] || continue
                [ -e "§new/§(basename "§f")" ] && continue
                $BIN/xray api "§del" --server="127.0.0.1:§API" "§(basename "§f" .json | sed 's/^[0-9]*-//')" >/dev/null 2>&1 || { live=0; break; }
              done
            fi
            if [ "§live" = 0 ]; then echo "The live update did not apply; restarting Xray with the new ports" >&2; fi
          fi
          rm -f "§D"/conf.d/2*-t-*.json
          for f in "§new"/*.json; do install -m 0640 -g maximus "§f" "§D/conf.d/§(basename "§f")"; done
          set_fallback "§D/conf.d/00-base.json" || true
          echo "§ports" > "§D/ports"
          if [ "§ROLE" = abroad ]; then
            for p in §old; do case " §ports " in *" §p "*) ;; *) fw delete "§p" ;; esac; done
          fi
          if [ "§live" = 1 ]; then
            echo "Applied without restarting Xray" >&2
          elif [ "§{1:-}" != --no-restart ]; then
            systemctl restart maximus-tunnel || true
            n=0
            while [ §n -lt 20 ] && ! systemctl is-active --quiet maximus-tunnel; do sleep 0.5; n=§((n + 1)); done
            if ! systemctl is-active --quiet maximus-tunnel; then
              rm -f "§D"/conf.d/2*-t-*.json
              for f in "§prev"/*.json; do if [ -e "§f" ]; then cp -p "§f" "§D/conf.d/"; fi; done
              if [ -e "§prev/.base" ]; then cp -p "§prev/.base" "§D/conf.d/00-base.json"; fi
              if [ -e "§prev/.ports" ]; then
                cp -p "§prev/.ports" "§D/ports"
                if [ "§ROLE" = abroad ]; then for p in §(cat "§prev/.ports"); do fw allow "§p"; done; fi
              fi
              systemctl restart maximus-tunnel || true
              rm -rf "§prev"
              echo "Xray did not start with the new ports; the previous ports are back" >&2; exit 34
            fi
          fi
          rm -rf "§prev"
        else
          set_fallback "§D/conf.d/00-base.json" || true
          if [ "§ROLE" = abroad ]; then
            for p in §old; do case " §ports " in *" §p "*) ;; *) fw delete "§p" ;; esac; done
          fi
        fi
        echo "PORTS=§ports"
    """.trimIndent()

    /**
     * The watchdog (a root oneshot every [WATCH_INTERVAL_S] seconds). On the Iran server it sends a real request through
     * the balancer's loopback door; on the server abroad it checks that the reverse link to the Iran
     * server is connected. After [WATCH_FAILS] misses in a row it restarts only this tunnel's own
     * services, and each restart doubles the misses needed for the next one (up to 60 checks), so a
     * border that is simply closed does not cause a restart loop.
     */
    private val WATCH_SCRIPT = """
        #!/bin/sh
        # Maximus Tunnel watchdog (see TunnelScripts.WATCH_SCRIPT in the app).
        set -u
        D=$DIR
        [ -f "§D/watch.env" ] || exit 0
        . "§D/watch.env"
        S=/run/maximus-tunnel-watch
        mkdir -p "§S"
        ok=0
        why=""
        case "§MODE" in
          iran)
            for i in 1 2; do
              code=§(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -x "socks5h://127.0.0.1:§PORT" "§URL" 2>/dev/null || true)
              if [ "§code" = 204 ]; then ok=1; break; fi
              sleep 2
            done
            # Hardened link: every DATA_EVERY-th passing check also pulls DATA_BYTES through the tunnel,
            # because the common failure in Iran is a link that connects and answers small requests but
            # stalls once data flows.
            if [ "§ok" = 1 ] && [ -n "§{DATA_URL:-}" ]; then
              runs=§((§(cat "§S/runs" 2>/dev/null || echo 0) + 1)); echo "§runs" > "§S/runs"
              if [ §((runs % §{DATA_EVERY:-10})) -eq 0 ]; then
                got=§(curl -s -o /dev/null -w '%{size_download}' --max-time 20 -x "socks5h://127.0.0.1:§PORT" "§DATA_URL" 2>/dev/null || true)
                if [ "§got" != "§DATA_BYTES" ]; then ok=0; why=" stall"; fi
              fi
            fi ;;
          abroad)
            if ss -Htn state established "( dport = :§RV_PORT )" 2>/dev/null | grep -q .; then ok=1; fi ;;
        esac
        now=§(date +%s)
        need=§(cat "§S/need" 2>/dev/null || echo "§MAX_FAILS")
        if [ "§ok" = 1 ]; then
          echo 0 > "§S/fails"; echo "§MAX_FAILS" > "§S/need"; echo "ok §now" > "§S/last"; exit 0
        fi
        fails=§((§(cat "§S/fails" 2>/dev/null || echo 0) + 1))
        echo "§fails" > "§S/fails"; echo "fail §now §fails§why" > "§S/last"
        echo "Tunnel check failed§why (§fails in a row, restart at §need)"
        if [ "§fails" -ge "§need" ]; then
          units=maximus-tunnel
          if systemctl is-enabled --quiet maximus-tunnel-hy 2>/dev/null; then units="§units maximus-tunnel-hy"; fi
          if systemctl is-enabled --quiet maximus-spoof 2>/dev/null; then units="maximus-spoof §units"; fi
          echo "Restarting §units after §fails failed checks"
          # a unit that hit its start limit (crash loop) refuses a plain restart until reset-failed
          systemctl reset-failed §units >/dev/null 2>&1 || true
          systemctl restart §units || true
          echo 0 > "§S/fails"
          next=§((need * 2)); [ "§next" -le 60 ] || next=60
          echo "§next" > "§S/need"
          echo "§now" >> "§S/restarts"
          tail -n 20 "§S/restarts" > "§S/restarts.tmp" && mv "§S/restarts.tmp" "§S/restarts"
        fi
    """.trimIndent()

    private val WATCH_UNIT = listOf(
        "[Unit]", "Description=Maximus Tunnel watchdog", "After=network-online.target", "", "[Service]", "Type=oneshot",
        "ExecStart=$WATCH", "NoNewPrivileges=yes", "PrivateTmp=yes", "ProtectHome=yes"
    ).joinToString("\n")

    private val WATCH_TIMER = listOf(
        "[Unit]", "Description=Maximus Tunnel watchdog every $WATCH_INTERVAL_S seconds", "", "[Timer]",
        "OnBootSec=2min", "OnUnitActiveSec=${WATCH_INTERVAL_S}s", "AccuracySec=5s", "", "[Install]", "WantedBy=timers.target"
    ).joinToString("\n")

    /** The Iran server's whole-system tuning (Backhaul's and Waterwall's "tcp-tune"): BBR + fq where the kernel has BBR, bigger TCP buffers. */
    private val SYSCTL_TUNING = listOf(
        "net.core.rmem_max=16777216", "net.core.wmem_max=16777216",
        "net.ipv4.tcp_rmem=4096 131072 16777216", "net.ipv4.tcp_wmem=4096 65536 16777216",
        "net.ipv4.tcp_slow_start_after_idle=0", "net.ipv4.tcp_mtu_probing=1", "net.ipv4.tcp_notsent_lowat=131072"
    ).joinToString("\n")

    /** Writes or removes the Iran server's system tuning; the values it replaced are kept in [SYSCTL_PREV]. */
    private fun tuningBlock(on: Boolean) = if (on) """
        if ! §SUDO test -f $SYSCTL_PREV; then
          printf 'net.ipv4.tcp_congestion_control=%s\nnet.core.default_qdisc=%s\n' "§(sysctl -n net.ipv4.tcp_congestion_control 2>/dev/null)" "§(sysctl -n net.core.default_qdisc 2>/dev/null)" | §SUDO tee $SYSCTL_PREV >/dev/null
        fi
        §SUDO modprobe tcp_bbr 2>/dev/null || true
        tune=§(mktemp)
        echo '@@SYSCTL@@' > "§tune"
        if grep -qw bbr /proc/sys/net/ipv4/tcp_available_congestion_control 2>/dev/null; then
          printf 'net.core.default_qdisc=fq\nnet.ipv4.tcp_congestion_control=bbr\n' >> "§tune"
          echo tcp_bbr | §SUDO tee $MODULES_FILE >/dev/null
        fi
        §SUDO install -m 0644 "§tune" $SYSCTL_FILE; rm -f "§tune"
        §SUDO sysctl -q -p $SYSCTL_FILE >/dev/null 2>&1 || true
    """.trimIndent() else untuneBlock()

    private fun untuneBlock() = """
        if §SUDO test -f $SYSCTL_FILE; then
          §SUDO rm -f $SYSCTL_FILE $MODULES_FILE
          if §SUDO test -f $SYSCTL_PREV; then §SUDO sysctl -q -p $SYSCTL_PREV >/dev/null 2>&1 || true; fi
        fi
        §SUDO rm -f $SYSCTL_PREV
    """.trimIndent()

    /** Turns the watchdog on with [env] (its watch.env), or off. */
    private fun watchBlock(env: String?) = if (env != null) (listOf("write_file $DIR/watch.env 0600 <<'EOF_WENV'") + env.lines() + listOf(
        "EOF_WENV",
        "§SUDO systemctl daemon-reload",
        "§SUDO systemctl enable maximus-tunnel-watch.timer >/dev/null 2>&1",
        "§SUDO systemctl restart maximus-tunnel-watch.timer"
    )).joinToString("\n") else """
        §SUDO systemctl disable --now maximus-tunnel-watch.timer >/dev/null 2>&1 || true
        §SUDO rm -f $DIR/watch.env
    """.trimIndent()

    private fun iranWatchEnv(spec: TunnelSpec) = if (spec.watchdog) (listOf(
        "MODE=iran", "PORT=${spec.watchPort}", "URL=${TunnelConfigs.PROBE_URL}", "MAX_FAILS=$WATCH_FAILS"
    ) + if (spec.hardened) listOf("DATA_URL=$WATCH_DATA_URL", "DATA_BYTES=$WATCH_DATA_BYTES", "DATA_EVERY=$WATCH_DATA_EVERY") else emptyList()
    ).joinToString("\n") else null

    /** What the hardened watchdog downloads through the tunnel (the server abroad fetches it, not the Iran server). */
    const val WATCH_DATA_URL = "https://speed.cloudflare.com/__down?bytes=$WATCH_DATA_BYTES"

    private fun abroadWatchEnv(spec: TunnelSpec) =
        if (spec.watchdog && TunnelTransport.REVERSE in spec.transports) listOf("MODE=abroad", "RV_PORT=${spec.entryPort}", "MAX_FAILS=$WATCH_FAILS").joinToString("\n") else null

    /** Opens the forwarded ports on the Iran server's firewall and closes the ones a previous setup opened. */
    private fun forwardFirewall(spec: TunnelSpec): String {
        val now = spec.forwards.flatMap { f -> (if (f.network == "both") listOf("tcp", "udp") else listOf(f.network)).map { "${f.from}:${f.to}/$it" } }
        return """
            fwr() {
              r=§(echo "§2" | cut -d/ -f1); p=§(echo "§2" | cut -d/ -f2); a=§(echo "§r" | cut -d: -f1); b=§(echo "§r" | cut -d: -f2)
              if [ "§a" = "§b" ]; then u="§a/§p"; f="§a/§p"; else u="§a:§b/§p"; f="§a-§b/§p"; fi
              if have ufw && §SUDO ufw status 2>/dev/null | grep -q 'Status: active'; then
                if [ "§1" = allow ]; then §SUDO ufw allow "§u" >/dev/null; else §SUDO ufw delete allow "§u" >/dev/null 2>&1 || true; fi
              fi
              if have firewall-cmd && §SUDO firewall-cmd --state >/dev/null 2>&1; then
                if [ "§1" = allow ]; then §SUDO firewall-cmd --permanent --add-port="§f" >/dev/null
                else §SUDO firewall-cmd --permanent --remove-port="§f" >/dev/null 2>&1 || true; fi
                §SUDO firewall-cmd --reload >/dev/null 2>&1 || true
              fi
            }
            fw_now="${now.joinToString(" ")}"
            for e in §(§SUDO cat $DIR/forwards.fw 2>/dev/null || true); do
              case " §fw_now " in *" §e "*) ;; *) fwr close "§e" ;; esac
            done
            for e in §fw_now; do fwr allow "§e"; done
            echo "§fw_now" | §SUDO tee $DIR/forwards.fw >/dev/null
        """.trimIndent()
    }

    private fun rotateEnv(spec: TunnelSpec, role: String): String {
        val names = TunnelTransport.ROTATING.filter { it in spec.transports }
        return (listOf(
            "ROLE=$role", "SEED=${spec.seed}", "HOURS=${spec.rotationHours}",
            "NAMES=\"${names.joinToString(" ") { it.id }}\"",
            "AVOID=\"${spec.avoidPorts.sorted().joinToString(" ")}\"",
            // Loopback port of the running Xray's API, for rotations without a restart (empty: restart).
            "API=${spec.apiPort.takeIf { it > 0 } ?: ""}",
            // With BackPack failover the fallback is the fixed BackPack link, which rotations leave alone.
            "FALLBACK=${spec.balancerFallback.takeIf { role == TunnelSpec.ROLE_IRAN && it in TunnelTransport.ROTATING && !spec.failoverActive }?.id ?: ""}",
            // Camouflage sites the rotating ways take turns with (empty: one fixed site in the templates).
            "SNIS=\"${if (spec.rotatesSni) spec.exitSnis.joinToString(" ") else ""}\""
        ) + names.mapNotNull { t -> spec.fixedPorts[t]?.let { "FIXED_${t.id}=$it" } }).joinToString("\n")
    }

    private fun mainUnit(role: String) = ToolScripts.unit(
        if (role == TunnelSpec.ROLE_IRAN) "Maximus Tunnel (Iran side)" else "Maximus Tunnel (abroad side)",
        listOf("Environment=XRAY_LOCATION_ASSET=$DIR", "ExecStart=$BIN/xray run -confdir $DIR/conf.d"),
        extra = listOf("LimitNOFILE=65535", "AmbientCapabilities=CAP_NET_BIND_SERVICE", "CapabilityBoundingSet=CAP_NET_BIND_SERVICE")
    )

    private fun hyUnit(role: String) = ToolScripts.unit(
        if (role == TunnelSpec.ROLE_IRAN) "Maximus Tunnel Hysteria2 client" else "Maximus Tunnel Hysteria2 server",
        listOf(
            "Environment=HYSTERIA_DISABLE_UPDATE_CHECK=1",
            if (role == TunnelSpec.ROLE_IRAN) "ExecStart=$BIN/hysteria client -c $DIR/hy/client.yaml --disable-update-check"
            else "ExecStart=$BIN/hysteria server -c $DIR/hy/server.yaml --disable-update-check"
        ),
        extra = listOf("AmbientCapabilities=CAP_NET_BIND_SERVICE", "CapabilityBoundingSet=CAP_NET_BIND_SERVICE")
    )

    private val ROTATE_UNIT = listOf(
        "[Unit]", "Description=Maximus Tunnel port rotation", "", "[Service]", "Type=oneshot", "ExecStart=$ROTATE"
    ).joinToString("\n")

    private fun timer(hours: Int): String = listOf(
        "[Unit]", "Description=Maximus Tunnel port rotation every $hours hours", "", "[Timer]",
        // systemd allows hour repetitions only below 24: "00/24" is rejected and the timer never fires again.
        "OnCalendar=*-*-* ${if (hours >= 24) "00" else "00/$hours"}:00:05 UTC", "OnBootSec=30s", "AccuracySec=1s", "Persistent=true",
        "", "[Install]", "WantedBy=timers.target"
    ).joinToString("\n")

    /** Creates (or keeps) this server's REALITY key pair in [file] and puts the private key into [targets]. */
    private fun keyBlock(file: String, renew: Boolean, targets: String) = """
        if [ ${if (renew) 1 else 0} = 1 ] || ! §SUDO test -s "$file"; then
          §SUDO $BIN/xray x25519 | §SUDO tee "$file" >/dev/null
          §SUDO chmod 600 "$file"
        fi
        PRIV=§(§SUDO awk -F': *' '/^PrivateKey/{print §2}' "$file")
        PUB=§(§SUDO awk -F': *' '/PublicKey|^Password/{print §2}' "$file" | head -n1)
        [ -n "§PRIV" ] && [ -n "§PUB" ] || { echo 'Could not create the REALITY key' >&2; exit 70; }
        for f in $targets; do §SUDO sed -i "s|$KEY_PLACEHOLDER|§PRIV|" "§f"; done
    """.trimIndent()

    private fun rollbackBlock() = """
        FRESH=1
        if §SUDO test -f /etc/systemd/system/maximus-tunnel.service; then FRESH=0; fi
        rollback() {
          §SUDO systemctl disable --now maximus-tunnel maximus-tunnel-hy maximus-tunnel-rotate.timer maximus-tunnel-watch.timer ${TunnelWeb.UNIT} >/dev/null 2>&1 || true
          §SUDO rm -f /etc/systemd/system/maximus-tunnel.service /etc/systemd/system/maximus-tunnel-hy.service \
            /etc/systemd/system/maximus-tunnel-rotate.service /etc/systemd/system/maximus-tunnel-rotate.timer $ROTATE \
            /etc/systemd/system/maximus-tunnel-watch.service /etc/systemd/system/maximus-tunnel-watch.timer $WATCH \
            /etc/systemd/system/${TunnelWeb.UNIT}.service
          §SUDO rm -rf ${TunnelWeb.LIB} ${TunnelWeb.CONF_DIR} ${TunnelWeb.STATE_DIR}
          @@UNTUNE@@
          §SUDO rm -rf "$DIR" "$BIN"
          §SUDO systemctl daemon-reload >/dev/null 2>&1 || true
        }
        # An update first saves what runs now, and puts it back if the update fails. The copy is kept
        # afterwards, so the app can also put it back when the other server's update fails.
        if [ "§FRESH" = 0 ]; then
          @@BACKUP@@
        fi
        trap 'rc=§?; if [ §rc -ne 0 ]; then
          if [ "§FRESH" = 1 ]; then echo "Setup failed, undoing its changes" >&2; rollback
          else echo "Update failed, putting the previous setup back" >&2; @@RESTORE@@; fi
        fi' EXIT
    """.trimIndent()

    private const val BACKUP_DIR = "/etc/maximus/tunnel-backup"
    private val UNIT_FILES = listOf("maximus-tunnel.service", "maximus-tunnel-hy.service", "maximus-tunnel-rotate.service", "maximus-tunnel-rotate.timer",
        "maximus-tunnel-watch.service", "maximus-tunnel-watch.timer")
    /** System files outside [DIR] a setup may write; an update saves and restores them with the rest. */
    private val EXTRA_FILES = listOf(WATCH, SYSCTL_FILE, MODULES_FILE)

    private val BACKUP_BLOCK = """
        §SUDO rm -rf "$BACKUP_DIR"
        §SUDO mkdir -p "$BACKUP_DIR/units"
        §SUDO chmod 700 "$BACKUP_DIR"
        §SUDO cp -a "$DIR" "$BACKUP_DIR/dir"
        for u in ${UNIT_FILES.joinToString(" ")}; do
          if §SUDO test -f "/etc/systemd/system/§u"; then §SUDO cp -a "/etc/systemd/system/§u" "$BACKUP_DIR/units/"; fi
        done
        if §SUDO test -f $ROTATE; then §SUDO cp -a $ROTATE "$BACKUP_DIR/rotate"; fi
        §SUDO mkdir -p "$BACKUP_DIR/extra"
        for f in ${EXTRA_FILES.joinToString(" ")}; do
          if §SUDO test -f "§f"; then §SUDO cp -a "§f" "$BACKUP_DIR/extra/§(echo "§f" | tr / _)"; fi
        done
        §SUDO touch "$BACKUP_DIR/extra/.saved"
    """.trimIndent()

    /** Puts the copy from [BACKUP_BLOCK] back and restarts what was running. Defines and calls restore_prev. */
    private val RESTORE_BLOCK = """
        restore_prev() {
          §SUDO test -d "$BACKUP_DIR/dir" || return 0
          §SUDO rm -rf "$DIR"
          §SUDO cp -a "$BACKUP_DIR/dir" "$DIR"
          for u in ${UNIT_FILES.joinToString(" ")}; do
            if §SUDO test -f "$BACKUP_DIR/units/§u"; then §SUDO cp -a "$BACKUP_DIR/units/§u" /etc/systemd/system/
            else §SUDO systemctl disable --now "§u" >/dev/null 2>&1 || true; §SUDO rm -f "/etc/systemd/system/§u"; fi
          done
          if §SUDO test -f "$BACKUP_DIR/rotate"; then §SUDO cp -a "$BACKUP_DIR/rotate" $ROTATE; fi
          # Backups made before these files existed have no extra/ folder; leave the files alone then.
          if §SUDO test -f "$BACKUP_DIR/extra/.saved"; then
            for f in ${EXTRA_FILES.joinToString(" ")}; do
              b="$BACKUP_DIR/extra/§(echo "§f" | tr / _)"
              if §SUDO test -f "§b"; then §SUDO cp -a "§b" "§f"; else §SUDO rm -f "§f"; fi
            done
            if §SUDO test -f $SYSCTL_FILE; then §SUDO sysctl -q -p $SYSCTL_FILE >/dev/null 2>&1 || true
            elif §SUDO test -f $SYSCTL_PREV; then §SUDO sysctl -q -p $SYSCTL_PREV >/dev/null 2>&1 || true; fi
          fi
          §SUDO systemctl daemon-reload >/dev/null 2>&1 || true
          for u in maximus-tunnel maximus-tunnel-hy; do
            if §SUDO test -f "/etc/systemd/system/§u.service" && systemctl is-enabled --quiet "§u" 2>/dev/null; then
              §SUDO systemctl restart "§u" >/dev/null 2>&1 || true
            fi
          done
          if §SUDO test -f /etc/systemd/system/maximus-tunnel-watch.timer && §SUDO test -f "$DIR/watch.env"; then
            §SUDO systemctl enable --now maximus-tunnel-watch.timer >/dev/null 2>&1 || true
          else §SUDO systemctl disable --now maximus-tunnel-watch.timer >/dev/null 2>&1 || true; fi
        }
        restore_prev
    """.trimIndent()

    private fun startBlock(spec: TunnelSpec) = """
        §SUDO systemctl daemon-reload
        units=maximus-tunnel
        if [ ${if (TunnelTransport.HYSTERIA2 in spec.transports) 1 else 0} = 1 ]; then units="§units maximus-tunnel-hy"
        else §SUDO systemctl disable --now maximus-tunnel-hy >/dev/null 2>&1 || true; fi
        §SUDO systemctl enable §units >/dev/null 2>&1
        §SUDO systemctl restart §units
        if [ ${spec.rotationHours} -gt 0 ]; then
          # restart, not just enable --now: a timer that already elapsed (or never parsed its calendar)
          # keeps no next run until it is restarted with the new unit.
          §SUDO systemctl enable maximus-tunnel-rotate.timer >/dev/null 2>&1
          §SUDO systemctl restart maximus-tunnel-rotate.timer
        else
          §SUDO systemctl disable --now maximus-tunnel-rotate.timer >/dev/null 2>&1 || true
        fi
        wait_active §units
    """.trimIndent()

    private fun prepareBlock(spec: TunnelSpec, a: String) = """
        step 1
        have systemctl || { echo 'systemd is required' >&2; exit 21; }
        ensure_user
        have openssl || pkg_install openssl
        have curl || pkg_install curl ca-certificates
        §SUDO mkdir -p "$DIR/conf.d" "$DIR/tpl" "$DIR/hy" "$BIN"
        §SUDO chown root:maximus "$DIR" "$DIR/conf.d" "$DIR/hy"; §SUDO chmod 750 "$DIR" "$DIR/conf.d" "$DIR/hy"
        §SUDO chmod 700 "$DIR/tpl"

        step 2
        fetch_bin xray-linux-$a ${ServerBinaries.sha("xray", a)} $BIN/xray
        if [ ${if (TunnelTransport.HYSTERIA2 in spec.transports) 1 else 0} = 1 ]; then
          fetch_bin hysteria-linux-$a ${ServerBinaries.sha("hysteria", a)} $BIN/hysteria
        fi
    """.trimIndent()

    private fun commonFiles(spec: TunnelSpec, role: String): Map<String, String> = mapOf(
        "ROTATE_SCRIPT" to ROTATE_SCRIPT,
        "ROTATE_ENV" to rotateEnv(spec, role),
        "MAIN_UNIT" to mainUnit(role),
        "HY_UNIT" to hyUnit(role),
        "ROTATE_UNIT" to ROTATE_UNIT,
        "TIMER" to timer(spec.rotationHours.coerceAtLeast(1)),
        "WATCH_SCRIPT" to WATCH_SCRIPT,
        "WATCH_UNIT" to WATCH_UNIT,
        "WATCH_TIMER" to WATCH_TIMER,
        "SYSCTL" to SYSCTL_TUNING
    )

    private val WRITE_COMMON = """
        write_file $ROTATE 0755 <<'EOF_ROTATE'
        @@ROTATE_SCRIPT@@
        EOF_ROTATE
        write_file $DIR/rotate.env 0600 <<'EOF_ENV'
        @@ROTATE_ENV@@
        EOF_ENV
        write_file /etc/systemd/system/maximus-tunnel.service 0644 <<'EOF_UNIT'
        @@MAIN_UNIT@@
        EOF_UNIT
        write_file /etc/systemd/system/maximus-tunnel-hy.service 0644 <<'EOF_UNIT'
        @@HY_UNIT@@
        EOF_UNIT
        write_file /etc/systemd/system/maximus-tunnel-rotate.service 0644 <<'EOF_UNIT'
        @@ROTATE_UNIT@@
        EOF_UNIT
        write_file /etc/systemd/system/maximus-tunnel-rotate.timer 0644 <<'EOF_UNIT'
        @@TIMER@@
        EOF_UNIT
        write_file $WATCH 0755 <<'EOF_WATCH'
        @@WATCH_SCRIPT@@
        EOF_WATCH
        write_file /etc/systemd/system/maximus-tunnel-watch.service 0644 <<'EOF_UNIT'
        @@WATCH_UNIT@@
        EOF_UNIT
        write_file /etc/systemd/system/maximus-tunnel-watch.timer 0644 <<'EOF_UNIT'
        @@WATCH_TIMER@@
        EOF_UNIT
    """.trimIndent()

    // ---------------------------------------------------------------- server abroad

    /**
     * Joins [body] with the shared blocks. Inserts are applied in order after the body is
     * de-indented: first the blocks (which hold further `@@NAME@@` lines), then the files.
     */
    private fun assemble(body: String, steps: List<String>, spec: TunnelSpec, role: String, arch: String,
                         keyFile: String, keyTargets: String, renew: Boolean, files: Map<String, String>): ToolScript {
        val inserts = linkedMapOf(
            "ROLLBACK" to rollbackBlock(),
            "BACKUP" to BACKUP_BLOCK,
            "RESTORE" to RESTORE_BLOCK.replace("\n", "\n  "),
            "PREPARE" to prepareBlock(spec, arch),
            "WRITE_COMMON" to WRITE_COMMON,
            "KEYS" to keyBlock(keyFile, renew, keyTargets),
            "START" to startBlock(spec),
            "UNTUNE" to untuneBlock().replace("\n", "\n  "),
            "TUNE" to tuningBlock(spec.tuning && role == TunnelSpec.ROLE_IRAN),
            "WATCHON" to watchBlock(if (role == TunnelSpec.ROLE_IRAN) iranWatchEnv(spec) else abroadWatchEnv(spec)),
            "FORWARD_FW" to if (role == TunnelSpec.ROLE_IRAN) forwardFirewall(spec) else ":"
        )
        inserts.putAll(files)
        inserts.putAll(commonFiles(spec, role))
        return ToolScripts.script(body, steps, inserts)
    }

    private fun writeTemplates(rotating: List<TunnelTransport>) = rotating.joinToString("\n") { t ->
        "write_file $DIR/tpl/${t.id}.json 0600 <<'EOF_TPL'\n@@TPL_${t.id}@@\nEOF_TPL"
    }.ifBlank { ":" }

    val ABROAD_STEPS = listOf("Prepare", "Download verified programs", "Write the configs", "Create keys", "Open the ports", "Start and verify")

    /**
     * Sets up (or updates) the exit on [abroadHost]. [renewKeys] replaces its REALITY key and
     * Hysteria2 certificate. Results: PUBKEY (REALITY public key), CERT (Hysteria2 certificate as
     * base64 PEM), PORTS.
     */
    fun abroadInstall(spec: TunnelSpec, arch: String, abroadHost: String, renewKeys: Boolean): ToolScript {
        validate(spec)
        require(ToolScripts.HOST.matches(abroadHost)) { "Invalid address of the server abroad" }
        val a = ToolScripts.arch(arch)
        val rotating = TunnelTransport.ROTATING.filter { it in spec.transports }
        val hy = if (TunnelTransport.HYSTERIA2 in spec.transports) 1 else 0
        val isIp = abroadHost.matches(Regex("[0-9.]+")) || abroadHost.contains(':')
        val san = if (isIp) "IP:$abroadHost" else "DNS:$abroadHost"
        val files = linkedMapOf("WRITE_TPL" to writeTemplates(rotating))
        rotating.forEach { files["TPL_${it.id}"] = TunnelConfigs.abroadTemplate(spec, it) }
        files["BASE"] = TunnelConfigs.abroadBase(spec)
        files["API"] = TunnelConfigs.api(spec)
        files["HY_SERVER"] = TunnelConfigs.abroadHysteria(spec, "$DIR/hy").trimEnd()
        // The REALITY exit BackPack links forward to (loopback only); it takes the same key as the other exits.
        val bpExit = if (spec.bpFailover && spec.bpExitPort > 0) 1 else 0
        files["BP_EXIT"] = if (bpExit == 1) TunnelConfigs.abroadBpExit(spec) else "{}"
        val keyTargets = rotating.map { "$DIR/tpl/${it.id}.json" } + if (bpExit == 1) listOf("$DIR/conf.d/${TunnelConfigs.BP_EXIT_FILE}") else emptyList()
        return assemble(
            """
            @@ROLLBACK@@

            @@PREPARE@@

            step 3
            @@WRITE_COMMON@@
            write_file $DIR/conf.d/00-base.json 0640 <<'EOF_BASE'
            @@BASE@@
            EOF_BASE
            §SUDO chgrp maximus $DIR/conf.d/00-base.json
            if [ ${if (spec.apiPort > 0) 1 else 0} = 1 ]; then
              write_file $DIR/conf.d/${TunnelConfigs.API_FILE} 0640 <<'EOF_API'
            @@API@@
            EOF_API
              §SUDO chgrp maximus $DIR/conf.d/${TunnelConfigs.API_FILE}
            else
              §SUDO rm -f $DIR/conf.d/${TunnelConfigs.API_FILE}
            fi
            if [ ${if (TunnelTransport.REVERSE in spec.transports) 1 else 0} = 0 ]; then §SUDO rm -f $DIR/conf.d/${TunnelConfigs.REVERSE_FILE}; fi
            if [ $bpExit = 1 ]; then
              write_file $DIR/conf.d/${TunnelConfigs.BP_EXIT_FILE} 0640 <<'EOF_BPX'
            @@BP_EXIT@@
            EOF_BPX
              §SUDO chgrp maximus $DIR/conf.d/${TunnelConfigs.BP_EXIT_FILE}
            else
              §SUDO rm -f $DIR/conf.d/${TunnelConfigs.BP_EXIT_FILE}
            fi
            @@WRITE_TPL@@
            OLD_HY=§(§SUDO awk '/^listen:/{sub(/.*:/, ""); print}' $DIR/hy/server.yaml 2>/dev/null || true)
            if [ $hy = 1 ]; then
              write_file $DIR/hy/server.yaml 0640 <<'EOF_HY'
            @@HY_SERVER@@
            EOF_HY
              §SUDO chgrp maximus $DIR/hy/server.yaml
            fi

            step 4
            @@KEYS@@
            result PUBKEY "§PUB"
            if [ $hy = 1 ]; then
              if [ ${if (renewKeys) 1 else 0} = 1 ] || ! §SUDO test -s "$DIR/hy/cert.pem"; then
                §SUDO openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 \
                  -keyout "$DIR/hy/key.pem" -out "$DIR/hy/cert.pem" -subj "/CN=maximus-tunnel" \
                  -addext "subjectAltName=$san" >/dev/null 2>&1
              fi
              §SUDO chown root:maximus "$DIR/hy/key.pem" "$DIR/hy/cert.pem"; §SUDO chmod 640 "$DIR/hy/key.pem"
              result CERT "§(§SUDO base64 "$DIR/hy/cert.pem" | tr -d '\n')"
            fi

            step 5
            OUT=§(§SUDO $ROTATE --no-restart)
            result PORTS "§(echo "§OUT" | sed -n 's/^PORTS= *//p')"
            if [ $hy = 1 ]; then
              fw_allow ${spec.hyPort} udp
              if [ -n "§OLD_HY" ] && [ "§OLD_HY" != ${spec.hyPort} ]; then fw_close "§OLD_HY" udp; fi
            elif [ -n "§OLD_HY" ]; then fw_close "§OLD_HY" udp; fi

            step 6
            @@START@@
            if [ ${if (abroadWatchEnv(spec) == null) 1 else 0} = 1 ]; then
              @@WATCHON@@
            fi
            """,
            ABROAD_STEPS, spec, TunnelSpec.ROLE_ABROAD, a,
            "$DIR/reality.key", keyTargets.joinToString(" "), renewKeys, files
        )
    }

    // ---------------------------------------------------------------- Iran server

    val IRAN_STEPS = listOf("Prepare", "Download verified programs", "Write the configs", "Create keys", "Open the phone's port", "Start and verify")

    /** Sets up (or updates) the Iran server. Results: PUBKEY (the phone's REALITY public key), PORTS. */
    fun iranInstall(spec: TunnelSpec, arch: String, abroadHost: String, renewKeys: Boolean, oldEntryPort: Int?,
                    iranHost: String = "127.0.0.1", webFiles: Map<String, String>? = null): ToolScript {
        validate(spec)
        require(ToolScripts.HOST.matches(abroadHost)) { "Invalid address of the server abroad" }
        require(spec.exitPublicKey.isNotEmpty()) { "Set up the server abroad first" }
        val a = ToolScripts.arch(arch)
        val rotating = TunnelTransport.ROTATING.filter { it in spec.transports }
        val hy = if (TunnelTransport.HYSTERIA2 in spec.transports) 1 else 0
        if (hy == 1) require(CERT.matches(spec.hyCertPem.trim())) { "Missing the Hysteria2 certificate of the server abroad" }
        oldEntryPort?.let { ToolScripts.port(it, "old") }
        val files = linkedMapOf("WRITE_TPL" to writeTemplates(rotating))
        rotating.forEach { files["TPL_${it.id}"] = TunnelConfigs.iranTemplate(spec, abroadHost, it) }
        files["BASE"] = TunnelConfigs.iranBase(spec)
        files["API"] = TunnelConfigs.api(spec)
        files["BLOCK"] = TunnelConfigs.iranDefaultBlock()
        files["HY_OUT"] = TunnelConfigs.iranHysteriaOutbound(spec)
        files["HY_CLIENT"] = TunnelConfigs.iranHysteriaClient(spec, abroadHost, "$DIR/hy")
        files["HY_CERT"] = spec.hyCertPem.trim()
        files["BP_FO"] = bpFailoverBlock(spec)
        // The web panel is optional: if it cannot be set up (no python3 with ssl), the tunnel stays installed.
        files["WEB"] = "(\n" + TunnelWeb.block(spec, iranHost, webFiles) +
            "\n) || { echo 'The web panel could not be set up; the tunnel itself is fine' >&2; result WEB failed; }"
        val closeOld = if (oldEntryPort != null && oldEntryPort != spec.entryPort) "fw_close $oldEntryPort tcp" else ":"
        return assemble(
            """
            @@ROLLBACK@@

            @@PREPARE@@

            step 3
            @@WRITE_COMMON@@
            write_file $DIR/conf.d/00-base.json 0640 <<'EOF_BASE'
            @@BASE@@
            EOF_BASE
            §SUDO chgrp maximus $DIR/conf.d/00-base.json
            if [ ${if (spec.apiPort > 0) 1 else 0} = 1 ]; then
              write_file $DIR/conf.d/${TunnelConfigs.API_FILE} 0640 <<'EOF_API'
            @@API@@
            EOF_API
              §SUDO chgrp maximus $DIR/conf.d/${TunnelConfigs.API_FILE}
            else
              §SUDO rm -f $DIR/conf.d/${TunnelConfigs.API_FILE}
            fi
            write_file $DIR/conf.d/${TunnelConfigs.IRAN_BLOCK_FILE} 0640 <<'EOF_BLOCK'
            @@BLOCK@@
            EOF_BLOCK
            §SUDO chgrp maximus $DIR/conf.d/${TunnelConfigs.IRAN_BLOCK_FILE}
            @@WRITE_TPL@@
            if [ $hy = 1 ]; then
              write_file $DIR/conf.d/30-t-hy2.json 0640 <<'EOF_HYOUT'
            @@HY_OUT@@
            EOF_HYOUT
              write_file $DIR/hy/client.yaml 0640 <<'EOF_HY'
            @@HY_CLIENT@@
            EOF_HY
              write_file $DIR/hy/abroad-cert.pem 0644 <<'EOF_CERT'
            @@HY_CERT@@
            EOF_CERT
              §SUDO chgrp maximus $DIR/conf.d/30-t-hy2.json $DIR/hy/client.yaml
            else
              §SUDO rm -f $DIR/conf.d/30-t-hy2.json
            fi
            if [ ${if (TunnelTransport.REVERSE in spec.transports) 1 else 0} = 1 ]; then
              write_file $DIR/reverse.env 0600 <<'EOF_RV'
            RV_FROM=$abroadHost
            RV_PORT=${spec.entryPort}
            RV_PROBE=${spec.rvProbePort.takeIf { it > 0 } ?: ""}
            EOF_RV
            else
              §SUDO rm -f $DIR/reverse.env
            fi
            @@BP_FO@@

            step 4
            @@KEYS@@
            result PUBKEY "§PUB"

            step 5
            OUT=§(§SUDO $ROTATE --no-restart)
            result PORTS "§(echo "§OUT" | sed -n 's/^PORTS= *//p')"
            fw_allow ${spec.entryPort} tcp
            $closeOld
            @@FORWARD_FW@@
            @@TUNE@@

            step 6
            @@START@@
            @@WATCHON@@
            @@WEB@@
            """,
            IRAN_STEPS, spec, TunnelSpec.ROLE_IRAN, a,
            "$DIR/entry.key", "$DIR/conf.d/00-base.json", renewKeys, files
        )
    }

    /**
     * Writes or removes the Iran server's outbound into the BackPack standby link ([TunnelConfigs.BP_TAG]),
     * by [TunnelSpec.failoverActive]. The balancer's fallbackTag in 00-base.json comes from the same spec.
     */
    private fun bpFailoverBlock(spec: TunnelSpec): String = if (spec.failoverActive) """
        write_file $DIR/conf.d/${TunnelConfigs.BP_FAILOVER_FILE} 0640 <<'EOF_BPFO'
        ${TunnelConfigs.iranBpFailover(spec).replace("\n", "\n        ")}
        EOF_BPFO
        §SUDO chgrp maximus $DIR/conf.d/${TunnelConfigs.BP_FAILOVER_FILE}
    """.trimIndent() else "§SUDO rm -f $DIR/conf.d/${TunnelConfigs.BP_FAILOVER_FILE}"

    val BP_LINK_STEPS = listOf("Point the fallback", "Restart and verify")

    /**
     * On the Iran server, after a BackPack link was set up, changed or removed: turns the balancer's
     * BackPack fallback on or off by [TunnelSpec.failoverActive] without reinstalling the tunnel. A
     * failed restart puts the previous files back.
     */
    fun bpLink(spec: TunnelSpec): ToolScript {
        validate(spec)
        val tag = if (spec.failoverActive) TunnelConfigs.BP_TAG else TunnelConfigs.fallbackTag(spec)
        require(Regex("^[a-z0-9-]{2,40}$").matches(tag)) { "Invalid fallback" }
        return ToolScripts.script(
            """
            step 1
            §SUDO test -f $DIR/conf.d/00-base.json || { echo 'Maximus Tunnel is not installed on this server' >&2; exit 22; }
            bak=§(§SUDO mktemp -d)
            §SUDO cp -p $DIR/conf.d/00-base.json "§bak/" 
            if §SUDO test -f $DIR/conf.d/${TunnelConfigs.BP_FAILOVER_FILE}; then §SUDO cp -p $DIR/conf.d/${TunnelConfigs.BP_FAILOVER_FILE} "§bak/"; fi
            @@BP_FO@@
            §SUDO sed -i -E 's/"fallbackTag": *"[^"]*"/"fallbackTag": "$tag"/' $DIR/conf.d/00-base.json
            §SUDO sed -i -E 's/^FALLBACK=.*/FALLBACK=${if (spec.failoverActive) "" else spec.balancerFallback.takeIf { it in TunnelTransport.ROTATING }?.id ?: ""}/' $DIR/rotate.env 2>/dev/null || true
            step 2
            §SUDO systemctl restart maximus-tunnel
            sleep 3
            if ! §SUDO systemctl is-active --quiet maximus-tunnel; then
              echo 'Xray did not start with the change; putting the previous files back' >&2
              §SUDO rm -f $DIR/conf.d/${TunnelConfigs.BP_FAILOVER_FILE}
              §SUDO cp -p "§bak"/* $DIR/conf.d/ 2>/dev/null || true
              §SUDO systemctl restart maximus-tunnel || true
              §SUDO rm -rf "§bak"
              exit 41
            fi
            §SUDO rm -rf "§bak"
            result FAILOVER ${if (spec.failoverActive) "on" else "off"}
            """,
            BP_LINK_STEPS, mapOf("BP_FO" to bpFailoverBlock(spec))
        )
    }

    val REVERSE_STEPS = listOf("Link back to the Iran server", "Start and verify")

    /**
     * On the server abroad, after the Iran server is set up: writes the reverse link to [iranHost]
     * (it needs the Iran server's public key) and restarts Xray. The server abroad only connects
     * out, so no port is opened for it.
     */
    fun abroadReverse(spec: TunnelSpec, iranHost: String): ToolScript {
        validate(spec)
        require(TunnelTransport.REVERSE in spec.transports)
        require(ToolScripts.HOST.matches(iranHost)) { "Invalid address of the Iran server" }
        return ToolScripts.script(
            """
            step 1
            write_file $DIR/conf.d/${TunnelConfigs.REVERSE_FILE} 0640 <<'EOF_RV'
            @@RV@@
            EOF_RV
            §SUDO chgrp maximus $DIR/conf.d/${TunnelConfigs.REVERSE_FILE}
            step 2
            §SUDO systemctl restart maximus-tunnel
            wait_active maximus-tunnel
            @@WATCHON@@
            result REVERSE linked
            """,
            REVERSE_STEPS,
            mapOf("RV" to TunnelConfigs.abroadReverse(spec, iranHost), "WATCHON" to watchBlock(abroadWatchEnv(spec)))
        )
    }

    // ---------------------------------------------------------------- manage

    val STATUS_STEPS = listOf("Read the tunnel", "Test each path")

    /**
     * On the Iran server: the current ports and a real request over each path to the server abroad,
     * each through a short-lived Xray that uses only that path. Results: PATH_<tag>=ok:<ms>:<exit ip>,
     * link:<rtt ms> (reverse connection open, no request carried) or fail; LOCAL_IPS and DIRECT_IP
     * (the Iran server's own addresses); PORTS, SVC_<unit>, TIME. See [TunnelStatus.fromResults].
     */
    fun iranStatus(): ToolScript = ToolScripts.script(
        """
        step 1
        result TIME "§(date +%s)"
        result PORTS "§(cat $DIR/ports 2>/dev/null | tr -s ' ' | sed 's/^ //')"
        for u in ${UNITS.joinToString(" ")}; do
          st=§(systemctl is-active §u 2>/dev/null || true)
          # A unit this tunnel does not use (Hysteria2 turned off) reports "off", not a failure.
          if [ "§st" != active ] && ! systemctl is-enabled --quiet §u 2>/dev/null; then st=off; fi
          result "SVC_§u" "§st"
        done
        # The Xray version on this server (the phone's libXray and both servers should match).
        result XRAY "§($BIN/xray version 2>/dev/null | awk 'NR == 1 {print §2}')"
        if §SUDO test -f /etc/systemd/system/maximus-spoof.service; then
          result SVC_maximus-spoof "§(systemctl is-active maximus-spoof 2>/dev/null || true)"
        fi
        step 2
        # The Iran server's own addresses: an exit equal to one of them proves nothing about abroad.
        own=§(hostname -I 2>/dev/null || true)
        if [ -z "§own" ] && have ip; then own=§(ip -o addr show scope global 2>/dev/null | awk '{sub(/\/.*/, "", §4); print §4}' | tr '\n' ' '); fi
        result LOCAL_IPS "§(echo §own)"
        result DIRECT_IP "§(curl -s --max-time 8 ${TunnelConfigs.TRACE_URL} 2>/dev/null | sed -n 's/^ip=//p' | head -n1)"
        # One path through a local SOCKS port: a 204 from one target, then the exit address from a
        # second, independent one. Prints ok:<ms>:<exit ip> or fail.
        probe() {
          r=§(curl -s -o /dev/null -w '%{http_code} %{time_total}' --max-time 12 -x "socks5h://127.0.0.1:§1" ${TunnelConfigs.PROBE_URL} 2>/dev/null || true)
          if [ "§(echo "§r" | awk '{print §1}')" != 204 ]; then echo fail; return 0; fi
          ip=§(curl -s --max-time 10 -x "socks5h://127.0.0.1:§1" ${TunnelConfigs.TRACE_URL} 2>/dev/null | sed -n 's/^ip=//p' | head -n1)
          echo "ok:§(echo "§r" | awk '{printf "%d", §2 * 1000}'):§ip"
        }
        work=§(mktemp -d)
        pid=""
        trap 'if [ -n "§pid" ]; then kill "§pid" 2>/dev/null || true; fi; rm -rf "§work"' EXIT
        i=0
        for f in §(§SUDO sh -c 'ls $DIR/conf.d/2*-t-*.json $DIR/conf.d/30-t-hy2.json 2>/dev/null' || true); do
          tag=§(basename "§f" .json | sed 's/^[0-9]*-//')
          i=§((i + 1))
          port=§((39000 + (§§ % 500) * 2 + i))
          rm -rf "§work/c"; mkdir -p "§work/c"
          printf '{"inbounds":[{"listen":"127.0.0.1","port":%s,"protocol":"socks","settings":{"udp":false}}]}\n' "§port" > "§work/c/00-in.json"
          §SUDO cat "§f" > "§work/c/10-out.json"
          $BIN/xray run -confdir "§work/c" >/dev/null 2>&1 &
          pid=§!
          n=0
          if have ss; then
            while [ §n -lt 25 ] && ! ss -Hlnt "sport = :§port" 2>/dev/null | grep -q .; do sleep 0.2; n=§((n + 1)); done
          else sleep 1; fi
          v=§(probe "§port")
          kill "§pid" 2>/dev/null || true; wait "§pid" 2>/dev/null || true; pid=""
          result "PATH_§tag" "§v"
        done
        rm -rf "§work"
        # Reverse: a real request through the running Xray's loopback test port, which can only use
        # the reverse link. Without one (older setups), or when the request fails, an open connection
        # from the server abroad is reported as "link" (kernel round trip), which is not proof of traffic.
        if §SUDO test -f $DIR/reverse.env; then
          RV_FROM=§(§SUDO sed -n 's/^RV_FROM=//p' $DIR/reverse.env)
          RV_PORT=§(§SUDO sed -n 's/^RV_PORT=//p' $DIR/reverse.env)
          RV_PROBE=§(§SUDO sed -n 's/^RV_PROBE=//p' $DIR/reverse.env)
          v=fail
          if [ -n "§RV_PROBE" ]; then v=§(probe "§RV_PROBE"); fi
          if [ "§v" = fail ]; then
            ips=§(getent ahosts "§RV_FROM" 2>/dev/null | awk '{print §1}' | sort -u | tr '\n' ' ')
            [ -n "§ips" ] || ips="§RV_FROM"
            rtt=""
            if have ss; then
              rtt=§(ss -Htni state established "( sport = :§RV_PORT )" 2>/dev/null | awk -v ips=" §ips " '
                /^[ \t]/ { if (m && match(§0, /rtt:[0-9.]+/)) { v = substr(§0, RSTART + 4, RLENGTH - 4) + 0; if (best == "" || v < best) best = v }; next }
                { p = §4; sub(/:[0-9]+§/, "", p); gsub(/[][]/, "", p); sub(/^::ffff:/, "", p); m = index(ips, " " p " ") > 0 }
                END { if (best != "") printf "%d", (best < 1 ? 1 : best) }')
            fi
            if [ -n "§rtt" ]; then v="link:§rtt"; fi
          fi
          result "PATH_${TunnelTransport.REVERSE.tagPrefix}" "§v"
        fi
        # Traffic per path and per forwarded port since the tunnel started (tunnels with link tuning).
        API=§(§SUDO sed -n 's/^API=//p' $DIR/rotate.env 2>/dev/null)
        if [ -n "§API" ] && §SUDO grep -q StatsService $DIR/conf.d/${TunnelConfigs.API_FILE} 2>/dev/null; then
          $BIN/xray api statsquery --server="127.0.0.1:§API" 2>/dev/null | awk -F'"' '
            /"name"/ { n = §4; v[n] = 0; o[++k] = n }
            /"value"/ { x = §3; gsub(/[^0-9]/, "", x); v[n] = x }
            END { for (i = 1; i <= k; i++) { split(o[i], a, ">>>"); t[a[2]] = 1; if (a[4] == "uplink") u[a[2]] = v[o[i]]; else d[a[2]] = v[o[i]] }
                  for (g in t) if (g ~ /^(t-|fw-)/) printf "%s %d %d\n", g, u[g], d[g] }' | while read -r g up dn; do
            result "TRAFFIC_§g" "§up:§dn"
          done
        fi
        # The path the balancer sends new connections over now (hardened link: RoutingService).
        if [ -n "§API" ] && §SUDO grep -q RoutingService $DIR/conf.d/${TunnelConfigs.API_FILE} 2>/dev/null; then
          result BALANCER "§($BIN/xray api bi --server="127.0.0.1:§API" abroad 2>/dev/null | grep -o 't-[a-z0-9-]*' | head -n1)"
        fi
        if §SUDO test -f $DIR/watch.env; then
          result WATCH "§(cat /run/maximus-tunnel-watch/last 2>/dev/null || echo waiting)"
          result WATCH_RESTARTS "§(wc -l < /run/maximus-tunnel-watch/restarts 2>/dev/null || echo 0)"
        fi
        """,
        STATUS_STEPS
    )

    /**
     * Puts back the setup this server ran before its last update (saved by the update itself). Used
     * when the server abroad was updated but the Iran server then failed, so the pair stays matched.
     */
    fun restorePrevious(): ToolScript = ToolScripts.script(
        """
        step 1
        if ! §SUDO test -d "$BACKUP_DIR/dir"; then echo 'No saved setup to put back' >&2; exit 33; fi
        @@RESTORE@@
        result RESTORED tunnel
        """,
        listOf("Put the previous setup back"),
        mapOf("RESTORE" to RESTORE_BLOCK)
    )

    /** A new rotation seed: every rotating port moves now, without waiting for the next period. */
    fun reseed(seed: String): ToolScript {
        require(HEX.matches(seed) && seed.length >= 32) { "Invalid seed" }
        return ToolScripts.script(
            """
            step 1
            §SUDO sed -i 's/^SEED=.*/SEED=$seed/' $DIR/rotate.env
            OUT=§(§SUDO $ROTATE)
            result PORTS "§(echo "§OUT" | sed -n 's/^PORTS= *//p')"
            """,
            listOf("Move the ports")
        )
    }

    /** Removes the tunnel from one server; [entryPort] closes the phone's port on the Iran server. */
    fun uninstall(role: String, entryPort: Int?, hyPort: Int?): ToolScript {
        entryPort?.let { ToolScripts.port(it, "entry") }
        hyPort?.let { ToolScripts.port(it, "Hysteria2") }
        val close = buildList {
            if (role == TunnelSpec.ROLE_ABROAD) add("for p in §(cat $DIR/ports 2>/dev/null || true); do fw_close \"§p\" tcp; done")
            if (role == TunnelSpec.ROLE_ABROAD && hyPort != null) add("fw_close $hyPort udp")
            if (role == TunnelSpec.ROLE_IRAN && entryPort != null) add("fw_close $entryPort tcp")
        }.joinToString("\n")
        return ToolScripts.script(
            """
            step 1
            §SUDO systemctl disable --now maximus-tunnel maximus-tunnel-hy maximus-tunnel-rotate.timer maximus-tunnel-watch.timer ${TunnelWeb.UNIT} >/dev/null 2>&1 || true
            if §SUDO test -f ${TunnelWeb.CONF_DIR}/panel.env; then
              wp=§(§SUDO sed -n 's/^PORT=//p' ${TunnelWeb.CONF_DIR}/panel.env)
              if [ -n "§wp" ]; then fw_close "§wp" tcp; fi
            fi
            §SUDO rm -rf /etc/systemd/system/${TunnelWeb.UNIT}.service ${TunnelWeb.LIB} ${TunnelWeb.CONF_DIR} ${TunnelWeb.STATE_DIR}
            @@CLOSE@@
            for e in §(§SUDO cat $DIR/forwards.fw 2>/dev/null || true); do
              r=§(echo "§e" | cut -d/ -f1); p=§(echo "§e" | cut -d/ -f2)
              if [ "§(echo "§r" | cut -d: -f1)" = "§(echo "§r" | cut -d: -f2)" ]; then fw_close "§(echo "§r" | cut -d: -f1)" "§p"; else fw_close "§r" "§p"; fi
            done
            §SUDO rm -f /etc/systemd/system/maximus-tunnel.service /etc/systemd/system/maximus-tunnel-hy.service \
              /etc/systemd/system/maximus-tunnel-rotate.service /etc/systemd/system/maximus-tunnel-rotate.timer $ROTATE \
              /etc/systemd/system/maximus-tunnel-watch.service /etc/systemd/system/maximus-tunnel-watch.timer $WATCH
            @@UNTUNE@@
            §SUDO rm -rf "$DIR" "$BIN"
            §SUDO systemctl daemon-reload
            result REMOVED tunnel
            """,
            listOf("Stop and remove"),
            mapOf("CLOSE" to close.ifBlank { ":" }, "UNTUNE" to untuneBlock())
        )
    }

    fun restart(): ToolScript = ToolScripts.script(
        """
        step 1
        units=maximus-tunnel
        if systemctl is-enabled --quiet maximus-tunnel-hy 2>/dev/null; then units="§units maximus-tunnel-hy"; fi
        §SUDO systemctl restart §units
        wait_active §units
        result RESTARTED tunnel
        """,
        listOf("Restart")
    )

    fun logs(lines: Int = 40): ToolScript = ToolScripts.script(
        "step 1\n§SUDO journalctl -u maximus-tunnel -u maximus-tunnel-hy -u maximus-tunnel-rotate -u maximus-spoof -n $lines --no-pager -o short-iso 2>&1 | tail -n $lines",
        listOf("Read logs")
    )
}
