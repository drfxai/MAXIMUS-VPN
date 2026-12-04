#!/usr/bin/env python3
"""Prints Cloudflare's pinned IPv4 ranges from the app's one copy (CloudflareRanges.kt), one per line."""
import pathlib, re
src = pathlib.Path(__file__).resolve().parents[2] / "app/src/main/java/com/example/vpn/connections/CloudflareRanges.kt"
text = src.read_text()
block = text.split("val V4 = listOf(", 1)[1].split(")", 1)[0]
for cidr in re.findall(r'"([0-9./]+)"', block):
    print(cidr)
