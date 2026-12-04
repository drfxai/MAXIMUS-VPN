# Psiphon and DNS tunnel engines

Both run as separate programs next to the app (see `app/src/main/java/com/example/vpn/sidecar/`).
Each is shipped in the APK as `lib<binary>.so`, listens on a loopback port the app chooses, and
Xray's only proxy becomes that port. Xray keeps the TUN, DNS handling and kill switch.

| Engine | Kotlin | Binary | Upstream | License |
|---|---|---|---|---|
| Psiphon | `PsiphonSidecar.kt` (id `psiphon`) | `libpsiphon.so` | psiphon-tunnel-core `ConsoleClient` | GPL-3.0 |
| DNS tunnel | `DnsttSidecar.kt` (id `dns-tunnel`) | `libdnstt.so` | dnstt `dnstt-client` | Public domain (CC0 1.0) |

## Psiphon

Psiphon finds and connects to Psiphon's own servers (many protocols, server lists fetched and
signature-checked at run time). The app writes a config file and starts
`libpsiphon.so -config <file> -dataRootDirectory <dir> -formatNotices`.

**Network settings.** Psiphon needs a PropagationChannelId, SponsorId, remote server list URLs and
signing key (and usually more) issued by Psiphon Inc. They are not in this repository. CI writes
them as the asset `psiphon/config.json` from a secret; builds without it report "Psiphon needs this
build's Psiphon network settings, which are not included" for Psiphon profiles. Do not copy these
values from another app.

The app takes that JSON and replaces the fields it owns: `LocalSocksProxyPort` (the chosen port),
`DisableLocalHTTPProxy: true`, `DataRootDirectory`, `EgressRegion` (from the profile; empty means
any), `EnableUpgradeDownload: false`; it removes `LocalHttpProxyPort`, `ListenInterface`,
`UpstreamProxyURL`, unix-socket and notice-file settings. When the JSON has no
`DNSResolverAlternateServers` it adds `1.1.1.1, 8.8.8.8, 9.9.9.9`: without the Android Java library
Psiphon has no system DNS list, and Go's own resolver on Android without cgo asks 127.0.0.1:53.

**Readiness.** The SOCKS port (SOCKS4a/5, CONNECT only, no UDP) opens as soon as the program starts,
before any tunnel exists (`ListeningSocksProxyPort` notice); CONNECT requests fail until a `Tunnels`
notice with count >= 1. Checked by running ConsoleClient locally with placeholder settings: the
port answered within a second and replied "general failure" to CONNECT with no tunnel. So the app's
port check passes early and traffic stays blocked, not leaked, until Psiphon has a server. If the
port is taken, ConsoleClient exits instead of choosing another one. The data directory must exist
before start (the app creates it). SIGTERM stops it cleanly.

Psiphon's SOCKS server treats a SOCKS login as transport arguments rather than checking it, so the
app sends none (`socksAuth = false`).

**Profile.** `PsiphonSidecar.profile(region)` makes a `VlessProfile` with
`protocolType = MIXED` and `extraSettings = {"engine":"psiphon","region":"<CC>"}`.

## DNS tunnel (dnstt)

dnstt-client carries one local TCP port to a dnstt-server inside DNS queries sent through a public
resolver (DoH, DoT or plain UDP DNS), encrypted with Noise to the server's public key. The server
forwards the stream to whatever its operator runs; for this app that must be a SOCKS5 server
without a login. The app starts
`libdnstt.so (-doh URL | -dot IP:PORT | -udp IP:PORT)... -pubkey <hex> [-utls SPEC] -qps <N> [-qps-per-resolver] [-domains <backup>,...] <domain> 127.0.0.1:<port>`.

**Query rate cap.** Some networks block a client that sends more than about 5 DNS queries a
second. The build applies `scripts/engines/dnstt-query-rate.patch`, which adds `-qps` to
dnstt-client: queries (data and polls together) are spaced evenly at least 1/N s + 10 ms apart, so
no one-second window holds more than N. The app always passes `-qps`, 4 by default; a profile may
ask for 1 to 4 (`qps=` in the link). Measured against a local dnstt-server under a full download:
the unpatched client sent 392 queries in one second, the patched one at most 4. The cost is speed:
a 20 KB download took about 8 s over plain UDP DNS at 4 queries a second.

**Several resolvers, backup domains.** `scripts/engines/dnstt-multipath.patch` (applied after the
rate patch) lets the resolver options repeat, up to 6. Queries are shared between the resolvers in
turn, all under one `-qps` limit, or each under its own with `-qps-per-resolver` (faster, but the
total is N times the number of resolvers; off by default). A resolver with no good answer in 10 s
and 8 queries is rested for 30 s, doubling up to 5 min, then tried again; "name does not exist"
(NXDOMAIN) answers are logged and never count against it, since some networks inject fake ones
(over UDP the real answer still arrives after the fake one). `-domains` lists up to 3 backup tunnel
domains: when the current domain has had no good answer through any resolver for 15 s and 12
queries, the client moves to the next one. The KCP/Noise session is not tied to a domain, so the
connection carries on when the server answers all of them; `scripts/server-tools/dnstt-server-domains.patch`
lets dnstt-server take a comma-separated DOMAIN list, and the Install Center passes the backups.
Measured locally against the patched server, with fake resolvers in front of it:
three resolvers (one answering, one silent, one sending a fake NXDOMAIN before every real answer)
delivered 20 KB in about 15 s with at most 4 queries in any second over all three, the silent one
rested after 10 s and the NXDOMAIN one kept; two resolvers with the per-resolver limit delivered
60 KB in about 17 s (at most 4 a second each, 8 in all) against about 45 s through one; with the
main domain answered only by NXDOMAIN, the client moved to the backup after 15 s and the same
session finished the download.

The client listens before the Noise handshake, so the port check passes on start; it exits if the
session fails. The resolver must be reachable without a DNS lookup: a DoH URL with an IP host
(well-known DoH names are replaced via `DnsResolvers`), or an IP for DoT/UDP. Host names are refused.

Link format (this app's own):
`dnstt://<64-hex server key>@<tunnel domain>?doh=https://1.1.1.1/dns-query#Name`
(`dot=9.9.9.9[:853]` or `udp=8.8.8.8[:53]` instead of `doh`, and any of them repeated for several resolvers;
optional `utls=`, `qps=1..4`, `perresolver=1` and `domains=<backup>,<backup>`). With no resolver
the link uses `https://1.1.1.1/dns-query`. `DnsttSidecar.parse`, `toLink` and `profile` build
profiles with `extraSettings = {"engine":"dnstt",...}`.

## Pinned versions and hashes

Both are built by `scripts/engines/psiphon.sh` and `scripts/engines/dnstt.sh`
(`ABI=arm64-v8a|armeabi-v7a|x86_64 OUT=<dir>`), with `CGO_ENABLED=0 GOOS=android`,
`-trimpath -ldflags "-s -w"` and Go toolchain go1.26.11. Source comes from `go mod download`,
which checks it against the Go checksum database, and the scripts also compare the hash below.

| Module | Version | Commit | Module hash (h1, sum.golang.org) | go.mod hash |
|---|---|---|---|---|
| `github.com/Psiphon-Labs/psiphon-tunnel-core` | `v0.0.14-beta-ios.0.20261203201844-0848e91c7bfa` | `0848e91c7bfa690243b2a4804560a112102dd8b2` | `h1:SdA12cShJQ/Gk9+/xCKcgtBX/GfgjRd96K9WjLpKyAM=` | `h1:DGgzlg/HYLqq5mbmEUduTtmZl8qoJs3GYh4GBgRS6t4=` |
| `www.bamsoftware.com/git/dnstt.git` | `v1.20260501.0` | `0c5c52a57d899c05428c116898941761a2ed83c2` | `h1:8i4tQWwBCrhsn6+c8fpjSIyaa+u0MOvdOa1FIxNOz6M=` | `h1:J4kVFxhn2bZqSqfE9l7keNTtsc+dRR6+uNH4kPu5VIs=` |

Dependencies are pinned by each module's own `go.sum` and checked the same way.

Build notes for Psiphon:
- Its `go.mod` replaces `github.com/pion/dtls/v2` with `./replace/dtls`, a nested module the
  published module zip leaves out. It is only used with the `PSIPHON_ENABLE_REFRACTION_NETWORKING`
  build tag, which this build does not set; the script drops the replace (and `go version -m`
  shows `pion/dtls/v2` is not linked into the program).
- `github.com/wlynxg/anet` (Android network interfaces for the WebRTC code) uses `//go:linkname`
  into `net`, which Go 1.23+ only links with `-ldflags=-checklinkname=0`; the script passes it.
- No build tags are set, so the default bolt data store is used and refraction networking
  (Conjure) is not included.

## Licenses

- **psiphon-tunnel-core**: GNU GPL version 3 (`LICENSE` in the module, verified; source files say
  "version 3 ... or (at your option) any later version"). The program also contains Go modules under
  their own permissive licenses (listed in its `go.sum`).
- **dnstt**: `COPYING` in the module is the CC0 1.0 Universal public-domain dedication (verified).

The app talks to both programs only over a local socket, so they stay separate works from the app.

## Source for the Psiphon program (GPL-3.0 offer)

Every APK that contains `libpsiphon.so` must make its complete corresponding source available.
It is exactly:

1. The module above at the pinned version, downloadable from the Go module proxy:
   `https://proxy.golang.org/github.com/!psiphon-!labs/psiphon-tunnel-core/@v/v0.0.14-beta-ios.0.20261203201844-0848e91c7bfa.zip`
   (or `git clone https://github.com/Psiphon-Labs/psiphon-tunnel-core` and check out commit
   `0848e91c7bfa690243b2a4804560a112102dd8b2`).
2. Its dependencies, fetched by `go mod download` in that source (versions and hashes in its `go.sum`).
3. The build script `scripts/engines/psiphon.sh` in this repository, which says how the program was built.

Releases that ship the program should attach (or link next to the APK) an archive made with
`go mod vendor` in that source plus the build script, and keep it available for at least three
years, so the source does not depend on third-party hosting.
