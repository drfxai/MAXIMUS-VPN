#!/usr/bin/env python3
"""Build app/src/main/assets/resolvers/part_{1..6}.txt and transport.txt from a resolver scan.

Usage: build-assets.py TCP_SCAN... --udp UDP_SCAN... [--write-tsv scan.tsv]
   or: build-assets.py --from-tsv scan.tsv

Scan lines are `IP ok|bad|open MS ...` (scan_remote.py from the Iran relay); a first pass and its retry pass are merged
(an address passes a transport when any pass answered honestly over it; its time is the best one). Addresses are ranked
TCP-first: both transports (by TCP time), then TCP-only (by TCP time), then UDP-only (by UDP time), and split into six
parts in that order. transport.txt tags every address `both`, `tcp` or `udp`.
"""
import ipaddress, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / "app/src/main/assets/resolvers"
# Dead on 2027-01-01 (no answer over UDP or TCP from the Iran relay); never shipped even if a later pass lists them.
DEAD = {"185.55.225.25", "185.55.224.24", "37.32.5.60", "37.32.5.61", "78.157.60.6", "194.104.158.48",
        "5.202.100.100", "5.202.100.101"}


def load(paths):
    best = {}
    for p in paths:
        for line in Path(p).read_text().splitlines():
            f = line.split()
            if len(f) >= 3 and f[1] == "ok":
                best[f[0]] = min(int(f[2]), best.get(f[0], 10**9))
    return best


def public(ip):
    try:
        a = ipaddress.IPv4Address(ip)
    except ValueError:
        return False
    return a.is_global and ip not in DEAD


def main(argv):
    if argv[:1] == ["--from-tsv"]:
        tcp, udp = {}, {}
        for line in Path(argv[1]).read_text().splitlines()[1:]:
            ip, t, u = line.split("\t")
            if t != "-": tcp[ip] = int(t)
            if u != "-": udp[ip] = int(u)
    else:
        i = argv.index("--udp")
        rest = argv[i + 1:]
        tsv = None
        if "--write-tsv" in rest:
            j = rest.index("--write-tsv"); tsv = rest[j + 1]; rest = rest[:j]
        tcp, udp = load(argv[:i]), load(rest)
        if tsv:
            ips = sorted(set(tcp) | set(udp), key=lambda s: tuple(int(x) for x in s.split(".")))
            Path(tsv).write_text("ip\ttcp_ms\tudp_ms\n" + "".join(
                f"{ip}\t{tcp.get(ip, '-')}\t{udp.get(ip, '-')}\n" for ip in ips))
    tcp = {k: v for k, v in tcp.items() if public(k)}
    udp = {k: v for k, v in udp.items() if public(k)}
    both = sorted(set(tcp) & set(udp), key=lambda k: (tcp[k], udp[k], k))
    tcp_only = sorted(set(tcp) - set(udp), key=lambda k: (tcp[k], k))
    udp_only = sorted(set(udp) - set(tcp), key=lambda k: (udp[k], k))
    ranked = [(ip, "both") for ip in both] + [(ip, "tcp") for ip in tcp_only] + [(ip, "udp") for ip in udp_only]
    size = -(-len(ranked) // 6)
    for n in range(6):
        chunk = ranked[n * size:(n + 1) * size]
        assert len(chunk) >= 50, "a resolver part needs at least 50 addresses"
        (OUT / f"part_{n + 1}.txt").write_text("".join(ip + "\n" for ip, _ in chunk))
    (OUT / "transport.txt").write_text(
        "# Resolver transport tags from the Iran relay scan; ranked TCP-first (see scripts/data/resolver-scan).\n" +
        "".join(f"{ip} {tag}\n" for ip, tag in ranked))
    print(f"{len(ranked)} resolvers: {len(both)} both, {len(tcp_only)} TCP-only, {len(udp_only)} UDP-only")


if __name__ == "__main__":
    main(sys.argv[1:])
