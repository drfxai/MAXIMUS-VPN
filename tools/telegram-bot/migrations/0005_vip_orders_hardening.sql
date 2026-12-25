-- VIP orders hardening (live sales Worker only). Apply after 0004_vip_antiabuse.sql.
-- Each crypto order gets a unique exact amount (price + a small per-order salt, see
-- uniqueAmount in vip-guard.js). amount_units is that amount in the chain's smallest
-- unit as text (USDT TRC20: 6 decimals, USDT BEP20: 18, TON: 9), so verification can
-- require an exact match instead of "at least the price". A stranger who sees someone
-- else's transaction hash cannot claim it: the amount only matches the order it was
-- created for, and the transaction must also be newer than the order.
-- Orders created before this migration have amount_units NULL; the Worker refuses to
-- verify them (the buyer creates a fresh order). tx_hash is already UNIQUE (0002).

ALTER TABLE vip_orders ADD COLUMN amount_units TEXT;

-- No two pending orders on the same method may share an exact amount. Paid/expired
-- orders free the amount again; the unique tx_hash plus the after-order check stop
-- an old transaction from being replayed against a later order with the same amount.
CREATE UNIQUE INDEX IF NOT EXISTS vip_orders_pending_amount
  ON vip_orders(method, amount_units)
  WHERE status = 'pending' AND amount_units IS NOT NULL;

CREATE INDEX IF NOT EXISTS vip_orders_account_status
  ON vip_orders(account_id, status, created_at);
