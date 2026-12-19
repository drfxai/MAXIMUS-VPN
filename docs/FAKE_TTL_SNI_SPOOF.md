# Fake-TTL SNI spoof (per profile, opt-in, no root)

**Android only. Off by default.** Edit a node → *Anti-DPI* → *Fake-TTL SNI spoof*.

## What it does

Before the real TLS ClientHello, a **fake ClientHello naming an allowed host** (the "fake SNI",
for example `chatgpt.com`) is sent on the same TCP socket with a **small IP TTL** (IPv6 hop limit).
The fake dies on the way, after the filter (DPI) but before the server. The kernel then retransmits
the **real** bytes in its place, with the socket's normal TTL. A DPI that does not rebuild the TCP
stream reads the allowed name; the server only ever sees the real ClientHello, so the real SNI,
credentials and certificate check are unchanged.

It needs no root: no raw socket. On Linux/Android the fake is put into the socket's send queue by
reference (`vmsplice` of an anonymous page into a pipe, `splice` into the socket) with `IP_TTL`
lowered; once it has left, the page is overwritten with the real bytes and the TTL is restored,
so every retransmission carries the real data.

## Where it comes from

- Hiddify 6.1.0 (2026-12-19) added the same method to its sing-box fork as `tls.spoof` method
  `fake-ttl` (`spoof_ttl`, default 8): hiddify-sing-box `common/tlsspoof/h_fake_ttl_linux.go`,
  hiddify-core commit c0dc149 ("add fake-ttl SNI spoof that needs no root").
- The technique is ByeDPI's `--fake` on Linux (`desync.c`, `send_fake`). MAXIMUS already bundles
  ByeDPI (MIT) and used it for Smart Connect's fake-SNI recovery and Network Lab, so this option
  reuses that engine. **No Hiddify code is copied.** Stock libXray / Xray-core has no fake-TTL
  sockopt or finalmask, so no core fork is needed.

## How MAXIMUS applies it

The option stores the profile as a ByeDPI-dialled profile (`engine=byedpi`, `fakeSni`, `fakeTtl`
in the profile extras; `fakeTtl=0` means **auto**). At connect time:

- ByeDPI starts with `--fake -1 --ttl <N> --fake-sni <host>`, restricted to the profile's server
  IP and port (`MAXIMUS_PEER_IP` / `MAXIMUS_PEER_PORT`), no UDP, no domains.
- Xray keeps doing the real VLESS/VMess/Trojan + TLS and only dials TCP through ByeDPI
  (`sockopt.dialerProxy`).
- **Auto TTL** = the lowest TTL that carried real traffic on this network in Smart Connect's
  fake-SNI search (kept 3 days per network), else 8.

Requirements: structured VLESS/VMess/Trojan link, verified TLS (not REALITY, no
`allowInsecure`), a TCP-based transport, a **literal public IPv4 server address**, no
`finalMask`, core AUTO or XRAY, VPN mode (not the local proxy). The editor shows the reason when a
profile does not qualify. Smart Connect's order and defaults are unchanged.

## Windows

Not available: `vmsplice`/`splice` are Linux-only. (Windows keeps its separate opt-in sing-box
`tls.spoof` from #394, TUN mode only, which uses raw-packet methods.)

## Field test checklist

TTL too low: the DPI never sees the fake (no effect). TTL too high: the server gets the fake and
TLS fails. Test per operator (Irancell, MCI, Rightel, fixed lines) and per decoy.
