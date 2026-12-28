# Hiddify panel in Maximus

Maximus installs and runs [Hiddify-Manager](https://github.com/hiddify/Hiddify-Manager) (GPL-3.0) on a
user's own server and now manages its panel from the app over HiddifyPanel's admin API v2.
Nothing from Hiddify is shipped in the APK; the app talks to the panel the user installed.

## Upstream reference (audited 2026-12-28)

| | Version | Commit |
|---|---|---|
| Hiddify-Manager, latest stable | v14.2.0 (2026-11-06) | `0621a1b6` |
| HiddifyPanel bundled with it | 14.2.0 | `9f811a25` |
| Newer pre-releases (not used) | v14.5.0b0–b2 | |

Install and update pin: `hiddify_installer.sh` and `utils.sh` from the `v14.2.0` tag, each checked
against a pinned SHA-256 before it runs (`HiddifyScripts.INSTALLER_SHA256`). The installer then
downloads the tag's `hiddify-manager.zip` release asset; GitHub's digest for it is recorded as
`HiddifyScripts.RELEASE_ZIP_SHA256` for audit (the upstream installer fetches it by tag itself).

### Admin API v2 used by the app (`/<admin_path>/api/v2/admin/…`, header `Hiddify-API-Key: <admin uuid>`)

| Feature | Endpoint | Notes |
|---|---|---|
| Users list + meta | `GET users/` | users with status (active/disabled/expired/no_data), usage, days, last_online; `can_add`, `read_only`, `link_domains` |
| Create user | `POST users/` | `uuid`, `name`, `package_days`, `usage_limit_GB`, `enable` |
| Edit / quick actions | `PATCH users/<uuid>/` | name, comment, days, quota, enable, mode, `reset_usage`, `reset_days` |
| Delete | `DELETE users/<uuid>/` | soft delete, last user is kept |
| Server load | `GET server_status/` | CPU, RAM, disk, Hiddify size, connections, unique IPs, traffic |
| Protocol switches | `GET/PUT protocols/` | super admin; returns `restart_mode` (nothing / apply_config / reinstall) |
| Apply | `GET apply/`, `POST apply/apply/`, `POST apply/install/` | 409 while another action runs |
| Backups | `GET backup/`, `POST backup/files/`, `GET backup/download/` | download holds every key |
| Restore | `POST backup/restore/` (dry run, then token), `POST backup/restore/run/` | then a reinstall; may change the admin path |

User links follow Hiddify's user page: `https://<domain>/<client_path>/<uuid>/` plus `auto/`, `sub/`,
`sub64/`, `singbox/`, `clashmeta/`, and the app deep link `hiddify://import/<page>#<name>`.

## Gap analysis: Maximus before this change vs upstream

| Upstream feature | Maximus before | Now |
|---|---|---|
| Install / update pinned | v14.0.5 | **v14.2.0** (installer SHA-256 pins refreshed) |
| Status, services, logs, uninstall, server backup (SSH) | yes | unchanged |
| Admin link recovery, never logged, no redirects | yes | kept; used by every API call |
| User list with usage / days / online / enabled | no | **yes** (search + filters, online = last 5 min like Hiddify's dashboard) |
| Create user | quick dialog (one user, auto import) | kept + **full create** (name, days, GB, optional add to phone), lost answers recovered by operation UUID |
| Edit days / quota / name / reset mode | no | **yes** (one PATCH with changed fields only) |
| Enable / disable, reset usage, restart days | no | **yes** |
| Delete user | no | **yes**, with confirmation |
| Subscription links, QR, copy / share | only Telegram links | **yes**: Hiddify app deep link, auto, sub, base64, sing-box, Clash Meta, user page; QR; share sheet; per-domain (direct / CDN) |
| Add a user's subscription to this phone | quick user only | **any user** |
| Server overview | SSH facts only | **+ panel load** (`server_status/`) |
| Protocol / transport switches | open official panel | **in-app switches** (save → confirm apply / reinstall) |
| Backup download / restore | server-side backup only | **download to phone (SAF), server backups list, make backup, restore from server or phone file** (dry-run summary, choose parts, confirmation) |
| Telegram MTProxy links | yes | unchanged |
| Domains (add / CDN / REALITY SNI), admins, nodes, custom proxies, outbounds, broadcast, Telegram bot, clean-IP | — | **deferred** – official panel button on the screen |
| Bulk actions (`users/bulk/`, `users/bulk-create/`) | — | deferred |

## Security rules kept

- The admin key goes only to the admin link's own origin; redirects are never followed
  (`followRedirects(false)`), connection retries are off and no mutation is retried by the app.
- Errors never include response bodies; only the panel's one-line `message`, with UUIDs masked.
- Responses are size-capped (8 MB JSON, 256 MB backup stream, 48 MB phone backup for restore).
- Backups go only to a file the user picks, with a warning that they hold every key.
- Restore needs a dry-run summary and an explicit confirmation; a restore that changes the admin
  path clears the stored link so it is recovered over SSH next time.

## Ideas for Maximus inspired by Hiddify (prioritized)

1. **Multi-protocol subscription with auto-select (urltest).** Hiddify's `auto/` link lets the client
   pick the fastest working protocol. Maximus has Smart Connect and post-connect speed pick for its own
   lists; import a Hiddify `auto/` / sing-box subscription as one *group* and race its members the
   same way, instead of a flat node list.
2. **XHTTP split up/down (download over CDN, upload over REALITY).** Maximus has XHTTP profiles
   (`XhttpProfiles`, xPadding/xmux) but no `downloadSettings` split (Hiddify: `xhttp_different_up_down_enable`). Add it to the manager's Xray
   recipe and the client builder.
3. **Protocol minimalism advisor.** "Fewer ports, less fingerprint": after install, suggest turning
   off protocols nobody uses (from Hiddify usage + Maximus test results) via the new switches.
4. **TLS tricks as a per-network ladder.** Fragment, ECH and FinalMask exist; **mixed-case SNI** and
   TLS padding (Hiddify's `tls_mixed_case` / `tls_padding_enable`) do not. Add them as cheap ladder steps.
5. **Mieru and AmneziaWG on the server side.** Maximus imports Mieru (mihomo) and runs AmneziaWG on
   the client; add both as Smart Manager recipes so a user's own server can offer them.
6. **WARP over MASQUE endpoint scanner on the panel.** Maximus has MASQUE (Aether) and clean-IP scans;
   feed scan winners into Hiddify's WARP outbound so server-side WARP uses a working endpoint.
7. **Telegram proxy as a first-class tool.** Today only Hiddify's MTProxy links are read; a standalone
   fake-TLS MTProxy recipe would help users without Hiddify.
8. **DNS tunnels as Hiddify fallback.** DNSTT / Slipstream / MasterDNS already exist; offer them on
   the same server page as "last resort" links next to the Hiddify user links.
9. **Bulk users and plans.** Mirror `users/bulk-create/` (prefix-01…N) and bulk add-days / add-GB for
   resellers.
10. **Hiddify Telegram bot setup from the app.** Read whether the bot is set (`backup/` → telegram
    state) and guide the user through connecting it for automatic backups.

## Panel extras (ideas 3, 6, 8, 9, 10)

- **Fewer ports, less fingerprint** (Protocols tab): `HiddifyProtocolAdvisor` reads `protocols/` and keeps one
  base (VLESS, else Trojan), one REALITY path, one CDN path (XHTTP → WS → HTTPUpgrade → gRPC) and one UDP path
  (Hysteria2 → TUIC). Other protocol/transport switches that are on are offered to be turned off in one confirmed
  step; TLS tricks, mux, subscriptions, the DNS tunnel and the Telegram proxy are never touched, nothing is ever
  turned on, and a panel without a base + REALITY/CDN path is left alone. The usual Apply step follows.
- **Server WARP endpoint** (Server tab, over SSH): HiddifyPanel has no API for the endpoint, so the app reads and
  edits Hiddify's own files: usque/MASQUE (`data/services/warp/usque/config.json`, `endpoint_v4` and
  `endpoint_h2_v4`, unit `hiddify-warp`) or WireGuard (`wgcf-profile.conf`, unit `wg-quick@warp`). Up to 6
  candidates (Cloudflare MASQUE defaults, or winners pasted from a MASQUE / clean-IP scan) are tried one at a time;
  the first that makes `cdn-cgi/trace` through the `warp` interface say `warp=on|plus` within 20 s stays, otherwise
  the old file is restored. Nothing changes while WARP is off. Checked read-only against HiddifyPanel 14.5.0b2.
- **DNS tunnel as last resort** (user links): DNSTT / Slipstream / MasterDNS links from the user's own
  `api/v2/user/all-configs/` (never with the admin key) appear under the user's links when the panel has any.
- **Bulk users**: `users/bulk-create/` (`prefix-01…N`) and `users/bulk/` (enable, disable, delete, add days,
  add GB via `add_limits`) in chunks of 200; on a panel without them the same change goes user by user, with
  operation-derived UUIDs so a repeat after a lost answer never makes duplicates.
- **Telegram bot** (Backup tab): reads `backup/` → `telegram {bot, connected}`, guides through @BotFather, sends
  the token only to the panel (`PUT settings/`, `telegram_bot_token`; the reply's `telegram {ok, username, error}`
  is read, the token is never stored or echoed), opens `t.me/<bot>?start=admin_<key>` to connect the admin, and
  can send a backup to Telegram (`backup/telegram/`).
## Client upgrades (ideas 1, 2, 4)

- **Subscription as an Auto group** (idea 1): Nodes, grouped by subscription, shows **Auto** on each subscription's
  header. It starts Smart Connect with the race limited to that subscription's configs (`SubscriptionGroup`,
  `RayVpnService.EXTRA_SMART_GROUP`), like Hiddify's `auto/` (sing-box `urltest`) link; failover in the same session
  stays inside the group and falls back to every saved server only when the group has nothing left to race.
- **XHTTP split up/down** (idea 2): Xray `downloadSettings` inside the XHTTP `extra` (as Hiddify and 3X-UI links carry
  it) round-trips on import/export, can be edited in the node editor (address, port, none/TLS/REALITY, SNI, pbk/sid,
  host, path), gets the VPN socket mark in the generated config (without it the download dialer looped into the
  tunnel), the REALITY post-quantum fingerprint swap, and its host is looked up outside the tunnel like the main one.
- **TLS tricks** (idea 4): Hiddify links' `mc=1` sends the TLS server name in mixed case (new letters each config
  build; TLS only, never REALITY), it is a switch in the node editor and a per-network stealth ladder step
  (`mixed-case-sni`). `padsize` is kept and exported but not sent: neither stock Xray nor upstream sing-box can size
  the ClientHello padding (only Hiddify's own sing-box fork), and padding outside the TLS stack breaks the handshake.
