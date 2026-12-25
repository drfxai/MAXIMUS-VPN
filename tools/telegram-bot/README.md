# Telegram distribution bot

A Cloudflare Worker that gives users ready-to-paste configurations and subscription addresses (with
CDN mirrors) over Telegram. It is for people who cannot open any web address yet: Telegram is often
still reachable, or reachable through its built-in proxy.

User commands: `/configs`, `/sub`, `/app`, `/help` (English and Persian).
Admin commands (only the `ADMIN_ID` account; send `/admin` for the list):

| | Free | VIP |
|---|---|---|
| Add one or more links | `/addfree <links>` | `/addvip <links>` |
| Show them, numbered | `/listfree` | `/listvip` |
| Delete by number or range | `/delfree 2 5-7` | `/delvip 2 5-7` |
| Delete all | `/clearfree` | `/clearvip` |

Free subscription links: `/addsub <url>`, `/editsub <n> <url>`, `/delsub <n or url>`. `/list` shows an
overview. `/addconfig` and `/clearconfigs` still work as the older names of `/addfree` and `/clearfree`.

Deleting always asks first: the bot shows the items and Yes/No buttons, and nothing is removed until
you press Yes. `/admin` also shows buttons for the lists.

## Signed subscription (`/sub.signed`, `/vip.signed`)

With the secret `OFFICIAL_SIGNING_KEY` (ECDSA P-256, PKCS#8 PEM) the Worker also serves the
subscriptions as signed envelopes that any mirror can copy unchanged. The app then accepts the official
subscription only when signed, and tries independent mirrors when the Worker is blocked. Setup, mirrors
and key handling: [docs/SUBSCRIPTIONS.md](../../docs/SUBSCRIPTIONS.md).

## VIP accounts (phase 1, free during launch)

Every app install gets an anonymous VIP account and a personal, signed VIP link. No email or phone: an
account is a device key (ECDSA P-256 from the Android Keystore), a plan (`launch_free`) and dates. The
accounts, devices, token hashes, activation codes (phase 2), used nonces, counters and one stats row per
day live in **Cloudflare D1** (binding `VIP_DB`); KV keeps only the VIP config list from `/addvip`.

| Route | What it does |
| --- | --- |
| `GET /vip/challenge` | Proof-of-work challenge (`VIP_POW_BITS`, default 20: a few seconds on a phone) |
| `POST /vip/register` | `{public_key, challenge, solution}` → account id, token and recovery code (returned once, stored only as SHA-256) |
| `POST /vip/recover` | `{recovery_code, public_key, challenge, solution[, replace_device_id]}` → this device joins the account |
| `GET /vip/<token>.signed` | The personal signed list (`id: official-vip:<account_id>`, with plan, expiry and device count) |
| `GET /vip/devices`, `DELETE /vip/devices/<id>` | List / remove the account's devices (max 3) |
| `POST /vip/redeem` | Activation codes: answers "not available yet" until phase 2 |

Personal requests are signed by the device (`X-Vip-Device`, `X-Vip-Timestamp`, `X-Vip-Nonce`,
`X-Vip-Signature` over `METHOD\nPATH\nTIMESTAMP\nNONCE`); a timestamp more than 5 minutes off or a reused
nonce is refused. Limits are per device and per account; the per-network limits below are generous because
of carrier NAT in Iran, and a request through a mirror Worker without a signed client address has no network.
`VIP_MODE=free` (default) ignores plan expiry; `paid` refuses an expired plan. `/vipstats` (admin only)
shows accounts, devices and today's active devices. The shared `/vip` and `/vip.signed` follow `VIP_SHARED` (below).

Without the `VIP_DB` binding these routes answer 503 and the app keeps using the shared `/vip.signed`.

Setup:

1. **Storage & Databases** → **D1** → **Create**, name it `maximus-vip` (or `npx wrangler d1 create maximus-vip`).
2. Open its **Console**, paste `migrations/0001_vip_accounts.sql` and run it
   (or `npx wrangler d1 migrations apply maximus-vip --remote` after filling `database_id` in `wrangler.toml`).
3. Worker **Settings** → **Bindings** → **Add** → **D1 database**, variable name `VIP_DB`, pick `maximus-vip`.
4. Worker **Variables**: `VIP_MODE` = `free`. Optional secret `VIP_POW_SECRET` (40 random characters).
   `OFFICIAL_SIGNING_KEY` must be set, since personal lists are signed with it.
5. Send `/vipstats` to the bot.

Rollback: remove the `VIP_DB` binding (the routes answer 503, apps fall back to the shared `/vip.signed`).

### VIP anti-abuse (`vip-guard.js`, migration `0004_vip_antiabuse.sql`)

The rule: 30 free days per phone and one 3-day trial per phone, decided only on the server.

| Hole | Control |
| --- | --- |
| Shared `/vip` hands the paid list to anyone with curl | `VIP_SHARED` (`open`/`legacy`/`off`); in paid mode the default is `legacy`: only `VIP_LEGACY_CONFIGS` (or KV `vip_legacy_configs`), never the paid list, never `{{uuid}}` templates |
| Reinstall / clear data / factory reset = new key = new 30 days | The app sends SHA-256 of ANDROID_ID and of the Widevine id; the Worker keys them with `VIP_IDENTITY_SECRET` (`vip_identities`). A new account on a known phone inherits that phone's period (`free_lane: reused`) |
| Modified app / emulator sending invented ids | Android Key Attestation of the device key: chain to Google's pinned roots, revocation list, challenge = SHA-256("maximus-vip-attest:" + PoW challenge), key = the registered key, TEE/StrongBox, verified + locked boot, package and `VIP_APP_CERT_SHA256`. `VIP_ATTESTATION=prefer` (default) grants unattested phones with a per-network daily quota; `require` grants only attested ones |
| 3-day trial again on a new account | `/vip/trial` keys: `acct:<id>` and every identity the account was seen with (`vip_identity_links`), inserted in one D1 batch with the grant: any used key rolls the batch back; parallel claims cannot both win |
| Recovery code passed around, delete and re-add devices | `VIP_DEVICE_ADDS_PER_30D` (default 6) device adds per account per rolling 30 days, removals included in nothing |
| Script farms | `VIP_REGISTER_PER_IP_HOUR` (default 30) per /24 or /48; mirror Workers forward the client address in `X-Mx-Client-Ip` + `X-Mx-Client-Sig` = HMAC-SHA256(`MIRROR_SECRET`, ip) |
| One paid user shares the configs / configs keep working after expiry | VIP links with `{{uuid}}` / `{{pass}}` are filled per account from `VIP_CRED_SECRET`; `VIP_XUI_PANELS` keeps one 3X-UI client per account with `expiryTime` = plan end and `limitIp` = device limit, so the panel cuts it off by itself (synced on the personal list fetch and by the optional cron) |
| Captured signed request sent with another body | v2 signatures (`X-Vip-Sign: 2`) cover SHA-256 of the body; the Worker says `sign_v2: true`, the app switches; `VIP_REQUIRE_SIGN_V2=on` once old apps are gone |
| Expired account falls back to the shared list in the app | The app no longer falls back when the server answers `plan_expired` / `account_blocked` |
| Claiming someone else's on-chain payment | `uniqueAmount`, `verifyTrc20`, `verifyBep20`, `verifyTon`: exact per-order amount, official USDT contract, confirmed, after the order, to our address (for the live sales code) |

`/vipstats` shows the free-period lanes, attestation verdicts and how many VIP links are still shared by
everyone. For the dashboard editor (one file), `node tools/telegram-bot/bundle.mjs` writes
`dist/worker.single.js` with `vip-guard.js` inlined.

## Free list status from Telegram

`/statusfree` shows the published free list (count, age, signature, rejection reasons), `/sources` each
source's result, `/iranstatus` what is known about Iran (always "unknown" for now: the list is built on
GitHub's servers outside Iran and phones keep their own results private), `/health` the bot's own parts
and `/diagnostics` the last problems the bot recorded (without links, tokens or keys). `/refreshfree`
asks Yes/No and then starts the free list builder on GitHub; it needs a `GH_TOKEN` secret (a
fine-grained GitHub token for this repository with "Actions: read and write").

## Admin panel (Telegram Mini App)

After `/setup`, the bot's menu button in your own chat opens the panel (or send `/panel`). It has
Dashboard, Configs (Free/VIP: add, delete, clear, copy a link on request), Sources, Validation, Iran
Health, Gemini AI, Diagnostics and Settings. The page itself holds no data; every request carries the
init data Telegram signs for the Mini App, and the Worker checks that signature against `BOT_TOKEN`,
refuses data older than an hour and accepts only the `ADMIN_ID` account. Deleting and starting a
build ask first, and the server refuses them without that confirmation. Server addresses and
credentials are never shown in the lists.

## AI assistant (optional)

Save a Gemini API key (from aistudio.google.com) in the panel's Gemini AI tab, or send `/setkey <key>`
(or `/setkey` and then the key as the next message). The bot deletes your message, stores the key only
encrypted (AES-GCM) in `STORE`, and checks it with Google straight away. Neither the panel, the chat,
the logs nor the app ever receive the key again: only "Configured" and its last four characters
(••••ABCD). Set a `KEY_ENCRYPTION_SECRET` secret (any long random string) to encrypt it; without one the
encryption key is derived from `BOT_TOKEN`, and changing the token means saving the Gemini key again.
A key saved by an older version as plain text is encrypted the first time it is used.

From then on you can write normally, in Persian or English: "show the VIP list", "add these to VIP"
followed by links, "move 3 to free", "delete the German free servers". `/ai` shows the status,
`/model` shows or changes the model (default `gemini-3.8-flash`; "Gemini 3.8 Flash" works too). A model
is only accepted when Google lists it for your key; otherwise you get an error and the model stays as
it was, never a different one. `/reset` forgets the conversation, `/delkey` removes the key. A
`GEMINI_API_KEY` secret on the Worker is used only when no key was saved.

Gemini is advisory: it never sees config links or web addresses (they are replaced by placeholders and
the lists it reads show only protocol and name), deleting always needs your Yes, and it has no say in
which configs the free list publishes. Only the `ADMIN_ID` account can use it.

## If the bot does not answer

Open `https://<worker>/status?secret=<WEBHOOK_SECRET>`. It shows what is missing and Telegram's last
delivery error, and never shows a secret. `WEBHOOK_SECRET` may only contain letters, digits, `_` and
`-`: Telegram rejects anything else and then never delivers messages. `/setup` now refuses such a
secret with an explanation.

`https://<worker>/sub` is the app's free subscription: every configuration from the admin's links
and free configs, in the standard Base64 format. `https://<worker>/vip` serves only the VIP configs and
feeds the app's VIP section. The app adds it on first launch and refreshes it
every 6 hours (and after each connect), so a change made with `/addsub`, `/editsub` or `/delsub`
reaches every phone without an app update.

## Install from the Cloudflare dashboard (no tools needed)

1. In Telegram, open @BotFather, send `/newbot`, pick a name, and copy the token it gives you.
2. Open dash.cloudflare.com → **Workers & Pages** → **Create** → **Create Worker**. Name it
   `maximus-bot` and press **Deploy**.
3. Press **Edit code**, delete everything, paste the whole of `worker.js`, and press **Deploy**.
4. Go to the Worker's **Settings** → **Variables and Secrets** and add:
   - `BOT_TOKEN` (type **Secret**): the token from step 1.
   - `WEBHOOK_SECRET` (type **Secret**): 40 or so letters and digits. Only letters, digits, `_` and `-`
     are allowed; Telegram rejects anything else.
   - `ADMIN_ID` (type **Secret**): your numeric Telegram ID. Keep it out of the repository.
   - `APP_URL` (type **Text**, optional): where people download the app.
   - `KEY_ENCRYPTION_SECRET` (type **Secret**, recommended): 40 or so random letters and digits; encrypts
     the saved Gemini key.
   - `GH_TOKEN` (type **Secret**, optional): lets `/refreshfree` and the panel start the free list build.
5. Go to **Storage & Databases** → **KV** → **Create**, name it `maximus-bot-store`. Back in the
   Worker's **Settings** → **Bindings** → **Add** → **KV namespace**, variable name `STORE`, pick
   `maximus-bot-store`.
6. Open `https://maximus-bot.<your-subdomain>.workers.dev/setup?secret=<WEBHOOK_SECRET>` once in a
   browser. It should show `"ok":true`.
7. In Telegram, send your bot `/addsub https://your-subscription-link`, then `/list` and `/configs` to check.
8. Open `https://maximus-bot.<your-subdomain>.workers.dev/sub` in a browser: it should show a long
   block of letters (your configurations in Base64). Send this address to the developer so it can be
   built into the app.

Telegram only calls the webhook with the secret header, so other callers get 403. Requests are
limited to 6 a minute per chat. The Worker fetches subscriptions from Cloudflare's network and falls
back to the jsDelivr, Statically and Githack copies of a GitHub-hosted file.

## Test

`node test.mjs`
