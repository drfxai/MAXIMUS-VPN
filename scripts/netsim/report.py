#!/usr/bin/env python3
"""Markdown matrix from run-matrix.sh's results.jsonl and classifier.jsonl: engine x profile, pass/fail and seconds."""
import json, pathlib, sys

out = pathlib.Path(sys.argv[1])
rows = [json.loads(l) for l in (out / "results.jsonl").read_text().splitlines() if l.strip()]
cls = [json.loads(l) for l in (out / "classifier.jsonl").read_text().splitlines() if l.strip()] if (out / "classifier.jsonl").exists() else []

profiles, engines = [], []
for r in rows:
    if r["profile"] not in profiles: profiles.append(r["profile"])
    if r["engine"] not in engines: engines.append(r["engine"])
for c in cls:
    if c.get("profile") and c["profile"] not in profiles: profiles.append(c["profile"])
cell = {(r["engine"], r["profile"]): r for r in rows}

def fmt(r):
    if r is None: return "–"
    s = f'{r["seconds"]:.1f} s' if r.get("seconds") is not None else ""
    mark = "pass" if r["ok"] else "FAIL"
    exp = r.get("expected")
    note = ""
    if exp == "pass" and not r["ok"]: note = " (unexpected)"
    elif exp == "fail" and r["ok"]: note = " (unexpected pass)"
    elif exp == "fail": note = " (expected)"
    return f"{mark} {s}{note}".strip()

print("# Filtered-network simulator: engine x profile\n")
print("Each cell: result and time-to-connect (engine start until the first request through it succeeded).")
print("\"expected\" marks a cell the profile is meant to break; \"unexpected\" is a regression to look at.\n")
print("| Engine | " + " | ".join(profiles) + " |")
print("|---|" + "---|" * len(profiles))
for e in engines:
    print(f"| {e} | " + " | ".join(fmt(cell.get((e, p))) for p in profiles) + " |")

unexpected = [r for r in rows if (r.get("expected") == "pass" and not r["ok"]) or (r.get("expected") == "fail" and r["ok"])]
print(f"\nCells: {len(rows)}, passed: {sum(r['ok'] for r in rows)}, unexpected: {len(unexpected)}\n")

if cls:
    print("## Classifier (what each profile looks like from the client)\n")
    print("| Profile | UDP | Cloudflare | SNI reset | DNS | seconds |")
    print("|---|---|---|---|---|---|")
    for c in cls:
        if c.get("error"):
            print(f'| {c.get("profile")} | {c["error"]} | | | | |'); continue
        print(f'| {c.get("profile")} | {c.get("udp","?")} | {c.get("cloudflare","?")} | {c.get("sni_reset","?")} | {c.get("dns","?")} | {c.get("seconds","?")} |')
    print()

fails = [r for r in rows if not r["ok"]]
if fails:
    print("<details><summary>Failure details</summary>\n")
    for r in fails:
        print(f'- {r["engine"]} / {r["profile"]}: {r["detail"]}')
    print("\n</details>")
