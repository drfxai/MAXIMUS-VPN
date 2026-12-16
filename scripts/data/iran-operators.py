#!/usr/bin/env python3
"""Builds app/src/main/assets/iran/operators.txt: the address ranges announced by the six Iranian ISPs that MahsaNet's
IRGFW reports compare (net4people/bbs#692), from the IPtoASN database (https://iptoasn.com/, BGP-derived IP range ->
origin AS table, Public Domain Dedication and License v1.0: https://opendatacommons.org/licenses/pddl/1-0/).
Only used on the phone to name the ISP of its own public address (BlockSignature); nothing is sent anywhere.
Re-run to refresh; the output is sorted and collapsed so diffs stay small.

(RIPEstat is not used: its Service Terms and Conditions, Article 3.3, forbid re-distributing RIPEstat Data.)

Usage: python3 scripts/data/iran-operators.py [out-file] [ip2asn-combined.tsv.gz]
"""
import datetime, gzip, ipaddress, sys, urllib.request

SOURCE = "https://iptoasn.com/data/ip2asn-combined.tsv.gz"

# operator key -> origin ASNs. Keys match com.example.vpn.smart.BlockSignature.Operator.key.
OPERATORS = {
    "mci": [197207],        # Mobile Communication Company of Iran (Hamrah-e-Aval)
    "irancell": [44244],    # MTN Irancell
    "tci": [58224],         # Iran Telecommunication Company (fixed lines, ADSL/FTTH)
    "shatel": [31549],      # Shatel (Aria Shatel)
    "asiatech": [43754],    # Asiatech
    "rightel": [57218],     # Rightel
}

def rows(path):
    if path:
        raw = open(path, "rb").read()
    else:
        with urllib.request.urlopen(SOURCE, timeout=120) as r:
            raw = r.read()
    for line in gzip.decompress(raw).decode("utf-8", "replace").splitlines():
        f = line.split("\t")
        if len(f) >= 3 and f[2].isdigit():
            yield f[0], f[1], int(f[2])

def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "app/src/main/assets/iran/operators.txt"
    by_asn = {a: k for k, v in OPERATORS.items() for a in v}
    nets = {k: [] for k in OPERATORS}
    for start, end, asn in rows(sys.argv[2] if len(sys.argv) > 2 else None):
        key = by_asn.get(asn)
        if key:
            nets[key] += ipaddress.summarize_address_range(ipaddress.ip_address(start), ipaddress.ip_address(end))
    lines = ["# Iranian ISP address ranges (operator key, CIDR), from the IPtoASN database (iptoasn.com, PDDL v1.0).",
             f"# Generated {datetime.date.today().isoformat()} by scripts/data/iran-operators.py; ASNs: " +
             ", ".join(f"{k}=AS{'/AS'.join(map(str, v))}" for k, v in OPERATORS.items()),
             "# Used on the device only, to name the ISP of the phone's own public address (no lookup service)."]
    for key in OPERATORS:
        for fam in (4, 6):
            for n in ipaddress.collapse_addresses(sorted({x for x in nets[key] if x.version == fam})):
                lines.append(f"{key} {n}")
    with open(out, "w") as f:
        f.write("\n".join(lines) + "\n")
    print(out, len(lines) - 3, "ranges")

if __name__ == "__main__":
    main()
