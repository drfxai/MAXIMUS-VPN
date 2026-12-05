# Loopback proxy credentials

Every engine in MAXIMUS VPN hands traffic to the next hop through a local proxy on `127.0.0.1`. Any other program on
the same device can connect to a loopback port, so a local proxy without credentials lets that program use the tunnel
(and, on Android, lets an app find out that a VPN engine is running by scanning ports). The rule:

> Every local SOCKS/HTTP inbound the app opens listens on `127.0.0.1` only, on a free random port, and requires a
> random username and password generated for that session, **where the engine supports authentication**. An engine
> that cannot authenticate its local port is listed below as an exception, with what limits the exposure.

## Android

| Inbound | Credentials |
| --- | --- |
| Engine sidecars that take a `SidecarContext` (Lantern/Radiance, sing-box, Mihomo, fork Xray, Serverless, Aether, MASQUE, ByeDPI, chain hops) | `Sidecars.randomToken(9)` user, `Sidecars.randomToken()` password per start (`SidecarContext`) |
| Connection tests (Connections screen) | the same, per test |
| Hotspot sharing (Settings › Sharing) | user-chosen, password-protected, off by default; the only non-loopback listener |

Exceptions (the engine has no local-port authentication):

- **Psiphon / Shir o Khorshid** (`PsiphonSidecar`): tunnel-core's `LocalSocksProxyPort` has no auth option. Loopback
  only, random port, `DisableLocalHTTPProxy=true` (no HTTP port at all).
- **Tor** (`TorSidecar`): `SocksPort` username/password are stream-isolation labels, not access control. Loopback only,
  random port, the Tor process lives only for the session.
- **Server-side reverse-tunnel probe** (`TunnelConfigs`, REVERSE probe inbound): runs on the user's own server, not on the
  phone; loopback only, routed to the reverse link alone.

## Windows

| Inbound | Credentials |
| --- | --- |
| Lantern / Radiance (`ConnectionManager.startLantern`) | `secret(12)` / `secret(24)` per start (`MAXIMUS_SOCKS_USER` / `MAXIMUS_SOCKS_PASS`) |
| Personal config as a local proxy for chains (`chain-node`) | `secret(12)` / `secret(24)` per start |
| Node latency / connect tests (`Services`, `Features`) | random UUID user / password per test |
| sing-box Clash API (live traffic totals) | `127.0.0.1`, random port, `secret(24)` bearer secret |
| LAN gateway (Settings) | user's username and password; off by default; the only non-loopback listener |
| MASQUE / WARP (`ConnectionManager.startMasque`, downloaded usque) | `secret(12)` / `secret(24)` per start (`--username` / `--password`) |

Exceptions:

- **Psiphon / Shir o Khorshid** (`startPsiphon`): the same tunnel-core limit as on Android. Loopback only, random port,
  `DisableLocalHTTPProxy=true`. The sing-box tunnel in front of it is what other programs use.
- **Tor** (`startTor`, downloaded Tor Expert Bundle): Tor reads a SOCKS user and password as circuit isolation, not as
  a login (as on Android). Loopback only, a fresh random port per start; only the session's tunnel dials it.
- **System Proxy mode inbound** (`SingBoxConfig.systemProxy`, tag `system-proxy-in`): Windows' system proxy setting
  (WinINet) has no way to hand credentials to the programs that follow it, so this port must be open to make System
  Proxy mode work at all. Loopback only, random port per session, removed with the system proxy setting on disconnect.
  TUN mode (the default) opens no such port.

`core` tests (`LoopbackCredentialsTest`) hold the sing-box side of this: the node proxy inbound always carries a user,
the System Proxy inbound is loopback-only, and a SOCKS upstream's credentials are passed on to sing-box.
