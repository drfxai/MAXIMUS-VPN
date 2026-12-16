# Aether account HTTPS and RegionHop

Aether's native TLS handshake can fail even when Android TLS reaches the same
Cloudflare API via Direct OOB. Auto/OOB account requests now use a per-session,
authenticated loopback adapter to Android TLS over that same SOCKS route. The
adapter accepts only the two Cloudflare account hosts and registration paths,
keeps CA/hostname verification, and forwards HTTP status/body/Retry-After without
redirecting or replaying requests. Explicit ECH remains native. WARP carrier
traffic never uses this account adapter.

Reference comparison: PattN `my-releases` AetherArguments.cs and PattNG
`my-releases` AetherCoreManager.kt/AetherIdentityManager.kt, whose Aether submodule
is patterniha/Aether 3834cfa5d74a01fee14f8bbd1c301f1663073e30 (v2.5.2).
The native build now pins that same fork/revision and applies MAXIMUS authentication
and certificate checks to it. Carrier-specific TLS
options and explicit two-hop scans follow those protocol distinctions. This
implementation retains MAXIMUS certificate verification and does not adopt the
upstream account client's unconditional disabled verification.

RegionHop is optional after 3X-UI, reachable from the server detail page and
Smart Manager Services. It installs v1.27.0 from reviewed source commit
`d5798d80f77fa6f40406ba30886d810c3c462147`; scripts, units and release bundle hashes
are pinned in `assets/regionhop/pins.json`. The installer refuses existing
installations, binds the panel to loopback and controls it over pinned SSH.
Legacy range-wide firewall migration/deletion is omitted on a fresh installation
so unrelated rules remain. RegionHop's dedicated per-location SOCKS chain is used.

Import Psiphon.config with the file picker: it is validated and encrypted on the
phone. Installation approval sends it to the chosen VPS over SSH. Deployment
identifiers, API tokens and config files are not included in repository assets.
The same imported settings supply the Android Psiphon client. Runtime-owned
listener, platform and upstream fields override imported desktop settings.

Create a country location, use its start/stop/restart/test/remove controls, then
synchronize `regionhop-*` outbounds using the same VPS loopback 3X-UI URL and an
API token. The user assigns inbounds/users in 3X-UI Routing; existing user routing
rules are not rewritten. A server proxy test does not prove Android tunnel
traffic or availability of every advertised country.

Private psiphond provisioning additionally requires the service's MainPID to own
the selected TCP listener. Active UFW installations get an installation-specific
rule which is removed on rollback/uninstall; existing allow rules remain.
External cloud firewall reachability still requires measurement from the phone.

Validation includes authenticated adapter/header/body tests, TLS trust/hostname
rejection tests, RegionHop HTTP control tests and an ephemeral systemd panel
installation. The latter uses a prerequisite executable fixture, not a full
3X-UI deployment or real Psiphon country connectivity. Physical Irancell traffic
and personal VPS deployment require device/server validation.

## Aether on Cloudflare-filtered mobile networks (cf=0)

Connect, the Connections page test and the LAB engine probe share one reading of the current link
(`ConnectionEngineRunner.linkHints`). When the LAB measured Cloudflare TLS failing while UDP answers,
WireGuard is tried first and every automatic carrier gets a fixed window (WireGuard and H3 75 s, H2 60 s)
on the first try and on every retry; elsewhere a recently failed carrier keeps a 90 s floor instead of
shrinking. A WireGuard handshake that passes while no HTTPS comes back is retried first on the same
endpoint with a 1200-byte data-plane MTU (full-size packets dropped by the carrier), then once with Aether's
`gfw` junk-packet profile and a fresh endpoint/port scan, then WARP-in-WARP last; a verified result is
remembered per network. The WireGuard MTU can also be set by hand (1180–1420) in the built-in connection's
Endpoint discovery settings. The pinned engine reads it from `AETHER_WG_MTU`, added by
`scripts/connections/harden-aether.py`; unset keeps upstream's 1280. When both WARP account hosts fail TLS through Direct OOB and a carrier has no saved
identity, that carrier fails immediately instead of waiting out a registration that cannot finish.
When every carrier fails and no saved server exists, the session continues into the recovery engines
(MASQUE, Psiphon, Tor bridges, chains) and ends cleanly if none carries a real request. None of this can
make a network deliver WARP data that its operator drops after the handshake.
