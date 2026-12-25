// VIP accounts (phase 1). Run through test.mjs, or alone: node tools/telegram-bot/test-vip.mjs
// D1 is stood in for by Node's built-in SQLite with the real migration applied, so the SQL is exercised too.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { createHash, generateKeyPairSync, sign as nodeSign, verify as nodeVerify } from "node:crypto";
import worker, { vipRoute, vipSigningString, vipTokenHash, recoveryHash, normalizeRecovery, powHash, derToRaw, vipStatsText, cleanupVip, handle, VIP_MAX_SKEW_MS } from "./worker.js";

const MIGRATION = ["0001_vip_accounts.sql", "0002_vip_orders.sql", "0003_vip_trial3_antifraud.sql", "0004_vip_antiabuse.sql", "0005_vip_orders_hardening.sql", "0006_vip_gift.sql", "0007_vip_referral.sql"]
  .map((f) => readFileSync(new URL("./migrations/" + f, import.meta.url), "utf8")).join("\n");

/** The part of Cloudflare's D1 API the Worker uses: prepare/bind/first/all/run and batch. */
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
  return {
    raw: db,
    prepare: (sql) => statement(sql),
    batch: async (list) => {
      db.exec("BEGIN");
      try {
        const out = list.map((s) => db.prepare(s.sql).run(...s.args));
        db.exec("COMMIT");
        return out;
      } catch (e) { db.exec("ROLLBACK"); throw e; }
    },
  };
}

const VIP_LINKS = ["vless://u@203.0.113.7:443?security=reality#vip1", "trojan://p@203.0.113.8:443?security=tls#vip2"];
const signing = generateKeyPairSync("ec", { namedCurve: "prime256v1" });

function vipEnv(extra = {}) {
  return {
    WEBHOOK_SECRET: "s3cret", BOT_TOKEN: "T", ADMIN_ID: "777",
    OFFICIAL_SIGNING_KEY: signing.privateKey.export({ type: "pkcs8", format: "pem" }),
    VIP_CONFIGS: VIP_LINKS.join("\n"), VIP_POW_BITS: "8", VIP_DB: fakeD1(), ...extra,
  };
}

function newDevice() {
  const pair = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const spki = pair.publicKey.export({ type: "spki", format: "der" });
  return { pair, spki: spki.toString("base64"), id: createHash("sha256").update(spki).digest("hex").slice(0, 32) };
}

const BASE = "https://bot.example";
const T0 = 1_800_000_000_000;

async function call(env, method, path, { body, headers, now = T0 } = {}) {
  const req = new Request(BASE + path, { method, headers: { "content-type": "application/json", ...headers }, body: body === undefined ? undefined : JSON.stringify(body) });
  const res = await vipRoute(req, env, new URL(req.url), now);
  const text = await res.text();
  let data = null;
  try { data = JSON.parse(text); } catch (_) { data = text; }
  return { status: res.status, data, headers: res.headers };
}

async function solve(challenge, deviceId, bits) {
  for (let i = 0; ; i++) {
    const h = await powHash(challenge, deviceId, String(i));
    let zero = 0;
    for (const b of h) { if (b === 0) { zero += 8; continue; } zero += Math.clz32(b) - 24; break; }
    if (zero >= bits) return String(i);
  }
}

async function solved(env, device, now = T0) {
  const c = (await call(env, "GET", "/vip/challenge", { now })).data;
  return { challenge: c.challenge, solution: await solve(c.challenge, device.id, c.bits) };
}

async function register(env, device = newDevice(), now = T0) {
  const r = await call(env, "POST", "/vip/register", { body: { public_key: device.spki, ...(await solved(env, device, now)) }, now });
  return { ...r, device };
}

let nonceN = 0;
function signedHeaders(device, method, path, { now = T0, nonce = `nonce-${String(++nonceN).padStart(12, "0")}`, timestamp = now, encoding = "der", key = device.pair.privateKey } = {}) {
  const sig = nodeSign("sha256", Buffer.from(vipSigningString(method, path, timestamp, nonce)), { key, dsaEncoding: encoding });
  return { "X-Vip-Device": device.id, "X-Vip-Timestamp": String(timestamp), "X-Vip-Nonce": nonce, "X-Vip-Signature": sig.toString("base64") };
}

async function fetchSigned(env, device, token, opts = {}) {
  const path = `/vip/${token}.signed`;
  return call(env, "GET", path, { headers: signedHeaders(device, "GET", path, opts), now: opts.now ?? T0 });
}

// --- Without D1 the new routes answer 503 and the old /vip keeps working.
{
  const env = vipEnv({ VIP_DB: undefined });
  const r = await call(env, "POST", "/vip/register", { body: {} });
  assert.equal(r.status, 503);
  assert.equal(r.data.error, "vip_accounts_unavailable");
  const old = await worker.fetch(new Request(BASE + "/vip"), env);
  assert.equal(old.status, 200);
  assert.deepEqual(atob(await old.text()).split("\n"), VIP_LINKS);
  const viaFetch = await worker.fetch(new Request(BASE + "/vip/challenge"), env);
  assert.equal(viaFetch.status, 503);
}

// --- Old /vip and /vip.signed are unchanged with D1 bound too.
{
  const env = vipEnv();
  const old = await worker.fetch(new Request(BASE + "/vip"), env);
  assert.equal(old.headers.get("profile-title"), "MAXIMUS VIP");
  assert.deepEqual(atob(await old.text()).split("\n"), VIP_LINKS);
  const signed = JSON.parse(await (await worker.fetch(new Request(BASE + "/vip.signed"), env)).text());
  const m = JSON.parse(signed.manifest);
  assert.equal(m.id, "official-vip");
  assert.equal(m.account, undefined);
}

// --- Proof of work: required, bound to the key, single use, and the challenge cannot be forged.
{
  const env = vipEnv();
  const d = newDevice();
  const c = (await call(env, "GET", "/vip/challenge")).data;
  assert.equal(c.bits, 8);
  let r = await call(env, "POST", "/vip/register", { body: { public_key: d.spki, challenge: c.challenge, solution: "x" } });
  assert.equal(r.status, 400);
  assert.equal(r.data.error, "bad_solution");
  // A solution found for another key does not count for this one.
  const other = newDevice();
  const zeros = (h) => { let z = 0; for (const b of h) { if (b === 0) { z += 8; continue; } return z + Math.clz32(b) - 24; } return z; };
  let foreign = 0;
  while (zeros(await powHash(c.challenge, other.id, String(foreign))) < 8 || zeros(await powHash(c.challenge, d.id, String(foreign))) >= 8) foreign++;
  r = await call(env, "POST", "/vip/register", { body: { public_key: d.spki, challenge: c.challenge, solution: String(foreign) } });
  assert.equal(r.data.error, "bad_solution");
  const forged = c.challenge.replace(/\.8\./, ".1.");
  r = await call(env, "POST", "/vip/register", { body: { public_key: d.spki, challenge: forged, solution: "0" } });
  assert.equal(r.data.error, "bad_challenge");
  r = await call(env, "POST", "/vip/register", { body: { public_key: d.spki, challenge: c.challenge, solution: await solve(c.challenge, d.id, 8) }, now: T0 + 11 * 60_000 });
  assert.equal(r.data.error, "challenge_expired");
  const sol = await solve(c.challenge, d.id, 8);
  r = await call(env, "POST", "/vip/register", { body: { public_key: d.spki, challenge: c.challenge, solution: sol } });
  assert.equal(r.status, 201);
  const again = newDevice();
  r = await call(env, "POST", "/vip/register", { body: { public_key: again.spki, challenge: c.challenge, solution: await solve(c.challenge, again.id, 8) } });
  assert.equal(r.status, 409);
  assert.equal(r.data.error, "challenge_used");
  // A key that is not P-256 SPKI is refused.
  r = await call(env, "POST", "/vip/register", { body: { public_key: "AAAA", challenge: c.challenge, solution: "0" } });
  assert.equal(r.data.error, "bad_public_key");
}

// --- Register: account, raw token and recovery code returned once; only hashes stored; plan launch_free.
{
  const env = vipEnv();
  const { status, data, device } = await register(env);
  assert.equal(status, 201);
  assert.match(data.account_id, /^[0-9a-f]{32}$/);
  assert.equal(data.device_id, device.id);
  assert.equal(data.plan, "launch_free");
  assert.equal(data.mode, "free");
  assert.equal(data.devices, 1);
  assert.equal(data.device_limit, 3);
  assert.equal(data.plan_expires, T0 + 30 * 86_400_000);
  assert.match(data.token, /^[A-Za-z0-9_-]{43}$/);
  assert.match(data.recovery_code, /^MXR(-[0-9A-HJKMNP-TV-Z]{5}){4}$/);
  const db = env.VIP_DB.raw;
  const tokens = db.prepare("SELECT * FROM vip_tokens").all();
  assert.equal(tokens.length, 1);
  assert.equal(tokens[0].hash, createHash("sha256").update(data.token).digest("hex"));
  assert.equal(tokens[0].hash, await vipTokenHash(data.token));
  const dump = JSON.stringify(db.prepare("SELECT * FROM vip_accounts").all()) + JSON.stringify(tokens);
  assert.ok(!dump.includes(data.token), "the raw token is never stored");
  assert.ok(!dump.includes(normalizeRecovery(data.recovery_code)), "the raw recovery code is never stored");
  assert.equal(db.prepare("SELECT recovery_hash FROM vip_accounts").get().recovery_hash, await recoveryHash(data.recovery_code));
  assert.equal(await recoveryHash(data.recovery_code.toLowerCase().replace(/-/g, " ")), await recoveryHash(data.recovery_code));
  // The same key cannot register twice.
  const twice = await register(env, device);
  assert.equal(twice.status, 409);
  assert.equal(twice.data.error, "device_registered");
  // Daily stats: one row, upserted.
  await register(env);
  assert.deepEqual({ ...db.prepare("SELECT day, registrations FROM vip_stats_daily").all()[0] }, { day: new Date(T0).toISOString().slice(0, 10), registrations: 2 });
  assert.equal(db.prepare("SELECT COUNT(*) AS n FROM vip_stats_daily").get().n, 1);
}

// --- Registration ceiling per hour (per server, never per IP).
{
  const env = vipEnv({ VIP_REGISTER_PER_HOUR: "1" });
  assert.equal((await register(env)).status, 201);
  const second = await register(env);
  assert.equal(second.status, 429);
  assert.equal(second.data.error, "busy");
  assert.equal((await register(env, newDevice(), T0 + 3_600_000)).status, 201);
}

// --- The personal signed manifest: device signature, token binding, account fields, verifiable signature.
{
  const env = vipEnv();
  const { data: acct, device } = await register(env);
  const ok = await fetchSigned(env, device, acct.token);
  assert.equal(ok.status, 200);
  assert.equal(ok.headers.get("cache-control"), "private, no-store");
  const m = JSON.parse(ok.data.manifest);
  assert.equal(m.id, `official-vip:${acct.account_id}`);
  assert.equal(m.account.id, acct.account_id);
  assert.equal(m.account.token_sha256, await vipTokenHash(acct.token));
  assert.equal(m.account.device, device.id);
  assert.equal(m.account.plan, "launch_free");
  assert.equal(m.account.mode, "free");
  assert.equal(m.account.devices, 1);
  assert.equal(m.account.device_limit, 3);
  assert.equal(m.account.plan_expires, T0 + 30 * 86_400_000);
  assert.equal(m.sha256, createHash("sha256").update(ok.data.payload).digest("hex"));
  assert.deepEqual(atob(ok.data.payload).split("\n"), VIP_LINKS);
  assert.ok(nodeVerify("sha256", Buffer.from(ok.data.manifest), { key: signing.publicKey, dsaEncoding: "der" }, Buffer.from(ok.data.signature, "base64")));
  // Another account's id in the manifest would break the signature.
  assert.ok(!nodeVerify("sha256", Buffer.from(ok.data.manifest.replaceAll(acct.account_id, "0".repeat(32))), { key: signing.publicKey, dsaEncoding: "der" }, Buffer.from(ok.data.signature, "base64")));
  // Raw r||s signatures (WebCrypto style) are accepted too.
  assert.equal((await fetchSigned(env, device, acct.token, { encoding: "ieee-p1363" })).status, 200);

  // Unsigned, wrong key, wrong path, unknown token, another device's token.
  const path = `/vip/${acct.token}.signed`;
  assert.equal((await call(env, "GET", path)).data.error, "unsigned");
  const stranger = newDevice();
  assert.equal((await fetchSigned(env, device, acct.token, { key: stranger.pair.privateKey })).data.error, "bad_signature");
  const h = signedHeaders(device, "GET", "/vip/devices");
  assert.equal((await call(env, "GET", path, { headers: h })).data.error, "bad_signature");
  assert.equal((await fetchSigned(env, device, "A".repeat(43))).data.error, "bad_token");
  const { data: other, device: otherDevice } = await register(env);
  assert.equal((await fetchSigned(env, otherDevice, acct.token)).data.error, "bad_token");
  assert.equal((await fetchSigned(env, device, other.token)).data.error, "bad_token");
  assert.equal((await fetchSigned(env, stranger, acct.token)).data.error, "unknown_device");

  // Stale timestamps (more than 5 minutes either way) are refused.
  assert.equal((await fetchSigned(env, device, acct.token, { timestamp: T0 - VIP_MAX_SKEW_MS - 1 })).data.error, "stale_timestamp");
  assert.equal((await fetchSigned(env, device, acct.token, { timestamp: T0 + VIP_MAX_SKEW_MS + 1 })).data.error, "stale_timestamp");
  assert.equal((await fetchSigned(env, device, acct.token, { timestamp: T0 - VIP_MAX_SKEW_MS + 1000 })).status, 200);

  // A replayed request (same nonce) is refused.
  const replay = signedHeaders(device, "GET", path);
  assert.equal((await call(env, "GET", path, { headers: replay })).status, 200);
  const again = await call(env, "GET", path, { headers: replay });
  assert.equal(again.status, 401);
  assert.equal(again.data.error, "replayed");

  // Expired nonces are cleaned up.
  const db = env.VIP_DB.raw;
  assert.ok(db.prepare("SELECT COUNT(*) AS n FROM vip_nonces").get().n > 0);
  await cleanupVip(env, T0 + 3_600_000);
  assert.equal(db.prepare("SELECT COUNT(*) AS n FROM vip_nonces").get().n, 0);

  // Daily active: counted once per device per day, one stats row.
  const day = new Date(T0).toISOString().slice(0, 10);
  assert.equal(db.prepare("SELECT active FROM vip_stats_daily WHERE day = ?").get(day).active, 1);
  await fetchSigned(env, otherDevice, other.token);
  await fetchSigned(env, otherDevice, other.token);
  assert.equal(db.prepare("SELECT active FROM vip_stats_daily WHERE day = ?").get(day).active, 2);

  // /vipstats: admin only.
  const sent = [];
  const tgEnv = { ...env, fetchImpl: async (url, init) => { sent.push(JSON.parse(init.body)); return new Response(JSON.stringify({ ok: true })); } };
  await handle(777, "/vipstats", tgEnv);
  assert.match(sent.at(-1).text, /Accounts: 2\nDevices: 2\n/);
  assert.match(await vipStatsText(env, T0), /Accounts: 2\nDevices: 2\nToday \(.*\): 2 active, 2 new, 0 recovered/);
  await handle(5, "/vipstats", tgEnv);
  assert.doesNotMatch(sent.at(-1).text, /Accounts:/);
  assert.match(await vipStatsText({}), /not set up/);
}

// --- Per-device rate limit (not per IP).
{
  const env = vipEnv({ VIP_REQUESTS_PER_10MIN: "3" });
  const { data: acct, device } = await register(env);
  const { data: acct2, device: d2 } = await register(env);
  for (let i = 0; i < 3; i++) assert.equal((await fetchSigned(env, device, acct.token)).status, 200);
  assert.equal((await fetchSigned(env, device, acct.token)).data.error, "rate_limited");
  assert.equal((await fetchSigned(env, d2, acct2.token)).status, 200, "another device on the same network is not affected");
  assert.equal((await fetchSigned(env, device, acct.token, { now: T0 + 11 * 60_000 })).status, 200);
}

// --- VIP_MODE: free ignores expiry; paid refuses an expired plan.
{
  const env = vipEnv();
  const { data: acct, device } = await register(env);
  const later = T0 + 40 * 86_400_000;
  assert.equal((await fetchSigned(env, device, acct.token, { now: later })).status, 200);
  const paid = { ...env, VIP_MODE: "paid", CONFIGS: "vless://free-cred@198.51.100.20:443?security=tls#free-one" };
  const r = await fetchSigned(paid, device, acct.token, { now: later });
  assert.equal(r.status, 200, "expired VIP falls back to free configs automatically");
  const expiredPayload = Buffer.from(r.data.payload, "base64").toString();
  assert.ok(expiredPayload.includes("#free-one") && !expiredPayload.includes("vip"), expiredPayload);
  assert.equal(JSON.parse(r.data.manifest).account.tier, "free");
  const fresh = await fetchSigned(paid, device, acct.token);
  assert.equal(fresh.status, 200);
  assert.equal(JSON.parse(fresh.data.manifest).account.mode, "paid");
  assert.equal(JSON.parse((await fetchSigned({ ...env, VIP_MODE: "nonsense" }, device, acct.token)).data.manifest).account.mode, "free");
  // A blocked account gets nothing.
  env.VIP_DB.raw.prepare("UPDATE vip_accounts SET status = 'blocked'").run();
  assert.equal((await fetchSigned(env, device, acct.token)).data.error, "account_blocked");
}

// --- Recovery, the device cap, and removing a device.
{
  const env = vipEnv();
  const first = await register(env);
  const code = first.data.recovery_code;
  const recover = async (d, extra = {}, now = T0) =>
    call(env, "POST", "/vip/recover", { body: { recovery_code: code, public_key: d.spki, ...(await solved(env, d, now)), ...extra }, now });

  const wrongDevice = newDevice();
  const wrong = await call(env, "POST", "/vip/recover", { body: { recovery_code: "MXR-00000-00000-00000-00000", public_key: wrongDevice.spki, ...(await solved(env, wrongDevice)) } });
  assert.equal(wrong.status, 404);
  assert.equal(wrong.data.error, "unknown_recovery_code");

  const second = newDevice();
  const r2 = await recover(second);
  assert.equal(r2.status, 200);
  assert.equal(r2.data.account_id, first.data.account_id);
  assert.equal(r2.data.devices, 2);
  assert.equal(r2.data.recovery_code, undefined, "the recovery code is not sent again");
  const m2 = JSON.parse((await fetchSigned(env, second, r2.data.token)).data.manifest);
  assert.equal(m2.id, `official-vip:${first.data.account_id}`);
  assert.equal(m2.account.devices, 2);
  // Each device has its own token: the second device cannot use the first one's link.
  assert.equal((await fetchSigned(env, second, first.data.token)).data.error, "bad_token");

  const third = newDevice();
  assert.equal((await recover(third)).data.devices, 3);
  // The fourth device gets a clear error with the account's devices.
  const fourth = newDevice();
  const full = await recover(fourth);
  assert.equal(full.status, 409);
  assert.equal(full.data.error, "device_limit");
  assert.equal(full.data.device_limit, 3);
  assert.equal(full.data.devices.length, 3);
  assert.match(full.data.message, /3 of 3 devices/);

  // Listing and removing need a signature from one of the account's devices.
  const list = await call(env, "GET", "/vip/devices", { headers: signedHeaders(first.device, "GET", "/vip/devices") });
  assert.equal(list.data.devices.length, 3);
  assert.equal(list.data.devices.filter((d) => d.this_device).length, 1);
  const outsider = await register(env);
  const steal = await call(env, "DELETE", `/vip/devices/${third.id}`, { headers: signedHeaders(outsider.device, "DELETE", `/vip/devices/${third.id}`) });
  assert.equal(steal.status, 404);
  const removed = await call(env, "DELETE", `/vip/devices/${third.id}`, { headers: signedHeaders(first.device, "DELETE", `/vip/devices/${third.id}`) });
  assert.equal(removed.status, 200);
  assert.equal(removed.data.devices, 2);
  assert.equal((await fetchSigned(env, third, "A".repeat(43))).data.error, "unknown_device");
  // Now the fourth device fits.
  const r4 = await recover(fourth);
  assert.equal(r4.status, 200);
  assert.equal(r4.data.devices, 3);
  // A full account can also be recovered by naming the device to replace (a lost phone).
  const fifth = newDevice();
  const r5 = await recover(fifth, { replace_device_id: second.id });
  assert.equal(r5.status, 200);
  assert.equal(r5.data.devices, 3);
  assert.equal((await fetchSigned(env, second, r2.data.token)).data.error, "unknown_device");
  assert.equal((await fetchSigned(env, fifth, r5.data.token)).status, 200);
  // Recoveries per account per day are capped.
  for (let i = 0; i < 2; i++) await recover(newDevice(), { replace_device_id: fifth.id }).catch(() => {});
  const capped = await recover(newDevice());
  assert.equal(capped.status, 429);
}

// --- Activation codes (phase 2): a bad code is refused, unsigned requests stay refused.
{
  const env = vipEnv();
  const { device } = await register(env);
  const r = await call(env, "POST", "/vip/redeem", { headers: signedHeaders(device, "POST", "/vip/redeem"), body: { code: "ABC" } });
  assert.equal(r.status, 400);
  assert.equal(r.data.error, "bad_code");
  assert.equal((await call(env, "POST", "/vip/redeem", { body: { code: "ABC" } })).data.error, "unsigned");
}

// --- DER <-> raw conversion edge cases (leading zero bytes in r and s).
{
  const raw = new Uint8Array(64);
  raw[31] = 5; raw[32] = 0x80; raw[63] = 1;
  const der = Uint8Array.from([0x30, 0x26, 0x02, 0x01, 0x05, 0x02, 0x21, 0x00, ...raw.slice(32)]);
  assert.deepEqual(derToRaw(der), raw);
}

console.log("telegram bot VIP accounts: all checks passed");

// --- Regression: re-entering your own recovery code on the same phone adds no device.
{
  const env = vipEnv();
  const first = await register(env);
  const code = first.data.recovery_code;
  const recover = async (d, extra = {}) =>
    call(env, "POST", "/vip/recover", { body: { recovery_code: code, public_key: d.spki, ...(await solved(env, d)), ...extra } });
  // The app now sends its current device id; below the limit it must still replace, not add.
  const samePhone = newDevice();
  const again = await recover(samePhone, { replace_device_id: first.device.id });
  assert.equal(again.status, 200);
  assert.equal(again.data.devices, 1, "same-phone recovery keeps one device");
  assert.equal(env.VIP_DB.raw.prepare("SELECT COUNT(*) AS n FROM vip_devices WHERE account_id = ?").get(first.data.account_id).n, 1);
  // An extra device can be removed from this phone; this phone cannot remove itself.
  const extra = newDevice();
  assert.equal((await recover(extra)).data.devices, 2);
  const self = await call(env, "DELETE", `/vip/devices/${samePhone.id}`,
    { headers: signedHeaders(samePhone, "DELETE", `/vip/devices/${samePhone.id}`) });
  assert.equal(self.status, 409);
  assert.equal(self.data.error, "this_device");
  const removed = await call(env, "DELETE", `/vip/devices/${extra.id}`,
    { headers: signedHeaders(samePhone, "DELETE", `/vip/devices/${extra.id}`) });
  assert.equal(removed.status, 200);
  assert.equal(removed.data.devices, 1);
}
console.log("telegram bot VIP same-phone recovery: all checks passed");

// --- Referral: both +30 once per pair, repeat with another new friend, no self/reused.
{
  const env = vipEnv({ VIP_MODE: "paid", VIP_ATTESTATION: "prefer", VIP_REFERRAL_REQUIRE_ATTESTATION: "off" });
  const id = (n) => ({ android_id: createHash("sha256").update("phone" + n).digest("hex") });
  const reg = async (n, invite) => {
    const d = newDevice();
    const r = await call(env, "POST", "/vip/register", { body: { public_key: d.spki, install: id(n), invite_code: invite, ...(await solved(env, d)) } });
    return { ...r, device: d };
  };
  const a = await reg(1); assert.equal(a.status, 201);
  const ref = await call(env, "GET", "/vip/referral", { headers: signedHeaders(a.device, "GET", "/vip/referral") });
  assert.match(ref.data.invite_code, /^MXI-/);
  const expiry = (acct) => env.VIP_DB.raw.prepare("SELECT plan_expires_at AS e FROM vip_accounts WHERE id=?").get(acct).e;
  const a0 = expiry(a.data.account_id);
  const b = await reg(2, ref.data.invite_code);
  assert.equal(b.data.referral.status, "rewarded");
  assert.equal(expiry(a.data.account_id), a0 + 30 * 86_400_000, "referrer +30");
  assert.equal(expiry(b.data.account_id), T0 + 60 * 86_400_000, "referee free 30 + referral 30");
  // Same pair again via claim: no double.
  const again = await call(env, "POST", "/vip/referral/claim", { headers: signedHeaders(b.device, "POST", "/vip/referral/claim"), body: { invite_code: ref.data.invite_code, install: id(2) } });
  assert.equal(again.data.referral.status, "already_claimed");
  // Reused phone (phone 2 identity, new account) gets nothing.
  const reused = await reg(2, ref.data.invite_code);
  assert.equal(reused.data.referral.status, "not_new_phone");
  // Self: referrer phone identity claiming own code on new account is reused/self, no reward.
  const self = await reg(1, ref.data.invite_code);
  assert.ok(["not_new_phone", "self"].includes(self.data.referral.status));
  // Another genuinely new friend: both rewarded again.
  const a1 = expiry(a.data.account_id);
  const c = await reg(3, ref.data.invite_code);
  assert.equal(c.data.referral.status, "rewarded");
  assert.equal(expiry(a.data.account_id), a1 + 30 * 86_400_000, "referrer +30 again");
  assert.equal(expiry(c.data.account_id), T0 + 60 * 86_400_000);
  console.log("referral checks passed");
}

// --- Re-attestation: an existing account rotates to a fresh key in place (same account/devices),
// the old key and token stop working, and "require" mode refuses a missing attestation unchanged.
{
  const env = vipEnv({ VIP_MODE: "paid" });
  const first = await register(env);
  assert.equal(first.status, 201);
  const next = newDevice();
  const body = { public_key: next.spki, ...(await solved(env, next)) };
  const r = await call(env, "POST", "/vip/attest", {
    body, headers: signedHeaders(first.device, "POST", "/vip/attest"),
  });
  assert.equal(r.status, 200, JSON.stringify(r.data));
  assert.equal(r.data.account_id, first.data.account_id);
  assert.equal(r.data.device_id, next.id);
  assert.equal(r.data.devices, 1);
  assert.equal(r.data.attested, false);
  assert.equal(r.data.attestation_reason, "missing");
  // The new key + token fetch the personal manifest; the old key is dead.
  assert.equal((await fetchSigned(env, next, r.data.token)).status, 200);
  assert.equal((await fetchSigned(env, first.device, first.data.token)).status, 401);
  // Require mode: no attestation, no rotation, and the reason is explicit.
  const envReq = vipEnv({ VIP_MODE: "paid", VIP_ATTESTATION: "require" });
  const a = await register(envReq);
  const b = newDevice();
  const refused = await call(envReq, "POST", "/vip/attest", {
    body: { public_key: b.spki, ...(await solved(envReq, b)) },
    headers: signedHeaders(a.device, "POST", "/vip/attest"),
  });
  assert.equal(refused.status, 403);
  assert.equal(refused.data.error, "attestation_failed");
  assert.equal(refused.data.attestation_reason, "missing");
  assert.equal((await fetchSigned(envReq, a.device, a.data.token)).status, 200);
}

// --- Template-only VIP list without VIP_CRED_SECRET: an explicit reason, never a silent empty or short list.
{
  const tpl = "vless://{{uuid}}@vip.example.com:443?security=tls&sni=vip.example.com&type=tcp#VIP%20Template";
  const env = vipEnv({ VIP_CONFIGS: tpl });
  const a = await register(env);
  assert.equal(a.status, 201);
  const r = await fetchSigned(env, a.device, a.data.token);
  assert.equal(r.status, 503);
  assert.equal(r.data.error, "vip_credentials_unavailable");
  const withSecret = vipEnv({ VIP_CONFIGS: tpl, VIP_CRED_SECRET: "test-cred-secret" });
  const b = await register(withSecret);
  assert.equal((await fetchSigned(withSecret, b.device, b.data.token)).status, 200);
  console.log("VIP template credentials checks passed");
}
