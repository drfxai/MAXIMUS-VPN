#!/usr/bin/env python3
"""Authenticated WARP provisioning and mandatory gateway pins for the exact pinned source."""
import pathlib, sys
root = pathlib.Path(sys.argv[1])
src = root / 'aether/src'
def replace(name, old, new):
    path = src / name
    text = path.read_text()
    if old not in text:
        raise SystemExit(f'Pinned Aether source mismatch: {name}: {old[:90]!r}')
    path.write_text(text.replace(old, new))
# Fingerprint customization must never turn verification off for HTTPS account calls.
replace('tls.rs', 'builder.set_verify(SslVerifyMode::NONE);',
'''builder.set_verify(SslVerifyMode::PEER);''')
text = (src / 'tls.rs').read_text()
start = text.index('pub(crate) fn verify_enabled() -> bool {')
end = text.index('\npub(crate) fn insecure() -> bool {', start)
text = text[:start] + 'pub(crate) fn verify_enabled() -> bool { true }\n' + text[end:]
# 2.5: AETHER_INSECURE would turn web (bridge/zerotrust) certificate checks off; never in this build.
old = '''pub(crate) fn insecure() -> bool {
    crate::settings::flag("AETHER_INSECURE")
}'''
assert old in text
text = text.replace(old, 'pub(crate) fn insecure() -> bool { false }')
# Reject missing pins instead of silently accepting a certificate without authentication.
old = '''        builder.set_verify(SslVerifyMode::PEER);
        announce_once("tls verification: none, this connection has no pins to check".to_string());'''
assert old in text
text = text.replace(old, '''        return Err(AetherError::Tls("Missing gateway SPKI pins".into()));''')
(src / 'tls.rs').write_text(text)
# Chrome's requested root IDs are not proof that Android trusts those roots. Let the
# authenticated API server supply its ordinary chain, checked against Android's CA bundle
# (MAXIMUS_CA_BUNDLE; a desktop build without it uses the system roots that Aether 2.5 loads).
# Keep the transport fingerprint (including MASQUE's separate SPKI policy) unchanged.
# Aether 2.5 checks web certificates itself unless --insecure; this build checks every request's host.
replace('https.rs', '        let mut config = configuration(fingerprint, verify.then_some(request.host))?;',
        '        let _ = verify;\n        let mut config = configuration(fingerprint, Some(request.host))?;')
replace('https.rs', '''    fingerprint.apply(&mut builder, ALPN_H2_HTTP1)?;
    if verify_host.is_some() {
        if crate::tls::load_os_roots(&mut builder) == 0 {''', '''    let mut api_fingerprint = fingerprint.clone();
    api_fingerprint.trust_anchors = None;
    api_fingerprint.apply(&mut builder, ALPN_H2_HTTP1)?;
    if verify_host.is_some() {
        if let Ok(bundle) = std::env::var("MAXIMUS_CA_BUNDLE") {
            builder.set_ca_file(bundle).map_err(|e| AetherError::Tls(e.to_string()))?;
        } else if cfg!(target_os = "android") {
            return Err(AetherError::Tls("Missing trusted certificate bundle".into()));
        } else if crate::tls::load_os_roots(&mut builder) == 0 {''')
replace('https.rs', '    fingerprint.prepare(&mut config, ALPN_H2_HTTP1)?;\n    Ok(config)',
        '    api_fingerprint.prepare(&mut config, ALPN_H2_HTTP1)?;\n    Ok(config)')
# Consumer registration always uses its authenticated API host for both HTTP and TLS.
replace('https.rs', '    let (address, port) = request.address.unwrap_or((request.host, request.port));', '''    if request.sni.is_some_and(|sni| sni != request.host) {
        return Err(AetherError::Tls("Account SNI must match authenticated host".into()));
    }
    let (address, port) = request.address.unwrap_or((request.host, request.port));''')
# Keep the account bootstrap proxy separate from the actual WARP transport uplink.
replace('https.rs', '    match crate::upstream::configured() {', '''    let api = std::env::var("MAXIMUS_API_UPSTREAM").ok()
        .map(|value| crate::upstream::Upstream::parse(&value)).transpose()?;
    match api.or_else(crate::upstream::configured) {''')
# A Direct OOB helper already changes the wire pattern. Fragmenting its input a
# second time differs from the Android TLS reachability probe and can break it.
# Retry only a failed TLS handshake, before HTTP bytes (and registration) were sent.
replace('https.rs', '''    tokio::time::timeout(
        timeout,
        exchange(request, fingerprint, ech, fragment, verify),
    )''', r'''    let bridged = std::env::var_os("MAXIMUS_API_UPSTREAM").is_some();
    let fragment = if bridged { FragmentConfig::disabled() } else { fragment };
    tokio::time::timeout(timeout, async {
        let mut ech = ech;
        let first = exchange(request, fingerprint, ech.as_deref_mut(), fragment, verify).await;
        match first {
            Err(ref error) if maximus_api_tls_retry(error) => {
                eprintln!("MAXIMUS_AETHER_API_TLS:compatible-retry");
                let compatible = Fingerprint {
                    groups: "X25519:P-256".to_string(),
                    grease: false,
                    permute_extensions: false,
                    ..Fingerprint::default()
                };
                // Same CA/hostname authentication and explicit ECH key. No HTTP
                // request existed on the failed TLS connection, so no signup is replayed.
                exchange(request, &compatible, ech, fragment, verify).await
            }
            other => other,
        }
    })''')
# Bound only the handshake, where no POST can have been written. A whole-request
# timeout remains non-retryable because the server may already have registered it.
replace('https.rs', '        match tokio_boring::connect(config, request.sni.unwrap_or(request.host), stream).await {', r'''        let handshake = tokio::time::timeout(Duration::from_secs(8),
            tokio_boring::connect(config, request.sni.unwrap_or(request.host), stream))
            .await.map_err(|_| AetherError::Tls(format!(
                "handshake with {}: pre-HTTP timeout", authority(address, port))))?;
        match handshake {''')
replace('https.rs', 'async fn exchange(', r'''fn maximus_api_tls_retry(error: &AetherError) -> bool {
    let AetherError::Tls(message) = error else { return false; };
    let lower = message.to_ascii_lowercase();
    message.starts_with("handshake with ") &&
        !["certificate", "hostname", "unknown ca", "unknown_ca", "ip address mismatch", "ech"].iter().any(|word| lower.contains(*word))
}

#[cfg(test)]
mod maximus_api_retry_tests {
    use super::*;
    #[test]
    fn only_pre_http_handshake_errors_can_retry() {
        assert!(maximus_api_tls_retry(&AetherError::Tls("handshake with api: connection reset".into())));
        assert!(maximus_api_tls_retry(&AetherError::Tls("handshake with api: pre-HTTP timeout".into())));
        for text in ["handshake with api: CERTIFICATE_VERIFY_FAILED", "handshake with api: hostname mismatch",
            "handshake with api: unknown ca", "handshake with api: TLSV1_ALERT_UNKNOWN_CA",
            "handshake with api: IP address mismatch", "handshake with api: ECH_REJECTED", "Missing trusted certificate bundle"] {
            assert!(!maximus_api_tls_retry(&AetherError::Tls(text.into())));
        }
        // Includes response timeouts: POST might already have registered the device.
        assert!(!maximus_api_tls_retry(&AetherError::Api("registration did not answer".into())));
        assert!(!maximus_api_tls_retry(&AetherError::Api("h2 answer failed".into())));
    }
}

async fn exchange(''')

# Android account HTTPS adapter: authenticated loopback IPC, only the two WARP
# account hosts. Explicit ECH remains on native TLS rather than silently losing ECH.
replace('https.rs', '    let (address, port) = request.address.unwrap_or((request.host, request.port));', r'''    if ech.is_none() && matches!(request.host, "api.devices.cloudflare.com" | "api.cloudflareclient.com") {
        if let Ok(address) = std::env::var("MAXIMUS_API_HTTP") {
            let relay: std::net::SocketAddr = address.parse()
                .map_err(|_| AetherError::Api("Invalid account adapter address".into()))?;
            if !relay.ip().is_loopback() { return Err(AetherError::Api("Account adapter must be loopback".into())); }
            let token = std::env::var("MAXIMUS_API_HTTP_TOKEN")
                .map_err(|_| AetherError::Api("Account adapter authentication missing".into()))?;
            if token.len() < 32 || !token.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') {
                return Err(AetherError::Api("Invalid account adapter authentication".into()));
            }
            let mut headers = request.headers.to_vec();
            headers.push(("X-Maximus-Api-Token".into(), token));
            let local = Request { method: request.method, host: request.host, port: request.port,
                address: None, sni: None, path: request.path, headers: &headers, body: request.body };
            return over_http1(TcpStream::connect(relay).await?, &local).await;
        }
    }
    let (address, port) = request.address.unwrap_or((request.host, request.port));''')

# Require per-session RFC1929 credentials on the engine itself, including UDP associations.
replace('socks.rs', '    sock.write_all(&[VER, 0x00]).await?;\n    Ok(())', r'''    let expected_user = std::env::var("MAXIMUS_SOCKS_USER").unwrap_or_default();
    let expected_pass = std::env::var("MAXIMUS_SOCKS_PASS").unwrap_or_default();
    if expected_user.is_empty() || expected_pass.is_empty() || !methods.contains(&2) {
        sock.write_all(&[VER, 0xff]).await?;
        return Err(AetherError::Other("SOCKS authentication required".into()));
    }
    sock.write_all(&[VER, 2]).await?;
    let version = sock.read_u8().await?;
    let user_len = sock.read_u8().await? as usize;
    let mut user = vec![0u8; user_len];
    sock.read_exact(&mut user).await?;
    let pass_len = sock.read_u8().await? as usize;
    let mut pass = vec![0u8; pass_len];
    sock.read_exact(&mut pass).await?;
    let eq = |a: &[u8], b: &[u8]| -> bool {
        let mut difference = a.len() ^ b.len();
        for i in 0..a.len().max(b.len()) {
            difference |= usize::from(a.get(i).copied().unwrap_or(0) ^ b.get(i).copied().unwrap_or(0));
        }
        difference == 0
    };
    let valid = (version == 1) & eq(&user, expected_user.as_bytes()) & eq(&pass, expected_pass.as_bytes());
    sock.write_all(&[1, if valid { 0 } else { 1 }]).await?;
    if !valid { return Err(AetherError::Other("SOCKS credential refused".into())); }
    Ok(())''')
# An auth challenge also proves that a listener is serving; it does not grant proxy access.
replace('socks.rs', 'Some(reply == [VER, 0x00])', 'Some(reply == [VER, 0xff])')
# A local-only options validation entry for Android packaging checks; it opens no listeners.
replace('lib.rs', '    upstream::check_setting()?;', '''    upstream::check_setting()?;
    if std::env::var("MAXIMUS_VALIDATE_OPTIONS").as_deref() == Ok("1") {
        println!("MAXIMUS_AETHER_OPTIONS_OK");
        return Ok(());
    }''')
# Emit fixed stage events even when upstream logging is suppressed. A saved identity
# still refreshes its account before gateway selection; neither event proves traffic.
replace('lib.rs', '    upstream::check_setting()?;', '''    upstream::check_setting()?;
    eprintln!("MAXIMUS_AETHER_STAGE:account");''')
# Aether 2.5 moved the transports from lib.rs into modes/.
for function, name in (('run_masque', 'modes/masque.rs'), ('run_wireguard', 'modes/wireguard.rs')):
    path = src / name
    text = path.read_text()
    start = text.index(f'async fn {function}(')
    body = text.index(') -> Result<()> {', start) + len(') -> Result<()> {')
    text = text[:body] + '\n    eprintln!("MAXIMUS_AETHER_STAGE:identity");' + text[body:]
    path.write_text(text)
replace('modes/masque.rs', '    let mode = prober::ScanMode::parse(mode_str);', '''    eprintln!("MAXIMUS_AETHER_STAGE:scan");
    let mode = prober::ScanMode::parse(mode_str);''')
replace('modes/wireguard.rs', '    let mode = wg_prober::WgScanMode::parse(mode_str);', '''    eprintln!("MAXIMUS_AETHER_STAGE:scan");
    let mode = wg_prober::WgScanMode::parse(mode_str);''')
for name in ('modes/masque.rs', 'modes/wireguard.rs'):
    replace(name, '        log::info!("[+] using cloudflare edge {peer}");', '''        eprintln!("MAXIMUS_AETHER_STAGE:transport");
        log::info!("[+] using cloudflare edge {peer}");''')
# WhiteAestherMobile reports authenticated discovery separately from tunnel startup.
# Keep the bundled CluvexStudio scanner and expose its exhausted-scan result without endpoint data.
replace('modes/masque.rs', '    let best = prober::hunt_best_gateway_avoiding(&probe, mode, avoid).await?;', '''    let best = prober::hunt_best_gateway_avoiding(&probe, mode, avoid)
        .await
        .inspect_err(|error| {
            if matches!(error, AetherError::NoCleanEndpoint) {
                eprintln!("MAXIMUS_AETHER_SCAN_EXHAUSTED");
            }
        })?;''')
# Mark the precise SOCKS listener only when it is being served.
replace('socks.rs', '    let listen = listener.borrow().local_addr()?;', '''    let listen = listener.borrow().local_addr()?;
    eprintln!("MAXIMUS_AETHER_SOCKS_READY:{}", listen.port());''')
replace('socks.rs', '    log::info!("[+] {kind} listening on {listen}");', '''    log::info!("[+] {kind} listening on {listen}");
    eprintln!("MAXIMUS_AETHER_SOCKS_READY:{}", listen.port());''')
replace('psiphon.rs', '    let socks_relay = async move {\n        if routed {',
'''    eprintln!("MAXIMUS_AETHER_SOCKS_READY:{}", listen.port());
    let socks_relay = async move {
        if routed {''')
# The bundled relay clients authenticate to the tunnel listener as external app clients do.
with (src / 'upstream.rs').open('a') as output:
    output.write(r'''
pub fn maximus_loopback_proxy(address: std::net::SocketAddr) -> String {
    let user = std::env::var("MAXIMUS_SOCKS_USER").unwrap_or_default();
    let pass = std::env::var("MAXIMUS_SOCKS_PASS").unwrap_or_default();
    if user.is_empty() || pass.is_empty() { return format!("socks5://{address}"); }
    format!("socks5://{}:{}@{}", percent_encode(&user), percent_encode(&pass), address)
}
''')
replace('tor.rs', '                    format!("socks5://{tunnel}")\n                        .parse()',
        '                    crate::upstream::maximus_loopback_proxy(tunnel)\n                        .parse()')
replace('psiphon.rs', 'Some(format!("socks5://{through}"))', 'Some(crate::upstream::maximus_loopback_proxy(through))')
# Aether 2.5's own clients of its authenticated listeners: the --handshake-via carrier psiphon dials, and the
# bridge and exit-country lookups (reqwest, socks5h) through the tunnel's listener.
replace('handoff.rs', '        url: format!("socks5://{outer_addr}"),', '        url: crate::upstream::maximus_loopback_proxy(outer_addr),')
replace('bridges.rs', 'reqwest::Proxy::all(format!("socks5h://{proxy}"))', 'reqwest::Proxy::all(crate::upstream::maximus_loopback_proxy(proxy).replacen("socks5://", "socks5h://", 1))')
replace('exitloc.rs', 'reqwest::Proxy::all(format!("socks5h://{proxy}"))', 'reqwest::Proxy::all(crate::upstream::maximus_loopback_proxy(proxy).replacen("socks5://", "socks5h://", 1))')
replace('modes/gool.rs', 'let tunnel = upstream::Upstream::parse(&format!("socks5h://{through}"))?;',
        'let tunnel = upstream::Upstream::parse(&upstream::maximus_loopback_proxy(through))?;')
# carrier_upstream also connects to the authenticated Tor listener. Psiphon uses its own proxy.
replace('carrier.rs', '    let setting = format!("socks5://{socks}");', '''    let setting = if name == "tor" {
        upstream::maximus_loopback_proxy(socks)
    } else { format!("socks5://{socks}") };''')
# WireGuard data-plane MTU chosen by the app for links whose WireGuard handshake passes but whose
# full-size packets are dropped (common on Iranian mobile carriers). AETHER_WG_MTU accepts 1180-1420;
# unset or out of range keeps upstream's 1280. The inner WARP-in-WARP hop always fits inside the outer.
# Aether 2.5 keeps these in modes/mod.rs; its submodules reach them through super::.
replace('modes/mod.rs', 'const H2_TUNNEL_MTU: usize = 1500;', '''const H2_TUNNEL_MTU: usize = 1500;

fn maximus_wg_mtu() -> usize {
    std::env::var("AETHER_WG_MTU")
        .ok()
        .and_then(|value| value.trim().parse::<usize>().ok())
        .filter(|mtu| (1180..=1420).contains(mtu))
        .unwrap_or(TUNNEL_MTU)
}

fn maximus_wg_inner_mtu() -> usize {
    INNER_MTU.min(maximus_wg_mtu().saturating_sub(80))
}''')
replace('modes/wireguard.rs', '''        TUNNEL_MTU,
        inbound_rx,
        outbound_tx,
    )?;''', '''        super::maximus_wg_mtu(),
        inbound_rx,
        outbound_tx,
    )?;
    eprintln!("MAXIMUS_AETHER_WG_MTU:{}", super::maximus_wg_mtu());''')
replace('modes/gool.rs', 'establish_wg(&primary, peer, TUNNEL_MTU, true, 5, "outer")',
        'establish_wg(&primary, peer, super::maximus_wg_mtu(), true, 5, "outer")')
replace('modes/gool.rs', 'establish_wg(&secondary, forwarder, INNER_MTU, false, 20, "inner")',
        'establish_wg(&secondary, forwarder, super::maximus_wg_inner_mtu(), false, 20, "inner")')
replace('modes/gool.rs', 'establish_wg(identity, forwarder, INNER_MTU, false, 25, "inner")',
        'establish_wg(identity, forwarder, super::maximus_wg_inner_mtu(), false, 25, "inner")')
# WARP account API lanes for Iranian mobile networks (UAC SNI Spoofer 200de3b oob.rs/relay.rs,
# AGPL-3.0-only, adapted): an OOB/urgent-byte ClientHello desync to api.cloudflareclient.com and an
# optional user-owned Worker relay race Aether's own call; only the first finished handshake sends
# the request, so nothing is replayed. Opt-in per run (AETHER_API_OOB=1 / AETHER_API_RELAY=https://..).
here = pathlib.Path(__file__).resolve().parent
# In the source offer this script is MAXIMUS_PATCH.py beside MAXIMUS_PATCH_FILES/.
lane_source = next(p for p in (here / 'aether/maximus_api_lane.rs', here / 'MAXIMUS_PATCH_FILES/aether/maximus_api_lane.rs') if p.is_file())
(src / 'maximus_api_lane.rs').write_text(lane_source.read_text())
replace('https.rs', '    let (address, port) = request.address.unwrap_or((request.host, request.port));', r"""    if maximus_api_lane::applies(request) {
        return maximus_api_lane::race(request, fingerprint, ech, fragment).await;
    }
    let (address, port) = request.address.unwrap_or((request.host, request.port));""")
with (src / 'https.rs').open('a') as output:
    output.write('\n#[path = "maximus_api_lane.rs"]\nmod maximus_api_lane;\n')
# MASQUE-H2 download path (idea from UAC SNI Spoofer core/aether h2_receive.rs and its
# AETHER_MASQUE_H2_SOCKET_TUNING, AGPL-3.0-only, used with the owner's authorization; rewritten here).
# 1) Backpressure: when the netstack's inbound queue is full, wait for room instead of dropping the
#    datagram, and only then return the bytes to the HTTP/2 flow-control window, so a slow consumer
#    slows the server down instead of making every inner TCP flow retransmit and shrink its window.
#    A wait is bounded (H2_INBOUND_WAIT) so a wedged consumer can never freeze ping/close handling.
# 2) 1 MB SO_SNDBUF/SO_RCVBUF on the outer TCP socket, set before connect so the window scale fits.
replace('masque_h2.rs', '''                    Some(Ok(chunk)) => {
                        let _ = recv_body.flow_control().release_capacity(chunk.len());
                        capsules.push(&chunk);
                        let got_data = drain_capsules(&mut capsules, &inbound_tx, &addr_tx);''', '''                    Some(Ok(chunk)) => {
                        capsules.push(&chunk);
                        let got_data = drain_capsules(&mut capsules, &inbound_tx, &addr_tx).await;
                        // Flow-control credit goes back only once the packets were handed on.
                        let _ = recv_body.flow_control().release_capacity(chunk.len());''')
replace('masque_h2.rs', '''fn drain_capsules(
    capsules: &mut CapsuleParser,''', """/// Longest wait for room in the netstack's inbound queue before one datagram is dropped.
const H2_INBOUND_WAIT: Duration = Duration::from_secs(2);

async fn drain_capsules(
    capsules: &mut CapsuleParser,""")
replace('masque_h2.rs', '''                match inbound_tx.try_send(pkt) {
                    Ok(()) => {}
                    Err(mpsc::error::TrySendError::Full(_)) => {
                        log::trace!("[h2] inbound queue full, dropping datagram");
                    }
                    Err(mpsc::error::TrySendError::Closed(_)) => return delivered,
                }''', '''                match inbound_tx.try_send(pkt) {
                    Ok(()) => {}
                    Err(mpsc::error::TrySendError::Full(pkt)) => {
                        // Backpressure: wait for the consumer rather than drop (MAXIMUS).
                        match tokio::time::timeout(H2_INBOUND_WAIT, inbound_tx.send(pkt)).await {
                            Ok(Ok(())) => {}
                            Ok(Err(_)) => return delivered,
                            Err(_) => log::debug!("[h2] inbound queue stalled, dropped one datagram"),
                        }
                    }
                    Err(mpsc::error::TrySendError::Closed(_)) => return delivered,
                }''')
replace('masque_h2.rs', '''        _ => crate::egress::tcp_connect(peer)
            .await
            .map_err(AetherError::Io),
    }
}''', '''        _ => maximus_h2_tcp_connect(peer).await.map_err(AetherError::Io),
    }
}

/// SO_SNDBUF / SO_RCVBUF asked for on the outer HTTP/2 TCP socket (the kernel may clamp it).
const MAXIMUS_H2_SOCKET_BUFFER: u32 = 1024 * 1024;

/// `egress::tcp_connect` plus 1 MB socket buffers, set before connect (MAXIMUS).
async fn maximus_h2_tcp_connect(peer: SocketAddr) -> std::io::Result<TcpStream> {
    let socket = if peer.is_ipv4() {
        tokio::net::TcpSocket::new_v4()?
    } else {
        tokio::net::TcpSocket::new_v6()?
    };
    crate::egress::apply(socket2::SockRef::from(&socket))?;
    // Best effort: a refused size keeps the system default.
    let _ = socket.set_send_buffer_size(MAXIMUS_H2_SOCKET_BUFFER);
    let _ = socket.set_recv_buffer_size(MAXIMUS_H2_SOCKET_BUFFER);
    socket.connect(peer).await
}''')
# Build 180 device test (A7): a gateway scan only said "completed without a verified endpoint". Count the endpoints a
# scan tries and the stage each failed probe stopped at (TCP connect, TLS/pin, HTTP/2 CONNECT, timeout), and name the
# SNI and address family, as fixed MAXIMUS_AETHER_SCAN lines. Counts and stage words only: no endpoint address or key.
replace('prober.rs', '    let ironclad = mode == ScanMode::Ironclad;\n', r"""    maximus_scan_reset();
    eprintln!("MAXIMUS_AETHER_SCAN:start candidates={} family={} sni={} names={}", candidates.len(), effective_ip.label(),
        maximus_sni_label(probe.guises.first().map(|g| g.sni.as_str()).unwrap_or("")), probe.guises.len());
    let ironclad = mode == ScanMode::Ironclad;
""")
replace('prober.rs', '''            Ok(pr)
        }
        None => Err(AetherError::NoCleanEndpoint),
''', r"""            maximus_scan_report("found");
            // Aether 2.5 picks the server name (and opener) among several; tell the app which one answered.
            if let Some(guise) = probe.guises.get(pr.guise) {
                eprintln!("MAXIMUS_AETHER_SNI:{} opener={}", maximus_sni_label(&guise.sni), guise.opener);
            }
            Ok(pr)
        }
        None => {
            maximus_scan_report("none");
            Err(AetherError::NoCleanEndpoint)
        }
""")
replace('prober.rs', 'log::trace!("h2 probe {ip}:{port} -> {e}");', 'maximus_note_fail(&e);\n                log::trace!("h2 probe {ip}:{port} -> {e}");')
replace('prober.rs', 'log::trace!("probe {ip}:{port} -> {e}");', 'maximus_note_fail(&e);\n            log::trace!("probe {ip}:{port} -> {e}");')
replace('prober.rs', 'log::trace!("[-] ironclad {ip}:{port} failed real http check: {e}");',
        'maximus_note_fail(&e);\n                log::trace!("[-] ironclad {ip}:{port} failed real http check: {e}");')
with (src / 'prober.rs').open('a') as output:
    output.write(r"""
// MAXIMUS: per-scan failure stage counters (see harden-aether.py, Build 181 A7).
static MAXIMUS_FAIL_TCP: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static MAXIMUS_FAIL_TLS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static MAXIMUS_FAIL_H2: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static MAXIMUS_FAIL_TIMEOUT: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static MAXIMUS_FAIL_OTHER: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

fn maximus_scan_reset() {
    for counter in [&MAXIMUS_FAIL_TCP, &MAXIMUS_FAIL_TLS, &MAXIMUS_FAIL_H2, &MAXIMUS_FAIL_TIMEOUT, &MAXIMUS_FAIL_OTHER] {
        counter.store(0, std::sync::atomic::Ordering::Relaxed);
    }
}

/// The stage a failed probe stopped at, from its error text: 0 TCP, 1 TLS or pin, 2 HTTP/2 or MASQUE, 3 timeout, 4 other.
fn maximus_fail_stage(text: &str) -> usize {
    let t = text.to_ascii_lowercase();
    if t.contains("timed out") || t.contains("timeout") || t.contains("deadline") || t.contains("elapsed") {
        3
    } else if t.contains("pin") || t.contains("certificate") || t.contains("tls") || t.contains("handshake") || t.contains("ssl") {
        1
    } else if t.contains("refused") || t.contains("unreachable") || t.contains("reset") || t.contains("connect") || t.contains("broken pipe") {
        0
    } else if t.contains("status") || t.contains("h2") || t.contains("http") || t.contains("capsule") || t.contains("stream") {
        2
    } else {
        4
    }
}

fn maximus_note_fail<E: std::fmt::Display>(error: &E) {
    let counter = match maximus_fail_stage(&error.to_string()) {
        0 => &MAXIMUS_FAIL_TCP,
        1 => &MAXIMUS_FAIL_TLS,
        2 => &MAXIMUS_FAIL_H2,
        3 => &MAXIMUS_FAIL_TIMEOUT,
        _ => &MAXIMUS_FAIL_OTHER,
    };
    counter.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
}

/// The SNI as a label: a DNS name is shown, anything else (unexpected) only as "custom".
fn maximus_sni_label(sni: &str) -> String {
    if !sni.is_empty() && sni.len() <= 253 && sni.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-') {
        sni.to_string()
    } else {
        "custom".to_string()
    }
}

fn maximus_scan_report(result: &str) {
    let load = |c: &std::sync::atomic::AtomicUsize| c.load(std::sync::atomic::Ordering::Relaxed);
    eprintln!("MAXIMUS_AETHER_SCAN:result={} failed_tcp={} failed_tls={} failed_h2={} failed_timeout={} failed_other={}",
        result, load(&MAXIMUS_FAIL_TCP), load(&MAXIMUS_FAIL_TLS), load(&MAXIMUS_FAIL_H2),
        load(&MAXIMUS_FAIL_TIMEOUT), load(&MAXIMUS_FAIL_OTHER));
}
""")
# The bundled tunnel-core (scripts/engines/psiphon.sh, rev 0848e91) has no FRONTED-MEEK-CDN-* protocols, so a
# LimitTunnelProtocols naming one is rejected at config load ("invalid tunnel protocol: FRONTED-MEEK-CDN-OSSH") and
# Aether -> Psiphon exited before it was ready (Android 15 emulator, build 187, 2026-12-02). Keep them out of the
# default and chained lists; the explicit CDN mode (AETHER_PSIPHON_MODE=cdn, not used by the app) is left as it is.
text = (src / 'psiphon.rs').read_text()
start = text.index('const NON_INPROXY_PROTOCOLS: &[&str] = &[')
end = text.index('pub enum Shape {', start)
block = text[start:end]
cdn = [line for line in block.splitlines(keepends=True) if line.strip().startswith('"FRONTED-MEEK-CDN-')]
if len(cdn) != 5:
    raise SystemExit('Pinned Aether source mismatch: psiphon.rs CDN protocol lists')
block = ''.join(line for line in block.splitlines(keepends=True) if not line.strip().startswith('"FRONTED-MEEK-CDN-'))
(src / 'psiphon.rs').write_text(text[:start] + block + text[end:])
# 2026-12-07: post-quantum badge. The TLS profiles (AetherTlsProfiles) offer the hybrid X25519MLKEM768 first with
# X25519 as the fallback; after each MASQUE handshake, report the group BoringSSL actually negotiated
# (SSL_get_curve_id, an IANA group id such as 0x11ec) on a fixed line, so the app shows the badge only for a real
# hybrid key exchange. Only the numeric id is printed: no address, name or key.
replace('masque_h2.rs', '''            Ok(tls) => {
                if ech.is_some() {''', '''            Ok(tls) => {
                eprintln!("MAXIMUS_AETHER_TLS_GROUP:h2:{}", tls.ssl().curve().unwrap_or(0));
                if ech.is_some() {''')
replace('quic.rs', '''            established_ever = true;''', '''            established_ever = true;
            {
                let ssl: &mut boring::ssl::SslRef = conn.as_mut();
                eprintln!("MAXIMUS_AETHER_TLS_GROUP:h3:{}", ssl.curve().unwrap_or(0));
            }''')
(root / 'MAXIMUS_POLICY').write_text('WARP API: CA + hostname on every lane (direct, OOB, relay); MASQUE: mandatory upstream SPKI pins\n')
print('Aether authenticated registration and gateway pin policy applied')
