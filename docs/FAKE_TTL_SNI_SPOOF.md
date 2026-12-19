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

The option stores the profile as a ByeDPI-dialled profile (`engine=byedpi`, `fakeSni`, `fakeTtl`,
`fakeTtlSpoof=true` in the profile extras; `fakeTtl=0` means **auto**). At connect time:

- **Server name as address**: the name is resolved at every connect with the same lookup Smart
  Connect's fake-SNI recovery uses (`RayVpnService.resolveEndpoint`: outside the tunnel, the
  network's DNS with DoH fallback, or DoH only in the private-lookup modes; A records, public
  answers only). ByeDPI is locked to that IPv4; the name stays the TLS SNI / Host and the
  certificate is still checked against it. The saved profile keeps the name, so a reconnect
  resolves again.

- ByeDPI starts with `--fake -1 --ttl <N> --fake-sni <host>`, restricted to the profile's server
  IP and port (`MAXIMUS_PEER_IP` / `MAXIMUS_PEER_PORT`), no UDP, no domains.
- Xray keeps doing the real VLESS/VMess/Trojan + TLS and only dials TCP through ByeDPI
  (`sockopt.dialerProxy`).
- **Auto TTL** = the lowest TTL that carried real traffic on this network in Smart Connect's
  fake-SNI search (kept 3 days per network, same network key as that search), else 8.

### It never breaks a working profile

The spoof is dropped **for that connect only** (logged as "Fake-TTL SNI spoof skipped … connecting
without it") and the profile connects as a plain Xray profile when:

- the server name does not resolve, or resolves only to an IPv6 / private / reserved address;
- the profile no longer passes ByeDPI's checks (e.g. edited to an IPv6 address);
- ByeDPI is missing from the build, or does not start or bind its local port
  (event `fake_ttl_spoof.fallback`);
- the app runs in local-proxy mode (ByeDPI needs VPN mode).

A spoof that starts but whose TTL is wrong (traffic fails) is handled like any failed profile
(Smart Connect / failover); it is not retried without the spoof automatically.

ByeDPI and its health listener take OS-assigned free loopback ports at each start (as Smart
Connect and Network Lab do), and the process is stopped on Stop, profile switch and before any
other engine starts. Lab profiles and Smart Connect's recovery candidates are unchanged: they
still need a literal address and do not fall back.

Requirements: structured VLESS/VMess/Trojan link, verified TLS (not REALITY, no
`allowInsecure`), a TCP-based transport, a **public IPv4 address or a public server name**
(not IPv6, private, `localhost` or `.local`), no
`finalMask`, core AUTO or XRAY, VPN mode (not the local proxy). The editor shows the reason when a
profile does not qualify. Smart Connect's order and defaults are unchanged.

## Windows

Not available: `vmsplice`/`splice` are Linux-only. (Windows keeps its separate opt-in sing-box
`tls.spoof` from #394, TUN mode only, which uses raw-packet methods.)

## Field test checklist

TTL too low: the DPI never sees the fake (no effect). TTL too high: the server gets the fake and
TLS fails. Test per operator (Irancell, MCI, Rightel, fixed lines) and per decoy.

Iran test plan (before merge):

1. A profile with a literal IPv4 and one with a server name (CDN-fronted name and a direct one),
   each with Auto TTL, on Irancell, MCI (Hamrah-e-Aval), Rightel and a fixed line.
2. Check the log: "server name resolved to a public IPv4; ByeDPI is locked to it", ByeDPI's
   `--ttl` value, and that traffic passes. Repeat with TTL 3/5/8/12 where Auto fails.
3. Decoys: `chatgpt.com`, `auth.vercel.com`, `www.hcaptcha.com`.
4. Fallbacks: a name that does not resolve (expect a plain connect and the "skipped" line),
   Stop/Connect and switching profiles (no ByeDPI process left: `ps`/Engine status), toggling
   Wi-Fi ↔ mobile data (new lookup, Auto TTL from that network).
