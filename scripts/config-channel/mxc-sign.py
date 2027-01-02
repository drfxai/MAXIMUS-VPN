#!/usr/bin/env python3
"""Signs a config list for the app's signed config channel (build 229, SignedConfigChannel.kt).

Envelope: MXC1.<payload base64url>.<Ed25519 signature base64url>, the signature over the ASCII bytes
"MXC1.<payload base64url>". Payload: {"v":1,"id":"maximus-channel","seq":N,"iat":ms,"exp":ms,"configs":"..."}.

Usage:
  MXC_SIGNING_KEY=<base64 raw 32-byte Ed25519 private key> \
    python3 mxc-sign.py --configs configs.txt --seq 12 --days 14 --out envelope.txt --txt txt-records.txt

--out gets the envelope (upload it as the Google Drive file, shared "anyone with the link").
--txt gets one TXT record per line (mxc1:<i>/<n>:<chunk>, each under 255 bytes): publish them all on the channel's
name (e.g. _mxc.example.com). The sequence must go up with every publish; the app refuses an older one.
The private key never goes into this repository.
"""
import argparse
import base64
import json
import os
import sys
import time

PREFIX = "MXC1."
CHUNK = 230


def b64url(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def envelope(private_raw: bytes, configs: str, seq: int, days: float, now_ms: int | None = None) -> str:
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    payload = json.dumps({"v": 1, "id": "maximus-channel", "seq": seq, "iat": now_ms,
                          "exp": now_ms + int(days * 86_400_000), "configs": configs}, separators=(",", ":"))
    p64 = b64url(payload.encode())
    sig = Ed25519PrivateKey.from_private_bytes(private_raw).sign((PREFIX + p64).encode("ascii"))
    return PREFIX + p64 + "." + b64url(sig)


def txt_records(env: str, chunk: int = CHUNK) -> list[str]:
    parts = [env[i:i + chunk] for i in range(0, len(env), chunk)]
    return [f"mxc1:{i}/{len(parts)}:{p}" for i, p in enumerate(parts, 1)]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--configs", required=True)
    ap.add_argument("--seq", type=int, required=True)
    ap.add_argument("--days", type=float, default=14)
    ap.add_argument("--out", required=True)
    ap.add_argument("--txt")
    a = ap.parse_args()
    key = os.environ.get("MXC_SIGNING_KEY", "").strip()
    if not key:
        print("MXC_SIGNING_KEY is not set", file=sys.stderr)
        return 2
    raw = base64.b64decode(key)
    if len(raw) != 32:
        print("MXC_SIGNING_KEY must be a raw 32-byte Ed25519 private key in base64", file=sys.stderr)
        return 2
    env = envelope(raw, open(a.configs, encoding="utf-8").read().strip(), a.seq, a.days)
    open(a.out, "w").write(env + "\n")
    if a.txt:
        open(a.txt, "w").write("\n".join(txt_records(env)) + "\n")
    print(f"sequence {a.seq}, {len(env)} bytes, {len(txt_records(env))} TXT record(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
