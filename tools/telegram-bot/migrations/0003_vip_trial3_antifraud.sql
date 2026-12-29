-- VIP 3-day trial + anti-fraud binding (phase 2 hardening).
-- A trial can be claimed once per account, once per device key and once per device
-- fingerprint. Only a peppered SHA-256 of the fingerprint is stored, never the raw value.
CREATE TABLE IF NOT EXISTS vip_trial_claims (
  account_id TEXT PRIMARY KEY REFERENCES vip_accounts(id),
  device_id TEXT NOT NULL UNIQUE,
  fingerprint_hash TEXT NOT NULL UNIQUE,
  claimed_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

-- Every trial claim attempt is logged (hashes and ids only) for abuse review.
CREATE TABLE IF NOT EXISTS vip_trial_attempts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id TEXT,
  device_id TEXT,
  fingerprint_hash TEXT,
  result TEXT NOT NULL,              -- granted | trial_used | rate_limited | bad_fingerprint | account_blocked
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS vip_trial_attempts_device ON vip_trial_attempts(device_id, created_at);
CREATE INDEX IF NOT EXISTS vip_trial_attempts_account ON vip_trial_attempts(account_id, created_at);

-- Activation codes issued for a purchase are bound to the buyer's account and cannot be
-- transferred to, or redeemed by, any other account. NULL means an unbound admin gift code.
ALTER TABLE vip_codes ADD COLUMN bound_account_id TEXT;

-- Orders record the account they were bought for, so delivery binds the code to it.
ALTER TABLE vip_orders ADD COLUMN account_id TEXT;
