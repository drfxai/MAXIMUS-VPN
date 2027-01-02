# MAXIMUS tunnel autopilot (server side) — DRAFT

Additive server tooling for the Iran relay -> abroad exit tunnel. It does not change the app's
Maximus Tunnel (TunnelScripts) files; it runs next to them. Nothing here is wired into the app yet.

## What it adds
| Side | Unit | What |
|---|---|---|
| Iran | `maximus-pool` | one local SOCKS (127.0.0.1:18090) over every relay->abroad path, as Xray balancer `pool` (`pool-gen` writes its config from the tunnel's own inbounds + the carriers below) |
| Iran | `maximus-autopilot` | ranks the paths by real bulk tests and moves NEW connections to the best live one (make-before-break), failover in ~5-12 s |
| Iran | `maximus-ap-frps` | frp v0.73.0 server, TLS/TCP :18443, binds the reverse SOCKS on 127.0.0.1 only |
| Iran | `maximus-ap-paqet` | paqet client (KCP inside raw TCP packets) -> SOCKS 127.0.0.1:18103 |
| Abroad | `maximus-ap-frpc-tls` | frp client dialling the relay (SNI = the relay's domain, standard TLS first byte, 8 pooled TCP work connections, no mux) with a socks5 plugin -> relay 127.0.0.1:18101 |
| Abroad | `maximus-ap-paqet` | paqet server :17391 (NOTRACK + RST-drop rules set/removed by the unit, comment `maximus-ap`) |
| Abroad | `maximus-rv-guard` | closes a single reverse socket that is open but stalled/crawling (the app's tunnel-watch only checks that a TCP connection exists) |

frp over QUIC is supported (`FRP_QUIC_SOCKS`) but off by default: the relay we tested drops inbound UDP from abroad.

## Autopilot logic
- Liveness: tiny HTTP 204 through the current path every 3 s (dead after 2 misses), warm standby every 15 s.
- Health: 2 concurrent ranged downloads of 512 KiB; every stream must reach 150 KB/s; a stream below 20 KB/s for 3 s is cut. Current path every 5 min, one other path every 3 min (round robin). Never ping.
- Score = EWMA(bulk B/s) x reliability^2 / (1 + TTFB penalty); persisted in /var/lib/maximus-autopilot/scores.json.
- Quarantine on failure: backoff ladder 180 s -> 6 min -> 15 min -> 30 min cap (`QUARANTINE_STEPS`), reset only after the path stays healthy (a passing bulk test and no failure since) for 10 min (`HEALTHY_RESET`). Events say the step and the next probe time.
- Family quarantine: when every UDP path (Hysteria2/QUIC + KCP raw + frp QUIC) is quarantined, the family is parked and only one representative is probed per backoff step (`UDP family quarantined (...), next probe in 6 min via m-hyfast`).
- Bulk-test verdicts: a test below target on a path that still answers and moves data is a WARNING with the reason (streams cut, slowest stream vs target, TTFB, test host); it lowers the score but never quarantines. Only a path that moves no data (and misses the liveness check or stalls) is `FAILED`.
- Crash loops: the unit behind each path (`PATH_UNITS`) is watched; `NRestarts` up by 5 in 5 min (or systemd's start limit hit) marks the path crash-looping, stops the unit (never `maximus-tunnel`), keeps its last fatal log line in `state.json` (`paths.<tag>.crash.last_error`, `units`) and retries after 30 min, doubling to 4 h.
- Units: `StartLimitIntervalSec=300`, `StartLimitBurst=10`; restart delay 5 s growing to 2 min on systemd >= 254 (`RestartSteps`/`RestartMaxDelaySec`), fixed 15 s on older systemd.
- Warm standby from a different family (reverse / quic / xray-tcp / frp-tcp / frp-mux / frp-ws / kcp-raw / dns).
- Opportunistic switch: 1.5x better score, 10 min on the current path, max 3 per hour. Failover on death is never capped.
- Before a switch the target must answer a live probe; `xray api bo` then moves only new connections.
- `/run/maximus-autopilot/pin` (one tag) prefers that path while it is alive.
- `/run/maximus-autopilot/park` (one tag per line, written by the app's Tunnels tab, owner only) holds those paths like a tier park (`tier_hold: owner`; never the only live current path, lifted as a last resort). `/run/maximus-autopilot/bulk` (tags) queues bulk tests of those paths; it is consumed when read. Needs this version of `maximus-autopilot` on the relay (re-run install.sh).
- When the reverse path keeps failing while others work, the relay resets only the abroad server's sockets to the reverse port, so the abroad side re-dials a fresh flow.
- Test traffic: ~0.9 GB/day, estimated from probe sizes and cadence, not metered (the earlier 60 s pool-watch: ~3 GB/day).

## Hardening 2027: tiers from filtering to the national network
Design, sources and rollout: [`docs/tunnel-hardening-2027.md`](../../docs/tunnel-hardening-2027.md). All additive; nothing runs until enabled.

| Side | Unit / file | What |
|---|---|---|
| Iran | `maximus-tier` (+ `tier.env`) | measures the relay's own network every 30 s (a few hundred bytes) and classifies it: 0 normal, 1 heavy filtering, 2 UDP dead, 3 international throttled, 4 NIN / whitelist only (plus `local`, held). Hysteresis: worse after 2 rounds, better after 3 rounds and 5 min. Writes `/run/maximus-tier/state.json` with a policy (`park`, `standby`); optional `UDP_UNITS` (stopped while UDP abroad is dead, e.g. the crash-looping Hysteria clients) and `NIN_UNITS` |
| Iran | `maximus-hd-frps-mux` | frp server on `FRP_MUX_PORT` for the multiplexed carriers (TLS and WebSocket on one port) |
| Abroad | `maximus-hd-frpc-mux` / `maximus-hd-frpc-ws` | frp with yamux over a pool of 4 TCP flows (`m-frmux`), and over WebSocket, or WSS through a CDN with `FRP_CDN_HOST` (`m-frws`) |
| Abroad / Iran | `maximus-hd-dnstt-server` + `maximus-hd-dns-socks` / `maximus-hd-dnstt-client` | DNS-tunnel carrier `m-dns` through domestic resolvers (hardened dnstt-client from `build-dnstt-client.sh`; `hd-dns53` frees port 53 abroad) |

Autopilot tier policy: a path whose family the tier parks (quic/frp-quic when UDP is dead; plus kcp-raw under NIN) or keeps on standby counts as quarantined: no probes, ranking, warm set or bulk tests, and its family is not probed by the family quarantine. `m-dns` only counts in the NIN tier. Holds are lifted when no other path is alive (last resort); the current path is never parked while it is the only live one; a detector state older than `TIER_MAX_AGE` (180 s) is ignored. State: `state.json` `tier` and `paths.<tag>.tier_hold`.

```
# both: add the Hardening block of ap.env.example to /etc/maximus/ap/ap.env
sh install-hardening.sh abroad    # exit first; for DNS, delegate NS of DNS_DOMAIN to the exit, copy the printed key
bash build-dnstt-client.sh; sh install-hardening.sh iran
systemctl enable --now maximus-hd-frps-mux maximus-hd-dnstt-client maximus-tier; ./pool-gen
sh install-hardening.sh uninstall-iran|uninstall-abroad   # undo
```

## Install / undo
```
# both servers: fill /etc/maximus/ap/ap.env from ap.env.example (same secrets on both, mode 600)
sh install.sh iran     # relay; then: systemctl disable --now maximus-pool-watch.timer;
                       #   systemctl enable --now maximus-ap-frps maximus-ap-paqet maximus-autopilot
sh install.sh abroad   # exit;  then: systemctl enable --now maximus-ap-frpc-tls maximus-ap-paqet maximus-rv-guard
sh rollback.sh iran|abroad
```
Tools: `bench.py` (bulk throughput per path), `failover_test.py TAG blackhole|stop` (times a failover).
Tests: `python3 -m unittest discover -s scripts/tunnel-autopilot -p 'test_*.py'` (backoff, family quarantine, crash loops, bulk verdicts, tier detector and tier policy, rendered hardening units; no network).

## Measured 2026-12-30 (relay -> exit, 2 x 8 MiB, not an end-user ISP test)
m-rv 12.9-24.8 MB/s, m-bal 6.5-25.2, m-hyfast 6.6-10.1, m-hytun 5.4-9.5, m-frtls 6.0-6.7, m-paqet 5.5-7.9 (after KCP window tuning; 2.7-3.0 with defaults).
Failover: silent blackhole of the current path -> switch 8.4 s, new connections OK at 11.4 s; carrier stopped -> switch 4.7 s, OK at 5.3 s.

## Credits
Ideas (no code) from Hashem Panel's Autopilot / carrier swap / route backoff (pdnczone/hashem-panel). frp (Apache-2.0), paqet (MIT) are downloaded at install time and checked against pinned SHA-256.
