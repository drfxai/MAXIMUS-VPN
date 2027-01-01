#!/usr/bin/env python3
"""Real Xray run of Maximus Manager's post-quantum Xray install, using fixtures from MmPostQuantumTest.

1. Runs the installer's own key-filling shell (xray vlessenc / xray mldsa65) against the pinned server Xray.
2. Checks the filled server config with `xray run -test` and starts it on loopback.
3. Builds a client from the outbound the app itself made for the share link, with the reported client keys.
4. Proves traffic flows (REALITY + VLESS Encryption + Vision + ML-DSA-65), and that a client without VLESS
   Encryption and a client with a wrong ML-DSA-65 key are both refused.

The server Xray is the one Maximus Manager installs (server-tools release, SHA-256 pinned in
tools/server-tools/SHA256SUMS). REALITY borrows TLS from the fixture's target site, so this needs internet.
"""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import hashlib
import shutil
import socket
import subprocess
import tempfile
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
SUMS = ROOT / "tools" / "server-tools" / "SHA256SUMS"
# The release the app installs from (ServerBinaries.RELEASE_TAG), so this runs exactly the Xray users get.
TAG = re.search(r'RELEASE_TAG = "([^"]+)"', (ROOT / "app/src/main/java/com/example/panels/servers/ToolScripts.kt").read_text()).group(1)
URL = f"https://github.com/drfxai/MAXIMUS-VPN/releases/download/{TAG}/" + "{name}"
PROBES = ["https://www.cloudflare.com/cdn-cgi/trace", "https://www.google.com/generate_204"]


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def pinned_xray(dest: Path) -> Path:
    arch = {"x86_64": "amd64", "amd64": "amd64", "aarch64": "arm64", "arm64": "arm64"}[platform.machine().lower()]
    name = f"xray-linux-{arch}"
    sha = next(line.split()[0] for line in SUMS.read_text().splitlines() if line.split()[1] == name)
    path = dest / name
    with urllib.request.urlopen(URL.format(name=name), timeout=120) as r:
        path.write_bytes(r.read())
    got = hashlib.sha256(path.read_bytes()).hexdigest()
    if got != sha:
        raise SystemExit(f"{name}: SHA-256 {got} does not match the pinned {sha}")
    path.chmod(0o755)
    return path


def wait_port(port, proc, what, timeout=10):
    end = time.time() + timeout
    while time.time() < end:
        if proc.poll() is not None:
            out = proc.stdout.read() if proc.stdout else ''
            log = getattr(proc, 'log_path', None)
            if not out and log is not None and Path(log).exists():
                out = Path(log).read_text()[-2000:]
            raise SystemExit(f"{what} exited: {out}")
        with socket.socket() as s:
            if s.connect_ex(("127.0.0.1", port)) == 0:
                return
        time.sleep(0.2)
    raise SystemExit(f"{what} did not listen on {port}")


def through(socks_port, tries=3):
    """True when an HTTPS request through the client's SOCKS port succeeds."""
    for _ in range(tries):
        for url in PROBES:
            r = subprocess.run(["curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "--max-time", "15",
                                "-x", f"socks5h://127.0.0.1:{socks_port}", url], capture_output=True, text=True)
            if r.stdout.strip() in ("200", "204"):
                return True
        time.sleep(1)
    return False


def client_config(outbound: dict, server_port: int, socks_port: int) -> dict:
    ob = json.loads(json.dumps(outbound))
    settings = ob["settings"]
    # The flat form the app sends to libXray v26.12.31 (Xray-core #7505); the nested vnext form of older fixtures too.
    server = settings["vnext"][0] if "vnext" in settings else settings
    server["address"], server["port"] = "127.0.0.1", server_port
    sockopt = ob.get("streamSettings", {}).get("sockopt", {})
    sockopt.pop("dialerProxy", None)  # the app's fragment hop is not part of this check
    ob["tag"] = "proxy"
    return {"log": {"loglevel": "warning"},
            "inbounds": [{"listen": "127.0.0.1", "port": socks_port, "protocol": "socks", "settings": {"udp": False}}],
            "outbounds": [ob]}


def run(xray, cfg: Path, log: Path):
    """Xray on [cfg], its output in [log]; wait_port shows the log when it exits early."""
    p = subprocess.Popen([str(xray), "run", "-c", str(cfg)], stdout=log.open("w"), stderr=subprocess.STDOUT)
    p.log_path = log
    return p


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixtures", required=True)
    ap.add_argument("--xray", help="use this Xray instead of downloading the pinned server build")
    a = ap.parse_args()
    fx = Path(a.fixtures)
    meta = json.loads((fx / "meta.json").read_text())
    work = Path(tempfile.mkdtemp(prefix="mm-pq-"))
    procs = []
    try:
        xray = Path(a.xray) if a.xray else pinned_xray(work)
        print(subprocess.run([str(xray), "version"], capture_output=True, text=True).stdout.splitlines()[0])

        # 1. The installer's own fill script against the real binary.
        server_port = free_port()
        server = json.loads((fx / "server.json").read_text())
        inbound = server["inbounds"][0]
        inbound["listen"], inbound["port"] = "127.0.0.1", server_port
        cfg = work / "config.json"
        cfg.write_text(json.dumps(server, indent=2))
        script = (fx / "pq-fill.sh").read_text().replace(meta["bin"], str(xray)).replace(meta["config"], str(cfg))
        (work / "pq-fill.sh").write_text(script)
        env = dict(os.environ, SUDO="")
        r = subprocess.run(["sh", str(work / "pq-fill.sh")], capture_output=True, text=True, env=env, timeout=120)
        if r.returncode != 0:
            raise SystemExit(f"pq-fill.sh failed ({r.returncode}): {r.stdout}{r.stderr}")
        results = {}
        for line in r.stdout.splitlines():
            if line.startswith("##RESULT "):
                k, _, v = line[len("##RESULT "):].partition("=")
                results[k.strip()] = v.strip()
            elif not line.startswith("##"):
                print("  installer:", line)
        enc, verify = results.get(meta["encryptionResult"], ""), results.get(meta["verifyResult"], "")
        assert enc.startswith("mlkem768x25519plus.native.0rtt."), f"no VLESS Encryption client key: {results}"
        assert len(verify) == 2603, f"no ML-DSA-65 verify key: {len(verify)}"
        filled = json.loads(cfg.read_text())
        dec = filled["inbounds"][0]["settings"]["decryption"]
        assert dec.startswith("mlkem768x25519plus.native.600s.") and dec != enc, dec
        assert "MM_PQ_" not in cfg.read_text(), "a key slot was left empty"
        print(f"  keys: decryption {len(dec)} chars, encryption {len(enc)} chars, mldsa65 verify {len(verify)} chars")

        t = subprocess.run([str(xray), "run", "-test", "-c", str(cfg)], capture_output=True, text=True)
        assert t.returncode == 0, f"Xray rejected the filled server config: {t.stdout}{t.stderr}"
        print("  server config: Configuration OK")

        srv = run(xray, cfg, work / "server.log"); procs.append(srv)
        wait_port(server_port, srv, "server")

        # 2. The app's own outbound with the keys the installer reported.
        text = (fx / "client-outbound.json").read_text()
        text = text.replace(meta["encryptionPlaceholder"], enc).replace(meta["verifyPlaceholder"], verify)
        good = json.loads(text)

        def attempt(outbound, label):
            port = free_port()
            c = work / f"client-{label}.json"
            c.write_text(json.dumps(client_config(outbound, server_port, port), indent=2))
            p = run(xray, c, work / f"client-{label}.log")
            try:
                wait_port(port, p, f"client {label}")
                return through(port, tries=3 if label == "pq" else 1)
            finally:
                p.terminate(); p.wait(10)

        assert attempt(good, "pq"), "no traffic through REALITY + VLESS Encryption + ML-DSA-65: " + \
            (work / "client-pq.log").read_text()[-2000:] + (work / "server.log").read_text()[-2000:]
        print("  REALITY + VLESS Encryption + Vision + ML-DSA-65: traffic OK")

        plain = json.loads((fx / "client-outbound-plain.json").read_text())
        assert not attempt(plain, "plain"), "a client without VLESS Encryption got through"
        print("  client without VLESS Encryption: refused (as the install screen warns)")

        bad = json.loads(text)
        rs = bad["streamSettings"]["realitySettings"]
        rs["mldsa65Verify"] = rs["mldsa65Verify"][:-8] + ("AAAAAAAA" if not rs["mldsa65Verify"].endswith("AAAAAAAA") else "BBBBBBBB")
        assert not attempt(bad, "badpqv"), "a client with the wrong ML-DSA-65 key got through"
        print("  client with a wrong ML-DSA-65 key: refused")

        nopqv = json.loads(text)
        nopqv["streamSettings"]["realitySettings"].pop("mldsa65Verify")
        assert attempt(nopqv, "nopqv"), "a client without pqv must still connect (ML-DSA-65 is optional for clients)"
        print("  client without pqv: connects without the extra check")
        print("OK")
    finally:
        for p in procs:
            p.terminate()
            try:
                p.wait(10)
            except subprocess.TimeoutExpired:
                p.kill()
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
