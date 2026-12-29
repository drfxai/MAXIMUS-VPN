# Clean-IP scanner v2

Status: implemented on `feat/cleanip-scanner-v2` (2026-12-28). No code was copied from the projects below; only
techniques were compared. Their licences (GPL-3.0 for XIU2/CloudflareSpeedTest and vfarid/cf-ip-scanner, others vary)
therefore do not apply to this code.

## 1. Gap analysis

What MAXIMUS already had before v2 (kept as is): handshake scan of Cloudflare, Fastly, CloudFront, Gcore, Akamai and
Bunny edges with the config's own SNI and certificate check; origin-checked WebSocket/HTTPUpgrade scan
(`CleanIpOptimizer`); real request through the config (`RealDelayProbe`) before an edge is saved; per-network cache
(`CleanIpCache`, 6 h) and per-network endpoint scores; Cloudflare SNI-proxy detection; /24-diverse ordering; budgets by
battery / metered / beside-tunnel (`CleanScanBudget`); background upkeep task `CLEAN_IP_SCAN`; config revival using
clean edges for slow configs; Smart IP scan of WARP gateways.

| Capability | XIU2 CloudflareSpeedTest | CFScanner (Bashsiz) | vfarid cf-ip-scanner | BPB Warp Scanner | MAXIMUS before | MAXIMUS v2 |
|---|---|---|---|---|---|---|
| Range source | ip.txt / ipv6.txt, any CDN (`-f`, `-ip`) | Cloudflare subnets list | Cloudflare `ipv4.txt` | WARP endpoints | 6 CDNs, IPv4 only | + Cloudflare IPv6 (`ips-v6`) opt-in |
| Sampling | one random IP per /24 (`-allip` for all) | per subnet | random from list | quick/normal/deep counts | spread round-robin over ranges | + **adaptive narrowing** around winners' /24 (v6: /112) |
| Concurrency | `-n 200` (max 1000) | `--threads` | browser fetch | — | 16 workers, bounded | same + **deadline** |
| Latency test | TCPing ×4 (`-t`) or HTTPing | through xray | HTTP fetch | real delay via Xray | TCP+TLS ×2 with SNI, cert checked | same |
| HTTP / data check | HTTPing, valid status codes | real vmess/ws request | fetch | real delay | WS 101 (WS configs) or none | + **HTTP request after TLS** (`/cdn-cgi/trace` or `/`), post-handshake resets sink |
| Colo / data centre | from response headers for CF, CloudFront, Fastly, Gcore, CDN77, Bunny; `-cfcolo` filter | — | — | — | — (only SNI-proxy `loc`) | + **colo per edge** from the same headers / trace, shown with flag; `preferColos` ranking |
| Jitter / loss | loss rate filter `-tlr` | — | — | — | loss as failed-attempt cost (CDN scan) | + **jitter** (max−min) and loss % in score |
| Speed | download top `-dn 10` for `-dt 10 s` | download + upload through xray | — | — | small `/__down` sample of top 2 | same (budgeted) |
| Real-config verification | no | yes (core feature) | no | yes | yes (RealDelayProbe) | yes, identity-preserving swap also for literal-IP configs |
| Per-network memory | no | no | no | no | yes (6 h) | + **per-network per-config overrides** (12 h) |
| Export | `result.csv` | result file | copy | list | copy one IP / one link | + **copy all IPs, share CSV** |
| Apply to configs | no | no | no | to BPB | save one / optimize all CF WS copies | + **apply to all same-origin configs** (any fronted transport) |
| Automatic use | no | no | no | no | revival on slow connect | + **automatic mode**: background verify → override used on connect, original as fallback |
| Battery/data budget | n/a | n/a | n/a | n/a | yes | + narrowing/HTTP stage sized per budget |

Sources read: XIU2/CloudflareSpeedTest README (flags `-n -t -dn -dt -httping -cfcolo -tl -tlr -sl -allip`, header-based
colo for Cloudflare/CloudFront/Fastly/Gcore/CDN77/Bunny), MortezaBashsiz/CFScanner README and golang README (xray +
vmess + ws + tls verification), vfarid/cf-ip-scanner repo (browser scanner, `ipv4.txt`), BPB-Warp-Scanner README (real
delay via Xray, IPv4/IPv6 modes, quick/normal/deep). Cloudflare ranges: www.cloudflare.com/ips-v4 and /ips-v6
(fetched 2026-12-28).

## 2. What v2 does

### Scan pipeline (`CdnEdgeScanner.scan`, all new options default off for existing callers)
1. **Handshake** — TCP + TLS with the config's SNI, certificate verified; IPv6 samples interleaved when asked.
2. **Narrow** — `narrow` extra addresses from the /24 (IPv6 /112) of the best 4 edges (`CdnRanges.neighbours`).
3. **HTTP / colo** — `traceTop` best edges get one request (`EdgeTrace`): data flowing is required to rank well;
   colo read from `colo=` or CDN headers.
4. **Speed** — unchanged small download of the top few.
5. **Real request through the config** — done by the callers (Panels scan, upkeep), with `AutoCleanIp.pin` which keeps
   SNI and Host also for configs whose own address is a literal IP.

Score = median TCP+TLS + 600 per failed try + 0.5 × jitter + speed cost + 1500 when TLS finished but no data flowed.

### Automatic mode (`AutoCleanIp`, `CleanIpOverrides`, Settings → Anti-censorship → "Automatic clean IP for configs", on by default)
- Runs inside the existing upkeep `CLEAN_IP_SCAN` (network change — per network freshness, failed connect, daily, Run
  now; plus a Failover stall of a fronted config now requests it). Budgeted by `CleanScanBudget` (not beside a tunnel,
  lighter on metered data, none on low battery).
- Targets: the selected config, then favourites, then others (max 3), CDN-fronted over verified TLS, not clean-IP copies.
- One real request at the config's own address and one through each of the best edges. An edge wins when the own
  address failed, was slow (≥ 1.5 s), or the edge is ≥ 150 ms and ≥ 20 % faster.
- The winner is stored as a **remembered route** for that network (`RouteRecipe`, kind `CLEAN_IP`, 12 h). Smart
  Connect's stage A replays it only after a fresh real request; a failure counts against it (dropped after 2) and the
  connect continues with the config's own address. The saved config / subscription is never edited.
- An override is removed when the config's own address is good again. "IP optimized" status with Reset in Settings and
  in the Clean IP tab; "Learned network data → Clear" also clears overrides.

### Panels → Clean IP tab
- Live stage line (handshake / narrowing / HTTP check / speed / real request) with counts.
- "Include IPv6" (Cloudflare; routes WS configs through the handshake + real-request path).
- Colo and flag per result, jitter shown from the handshake.
- "Copy IPs", "Share list" (CSV), "Apply to N matching configs" (copies on the same origin, /24-diverse).

## 3. Deferred
- Upload/download throughput **through the config** (xray loopback) for the top edges in the background mode.
- Other CDNs' IPv6 lists (Fastly, CloudFront, Gcore) and range auto-refresh from the providers' APIs.
- Desktop (`core/` `CleanIpFinder`) port of narrowing, trace/colo and IPv6.
- User-facing colo filter field (the scanner already supports `preferColos`).
- ASN-level memory (today per network fingerprint = carrier / Wi-Fi).
