-- VIP accounts, phase 1. Apply with:
--   npx wrangler d1 migrations apply maximus-vip --remote
-- or paste this file into the D1 database's Console in the Cloudflare dashboard.
-- Nothing personal is stored: an account is a device key, a plan and dates. Raw tokens, recovery codes and
-- activation codes are never stored, only their SHA-256.

CREATE TABLE IF NOT EXISTS vip_accounts (
  id TEXT PRIMARY KEY,
  plan TEXT NOT NULL DEFAULT 'launch_free',
  status TEXT NOT NULL DEFAULT 'active',          -- active | blocked
  created_at INTEGER NOT NULL,                    -- ms since epoch
  plan_started_at INTEGER NOT NULL,
  plan_expires_at INTEGER,                        -- stored in free mode too, enforced only when VIP_MODE=paid
  recovery_hash TEXT NOT NULL UNIQUE
);

CREATE TABLE IF NOT EXISTS vip_devices (
  id TEXT PRIMARY KEY,                            -- first 32 hex digits of SHA-256(SPKI)
  account_id TEXT NOT NULL REFERENCES vip_accounts(id),
  public_key TEXT NOT NULL,                       -- ECDSA P-256 SPKI, Base64
  created_at INTEGER NOT NULL,
  last_seen_at INTEGER,
  last_active_day TEXT                            -- YYYY-MM-DD (UTC) of the last counted daily activity
);
CREATE INDEX IF NOT EXISTS vip_devices_account ON vip_devices(account_id);

CREATE TABLE IF NOT EXISTS vip_tokens (
  hash TEXT PRIMARY KEY,                          -- SHA-256 of the raw token
  account_id TEXT NOT NULL REFERENCES vip_accounts(id),
  device_id TEXT NOT NULL,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS vip_tokens_device ON vip_tokens(device_id);

-- Activation codes (phase 2; created now so the schema does not change later).
CREATE TABLE IF NOT EXISTS vip_codes (
  hash TEXT PRIMARY KEY,
  plan TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'unused',          -- unused | redeemed | revoked
  created_at INTEGER NOT NULL,
  expires_at INTEGER,
  redeemed_by TEXT,
  redeemed_at INTEGER
);

-- Used request nonces and proof-of-work challenges; expired rows are deleted by the Worker.
CREATE TABLE IF NOT EXISTS vip_nonces (
  key TEXT PRIMARY KEY,
  device_id TEXT,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS vip_nonces_expiry ON vip_nonces(expires_at);
CREATE INDEX IF NOT EXISTS vip_nonces_device ON vip_nonces(device_id, created_at);

-- Rate-limit counters (per hour / per account), deleted once expired.
CREATE TABLE IF NOT EXISTS vip_counters (
  key TEXT PRIMARY KEY,
  count INTEGER NOT NULL DEFAULT 0,
  expires_at INTEGER NOT NULL
);

-- One row per UTC day.
CREATE TABLE IF NOT EXISTS vip_stats_daily (
  day TEXT PRIMARY KEY,
  active INTEGER NOT NULL DEFAULT 0,
  registrations INTEGER NOT NULL DEFAULT 0,
  recoveries INTEGER NOT NULL DEFAULT 0
);
