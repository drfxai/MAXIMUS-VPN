-- VIP anti-abuse (see vip-guard.js). Apply after 0001 (and after the live Worker's own 0002/0003, if any):
--   npx wrangler d1 migrations apply maximus-vip --remote
-- Numbered 0004 so it never collides with 0002_vip_orders.sql / 0003_vip_trial3_antifraud.sql on the live Worker.
-- Nothing raw is stored: identities are HMACs of hashes the app sends, never an ANDROID_ID or Widevine id.

-- One row per install identity (hashed ANDROID_ID, hashed Widevine id). The first account that claimed it
-- owns it; a later account on the same phone inherits free_until instead of getting a fresh free period.
CREATE TABLE IF NOT EXISTS vip_identities (
  hash TEXT PRIMARY KEY,                          -- "<kind>:" + HMAC(VIP_IDENTITY_SECRET, ...)
  kind TEXT NOT NULL,                             -- aid | wv
  account_id TEXT NOT NULL,
  free_until INTEGER NOT NULL,                    -- end of the free period granted to this phone (ms)
  created_at INTEGER NOT NULL,
  last_seen_at INTEGER
);
CREATE INDEX IF NOT EXISTS vip_identities_account ON vip_identities(account_id);

-- Every account seen with an identity (the owner above is only the first one): the 3-day trial and other
-- once-per-phone rules look the phone up from any of its accounts.
CREATE TABLE IF NOT EXISTS vip_identity_links (
  hash TEXT NOT NULL,
  account_id TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (hash, account_id)
);
CREATE INDEX IF NOT EXISTS vip_identity_links_account ON vip_identity_links(account_id);

-- The one-time 3-day trial: one row per used key (acct:<id>, each identity hash, fp:<hash>). The primary
-- key makes a second claim on any of them fail, inside the same transaction as the grant.
CREATE TABLE IF NOT EXISTS vip_trial3_keys (
  key TEXT PRIMARY KEY,
  account_id TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

-- Device adds/removals per account, for the rolling 30-day device-add budget.
CREATE TABLE IF NOT EXISTS vip_device_log (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  event TEXT NOT NULL,                            -- add | remove | replace
  at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS vip_device_log_account ON vip_device_log(account_id, event, at);

-- The Android Key Attestation verdict for each device key (no certificates are kept).
CREATE TABLE IF NOT EXISTS vip_attestations (
  device_id TEXT PRIMARY KEY,
  account_id TEXT,
  verdict TEXT NOT NULL,                          -- ok | missing | untrusted_root | revoked | unlocked_or_unverified_boot | ...
  security_level TEXT,                            -- tee | strongbox | software
  boot_state TEXT,
  device_locked INTEGER,
  package TEXT,
  os_patch INTEGER,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS vip_attestations_account ON vip_attestations(account_id);

-- How the account's free period was decided (attested | signals | unidentified | reused | none), and the
-- plan end last written to the 3X-UI panels (-1 = disabled), so the Worker syncs only on a change.
ALTER TABLE vip_accounts ADD COLUMN free_lane TEXT;
ALTER TABLE vip_accounts ADD COLUMN panel_synced_expires INTEGER;
