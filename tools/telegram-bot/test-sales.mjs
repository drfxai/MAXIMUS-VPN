// VIP sales (phase 2): codes, redeem, revoke, bot purchase with mocked chain + Telegram.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { createHash, generateKeyPairSync, sign as nodeSign } from "node:crypto";
import { vipRoute, vipSigningString, powHash, handle, onButton, createActivationCode, redeemCode, vipStore } from "./worker.js";

const MIGRATION = ["0001_vip_accounts.sql", "0002_vip_orders.sql", "0003_vip_trial3_antifraud.sql", "0004_vip_antiabuse.sql", "0005_vip_orders_hardening.sql", "0006_vip_gift.sql", "0007_vip_referral.sql"]
  .map((f) => readFileSync(new URL("./migrations/" + f, import.meta.url), "utf8")).join("\n");

function fakeD1() {
  const db = new DatabaseSync(":memory:");
  db.exec(MIGRATION);
  const statement = (sql, args = []) => ({
    sql, args,
    bind: (...a) => statement(sql, a),
    first: async () => db.prepare(sql).get(...args) ?? null,
    all: async () => ({ results: db.prepare(sql).all(...args) }),
    run: async () => { const r = db.prepare(sql).run(...args); return { meta: { changes: Number(r.changes) } }; },
  });
  return { raw: db, prepare: (sql) => statement(sql),
    batch: async (list) => list.map((s) => db.prepare(s.sql).run(...s.args)) };
}
function fakeKV() {
  const m = new Map();
  return { get: async (k) => m.get(k) ?? null, put: async (k, v) => m.set(k, v), delete: async (k) => m.delete(k) };
}

const signing = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const sent = [];
const USDT_ADDR = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE"; // well-known sample Tron address (test only)
let mockValueUnits = "5000000"; // exact amount the mocked TRC20 transfer carries; tests set it per order
function tronHex20(address) {
  const alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
  let n = 0n;
  for (const ch of address) n = n * 58n + BigInt(alphabet.indexOf(ch));
  return n.toString(16).padStart(50, "0").slice(2, 42);
}
function env(extra = {}) {
  return {
    BOT_TOKEN: "test", ADMIN_ID: "42", WEBHOOK_SECRET: "test-secret",
    OFFICIAL_SIGNING_KEY: signing.privateKey.export({ type: "pkcs8", format: "pem" }),
    VIP_CONFIGS: "vless://u@203.0.113.7:443#vip1", VIP_POW_BITS: "8",
    VIP_DB: fakeD1(), STORE: fakeKV(),
    VIP_MODE: "paid", VIP_SALES: "on",
    VIP_PRICE_1M_USD: "5", VIP_PRICE_3M_USD: "12",
    VIP_PRICE_1M_TON: "2", VIP_PRICE_3M_TON: "5",
    VIP_PRICE_1M_TOMAN: "300000", VIP_PRICE_3M_TOMAN: "750000",
    PAY_USDT_TRC20_ADDRESS: USDT_ADDR, PAY_TON_ADDRESS: "UQtest", PAY_CARD_NUMBER: "6037000000000000",
    fetchImpl: async (url, opts) => {
      if (String(url).includes("api.telegram.org")) {
        sent.push(JSON.parse(opts.body));
        return { ok: true, json: async () => ({ ok: true, result: {} }) };
      }
      if (String(url).includes("trongrid")) {
        return { ok: true, json: async () => ({
          id: "mock", blockTimeStamp: 1_800_000_060_000, receipt: { result: "SUCCESS" },
          contract_address: "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t",
          log: [{ address: "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t",
            topics: ["ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef",
              "0".repeat(64), "0".repeat(24) + tronHex20(USDT_ADDR)],
            data: BigInt(mockValueUnits).toString(16).padStart(64, "0") }],
        }) };
      }
      throw new Error("unexpected fetch " + url);
    },
    ...extra,
  };
}

const T0 = 1_800_000_000_000;
function newDevice() {
  const pair = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const spki = pair.publicKey.export({ type: "spki", format: "der" });
  return { pair, spki: spki.toString("base64"), id: createHash("sha256").update(spki).digest("hex").slice(0, 32) };
}
async function call(e, method, path, { body, headers, now = T0 } = {}) {
  const req = new Request("https://bot.example" + path, { method, headers: { "content-type": "application/json", ...headers }, body: body === undefined ? undefined : JSON.stringify(body) });
  const res = await vipRoute(req, e, new URL(req.url), now);
  return { status: res.status, data: JSON.parse(await res.text()) };
}
async function register(e, now = T0) {
  const device = newDevice();
  const c = (await call(e, "GET", "/vip/challenge", { now })).data;
  let solution = "0";
  for (let i = 0; ; i++) {
    const h = await powHash(c.challenge, device.id, String(i));
    let zero = 0;
    for (const b of h) { if (b === 0) { zero += 8; continue; } zero += Math.clz32(b) - 24; break; }
    if (zero >= c.bits) { solution = String(i); break; }
  }
  const r = await call(e, "POST", "/vip/register", { body: { public_key: device.spki, challenge: c.challenge, solution }, now });
  return { ...r, device };
}
let nonceN = 0;
function signed(device, path, now = T0) {
  const nonce = `nonce-${String(++nonceN).padStart(12, "0")}`;
  const sig = nodeSign("sha256", Buffer.from(vipSigningString("POST", path, now, nonce)), { key: device.pair.privateKey, dsaEncoding: "der" });
  return { "X-Vip-Device": device.id, "X-Vip-Timestamp": String(now), "X-Vip-Nonce": nonce, "X-Vip-Signature": sig.toString("base64") };
}

// Store flag + paid-mode trial registration.
{
  const e = env();
  const store = vipStore(e);
  assert.equal(store.sales, true); assert.equal(store.mode, "paid"); assert.equal(store.buy_available, true);
  assert.equal(vipStore({ ...e, VIP_SALES: "off" }).buy_available, false);
  const soon = vipStore({ ...e, PAY_CARD_COMING_SOON: "on" });
  assert.equal(soon.methods.card, false); assert.equal(soon.methods.card_coming_soon, true);
  assert.equal(soon.card_coming_soon, true); assert.equal(soon.buy_available, true);
  const r = await register(e);
  assert.equal(r.status, 201);
  assert.equal(r.data.plan, "trial");
  assert.equal(r.data.plan_expires - T0, 30 * 86_400_000);
  // Redeem a vip_1m code: plan switches, 30 days from now (trial time does not stack).
  const code = await createActivationCode(e, "vip_1m", T0);
  const ok = await call(e, "POST", "/vip/redeem", { headers: signed(r.device, "/vip/redeem"), body: { code } });
  assert.equal(ok.status, 200); assert.equal(ok.data.plan, "vip_1m");
  assert.equal(ok.data.plan_expires - T0, 30 * 86_400_000);
  // Same code again: refused. Expired code: refused. Revoked code: refused.
  const again = await call(e, "POST", "/vip/redeem", { headers: signed(r.device, "/vip/redeem"), body: { code } });
  assert.equal(again.data.error, "code_used");
  const old = await createActivationCode(e, "vip_3m", T0 - 1000, T0 - 1);
  assert.equal((await redeemCode(e, { id: r.data.account_id, plan: "vip_1m", plan_expires_at: T0 }, old, T0)).error, "code_expired");
}

// Admin /gencode + /revoke account, and bot purchase with mocked USDT payment.
{
  const e = env();
  sent.length = 0;
  await handle(42, "/gencode vip_3m 2", e, T0);
  assert.ok(sent.at(-1).text.includes("MXV-"), "gencode delivers codes to admin");
  await handle(42, "/sales", e, T0);
  assert.ok(sent.at(-1).text.includes("VIP sales: ON"));

  const r = await register(e);
  await handle(42, `/revoke ${r.data.account_id}`, e, T0);
  const row = e.VIP_DB.raw.prepare("SELECT status FROM vip_accounts WHERE id = ?").get(r.data.account_id);
  assert.equal(row.status, "blocked");

  // Buyer flow through callbacks is exercised via handle /buy + direct order + /paid hash.
  sent.length = 0;
  const buyer = await register(e);
  await handle(777, `/buy ${buyer.data.account_id}`, e, T0);
  assert.ok(JSON.stringify(sent.at(-1)).includes("buy:plan:vip_1m"));
  // Coloured Telegram buttons: 1 month blue (primary), 3 months green (success).
  const planButtons = sent.at(-1).reply_markup.inline_keyboard.flat();
  assert.equal(planButtons.find((b) => b.callback_data === "buy:plan:vip_1m").style, "primary");
  assert.equal(planButtons.find((b) => b.callback_data === "buy:plan:vip_3m").style, "success");
  assert.ok(planButtons.filter((b) => b.callback_data.startsWith("buy:plan:")).every((b) => b.text.includes("Unlimited")));
  assert.ok(planButtons.some((b) => b.callback_data === "buy:giftstart:vip_1m"), "buy-for-a-friend button shown");
  // Simulate the method callback by inserting the order the callback would create is covered
  // end-to-end in the Worker; here verify crypto payment + one-code-per-tx through /paid.
  e.VIP_DB.raw.prepare("INSERT INTO vip_orders (id, chat_id, plan, method, amount, currency, status, created_at, account_id, amount_units) VALUES ('ord1', 777, 'vip_1m', 'usdt', 5, 'USDT', 'pending', ?, ?, '5000000')").run(Date.now(), buyer.data.account_id);
  await e.STORE.put("pending_pay:777", "ord1");
  const tx = "ab".repeat(32);
  // TronGrid mock returns `to` in a form the verifier must match; patch fetch to echo hex of address.
  const { createHash: ch } = await import("node:crypto");
  void ch;
  await handle(777, tx, e, Date.now());
  const order = e.VIP_DB.raw.prepare("SELECT status FROM vip_orders WHERE id = 'ord1'").get();
  assert.equal(order.status, "paid", "USDT payment verified and order paid: " + JSON.stringify(sent.slice(-2)));
  assert.ok(sent.some((m) => String(m.text || "").includes("MXV-")), "code delivered to buyer");
  // Same tx again: no second code.
  const codesBefore = e.VIP_DB.raw.prepare("SELECT COUNT(*) AS n FROM vip_codes").get().n;
  await handle(777, tx, e, Date.now());
  assert.equal(e.VIP_DB.raw.prepare("SELECT COUNT(*) AS n FROM vip_codes").get().n, codesBefore);
}
console.log("telegram bot VIP sales: all checks passed");

// --- 3-day trial: once per account, device and fingerprint; bound codes cannot move accounts.
{
  const e = env();
  const a = await register(e);
  const fp = "android-id-hash-0123456789abcdef";
  const claim = (device, fingerprint, now = T0) =>
    call(e, "POST", "/vip/trial", { headers: signed(device, "/vip/trial", now), body: { device_fingerprint: fingerprint }, now });
  const first = await claim(a.device, fp);
  assert.equal(first.status, 200);
  assert.equal(first.data.trial_days, 3);
  assert.equal(first.data.plan_expires - T0, 33 * 86_400_000, "3 trial days stack on the 30 free days");
  // Same account again, even with a different fingerprint: refused.
  assert.equal((await claim(a.device, "another-fingerprint-0123456789")).data.error, "trial_used");
  // New account + new device key on the same phone (same fingerprint): refused.
  const b = await register(e);
  assert.equal((await claim(b.device, fp)).data.error, "trial_used");
  // A genuinely different device/fingerprint can claim.
  assert.equal((await claim(b.device, "different-phone-fingerprint-xyz")).status, 200);
  // Missing/short fingerprint and unsigned requests are refused; attempts are logged.
  const c = await register(e);
  assert.equal((await claim(c.device, "short")).data.error, "bad_fingerprint");
  assert.equal((await call(e, "POST", "/vip/trial", { body: { device_fingerprint: fp } })).data.error, "unsigned");
  const attempts = e.VIP_DB.raw.prepare("SELECT result FROM vip_trial_attempts ORDER BY id").all().map((r) => r.result);
  assert.deepEqual(attempts, ["granted", "trial_used", "trial_used", "granted", "bad_fingerprint"]);
  assert.equal(e.VIP_DB.raw.prepare("SELECT COUNT(*) AS n FROM vip_trial_claims").get().n, 2);
  const dump = JSON.stringify(e.VIP_DB.raw.prepare("SELECT * FROM vip_trial_claims").all());
  assert.ok(!dump.includes(fp), "raw fingerprint is never stored");

  // A purchase code bound to account A cannot be redeemed by account B, and works once on A.
  const bound = await createActivationCode(e, "vip_1m", T0, null, a.data.account_id);
  const steal = await call(e, "POST", "/vip/redeem", { headers: signed(b.device, "/vip/redeem"), body: { code: bound } });
  assert.equal(steal.data.error, "code_bound_other");
  const own = await call(e, "POST", "/vip/redeem", { headers: signed(a.device, "/vip/redeem"), body: { code: bound } });
  assert.equal(own.status, 200);
  assert.equal((await call(e, "POST", "/vip/redeem", { headers: signed(a.device, "/vip/redeem"), body: { code: bound } })).data.error, "code_used");
  assert.equal(e.VIP_DB.raw.prepare("SELECT bound_account_id FROM vip_codes WHERE bound_account_id IS NOT NULL").get().bound_account_id, a.data.account_id);
}
console.log("telegram bot VIP trial3 antifraud: all checks passed");

// --- Admin menu button: one tap mints the admin's own single-use 1-month code, nobody else's.
{
  const e = env();
  const codeCount = () => e.VIP_DB.raw.prepare("SELECT COUNT(*) AS n FROM vip_codes").get().n;
  const tap = (fromId, chatId) => onButton(
    { id: "cb-test", data: "admin:code1m", from: { id: fromId }, message: { chat: { id: chatId }, message_id: 1 } }, e);

  // The button is visible in the admin menu.
  sent.length = 0;
  await handle(42, "/admin", e, T0);
  const menuButtons = sent.at(-1).reply_markup.inline_keyboard.flat();
  const codeButton = menuButtons.find((b) => b.callback_data === "admin:code1m");
  assert.ok(codeButton, "admin menu shows the 1-month code button");
  assert.ok(codeButton.text.includes("1-month VIP code"));

  // A normal user tapping it creates nothing and receives no code.
  sent.length = 0;
  await tap(777, 777);
  assert.equal(codeCount(), 0, "non-admin tap creates no code");
  assert.ok(!sent.some((m) => String(m.text || "").includes("MXV-")), "non-admin receives no code");

  // Even the admin tapping it inside a group chat creates nothing (no code leaks to a group).
  sent.length = 0;
  await tap(42, -1001234567890);
  assert.equal(codeCount(), 0, "group tap creates no code");
  assert.ok(!sent.some((m) => String(m.text || "").includes("MXV-")), "no code sent to a group");

  // The admin tapping it in their private chat gets exactly one unused vip_1m code.
  sent.length = 0;
  await tap(42, 42);
  assert.equal(codeCount(), 1, "admin tap creates exactly one code");
  const row = e.VIP_DB.raw.prepare("SELECT plan, status, bound_account_id FROM vip_codes").get();
  assert.equal(row.plan, "vip_1m");
  assert.equal(row.status, "unused");
  assert.equal(row.bound_account_id, null);
  const delivered = sent.filter((m) => m.chat_id === 42 && String(m.text || "").includes("MXV-"));
  assert.equal(delivered.length, 1, "code is delivered only to the admin chat");
  const code = delivered[0].text.match(/MXV-[0-9A-Z-]+/)[0];

  // That code works once, for 30 days, and never again.
  const r = await register(e);
  const ok = await call(e, "POST", "/vip/redeem", { headers: signed(r.device, "/vip/redeem"), body: { code } });
  assert.equal(ok.status, 200);
  assert.equal(ok.data.plan, "vip_1m");
  assert.equal(ok.data.plan_expires - T0, 30 * 86_400_000);
  const again = await call(e, "POST", "/vip/redeem", { headers: signed(r.device, "/vip/redeem"), body: { code } });
  assert.equal(again.data.error, "code_used", "admin button code is single-use");
}
console.log("telegram bot admin 1-month code button: all checks passed");

// --- In-app purchase: signed order, on-chain claim, plan applied to the same account.
{
  const e = env({ VIP_PRICE_1M_USD: "2", VIP_PRICE_3M_USD: "5", PAY_CARD_COMING_SOON: "on" });
  const buyer = await register(e);
  const create = (body) => call(e, "POST", "/vip/orders", { headers: signed(buyer.device, "/vip/orders"), body });
  const order = await create({ plan: "vip_1m", method: "usdt" });
  assert.equal(order.status, 201);
  assert.ok(order.data.amount > 2 && order.data.amount < 2.001, "unique exact amount, not the round price");
  assert.ok(order.data.amount_text.startsWith("2.000"));
  mockValueUnits = String(Math.round(order.data.amount * 1e6));
  assert.equal(order.data.currency, "USDT");
  assert.equal(order.data.unlimited, true);
  assert.ok(order.data.address);
  // The same pending order is reused, card-to-card is coming soon, unsigned is refused.
  assert.equal((await create({ plan: "vip_1m", method: "usdt" })).data.order_id, order.data.order_id);
  assert.equal((await create({ plan: "vip_1m", method: "card" })).data.error, "card_coming_soon");
  assert.equal((await call(e, "POST", "/vip/orders", { body: { plan: "vip_1m", method: "usdt" } })).data.error, "unsigned");
  // Claim with the mocked TRC20 payment: plan applies at once, no code is issued.
  const tx = "cd".repeat(32);
  const claimPath = `/vip/orders/${order.data.order_id}/claim`;
  const paid = await call(e, "POST", claimPath, { headers: signed(buyer.device, claimPath), body: { tx_hash: tx } });
  assert.equal(paid.status, 200, JSON.stringify(paid.data));
  assert.equal(paid.data.paid, true);
  assert.equal(paid.data.plan, "vip_1m");
  assert.equal(paid.data.plan_expires - T0, 30 * 86_400_000);
  assert.equal(e.VIP_DB.raw.prepare("SELECT COUNT(*) AS n FROM vip_codes").get().n, 0);
  // Re-claiming the paid order is a no-op; the same tx cannot pay for a second order.
  const again = await call(e, "POST", claimPath, { headers: signed(buyer.device, claimPath), body: { tx_hash: tx } });
  assert.equal(again.status, 200);
  assert.equal(again.data.plan_expires, paid.data.plan_expires);
  const second = await create({ plan: "vip_3m", method: "usdt" });
  const secondPath = `/vip/orders/${second.data.order_id}/claim`;
  const reuse = await call(e, "POST", secondPath, { headers: signed(buyer.device, secondPath), body: { tx_hash: tx } });
  assert.equal(reuse.data.error, "tx_used");
}
console.log("telegram bot VIP in-app purchase: all checks passed");

// --- Gift purchase: buy VIP for a friend (bound recipient or one-time shareable code).
{
  const e = env({ VIP_PRICE_1M_USD: "2", VIP_PRICE_3M_USD: "5", PAY_CARD_COMING_SOON: "on" });
  const buyer = await register(e);
  const friend = await register(e);
  const other = await register(e);
  const create = (body) => call(e, "POST", "/vip/orders", { headers: signed(buyer.device, "/vip/orders"), body });
  // Bound gift: only the named friend can redeem; buyer plan is untouched.
  const g1 = await create({ plan: "vip_1m", method: "usdt", gift: true, recipient_account_id: friend.data.account_id });
  assert.equal(g1.status, 201, JSON.stringify(g1.data));
  assert.equal(g1.data.gift, true);
  assert.equal(g1.data.recipient_account_id, friend.data.account_id);
  assert.ok(g1.data.amount_text.startsWith("2.000"), "gift uses exact unique amount");
  mockValueUnits = String(Math.round(g1.data.amount * 1e6));
  const claim1 = `/vip/orders/${g1.data.order_id}/claim`;
  const tx1 = "ab".repeat(32);
  const paid1 = await call(e, "POST", claim1, { headers: signed(buyer.device, claim1), body: { tx_hash: tx1 } });
  assert.equal(paid1.status, 200, JSON.stringify(paid1.data));
  assert.ok(paid1.data.gift_code?.startsWith("MXV-"), "gift code delivered to buyer once");
  assert.equal(paid1.data.plan, "trial", "buyer does not get the gift plan");
  const wrong = await call(e, "POST", "/vip/redeem", { headers: signed(other.device, "/vip/redeem"), body: { code: paid1.data.gift_code } });
  assert.equal(wrong.data.error, "code_bound_other", "bound gift fails on wrong account");
  const right = await call(e, "POST", "/vip/redeem", { headers: signed(friend.device, "/vip/redeem"), body: { code: paid1.data.gift_code } });
  assert.equal(right.status, 200); assert.equal(right.data.plan, "vip_1m");
  const again = await call(e, "POST", "/vip/redeem", { headers: signed(friend.device, "/vip/redeem"), body: { code: paid1.data.gift_code } });
  assert.equal(again.data.error, "code_used", "gift code is one-time");
  // Unbound gift: first redeemer wins, second fails; same tx cannot pay again.
  const g2 = await create({ plan: "vip_3m", method: "usdt", gift: true });
  assert.equal(g2.status, 201);
  mockValueUnits = String(Math.round(g2.data.amount * 1e6));
  const claim2 = `/vip/orders/${g2.data.order_id}/claim`;
  const reuseTx = await call(e, "POST", claim2, { headers: signed(buyer.device, claim2), body: { tx_hash: tx1 } });
  assert.equal(reuseTx.data.error, "tx_used", "gift tx cannot be reused");
  const paid2 = await call(e, "POST", claim2, { headers: signed(buyer.device, claim2), body: { tx_hash: "ef".repeat(32) } });
  assert.equal(paid2.status, 200, JSON.stringify(paid2.data));
  const first = await call(e, "POST", "/vip/redeem", { headers: signed(other.device, "/vip/redeem"), body: { code: paid2.data.gift_code } });
  assert.equal(first.status, 200); assert.equal(first.data.plan, "vip_3m");
  const second = await call(e, "POST", "/vip/redeem", { headers: signed(friend.device, "/vip/redeem"), body: { code: paid2.data.gift_code } });
  assert.equal(second.data.error, "code_used");
  // Expired gift code fails (30-day expiry enforced by redeem).
  const expired = await createActivationCode(e, "vip_1m", T0 - 31 * 86_400_000, T0 - 86_400_000, null);
  assert.equal((await redeemCode(e, { id: buyer.data.account_id, plan: "trial", plan_expires_at: T0 }, expired, T0)).error, "code_expired");
  // Bot gift flow: /giftcode -> plan -> method -> pay -> gift code to buyer chat only.
  sent.length = 0;
  await handle(99, "/giftcode", e, T0);
  assert.ok(JSON.stringify(sent.at(-1)).includes("Gift VIP"), "bot shows gift plans");
  await onButton({ id: "q1", data: "buy:plan:vip_1m", from: { id: 99 }, message: { chat: { id: 99 } } }, e, T0);
  await onButton({ id: "q2", data: "buy:method:vip_1m:usdt", from: { id: 99 }, message: { chat: { id: 99 } } }, e, T0);
  const botOrder = e.VIP_DB.raw.prepare("SELECT * FROM vip_orders WHERE chat_id = 99 AND gift = 1 AND status = 'pending'").get();
  assert.ok(botOrder, "bot gift order created");
  mockValueUnits = String(Math.round(botOrder.amount * 1e6));
  await handle(99, "12".repeat(32), e, T0);
  const delivered = sent.filter((m) => m.chat_id === 99 && String(m.text || "").includes("MXV-"));
  assert.equal(delivered.length, 1, "bot gift code delivered to buyer only");
  assert.ok(delivered[0].text.includes("gift"), "bot gift wording");
}
console.log("telegram bot VIP gift purchase: all checks passed");
