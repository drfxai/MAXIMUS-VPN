# Documentation

[Project overview](../README.md) · [معرفی فارسی](../README.fa.md) · [Download](https://github.com/drfxai/MAXIMUS-VPN/releases/latest)

## Connect and diagnose

| Guide | Contents |
| :--- | :--- |
| [Connection behavior](CONNECTIVITY.md) | Connection verification, health checks, recovery and failover. |
| [Smart Connect engines](SMART_CONNECT_ENGINE_RECOVERY.md) | Engines, transport requirements, TCP/UDP distinctions and limitations. |
| [Network LAB](MAXIMUS_NETWORK_LAB.md) | Measurements, experiments and result interpretation. |
| [Service checks](MAXIMUS_LAB_SERVICES.md) | Testing access to services through the selected route. |
| [Configuration revival](MAXIMUS_LAB_REVIVE.md) | Testing derived copies without overwriting originals. |
| [Network classification](MAXIMUS_NETWORK_STATE.md) | Physical-network measurements and evidence states. |
| [Optimal Node and Trade mode](MAXIMUS_OPTIMAL_NODE_TRADE.md) | Automatic route selection and a stable exit. |
| [Unlock mode](UNLOCK_DNS.md) | Anti-sanction DNS: DNS-only VPN session, server health checks, remote list updates and limits. |
| [DNS-first connectivity and automatic upkeep](DNS_FIRST.md) | DNS tunnel ladder, tunnel-aware resolver probing, scheduled resolver/clean-IP/revival/GeoFiles upkeep, and what is deferred. |
| [Subscriptions](SUBSCRIPTIONS.md) | Refresh, mirrors, signatures and offline copies. |

## Own your infrastructure

- [Panel automation](PANELS.md)
- [Servers and Install Center](MAXIMUS_PANELS_V2.md)
- [Maximus Manager: post-quantum Xray installs](MAXIMUS_MANAGER_POST_QUANTUM.md)
- [Domains and DNS setup](MAXIMUS_SMART_DOMAINS.md)
- [Engine chains](MAXIMUS_ENGINE_CHAIN.md)
- [WARP MASQUE](MAXIMUS_MASQUE.md)
- [Psiphon and DNS tunneling](engines/psiphon-dnstt.md)
- [Tunnel hardening 2027: relay tiers from filtering to the national network](tunnel-hardening-2027.md) (server autopilot, [scripts](../scripts/tunnel-autopilot/README.md))

## Develop and review

- [Build from source](BUILDING.md)
- [Contributing](../CONTRIBUTING.md)
- [Optional network assistant gateway](MAXIMUS_AI_GATEWAY.md)
- [Connectivity research](connectivity-research-2026-10-17.md) — dated reference, not a feature or acceptance-test list.
- [Route validation design record](adr/adaptive-route-validation.md) — distinguish proposals from implemented behavior.
- [Extreme-filtering resilience architecture](adr/iran-extreme-resilience-architecture.md) — Cloudflare-independent bootstrap, domestic-only states, safety gates and field acceptance plan (proposal; not verified).
- [Security policy](../SECURITY.md), [license](../LICENSE) and [third-party notices](../THIRD_PARTY_NOTICES.md).
- [Media gallery](media/README.md) — promotional designs and original app screenshots.
