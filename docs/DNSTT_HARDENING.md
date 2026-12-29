# DNS tunnel (dnstt) hardening

Fixes from the DNSTT engine review (main 0c2f6401).

## Client (`scripts/engines/dnstt-session-watch.patch`, applied after the other four patches)
- **No more zombie tunnel.** dnstt-client exits with a `DNSTT_SESSION_DEAD` log line when its smux session dies
  (keepalive timeout after a server restart, a long sleep or a resolver blackout) or when the server never answers
  the Noise handshake (`-handshake-timeout`, the app passes 45s). The listener closes with it. The app's engine
  watcher (`watchSidecar`) sees the process stop and hands over to failover / Smart Connect.
- **Ready means ready.** The app now waits for the client's `session ready` line (after the handshake) before it
  reports the connection up; the ready window is 50 s.
- **Resolver order is kept.** `-doh/-dot/-udp` are opened in command-line order, whatever their kind. With one rate
  limit for all resolvers the first usable one sends 3 of every 4 queries and the others take turns with the 4th,
  so they stay judged without spending the budget evenly. A resolver back from a rest is rested again after
  3 queries / 5 s without an answer (instead of 8 / 10 s).
- **Alphabet fallback is temporary.** After 24 NXDOMAIN answers to custom-alphabet names with no good custom answer,
  the client uses base32 for 2 minutes (doubling to 32), then tries the custom alphabet again. Only answers to
  custom-alphabet names count (base32 names never start with 0, 1, 8 or 9). One good custom answer keeps the custom
  alphabet for good.
- The app keeps dnstt-client's log for profiles with a SOCKS login (the client never sees the login).

## Server SOCKS helper (`tools/server-tools/socks`, server-tools-v6)
- `-auth-file` (one `user:pass` line): RFC 1929 login required. The Install Center and Maximus Manager create a
  random login per install (`/etc/maximus/dnstt/socks.auth`, 0640 root:maximus, kept with the key) and put
  `socksuser`/`sockspass` in the links they make. The phone already sends it (PR #458).
- **Legacy mode:** re-running the installer on a server installed before logins writes
  `/etc/maximus/dnstt/socks.legacy`; while it exists, clients without a login are accepted too, so old links keep
  working. Replacing the key ("renew") removes it: from then on a login is required.
- Destinations on the server's own interface addresses (public IPv4 and IPv6 included, re-read every minute) and
  the remaining reserved ranges (0.0.0.0/8, 192.0.0.0/24, documentation ranges, 240.0.0.0/4, 2002::/16, ...) are
  refused. Connections idle for 5 minutes in both directions are closed (`-idle`).

## Installers
- Maximus Manager no longer replaces the key, alphabet or SOCKS login when its dnstt recipe is run again.
- Port 53 is also redirected for IPv6 (best effort, `ip6tables`), so servers whose name-server record is AAAA work.
- Installer links list DoH (1.1.1.1, 8.8.8.8), DoT (1.1.1.1:853) and plain UDP (8.8.8.8:53), in that order.

## Probe
- The automation ladder's resolver probe sends at most 4 queries a second in all (one pacer per run, 2 resolvers at
  a time, burst queries spaced instead of sent at once), the same cap the tunnel keeps. Up to 8 resolvers per domain.

## App
- `+` in a `dnstt://` link (a password, a DoH path) is kept; it used to become a space. The `#name` part still reads
  `+` as a space, as other tools write it.
- Editor hints are localized (fa, ru) and show the expected speed (~1.2 KB per query, about 5 KB/s at 4 queries/s).

## Compatibility and breaking changes
- Existing links without a login keep working against servers installed before this change, and against re-run
  installs (legacy mode). They stop working after the server's key is renewed, which already broke them before.
- A link with a login works against both new and legacy servers. Against a server still on server-tools-v5 or older
  (no login support) a link with a login fails the SOCKS handshake; re-run the install to update the server.
- dnstt-client needs the new flag `-handshake-timeout`, which only builds with this patch; the app ships the matching
  engine, so no user action is needed.
- `-doh/-dot/-udp` order now matters (first = preferred); previously DoH resolvers were always used first.

## Deferred
- Maximus Manager and the Install Center still share unit names; a Manager re-run rewrites the units with its fixed
  ports and without backup domains (it no longer rotates the key).
- No credential-rotation action yet (renewing the key regenerates the login).
- The DoT scanner check is still looser than Go's (IP SAN), and the alphabet stays easy to fingerprint.
- The jitter patch still holds the pacer lock across its sleep (safe with one sender).
