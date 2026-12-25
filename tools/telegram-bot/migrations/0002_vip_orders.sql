-- VIP sales (phase 2): one row per purchase attempt in the Telegram bot.
-- No personal data beyond the buyer's Telegram chat id, which delivery of the code needs.
CREATE TABLE IF NOT EXISTS vip_orders (
  id TEXT PRIMARY KEY,
  chat_id INTEGER NOT NULL,
  plan TEXT NOT NULL,                             -- vip_1m | vip_3m
  method TEXT NOT NULL,                           -- usdt | ton | card
  amount REAL NOT NULL,
  currency TEXT NOT NULL,                         -- USDT | TON | TOMAN
  status TEXT NOT NULL DEFAULT 'pending',         -- pending | paid | rejected | expired
  tx_hash TEXT UNIQUE,                            -- a crypto payment can pay for exactly one order
  code_hash TEXT,                                 -- the activation code issued for this order
  created_at INTEGER NOT NULL,
  paid_at INTEGER
);
CREATE INDEX IF NOT EXISTS vip_orders_chat ON vip_orders(chat_id, status);
