# MAXIMUS tunnel hardening 2027 — tiers from normal filtering to the National Information Network

Status: design + first implementation (2027-01-02). Server side: `scripts/tunnel-autopilot/` (maximus-tier,
install-hardening.sh, pool-gen members, autopilot tier policy). App side: PR "No-config + Autopilot: THROTTLED tier"
(`SmartTiers`, `NetworkConditions`). Engines: PR "server Xray v26.12.31 (server-tools-v7)".

> خلاصهٔ فارسی در انتهای سند آمده است.

## 1. Where we are (live, 2027-01-02)

Iran relay (Ubuntu 24.04, datacenter) → exit abroad (Miami). One local SOCKS pool
(`maximus-pool`, Xray balancer `pool`) over the relay→abroad paths; `maximus-autopilot` ranks them by real bulk tests
and moves new connections make-before-break.

| Path | Family | Direction | Transport | State |
|---|---|---|---|---|
| m-rv | reverse | abroad dials Iran | VLESS+REALITY (Xray reverse) | in use, best (13–25 MB/s) |
| m-bal | xray-tcp | Iran dials abroad | REALITY / XHTTP / mux balancer | works |
| m-frtls | frp-tcp | abroad dials Iran | frp TLS, 8 pooled TCP, no mux | works |
| m-hytun, m-hyfast | quic | Iran dials abroad | Hysteria2 | quarantined (UDP disruption, #463); `maximus-tunnel-hy` crash-loops |
| m-paqet | kcp-raw | Iran dials abroad | KCP in raw TCP packets | quarantined |
| m-xdrive | — | via Google Drive | XDRIVE | works, slow |

Client-facing VLESS inbounds on the relay (8080 XHTTP+VLESS-Enc, 8880 TCP http-header, 2083 TLS+Vision, 2052 WS→XDRIVE)
failed end-to-end in the panel's test: that is a relay-inbound problem (below, §7), not a carrier problem.

## 2. What the 2025–2026 shutdowns taught (sources)

| Finding | Source |
|---|---|
| June 2025 and Jan/Feb–May 2026 shutdowns kept BGP up; the border dropped traffic (forwarding-plane null routes), DNS poisoning, protocol whitelisting, DPI. | Filterwatch 2025-10-02; IODA 2026-01-21; arXiv 2605.00187 |
| 2026: **source-IP allowlist**. Only ~0.02–0.07 % of Iranian IPs could reach out; after the 26 May partial restoration residential ISPs reopened (~86 %) but **datacenter ISPs stayed restricted**; inbound from foreign /24s to Iran ~2.8 %. Allowlisted IPs still get an SNI blocklist (TCP RST), no residual blocking. | RANDLab (UCSC) 2026-06-18, https://randlab.engineering.ucsc.edu/blogs/iran-allowlist |
| ArvanCloud CDN (AS205585) kept ~99.7 % visibility through the shutdown; most newly allowlisted IPs after May were Arvan's. | arXiv 2605.00187; RANDLab |
| "Internet Pro" tiers: business tier opens **IPsec/GRE/L2TP**; "ordinary users" tier = old blacklist model. Access is per identity. | RaazNet 2026-05-06 |
| Datacenter Internet stayed cut after 26 May while fixed/mobile came back. | Zoomit 2026-05-31 (ArvanCloud infra lead) |
| **DNS tunnels** (dnstt, Slipstream, NoizDNS, VayDNS, MasterDnsVPN) through **domestic resolvers** were the main thing that kept working in the Feb–May 2026 blackout; very slow; resolver choice matters more than server IP; base32-looking names get cut. | net4people/bbs#586; MasterDnsVPN README; Tunnel Atlas; PremierVPN SlipNet KB |
| paqet (KCP in raw TCP) worked Iran-datacenter→Hetzner in Jan 2026; GFW-knocker's author says the TCP-violation trick died after later censor changes. | net4people/bbs#570; GFW-knocker README |
| QUIC blocked and UDP unstable after restoration; 2026-12-31 UDP disruption on Irancell/Asiatech/Pishgaman. | FOCI 2026 (petsymposium); app #476 |
| Psiphon Conduit (26 M daily connections at the peak) and Snowflake carried many users; both need *some* path abroad. | Iran International 2026-01-24; Tor forum |

## 3. Patterns borrowed from the tunnel projects

| Project | Pattern | Used here |
|---|---|---|
| Backhaul (Musixal) | `tcpmux`/`wsmux`/`wssmux`: smux over a **pool** of TCP/WS connections (`connection_pool`, `mux_con`, `aggressive_pool`), short heartbeats | `m-frmux` / `m-frws` (frp yamux + pool 4, heartbeat 10 s / 30 s) |
| rathole | Noise/TLS/WebSocket transports, app-layer heartbeat timeout, retry 1 s | heartbeat timeout; WS transport |
| frp 0.73 | `tcpMux` (yamux), `poolCount`, `websocket` on bindPort, `wss` through a TLS-terminating proxy/CDN | all three carriers reuse the pinned frp |
| Waterwall / RTT (radkesvat) | reverse tunnels over TLS/REALITY **with mux recommended**, HalfDuplex (upload and download on different transports), multiport, load balancing across exits | mux reverse; HalfDuplex noted for a later phase |
| gost v3 | `mws`/`mwss` (multiplexed WebSocket), `tunnel+wss` reverse tunnels with connection pools and UUID tunnels | same shape as m-frws |
| Xray reverse + XHTTP + REALITY | reverse bridge/portal (m-rv), XHTTP `xmux` recycling, `xPaddingBytes`, `finalmask` TLS ClientHello fragment (`tlshello`, lengths, delays) | m-rv/m-bal unchanged; fragment already in the app (`finalMask`, BpbFix) |
| Hysteria2 | port hopping (`listen :20000-50000`, random `minHopInterval`/`maxHopInterval`), Salamander obfs | only helps when a *port* is throttled, not when UDP is dead → parked in udp-dead |
| paqet / GFK | no kernel handshake (raw TCP packets) | kept, parked under NIN |
| dnstt / Slipstream / MasterDnsVPN | DNS through recursive resolvers; custom alphabet; multi-resolver rest/rotate; qps cap | `m-dns` with this repo's hardened dnstt-client |
| Psiphon / Lantern / Outline Smart Dialer | replay what worked per network, parallel establishment, small exploration | already in the app's Autopilot v2 |
| hashem-panel Autopilot | path test every carrier, revert in 45 s, failed carrier last for hours, reason shown | already in maximus-autopilot |

## 4. Tiers, signals, and what each tier uses

The relay measures **its own** network (maximus-tier, every 30 s, a few hundred bytes); the phone measures its own
(NetworkClassifier/LinkTimingProbe). Moves to a worse tier after 2 rounds in a row, back after 3 rounds and 5 min.

| Tier | Detection signal (relay) | Relay→abroad carriers (order) | Parked | Phone (app) |
|---|---|---|---|---|
| **0 Normal** | all foreign refs answer over TCP, UDP DNS to 1.1.1.1/8.8.8.8/9.9.9.9 answers, neutral foreign TLS completes | ranked by bulk score: m-rv, m-bal, m-frtls, m-frmux, m-frws, quic | – (m-dns standby) | NORMAL order |
| **1 Heavy filtering** | TLS to neutral foreign names < 50 % (SNI/handshake cuts) or poisoning | reverse + mux first (m-rv, m-frmux, m-bal REALITY), WS | – | HEAVY (ECH own server, Lantern, relay) |
| **2 UDP dead** | no foreign resolver answers over UDP while TCP abroad works | TCP only: m-rv, m-frmux, m-frws, m-bal, m-frtls | quic, frp-quic (+ optional `UDP_UNITS` stopped: ends the Hysteria crash loop) | UDP_DISRUPTED (#476) + TCP carriers +3 |
| **3 International throttled** | < 75 % of foreign refs answer, or the best live path's bulk < 250 KB/s | fewest flows: m-frmux (yamux over 4 TCP), m-rv, m-frws; hold longer | quic | **THROTTLED** tier (multiplexed engines first, Tor last); relay +6 |
| **4 NIN / whitelist only** | no foreign ref answers, domestic refs do; extra flag when domestic resolvers still answer foreign names | whatever still lives (allowlisted relay keeps reverse/frp), **m-dns** unparked, m-frws via a domestic CDN if configured | quic, frp-quic, kcp-raw | WHITELIST: relay +30, DNS tunnel +20, foreign −20 |
| local | nothing answers, not even domestic | hold current tier | – | NEAR_SHUTDOWN |

### Notes per tier
- **Reverse first** (abroad dials Iran) survives outbound-SYN checks from the Iran side and is what works best today.
  Under the 2026 allowlist, inbound from foreign addresses to Iranian datacenters was also restricted, so even reverse
  carriers depend on the relay/exit IP pair being allowed.
- **Multiplexing** (yamux/smux) keeps a handful of long-lived TCP flows: fewer handshakes to throttle, fewer
  SNI/ClientHello inspections, and no new SYN per user connection.
- **WebSocket carrier** (`m-frws`) is ordinary HTTP upgrade traffic on one port and can be put behind a CDN
  (`FRP_CDN_HOST`, WSS on 443 → relay `FRP_MUX_PORT`). A *domestic* CDN whose edges stay allowlisted (ArvanCloud was the
  one that stayed visible in 2026) is the only TCP route that could still reach the relay from abroad under an
  allowlist. Caveats: Arvan is a US-sanctioned Iranian company, the account is identity-linked, ToS/KYC exposure;
  decide deliberately. Nothing in code depends on a specific CDN.
- **DNS carrier** (`m-dns`) is slow (tens to hundreds of KB/s) and only for the NIN tier or when nothing else lives. It
  uses this repo's hardened dnstt-client (custom alphabet, qps cap, several resolvers with rest, exits on a dead
  session) against the server-tools dnstt-server abroad. Resolvers: the domestic ones the relay scan found
  (`app/src/main/assets/resolvers/transport.txt`) and the curated Shecan/Electro/TCI set.
- **TLS ClientHello fragmentation** is already available for client profiles (`finalMask` fragment, BpbFix presets);
  for relay-originated TLS the REALITY paths need none.
- Later phases (designed, not implemented): Waterwall-style HalfDuplex (upload over TLS/TCP, download over another
  carrier); a second exit (load balancing across two abroad servers); IPsec/GRE carrier for an "Internet Pro"
  business line if the owner has one; MasterDnsVPN/NoizDNS as alternative DNS carriers after a device test.

## 5. What is implemented (this round)

| Piece | File | What |
|---|---|---|
| Tier detector | `scripts/tunnel-autopilot/maximus-tier`, `tier.env` | probes, classify, hysteresis, policy JSON at `/run/maximus-tier/state.json`, optional `UDP_UNITS`/`NIN_UNITS` |
| Autopilot tier policy | `maximus-autopilot` | reads `policy.park`/`standby` from `/run/maximus-tier/state.json` (ignored when older than 180 s); a parked/standby path counts as quarantined (no probing, ranking, warm set or bulk tests, its family not probed by the family quarantine) unless nothing else lives; the current path is never parked while it is the only live one; `m-dns` counts only in nin or as last resort |
| Multiplexed TCP carriers | `install-hardening.sh` | `maximus-hd-frps-mux` (Iran), `maximus-hd-frpc-mux` (TLS+yamux), `maximus-hd-frpc-ws` (WebSocket, or WSS via CDN) |
| DNS carrier | `install-hardening.sh`, `build-dnstt-client.sh`, `hd-dns53` | dnstt-server + loopback SOCKS abroad (server-tools-v7, SHA-256 pinned), hardened dnstt-client on the relay |
| Pool members | `pool-gen` | `m-frmux`, `m-frws`, `m-dns` when their ports are set |
| Tests | `test_hardening.py` | classify/policy/hysteresis/DNS parsing, rendered TOML and units |
| App | `SmartTiers` THROTTLED, `NetworkConditions` UDP-dead/throttled/whitelist preferences | see app PR |
| Server Xray | server-tools-v7 | Xray v26.12.31 on both servers (same as the app's libXray) |

## 6. Rollout (server)

0. Before any server runs Xray 26.12.31: every installed Xray config must use the **flat outbound form** (Xray-core
   #7505 removed `settings.vnext` / `settings.servers`; Xray 26.11.x reads the flat form too). The app writes it since
   the "flat outbound settings" PR and `pool-gen` since this one; configs already on the servers (tunnel `conf.d`
   outbounds, `/etc/maximus/pool/config.json`) must be regenerated or flattened, or the core will not start.
1. Both servers: update Maximus Tunnel to server-tools-v7 (Xray v26.12.31) **together** — Xray ≥ 26.12.22 changed
   XDRIVE's wire format, so `m-xdrive` needs both sides on the new core.
2. Both: add the Hardening block of `ap.env.example` to `/etc/maximus/ap/ap.env` (same `FRP_TOKEN`/SOCKS login).
   Suggested: `FRP_MUX_PORT=2087`, `FRP_MUX_SOCKS=18104`, `FRP_WS_SOCKS=18105`; open TCP 2087 on the relay.
3. Abroad: `sh install-hardening.sh abroad`; for DNS, delegate `NS t.<domain>` to the exit, set `DNS_DOMAIN`, re-run,
   copy the printed public key to the relay's `DNS_PUBKEY`; `systemctl enable --now` the printed units.
4. Iran: `bash build-dnstt-client.sh` (or copy the binary to `bin/`), `sh install-hardening.sh iran`,
   `systemctl enable --now maximus-hd-frps-mux maximus-hd-dnstt-client maximus-tier`, run `pool-gen`, restart
   `maximus-pool` and `maximus-autopilot`.
5. Optional: `UDP_UNITS="maximus-tunnel-hy fast-yt-hy2client"` in `tier.env` to stop the crash-looping Hysteria units
   while UDP is dead (they start again when UDP answers).
6. Watch `/run/maximus-tier/state.json` and the autopilot events; undo with `install-hardening.sh uninstall-iran|abroad`.

## 7. Client-facing inbounds that fail (8080/8880/2083/2052)

Not changed here. Likely causes to check on the relay, in order: Xray #7508 (VLESS Encryption without TLS/REALITY on
8080 — the server Xray was 26.11.9 upstream); the pool/edge-relay outbound these inbounds route to being a quarantined
member; TLS on 2083 with a certificate for the relay's edge domain that the test client does not send as SNI; XDRIVE on 2052
after a core mismatch. After step 1 of §6, re-run the panel's end-to-end test per inbound.

---

## خلاصهٔ فارسی

**هدف:** تونل ماکسیموس (سرور ایران ← سرور خارج) در سخت‌ترین شرایط فیلترینگ و حتی «اینترنت ملی/وایت‌لیست» زنده بماند.

**درس‌های قطعی‌های ۱۴۰۴–۱۴۰۵:** قطع اینترنت با وایت‌لیستِ IP مبدأ انجام شد؛ بعد از بازگشایی خرداد، اینترنت خانگی و موبایل برگشت ولی دیتاسنترها محدود ماندند؛ ابرآروان در تمام مدت قابل‌دسترس بود؛ تونل‌های DNS از طریق ریزالورهای داخلی تقریباً تنها راهی بود که کار کرد (کُند)؛ QUIC و UDP ناپایدار ماندند.

**پنج سطح و رفتار خودکار (Autopilot):**
- **۰ عادی:** همهٔ مسیرها بر اساس تست سرعت واقعی رتبه‌بندی می‌شوند.
- **۱ فیلترینگ سنگین:** تونل معکوس و مسیرهای چندکاناله (mux) اول.
- **۲ UDP مرده:** فقط TCP؛ Hysteria و QUIC کنار گذاشته می‌شوند (و در صورت تنظیم، سرویس‌های هیستریا که مدام کرش می‌کنند متوقف می‌شوند).
- **۳ بین‌الملل کُند/گلوگاه:** کمترین تعداد اتصال (yamux روی چند اتصال TCP) و نگه‌داشتن طولانی‌تر مسیر.
- **۴ اینترنت ملی (وایت‌لیست):** هر مسیری که هنوز زنده است + کریر DNS (dnstt مقاوم‌شده با ریزالورهای داخلی) و در صورت تنظیم، WebSocket از پشت CDN داخلی.

**پیاده‌سازی شده:** تشخیص‌دهندهٔ سطح روی سرور ایران (`maximus-tier`)، سیاست سطح در اتوپایلوت، دو کریر TCP چندکاناله به سبک Backhaul (frp با yamux روی TLS و روی WebSocket/WSS)، کریر DNS به‌عنوان آخرین راه، اعضای جدید pool، تست‌ها؛ در اپ: ردیف جدید «بین‌الملل کُند» در بخش بدون کانفیگ و اولویت‌های جدید اتوپایلوت؛ و ارتقای Xray سرور به 26.12.31.

**قدم‌های سرور:** اول هر دو سرور را هم‌زمان به Xray جدید ببرید (به‌خاطر تغییر فرمت XDRIVE)، بعد متغیرهای بخش Hardening را در `ap.env` پر کنید و `install-hardening.sh` را روی خارج و بعد ایران اجرا کنید (جزئیات در بخش ۶).
