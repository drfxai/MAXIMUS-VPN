#!/usr/bin/env python3
"""Network classifier probes, run inside the simulator's client namespace (netsim.sh).

Answers the four questions the apps' engine ordering depends on, each from one small probe:
  udp         a STUN binding request gets an answer (Snowflake / WebRTC, QUIC and WireGuard need UDP)
  cloudflare  a TLS handshake to 1.1.1.1:443 completes (the apps' cf=N/3 probe, one edge)
  sni_reset   a ClientHello naming a test-list SNI is answered with a TCP reset while a control SNI is not
  dns         the system resolver answers a test name with the poison address

Prints one JSON object. Nothing is sent after a handshake. This is the CI stand-in for the apps' own classifiers;
TODO(netsim): when Android / Windows expose a headless classifier CLI, run it next to this and compare (hooks/).
"""
import json, os, socket, ssl, struct, sys, time

POISON_IP = "10.10.34.36"
STUN = ("stun.l.google.com", 19302)


def udp_probe(timeout=3.0):
    try:
        host = socket.gethostbyname(STUN[0])
    except OSError as e:
        return "unknown", f"no DNS for STUN server ({e.__class__.__name__})"
    tid = os.urandom(12)
    req = struct.pack("!HHI", 0x0001, 0, 0x2112A442) + tid
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(timeout)
    try:
        for _ in range(2):
            s.sendto(req, (host, STUN[1]))
            try:
                data, _ = s.recvfrom(2048)
                if len(data) >= 20 and data[8:20] == tid:
                    return "open", "STUN answered"
            except socket.timeout:
                continue
        return "blocked", "no STUN answer in 2 tries"
    except OSError as e:
        # A local firewall drop surfaces as EPERM on send.
        return "blocked", "send refused (" + e.__class__.__name__ + ")"
    finally:
        s.close()


def tls_handshake(ip, sni, port=443, timeout=6.0):
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE  # a reachability probe: nothing is sent after the handshake
    raw = socket.create_connection((ip, port), timeout=timeout)
    try:
        with ctx.wrap_socket(raw, server_hostname=sni) as t:
            t.settimeout(timeout)
            return "ok"
    except ConnectionResetError:
        return "reset"
    except (socket.timeout, TimeoutError):
        return "timeout"
    except ssl.SSLError as e:
        return "tls-error:" + e.__class__.__name__
    except OSError as e:
        return "error:" + e.__class__.__name__


def cf_probe():
    try:
        r = tls_handshake("1.1.1.1", "one.one.one.one", timeout=5.0)
    except (socket.timeout, TimeoutError):
        r = "timeout"
    except OSError as e:
        r = "error:" + e.__class__.__name__
    return ("reachable" if r == "ok" else "blocked"), r


def sni_probe(ip, listed, control, port=443):
    def one(sni):
        try:
            return tls_handshake(ip, sni, port=port)
        except (socket.timeout, TimeoutError):
            return "timeout"
        except OSError as e:
            return "error:" + e.__class__.__name__
    a, b = one(listed), one(control)
    if a == "reset" and b != "reset":
        return "yes", f"listed={a} control={b}"
    if a == b == "reset":
        return "all-reset", f"listed={a} control={b}"
    return "no", f"listed={a} control={b}"


def dns_probe(name):
    try:
        ips = sorted({ai[4][0] for ai in socket.getaddrinfo(name, 443, socket.AF_INET, socket.SOCK_STREAM)})
    except OSError as e:
        return "failed", e.__class__.__name__
    if POISON_IP in ips:
        return "poisoned", ",".join(ips)
    return "clean", ",".join(ips)


def main():
    truth_ip = sys.argv[1] if len(sys.argv) > 1 else ""
    truth_port = int(sys.argv[2]) if len(sys.argv) > 2 else 443
    t0 = time.time()
    out = {}
    out["udp"], out["udp_detail"] = udp_probe()
    out["cloudflare"], out["cloudflare_detail"] = cf_probe()
    if truth_ip:
        out["sni_reset"], out["sni_detail"] = sni_probe(truth_ip, "sni-blocked.maximus.test", "cdn.maximus.test", truth_port)
    else:
        out["sni_reset"], out["sni_detail"] = "unknown", "no control address"
    out["dns"], out["dns_detail"] = dns_probe("www.wikipedia.org")
    out["seconds"] = round(time.time() - t0, 1)
    print(json.dumps(out))


if __name__ == "__main__":
    main()
