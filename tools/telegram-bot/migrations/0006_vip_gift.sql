-- VIP gift purchase: a buyer pays for a friend. The order records who bought it and,
-- when the buyer knows it, the recipient account the gift code is bound to. A gift
-- without a recipient issues a one-time code (hash only in vip_codes, 30-day expiry)
-- that binds to whoever redeems it first. Prices, exact unique amounts and the
-- one-transaction-one-order rule are unchanged.

ALTER TABLE vip_orders ADD COLUMN gift INTEGER NOT NULL DEFAULT 0;
ALTER TABLE vip_orders ADD COLUMN buyer_account_id TEXT;
ALTER TABLE vip_orders ADD COLUMN recipient_account_id TEXT;

CREATE INDEX IF NOT EXISTS vip_orders_buyer_status
  ON vip_orders(buyer_account_id, status, created_at);
