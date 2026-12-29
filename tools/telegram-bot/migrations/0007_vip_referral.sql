-- Referral gift: invite a genuinely new attested phone, both sides get +30 days.
-- Once per (referrer, referee phone identity) and once per referee account;
-- inviting another new person rewards again. Invite codes are stored as hash only.
ALTER TABLE vip_accounts ADD COLUMN invite_hash TEXT;
CREATE UNIQUE INDEX IF NOT EXISTS vip_accounts_invite_hash ON vip_accounts(invite_hash) WHERE invite_hash IS NOT NULL;
CREATE TABLE IF NOT EXISTS vip_referrals (
  referrer_account_id TEXT NOT NULL,
  referee_account_id TEXT NOT NULL UNIQUE,
  referee_identity_hash TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'pending',
  created_at INTEGER NOT NULL,
  rewarded_at INTEGER,
  UNIQUE(referrer_account_id, referee_identity_hash)
);
CREATE INDEX IF NOT EXISTS vip_referrals_referrer ON vip_referrals(referrer_account_id, created_at);
