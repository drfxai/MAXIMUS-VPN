# MAXIMUS VPN — Autopilot v2 design

Branch `feat/autopilot-v2`, stacked on `fix/463-quality-failover` (draft PR #468). English code, Persian/English/Russian UI.

## 1. Goal

At Connect, with no input from the user: measure the network (5–8 s at most), test the paths the user has in parallel, pick the
best one, connect. While connected: keep a proven backup path warm, move traffic to it make-before-break before the current
path dies or as soon as it does (target under 15 s), and learn per network what works so the next Connect on that network
starts from it. Never touch the user's own pinned pick (unchanged; still waiting on the owner's decision), never release
traffic silently, keep the 50 KB/s quality floor, domain-only / TLS paths.

## 2. What already existed (built on, not replaced)

| Piece | File | What it does |
|---|---|---|
| Connect-time classifier | `smart/NetworkClassifier`, `smart/NetworkCapabilityDetector` | ~10 parallel probes ≤ 5 s: UDP, QUIC, Cloudflare edges, SNI pair test, DNS tamper, DoH/DoT, intl/domestic TLS, IPv6 |
| Network fingerprint | `smart/NetworkIdentity`, `smart/NetworkKey` | `cell:<MCCMNC>` on mobile; `wifi:<salted hash of gateway/DNS/prefix/MTU>` on Wi‑Fi (no SSID, no location permission) |
| Per-network memory | `netaware/NetworkProfileBook` | per network × config: successes, failures, mid-session deaths, time-to-traffic, latency, throughput, death window; UDP / DNS / heavy verdicts with TTLs |
| Scoring | `netaware/PathScorer` | decayed credit/penalties, last-good first, UDP last unless proven open |
| First wave | `netaware/NetworkAware.firstWave` + `BudgetedRace` | parallel real-request race of the best-scored configs |
| Connected loop | `autopilot/AutopilotLoop`, `WarmStandby`, `RotationPolicy`, `DiversityGuard`, `BurnedRoutes`, `CoreSwap`, `MakeBeforeBreak` | throughput sampling, proactive rotation before the learned kill window, standby on hard networks, hot swap behind the same TUN |
| #468 | `StrikeWindow`, `WatchPolicy`, `ChurnGuard`, `QualityFloor`, hot-swap bulk verify, DNSTT ladder, `UnprotectedWarning` | per-attempt strikes, adaptive check timeout, switch-loop back-off, 50 KB/s floor, no silent release |
| ECH | `XrayConfigBuilder` (tlsSettings.echConfigList), `VlessParser`/`ProfileExtras` (`ech=`, `mode=`), `ForkConfigFormat` (flat VLESS for the Xray 26.12 fork) | ECH CDN profiles were already representable |

## 3. Research: what the best designs do

- **Lantern (flashlight)** — two-phase dialer: first connect through *anything* fast, then optimise with an **EXP3.S adversarial
  multi‑armed bandit** whose arms are (region, protocol); a small share of traffic keeps exploring so alternatives are proven
  before they are needed. Persisting bandit state across runs was tried and reverted once (stale rewards).
  https://lantern.io/en/blog/how-lantern-uses-adaptive-machine-learning-to-outsmart-censors-133 ,
  https://pkg.go.dev/github.com/getlantern/flashlight/v7/dialer
- **Psiphon tunnel-core** — **replay**: dial parameters that worked are stored per (server, **network ID**) with a TTL (24 h),
  replayed first, and a failed replay is retained only with probability 0.5; parallel establishment of many candidates.
  https://github.com/Psiphon-Labs/psiphon-tunnel-core/blob/master/psiphon/dialParameters.go
- **sing-box `urltest` / Clash-mihomo `url-test`/`fallback`** (Hiddify, NekoBox, Throne, v2rayNG-style auto) — periodic latency
  test of all members, switch only when the new best beats the current by a **tolerance** (hysteresis, default 50 ms), tests
  pause when idle; `fallback` = first healthy in order. Weakness: latency to a 204 says nothing about bulk throughput or upload
  (our build 222 failure). https://sing-box.sagernet.org/configuration/outbound/urltest/
- **Outline Smart Dialer** — per network, search a small strategy space (DNS: system/DoH/DoT/UDP/TCP × TLS: none/split/tlsfrag)
  against test domains and keep the first that works.
- **MahsaNG / v2rayNG / Hiddify** — fragment + ECH + mixed‑case SNI tricks, auto best‑ping group; no per-network learning.
- **Owner's research — pdnczone (Hashem)** — `hashem-panel` server-side **Autopilot**: a tunnel down for N minutes → check the far
  side answers → run a **path test of every carrier as the network is now** → move to the fastest that passed; **auto-revert in
  45 s** if the new carrier does not connect, try at most 3 per run; a failed carrier goes **last for 6 h**; cooldown and runs/day
  caps, quiet hours, and a visible *reason it is waiting*. `jafar`: live REALITY SNI grading from the user's own vantage points
  (A–F + one-line reason). `pro-config`: CDN + clean IPs + Hysteria2 + FinalMask on 3x‑ui.
  https://github.com/pdnczone/hashem-panel/blob/main/docs/AUTOPILOT.md

**Take-aways adopted:** learn per network ID (Psiphon replay, our `NetworkProfileBook`), generalise across configs by *kind*
(Lantern's arms are protocols, not servers), explore a little but never into what the measurement rules out, judge by real
traffic including upload (not 204 latency), hysteresis + cool-downs against flapping (urltest tolerance, Hashem's 6 h / ChurnGuard),
make-before-break with bounded retries (Hashem: 3 tries / 45 s; ours: 3 tries / 15 s), and always show the reason.

## 4. Design

### 4.1 Connect: network check (≤ 5 s, parallel)
`NetworkClassifier.beforeConnect` (existing, ≤ 5 s) **plus** `LinkTimingProbe` (new, ≤ 3.5 s, started at the same moment):
- RFC 8484 DoH question to 1.1.1.1 / 8.8.8.8 / 9.9.9.9 / 1.0.0.1 (`/dns-query`, the URL Xray's ECH lookup uses) → which
  resolver ECH can use here, with RTT;
- TCP connect RTT to 1.1.1.1:443 / 8.8.8.8:443 vs two domestic references → throttling hint;
- link MTU (API 29+) → TUN MTU hint.

Both feed `NetworkConditions` (pure): UDP, Cloudflare, SNI filter, DNS tamper, international k/n, domestic, DoH list, RTTs,
MTU → **severity** (open / filtered / heavy / **whitelist**) and `preference(kind)` points. Unknown adds nothing.

### 4.2 Path kinds
`PathKind`: ECH_CDN, XHTTP_SPLIT, REALITY, RELAY_TUNNEL (Maximus tunnel / BackPack via the user's Iran server),
REVERSE_TUNNEL, CDN_TLS, TLS_DIRECT, UDP, DNS_TUNNEL, ENGINE (serverless / config-free engines), PLAIN, OTHER.
Configs of one kind live and die together on a network (the filter judges traffic shape, not the UUID).

### 4.3 Scoring model (per network fingerprint)
`final = PathScorer.score (own history) + AutopilotScore.bonus`, bonus clamped to −60…+40 so the last good path
(+100) is never overruled by inference:
1. **conditions** `NetworkConditions.preference(kind)` — e.g. SNI filtered + Cloudflare up ⇒ ECH_CDN +20; Cloudflare down ⇒ CDN
   kinds −25…−30; UDP blocked ⇒ UDP −40; no DoH answers ⇒ ECH −10; whitelist ⇒ relay/reverse +30, every foreign kind −20.
2. **kind prior** — Beta(1,1)-smoothed success rate of the kind on this network, deaths count twice, half-life 3 days; full weight
   for a config never tried here, half for one with its own history.
3. **upload** — the transfer check's 64 KB upload per config here: failures −12 × fail ratio (half-life 6 h), success +4.
4. **exploration** — deterministic UCB term (≤ +6) for a kind never tried on this network while others were, only when the
   conditions are not negative for it (bandit exploration without wasting the budget on doomed kinds).

Persisted in `NetworkProfileBook` (same JSON, backward compatible): `kinds{code:[s,f,d,lastAt]}`, per config `uo/uf/ua`.
Applied in: the first wave, the failover make-before-break candidate list, the Autopilot rotation pool, and (bucketed by 10
points, stable) the full saved-server race order — so only a strong signal reorders and the existing speed/LAB/intel order holds
within a bucket.

### 4.4 Warm standby, switching
- Autopilot on ⇒ the standby is re-proven every minute on **every** network (was: hard networks only). One light real request
  through a separate test core per minute; a failover can use a standby proven < 10 s ago directly.
- Switching keeps #468's rules: 2 real strikes per attempt, adaptive timeout + 12 s grace, ChurnGuard back-off, hot swap behind the
  same TUN with bulk verify (≤ 3 replacements in 15 s), UnprotectedWarning instead of a silent release.
- Rotation stays make-before-break (`MakeBeforeBreak.prepare` proves the next path while the current one carries traffic).

### 4.5 ECH CDN front (`cdn.drfxai.top`)
The profile type is a normal VLESS link: `security=tls&sni=<front>&fp=chrome&ech=https://1.1.1.1/dns-query&type=xhttp&mode=packet-up`
(or `type=ws`). It already parses and builds: `tlsSettings.echConfigList` = DoH URL (Cloudflare rotates keys; a pasted base64
list goes stale), `xhttpSettings.mode=packet-up`, and `ForkConfigFormat` flattens VLESS (no `vnext`) for the Xray 26.12 fork;
stock libXray v26.11.9 still takes `vnext`. New: **`EchDoh`** — when the check found the config's DoH IP silent and another
answered, the config builder writes the one that answered (saved profile unchanged; base64, resolver-by-name, `udp://`,
answered or unmeasured resolvers untouched; 10 min freshness). Paths come from the user's subscription (Hiddify path changes).

### 4.6 UI
Settings → Connection → Failover: **Autopilot / خلبان خودکار / Автопилот** switch (default on, pref `autopilot_v2`) with a live
second line: checking this network → testing paths → protecting (· backup path ready) → moving to a verified path, plus the
network verdict (open / filtered / heavy filtering / whitelist). Off ⇒ no network check extension, no ranking bonus, no
everywhere-standby, no proactive rotation; the failover watchdog still works (`autoFailoverEnabled`).

### 4.7 Future-proofing (not in this PR)
- Replace the deterministic UCB term with EXP3.S per (network, kind) once field data exists (Lantern); keep it deterministic
  in tests by seeding.
- Per-network *strategy* memory à la Outline/Psiphon replay: remember the working DoH, fragment, mixed-case SNI, clean IP and
  ECH outer name per config × network and replay first (parts exist: Smart SNI/ECH, clean-IP memory).
- ASN of the public IP as part of the Wi‑Fi fingerprint (needs one lookup through the tunnel; privacy review).
- Hysteresis on proactive "better path" switches (urltest tolerance) — today rotation is death-window driven, not latency driven.
- Server side: Hashem-style carrier autopilot on the Iran relay (path test → swap → 45 s revert) so RELAY_TUNNEL survives
  protocol blocks without the phone noticing.
- Subscription metadata: let the subscription tag each entry's kind/front so `PathKind` does not rely on names for tunnels.

## 5. Safety rules kept
Pinned/manual pick unchanged (Autopilot only touches Smart Connect, never `exactSession`/locked exit); 50 KB/s floor; failover
< 15 s; no silent release; domain-only/TLS; nothing personal stored (configs by one-way fingerprint, Wi‑Fi by salted hash).
