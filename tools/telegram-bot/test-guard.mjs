// VIP anti-abuse (vip-guard.js + the routes that use it). Run through test.mjs, or alone:
//   node tools/telegram-bot/test-guard.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { createHash, createHmac, generateKeyPairSync, sign as nodeSign } from "node:crypto";
import worker, { vipRoute, vipSigningString, powHash, syncPanelsSweep, vipStatsText } from "./worker.js";
import {
  verifyAndroidAttestation, attestationChallengeFor, GOOGLE_ATTESTATION_ROOTS, resetRevocationCache, clientBucket,
  vipSigningStringV2, uniqueAmount, verifyTrc20, verifyBep20, verifyTon, tronToHex, tonRaw, accountCredentials,
  USDT_TRC20_CONTRACT, USDT_BEP20_CONTRACT, isTemplateLink, personalizeLinks,
} from "./vip-guard.js";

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
  return {
    raw: db,
    prepare: (sql) => statement(sql),
    // Like D1: a batch is one transaction; any failing statement rolls all of it back.
    batch: async (list) => {
      db.exec("BEGIN");
      try { const out = list.map((s) => db.prepare(s.sql).run(...s.args)); db.exec("COMMIT"); return out; }
      catch (e) { db.exec("ROLLBACK"); throw e; }
    },
  };
}

const signing = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const T0 = 1_800_000_000_000;
const DAY = 86_400_000;
const TEMPLATE = "vless://{{uuid}}@203.0.113.7:443?security=reality#vip-personal";
const SHARED = "trojan://p@203.0.113.8:443?security=tls#vip-shared";
const LEGACY = "vless://legacy@198.51.100.9:443?security=tls#legacy";

function env(extra = {}) {
  return {
    WEBHOOK_SECRET: "s3cret", BOT_TOKEN: "T", ADMIN_ID: "777",
    OFFICIAL_SIGNING_KEY: signing.privateKey.export({ type: "pkcs8", format: "pem" }),
    VIP_CONFIGS: [TEMPLATE, SHARED].join("\n"), VIP_LEGACY_CONFIGS: LEGACY, VIP_POW_BITS: "4",
    VIP_CRED_SECRET: "cred-secret", VIP_IDENTITY_SECRET: "id-secret", VIP_DB: fakeD1(),
    fetchImpl: async () => ({ ok: false, json: async () => ({}) }), // revocation list unreachable in tests
    ...extra,
  };
}

function newDevice() {
  const pair = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const spki = pair.publicKey.export({ type: "spki", format: "der" });
  return { pair, spkiDer: spki, spki: spki.toString("base64"), id: createHash("sha256").update(spki).digest("hex").slice(0, 32) };
}

async function call(e, method, path, { body, headers, now = T0, raw } = {}) {
  const req = new Request("https://bot.example" + path, {
    method, headers: { "content-type": "application/json", ...headers },
    body: raw !== undefined ? raw : body === undefined ? undefined : JSON.stringify(body),
  });
  const res = await vipRoute(req, e, new URL(req.url), now);
  const text = await res.text();
  let data;
  try { data = JSON.parse(text); } catch (_) { data = text; }
  return { status: res.status, data };
}

async function solve(challenge, deviceId, bits) {
  for (let i = 0; ; i++) {
    const h = await powHash(challenge, deviceId, String(i));
    let zero = 0;
    for (const b of h) { if (b === 0) { zero += 8; continue; } zero += Math.clz32(b) - 24; break; }
    if (zero >= bits) return String(i);
  }
}

const hash64 = (s) => createHash("sha256").update(s).digest("hex");

/** Registers a device; `phone` gives the install signals; `attest` adds a synthetic attestation chain. */
async function register(e, { phone, attest, device = newDevice(), now = T0, headers } = {}) {
  const c = (await call(e, "GET", "/vip/challenge", { now })).data;
  const body = { public_key: device.spki, challenge: c.challenge, solution: await solve(c.challenge, device.id, c.bits) };
  if (phone) body.install = { android_id: hash64("aid:" + phone), widevine: hash64("wv:" + phone) };
  if (attest) body.attestation = await attest(device, c.challenge);
  const r = await call(e, "POST", "/vip/register", { body, now, headers });
  return { ...r, device };
}

let nonceN = 0;
function signed(device, method, path, now = T0, body = null) {
  const nonce = `nonce-${String(++nonceN).padStart(12, "0")}`;
  const v2 = body !== null;
  const text = v2 ? vipSigningStringV2(method, path, now, nonce, hash64(body)) : vipSigningString(method, path, now, nonce);
  const sig = nodeSign("sha256", Buffer.from(text), { key: device.pair.privateKey, dsaEncoding: "der" });
  return { "X-Vip-Device": device.id, "X-Vip-Timestamp": String(now), "X-Vip-Nonce": nonce, "X-Vip-Signature": sig.toString("base64"), ...(v2 ? { "X-Vip-Sign": "2" } : {}) };
}

// ---------------------------------------------------------------- a tiny DER/X.509 writer for synthetic chains

const der = {
  len(n) { if (n < 128) return [n]; const b = []; while (n) { b.unshift(n & 255); n >>= 8; } return [0x80 | b.length, ...b]; },
  tlv(tag, body) { body = Buffer.from(body); return Buffer.from([...(Array.isArray(tag) ? tag : [tag]), ...der.len(body.length), ...body]); },
  seq: (...p) => der.tlv(0x30, Buffer.concat(p)),
  set: (...p) => der.tlv(0x31, Buffer.concat(p)),
  int(n) { let h = BigInt(n).toString(16); if (h.length % 2) h = "0" + h; let b = Buffer.from(h, "hex"); if (b[0] & 0x80) b = Buffer.concat([Buffer.from([0]), b]); return der.tlv(0x02, b); },
  enumv: (n) => der.tlv(0x0a, [n]),
  bool: (v) => der.tlv(0x01, [v ? 0xff : 0]),
  octet: (b) => der.tlv(0x04, b),
  utf8: (s) => der.tlv(0x0c, Buffer.from(s)),
  bits: (b) => der.tlv(0x03, Buffer.concat([Buffer.from([0]), b])),
  oid(s) {
    const p = s.split(".").map(Number); const out = [40 * p[0] + p[1]];
    for (const v of p.slice(2)) { const t = []; let x = v; do { t.unshift(x & 127); x >>= 7; } while (x); for (let i = 0; i < t.length - 1; i++) t[i] |= 128; out.push(...t); }
    return der.tlv(0x06, out);
  },
  utc: (s) => der.tlv(0x17, Buffer.from(s)),
  ctx(n, body) { // explicit, constructed, any tag number
    if (n < 31) return der.tlv(0xa0 | n, body);
    const t = []; let x = n; do { t.unshift(x & 127); x >>= 7; } while (x); for (let i = 0; i < t.length - 1; i++) t[i] |= 128;
    return der.tlv([0xbf, ...t], body);
  },
};
const ECDSA_SHA256 = der.seq(der.oid("1.2.840.10045.4.3.2"));
const name = (cn) => der.seq(der.set(der.seq(der.oid("2.5.4.3"), der.utf8(cn))));

function cert({ serial, issuer, subject, spki, signer, extensions = [] }) {
  const tbs = der.seq(
    der.ctx(0, der.int(2)), der.int(serial), ECDSA_SHA256, name(issuer),
    der.seq(der.utc("200101000000Z"), der.utc("491231000000Z")), name(subject), spki,
    ...(extensions.length ? [der.ctx(3, der.seq(...extensions.map(([oid, value]) => der.seq(der.oid(oid), der.octet(value)))))] : []),
  );
  const sig = nodeSign("sha256", tbs, { key: signer, dsaEncoding: "der" });
  return der.seq(tbs, ECDSA_SHA256, der.bits(sig));
}

function keyDescription({ challenge, level = 1, locked = true, boot = 0, pkg = "com.drfxai.maximusvpn", digest = "ab".repeat(32) }) {
  const appId = der.seq(der.set(der.seq(der.octet(Buffer.from(pkg)), der.int(1))), der.set(der.octet(Buffer.from(digest, "hex"))));
  return der.seq(
    der.int(4), der.enumv(level), der.int(4), der.enumv(level), der.octet(challenge), der.octet(Buffer.alloc(0)),
    der.seq(der.ctx(709, der.octet(appId))),
    der.seq(der.ctx(704, der.seq(der.octet(Buffer.alloc(32, 7)), der.bool(locked), der.enumv(boot), der.octet(Buffer.alloc(32, 9)))), der.ctx(706, der.int(202512))),
  );
}

const testRoot = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const testInter = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const rootSpki = testRoot.publicKey.export({ type: "spki", format: "der" });
const interSpki = testInter.publicKey.export({ type: "spki", format: "der" });
const TEST_ROOT_PIN = hash64(rootSpki);

/** A synthetic attestation chain (leaf, intermediate, root) for `device` and a PoW challenge. */
function attestWith(opts = {}) {
  return async (device, powChallenge) => {
    const challenge = opts.challenge || Buffer.from(await attestationChallengeFor(powChallenge));
    const leaf = cert({ serial: 3, issuer: "Test Intermediate", subject: "Android Keystore Key", spki: opts.spki || device.spkiDer, signer: testInter.privateKey,
      extensions: [["1.3.6.1.4.1.11129.2.1.17", keyDescription({ challenge, ...opts })]] });
    const inter = cert({ serial: 2, issuer: "Test Root", subject: "Test Intermediate", spki: interSpki, signer: testRoot.privateKey });
    const root = cert({ serial: 1, issuer: "Test Root", subject: "Test Root", spki: rootSpki, signer: testRoot.privateKey });
    return [leaf, inter, root].map((b) => b.toString("base64"));
  };
}

// ---------------------------------------------------------------- attestation parser on a real Google chain
{
  const sample = JSON.parse(readFileSync(new URL("./fixtures/attestation-google-sample-tee.json", import.meta.url), "utf8")).chain;
  const ok = await verifyAndroidAttestation(sample, { challenge: Buffer.from("abc"), requireLockedBoot: false });
  assert.equal(ok.ok, true, JSON.stringify(ok));
  assert.equal(ok.securityLevel, "tee");
  assert.equal(ok.rootPin, GOOGLE_ATTESTATION_ROOTS[0], "chains to Google's pinned RSA root");
  assert.equal((await verifyAndroidAttestation(sample, { challenge: Buffer.from("abc") })).reason, "unlocked_or_unverified_boot", "an unlocked bootloader is refused by default");
  assert.equal((await verifyAndroidAttestation(sample, { challenge: Buffer.from("abd"), requireLockedBoot: false })).reason, "challenge_mismatch");
  assert.equal((await verifyAndroidAttestation(sample, { challenge: Buffer.from("abc"), requireLockedBoot: false, packageName: "com.drfxai.maximusvpn" })).reason, "wrong_package");
  assert.equal((await verifyAndroidAttestation(sample, { challenge: Buffer.from("abc"), requireLockedBoot: false, spki: newDevice().spkiDer })).reason, "key_mismatch");
  // A revoked intermediate (by serial) refuses the chain.
  const { parseCertificate, fromB64 } = await import("./vip-guard.js");
  const serial = parseCertificate(fromB64(sample[1])).serialHex;
  assert.equal((await verifyAndroidAttestation(sample, { challenge: Buffer.from("abc"), requireLockedBoot: false, revoked: { [serial]: { status: "REVOKED" } } })).reason, "revoked");
  // A tampered leaf breaks the signature; a chain to any other root is untrusted.
  const bad = Buffer.from(sample[0], "base64"); bad[bad.length - 80] ^= 1;
  assert.equal((await verifyAndroidAttestation([bad.toString("base64"), ...sample.slice(1)], { requireLockedBoot: false })).reason, "chain_signature");
  const own = await attestWith()(newDevice(), "x");
  assert.equal((await verifyAndroidAttestation(own, { requireLockedBoot: false })).reason, "untrusted_root", "a self-made root is never trusted");
}
console.log("vip guard: attestation parser on a real Google chain passed");

// ---------------------------------------------------------------- free period: once per phone
{
  const e = env();
  const first = await register(e, { phone: "pixel-A" });
  assert.equal(first.status, 201, JSON.stringify(first.data));
  assert.equal(first.data.free_days, 30);
  assert.equal(first.data.free_lane, "signals");
  assert.equal(first.data.plan_expires - T0, 30 * DAY);
  // Reinstall / clear data: a new key and account on the same phone inherit the old period, 10 days later.
  const again = await register(e, { phone: "pixel-A", now: T0 + 10 * DAY });
  assert.equal(again.data.free_lane, "reused");
  assert.equal(again.data.plan_expires, first.data.plan_expires, "no fresh 30 days after a reinstall");
  // Factory reset changes ANDROID_ID but the Widevine id stays: still the same phone.
  const c = (await call(e, "GET", "/vip/challenge", { now: T0 + 40 * DAY })).data;
  const d = newDevice();
  const fr = await call(e, "POST", "/vip/register", { now: T0 + 40 * DAY, body: {
    public_key: d.spki, challenge: c.challenge, solution: await solve(c.challenge, d.id, c.bits),
    install: { android_id: hash64("aid:pixel-A-after-reset"), widevine: hash64("wv:pixel-A") } } });
  assert.equal(fr.data.free_lane, "reused");
  assert.ok(fr.data.plan_expires <= T0 + 40 * DAY, "the expired period comes back expired");
  // Nothing raw is stored.
  const dump = JSON.stringify(e.VIP_DB.raw.prepare("SELECT * FROM vip_identities").all());
  assert.ok(!dump.includes(hash64("aid:pixel-A")), "the app's hash is keyed again before it is stored");
  // Two parallel registrations from one new phone: exactly one gets the free period.
  const both = await Promise.all([register(e, { phone: "pixel-B" }), register(e, { phone: "pixel-B" })]);
  const fresh = both.filter((r) => r.data.free_lane === "signals").length;
  assert.equal(fresh, 1, "a race cannot double the free period: " + both.map((r) => r.data.free_lane));
}
console.log("vip guard: free period once per phone passed");

// ---------------------------------------------------------------- lanes: require mode, attestation, IP quotas
{
  const e = env({ VIP_ATTESTATION: "require", __attestRoots: [TEST_ROOT_PIN], VIP_APP_CERT_SHA256: "ab".repeat(32) });
  const none = await register(e, { phone: "p1" });
  assert.equal(none.data.free_lane, "none", "require: no attestation, no free days");
  assert.equal(none.data.free_days, 0);
  const ok = await register(e, { phone: "p2", attest: attestWith() });
  assert.equal(ok.data.free_lane, "attested", JSON.stringify(ok.data));
  assert.equal(ok.data.attested, true);
  assert.equal(ok.data.free_days, 30);
  // The same phone after attestation-less tries: it was released, so it can still get its period once.
  const p1 = await register(e, { phone: "p1", attest: attestWith() });
  assert.equal(p1.data.free_lane, "attested");
  assert.equal((await register(e, { phone: "p1", attest: attestWith() })).data.free_lane, "reused");
  // Unofficial app (other signing certificate), unlocked bootloader, wrong key, replayed challenge: refused.
  assert.equal((await register(e, { phone: "p3", attest: attestWith({ digest: "cd".repeat(32) }) })).data.free_lane, "none");
  assert.equal((await register(e, { phone: "p4", attest: attestWith({ locked: false, boot: 2 }) })).data.free_lane, "none");
  assert.equal((await register(e, { phone: "p5", attest: attestWith({ spki: newDevice().spkiDer }) })).data.free_lane, "none");
  assert.equal((await register(e, { phone: "p6", attest: attestWith({ challenge: Buffer.alloc(32, 1) }) })).data.free_lane, "none");
  assert.equal((await register(e, { phone: "p7", attest: attestWith({ level: 0 }) })).data.free_lane, "none", "a software keystore (emulator) is refused");
  const verdicts = e.VIP_DB.raw.prepare("SELECT verdict FROM vip_attestations").all().map((r) => r.verdict);
  for (const v of ["ok", "missing", "unofficial_app", "unlocked_or_unverified_boot", "key_mismatch", "challenge_mismatch", "software_keystore"]) {
    assert.ok(verdicts.includes(v), "verdict recorded: " + v);
  }

  // prefer: old apps without signals get at most VIP_FREE_UNIDENTIFIED_PER_IP_DAY per network a day.
  const p = env({ VIP_FREE_UNIDENTIFIED_PER_IP_DAY: "2" });
  const ip = { "CF-Connecting-IP": "5.6.7.8" };
  const lanes = [];
  for (let i = 0; i < 3; i++) lanes.push((await register(p, { headers: ip })).data.free_lane);
  assert.deepEqual(lanes, ["unidentified", "unidentified", "none"]);
  // ...and new accounts per network are capped per hour.
  const q = env({ VIP_REGISTER_PER_IP_HOUR: "2" });
  const codes = [];
  for (let i = 0; i < 3; i++) codes.push((await register(q, { headers: { "CF-Connecting-IP": "9.9.9." + i } })).status);
  assert.deepEqual(codes, [201, 201, 429], "same /24, third account this hour refused");
}
console.log("vip guard: lanes and attestation policy passed");

// ---------------------------------------------------------------- the 3-day trial: once per account AND per phone
{
  const e = env();
  const a = await register(e, { phone: "trial-phone" });
  const claim = (dev, now = T0, fp) => call(e, "POST", "/vip/trial", { headers: signed(dev, "POST", "/vip/trial", now), body: fp ? { device_fingerprint: fp } : {}, now });
  const ok = await claim(a.device);
  assert.equal(ok.status, 200, JSON.stringify(ok.data));
  assert.equal(ok.data.plan_expires - T0, 33 * DAY);
  const second = await claim(a.device);
  assert.equal(second.data.error, "trial_used", JSON.stringify(second));
  // A new account on the same phone (reinstall) cannot claim it again, whatever fingerprint it sends.
  const b = await register(e, { phone: "trial-phone" });
  assert.equal((await claim(b.device, T0, "a-brand-new-fingerprint-123")).data.error, "trial_used");
  // Parallel claims on a fresh phone: exactly one wins.
  const c = await register(e, { phone: "race-phone" });
  const d = c.device;
  const results = await Promise.all([claim(d), claim(d), claim(d)]);
  assert.equal(results.filter((r) => r.status === 200).length, 1, results.map((r) => r.status).join(","));
  const row = e.VIP_DB.raw.prepare("SELECT plan_expires_at FROM vip_accounts WHERE id = ?").get(c.data.account_id);
  assert.equal(row.plan_expires_at - T0, 33 * DAY, "3 days added once");
  // require mode: an account without a passing attestation cannot claim it.
  const r = env({ VIP_ATTESTATION: "require" });
  const x = await register(r, { phone: "x" });
  const res = await call(r, "POST", "/vip/trial", { headers: signed(x.device, "POST", "/vip/trial"), body: {} });
  assert.equal(res.data.error, "attestation_required");
}
console.log("vip guard: 3-day trial passed");

// ---------------------------------------------------------------- device-add budget (shared recovery codes)
{
  const e = env({ VIP_DEVICE_ADDS_PER_30D: "4" });
  const owner = await register(e, { phone: "owner" });
  const code = owner.data.recovery_code;
  const recover = async (now) => {
    const dev = newDevice();
    const c = (await call(e, "GET", "/vip/challenge", { now })).data;
    const devices = e.VIP_DB.raw.prepare("SELECT id FROM vip_devices WHERE account_id = ? AND id != ? ORDER BY created_at").all(owner.data.account_id, owner.device.id);
    const body = { recovery_code: code, public_key: dev.spki, challenge: c.challenge, solution: await solve(c.challenge, dev.id, c.bits) };
    if (devices.length >= 2) body.replace_device_id = devices[0].id; // kick someone out to make room
    return call(e, "POST", "/vip/recover", { body, now });
  };
  const statuses = [];
  for (let i = 0; i < 5; i++) statuses.push((await recover(T0 + i * 1000)).status);
  // 1 add at registration + 3 recoveries = 4; the 4th and 5th recovery are refused.
  assert.deepEqual(statuses, [200, 200, 200, 429, 429]);
  assert.equal((await recover(T0 + 31 * DAY)).status, 200, "the budget comes back after 30 days");
}
console.log("vip guard: device-add budget passed");

// ---------------------------------------------------------------- shared list and per-account links
{
  const free = env();
  const openList = await worker.fetch(new Request("https://bot.example/vip"), free);
  const openText = Buffer.from(await openList.text(), "base64").toString();
  assert.ok(openText.includes(SHARED) && !openText.includes("{{uuid}}"), "free mode: shared list as before, templates never shared");

  const paid = env({ VIP_MODE: "paid" });
  const legacy = Buffer.from(await (await worker.fetch(new Request("https://bot.example/vip"), paid)).text(), "base64").toString();
  assert.equal(legacy, LEGACY, "paid mode: the shared address serves only the legacy list");
  const signedLegacy = JSON.parse(await (await worker.fetch(new Request("https://bot.example/vip.signed"), paid)).text());
  assert.equal(Buffer.from(signedLegacy.payload, "base64").toString(), LEGACY);
  assert.equal((await worker.fetch(new Request("https://bot.example/vip"), env({ VIP_SHARED: "off" }))).status, 410);
  // The legacy view does not read the admin's paid KV list either.
  const kv = new Map([["vip_configs", "vless://paid-kv@203.0.113.50:443#paid"], ["vip_legacy_configs", "vless://legacy-kv@203.0.113.51:443#old"]]);
  const store = { get: async (k) => kv.get(k) ?? null };
  const viaKv = Buffer.from(await (await worker.fetch(new Request("https://bot.example/vip"), env({ VIP_MODE: "paid", STORE: store, VIP_LEGACY_CONFIGS: "" }))).text(), "base64").toString();
  assert.ok(viaKv.includes("legacy-kv") && !viaKv.includes("paid-kv"), viaKv);
  // No explicit legacy list: old apps get the FREE list only, VIP credential reuse filtered out.
  const freeOnly = Buffer.from(await (await worker.fetch(new Request("https://bot.example/vip"), env({ VIP_MODE: "paid", VIP_LEGACY_CONFIGS: "", CONFIGS: "vless://free@198.51.100.30:443#free\ntrojan://p@198.51.100.31:443#vip-cred-reuse" }))).text(), "base64").toString();
  assert.ok(freeOnly.includes("#free") && !freeOnly.includes("vip-cred-reuse") && !freeOnly.includes("203.0.113.8"), freeOnly);

  // Personal list: the template is filled with this account's own id; two accounts never share one.
  const e = env();
  const a = await register(e, { phone: "la" });
  const b = await register(e, { phone: "lb" });
  const manifest = async (r) => {
    const path = `/vip/${r.data.token}.signed`;
    const m = await call(e, "GET", path, { headers: signed(r.device, "GET", path) });
    return Buffer.from(m.data.payload, "base64").toString();
  };
  const pa = await manifest(a);
  const pb = await manifest(b);
  const ca = await accountCredentials(e, a.data.account_id);
  assert.ok(pa.includes(`vless://${ca.uuid}@`), pa);
  assert.ok(!pa.includes("{{"), "no placeholder left");
  assert.notEqual(pa.split("\n")[0], pb.split("\n")[0], "each account has its own credential");
  assert.match(ca.uuid, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  // Without VIP_CRED_SECRET a template link is dropped rather than sent with a placeholder.
  const n = env({ VIP_CRED_SECRET: "" });
  const nr = await register(n, { phone: "n" });
  const np = `/vip/${nr.data.token}.signed`;
  const nm = await call(n, "GET", np, { headers: signed(nr.device, "GET", np) });
  assert.equal(Buffer.from(nm.data.payload, "base64").toString(), SHARED);
}
// Placeholders in other spellings (percent-encoded, spaced, {{password}}) are filled too, and a link
// that would still carry one is never sent.
{
  assert.ok(isTemplateLink("vless://%7B%7Buuid%7D%7D@203.0.113.7:443?security=tls#x"));
  assert.ok(isTemplateLink("trojan://{{ pass }}@203.0.113.7:443#x"));
  assert.ok(isTemplateLink("hy2://{{password}}@203.0.113.7:36099#x"));
  assert.ok(!isTemplateLink("vless://11111111-1111-1111-1111-111111111111@203.0.113.7:443#x"));
  const e = { VIP_CRED_SECRET: "test-cred-secret" };
  const raw = ["vless://%7B%7Buuid%7D%7D@203.0.113.7:443?security=tls#a", "trojan://{{ pass }}@203.0.113.8:443#b", "hy2://{{password}}@203.0.113.9:36099#c"];
  const out = await personalizeLinks(e, raw, "0123456789abcdef0123456789abcdef");
  const c = await accountCredentials(e, "0123456789abcdef0123456789abcdef");
  assert.equal(out.length, 3);
  assert.ok(out[0].startsWith(`vless://${c.uuid}@`), out[0]);
  assert.ok(out.every((l) => !isTemplateLink(l) && !l.includes("{{")), out.join("\n"));
  assert.deepEqual(await personalizeLinks({}, raw, "0123456789abcdef0123456789abcdef"), []);
}
console.log("vip guard: shared list and per-account links passed");

// ---------------------------------------------------------------- 3X-UI sync
{
  const calls = [];
  const fetchImpl = async (url, opts = {}) => {
    calls.push({ url: String(url), body: opts.body });
    if (String(url).endsWith("/login")) return { ok: true, headers: new Headers({ "set-cookie": "3x-ui=abc; Path=/" }), json: async () => ({ success: true }) };
    if (String(url).includes("/updateClient/")) return { ok: true, headers: new Headers(), json: async () => ({ success: false, msg: "not found" }) };
    if (String(url).endsWith("/addClient")) return { ok: true, headers: new Headers(), json: async () => ({ success: true }) };
    return { ok: false, headers: new Headers(), json: async () => ({}) };
  };
  const panels = JSON.stringify([{ url: "https://panel.example:2053/p", username: "u", password: "pw", inbounds: [{ id: 3, protocol: "vless" }, { id: 4, protocol: "trojan" }] }]);
  const e = env({ VIP_MODE: "paid", VIP_XUI_PANELS: panels, fetchImpl });
  const a = await register(e, { phone: "panel" });
  calls.length = 0;
  const path = `/vip/${a.data.token}.signed`;
  assert.equal((await call(e, "GET", path, { headers: signed(a.device, "GET", path) })).status, 200);
  const adds = calls.filter((c) => c.url.endsWith("/addClient")).map((c) => JSON.parse(JSON.parse(c.body).settings).clients[0]);
  assert.equal(adds.length, 2);
  const cred = await accountCredentials(e, a.data.account_id);
  assert.equal(adds[0].id, cred.uuid);
  assert.equal(adds[1].password, cred.pass);
  assert.equal(adds[0].expiryTime, a.data.plan_expires, "the panel enforces the plan's end by itself");
  assert.equal(adds[0].limitIp, 3);
  // In step now: the next fetch does not touch the panel; a plan change does (cron sweep).
  calls.length = 0;
  await call(e, "GET", path, { headers: signed(a.device, "GET", path) });
  assert.equal(calls.length, 0);
  e.VIP_DB.raw.prepare("UPDATE vip_accounts SET status = 'blocked' WHERE id = ?").run(a.data.account_id);
  assert.equal(await syncPanelsSweep(e, T0), 1);
  const disabled = calls.filter((c) => c.url.endsWith("/addClient")).map((c) => JSON.parse(JSON.parse(c.body).settings).clients[0]);
  assert.equal(disabled[0].enable, false, "a blocked account's clients are switched off");
  assert.ok((await vipStatsText(e, T0)).includes("1 per-account, 1 shared"));
}
console.log("vip guard: 3X-UI sync passed");

// ---------------------------------------------------------------- v2 signatures cover the body
{
  const e = env();
  const a = await register(e, { phone: "sig" });
  const body = JSON.stringify({ device_fingerprint: "a-real-fingerprint-0001" });
  const h = signed(a.device, "POST", "/vip/trial", T0, body);
  const tampered = await call(e, "POST", "/vip/trial", { headers: h, raw: JSON.stringify({ device_fingerprint: "someone-elses-print-0002" }) });
  assert.equal(tampered.data.error, "bad_signature", "a v2 signature does not carry another body");
  assert.equal((await call(e, "POST", "/vip/trial", { headers: signed(a.device, "POST", "/vip/trial", T0, body), raw: body })).status, 200);
  const strict = env({ VIP_REQUIRE_SIGN_V2: "on" });
  const s = await register(strict, { phone: "strict" });
  assert.equal((await call(strict, "GET", "/vip/devices", { headers: signed(s.device, "GET", "/vip/devices") })).data.error, "unsigned");
  assert.equal((await call(strict, "GET", "/vip/devices", { headers: signed(s.device, "GET", "/vip/devices", T0, "") })).status, 200);
}
console.log("vip guard: v2 signatures passed");

// ---------------------------------------------------------------- client address buckets and mirrors
{
  const req = (headers) => new Request("https://x/", { headers });
  assert.equal(await clientBucket(req({ "CF-Connecting-IP": "5.6.7.8" }), {}), "v4:5.6.7");
  assert.equal(await clientBucket(req({ "CF-Connecting-IP": "2a01:4f8:c0c:1234::1" }), {}), "v6:2a01:4f8:c0c");
  // Through another Worker (a mirror) without a valid signature: unknown, so per-network limits do not lump
  // every mirror user together.
  assert.equal(await clientBucket(req({ "CF-Connecting-IP": "2a06:98c0:3600::103", "CF-Worker": "drfxai.top" }), {}), null);
  const sig = createHmac("sha256", "mirror-secret").update("5.6.7.9").digest("hex");
  assert.equal(await clientBucket(req({ "CF-Worker": "drfxai.top", "X-Mx-Client-Ip": "5.6.7.9", "X-Mx-Client-Sig": sig }), { MIRROR_SECRET: "mirror-secret" }), "v4:5.6.7");
  assert.equal(await clientBucket(req({ "CF-Worker": "drfxai.top", "X-Mx-Client-Ip": "5.6.7.9", "X-Mx-Client-Sig": "00" }), { MIRROR_SECRET: "mirror-secret" }), null);
}
console.log("vip guard: client buckets passed");

// ---------------------------------------------------------------- payments: one transfer, one order
{
  const a1 = uniqueAmount(2, "0a1b2c3d4e5f", 6);
  const a2 = uniqueAmount(2, "ffee00112233", 6);
  assert.notEqual(a1.units, a2.units, "two orders never ask for the same amount");
  assert.ok(Number(a1.text) > 2 && Number(a1.text) < 2.001, a1.text);
  assert.equal(uniqueAmount(2, "0a1b2c3d4e5f", 18).text, a1.text, "same visible amount on BEP20 (18 decimals)");
  assert.equal(uniqueAmount(2.8, "0a1b2c3d4e5f", 9).units, String(2_800_000_000n + BigInt(a1.salt) * 1000n));

  const PAY = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE";
  const payHex = tronToHex(PAY);
  const usdtHex = tronToHex(USDT_TRC20_CONTRACT);
  assert.equal(payHex.length, 42);
  const tronInfo = (over = {}) => ({
    id: "ab".repeat(32), blockTimeStamp: T0 + 60_000, contract_address: usdtHex, receipt: { result: "SUCCESS" },
    log: [{ address: usdtHex.slice(2), topics: ["ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef", "00".repeat(32), "000000000000000000000000" + payHex.slice(2)], data: BigInt(a1.units).toString(16).padStart(64, "0") }],
    ...over,
  });
  const tron = (info) => ({ fetchImpl: async () => ({ ok: true, json: async () => info }) });
  const q = { txHash: "ab".repeat(32), to: PAY, units: a1.units, notBefore: T0 };
  assert.equal((await verifyTrc20(tron(tronInfo()), q)).ok, true);
  assert.equal((await verifyTrc20(tron(tronInfo()), { ...q, units: a2.units })).reason, "no_matching_transfer", "someone else's transfer cannot pay this order");
  assert.equal((await verifyTrc20(tron(tronInfo({ blockTimeStamp: T0 - 1 })), q)).reason, "before_order", "an older transfer cannot be claimed");
  assert.equal((await verifyTrc20(tron(tronInfo({ receipt: { result: "REVERT" } })), q)).reason, "failed_tx");
  assert.equal((await verifyTrc20(tron(tronInfo({ contract_address: tronToHex("TXLAQ63Xg1NAzckPwKHvzw7CSEmLMEqcdj") })), q)).reason, "wrong_token", "a fake USDT token is refused");
  assert.equal((await verifyTrc20(tron({}), q)).reason, "not_confirmed");

  const to = "0x" + "12".repeat(20);
  const bsc = (over = {}) => ({ fetchImpl: async (_u, o) => {
    const m = JSON.parse(o.body).method;
    const result = {
      eth_getTransactionReceipt: { status: "0x1", blockNumber: "0x100", logs: [{ address: USDT_BEP20_CONTRACT, topics: ["0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef", "0x" + "00".repeat(32), "0x" + "00".repeat(12) + "12".repeat(20)], data: "0x" + BigInt(uniqueAmount(2, "0a1b2c3d4e5f", 18).units).toString(16) }] },
      eth_blockNumber: "0x120", eth_getBlockByNumber: { timestamp: "0x" + Math.floor((T0 + 60_000) / 1000).toString(16) }, ...over,
    }[m];
    return { ok: true, json: async () => ({ result }) };
  } });
  const bq = { txHash: "cd".repeat(32), to, units: uniqueAmount(2, "0a1b2c3d4e5f", 18).units, notBefore: T0 };
  assert.equal((await verifyBep20(bsc(), bq)).ok, true);
  assert.equal((await verifyBep20(bsc({ eth_blockNumber: "0x101" }), bq)).reason, "not_confirmed");
  assert.equal((await verifyBep20(bsc(), { ...bq, to: "0x" + "34".repeat(20) })).reason, "no_matching_transfer");

  const raw = "0:" + "a1".repeat(32);
  const friendly = Buffer.concat([Buffer.from([0x11, 0x00]), Buffer.from("a1".repeat(32), "hex"), Buffer.from([0, 0])]).toString("base64url");
  assert.equal(tonRaw(friendly), raw);
  const ton = (tx) => ({ fetchImpl: async () => ({ ok: true, json: async () => ({ transactions: [tx] }) }) });
  const tx = { account: raw.toUpperCase(), now: Math.floor((T0 + 60_000) / 1000), description: { aborted: false, compute_ph: { success: true } }, in_msg: { source: "0:" + "b2".repeat(32), value: uniqueAmount(2.8, "0a1b2c3d4e5f", 9).units } };
  const tq = { txHash: "x", to: friendly, units: uniqueAmount(2.8, "0a1b2c3d4e5f", 9).units, notBefore: T0 };
  assert.equal((await verifyTon(ton(tx), tq)).ok, true);
  assert.equal((await verifyTon(ton({ ...tx, in_msg: { ...tx.in_msg, value: "2800000000" } }), tq)).reason, "wrong_amount");
}
console.log("vip guard: payment checks passed");

// ---------------------------------------------------------------- the single-file build for the dashboard
{
  const { bundle } = await import("./bundle.mjs");
  const { writeFileSync, mkdtempSync } = await import("node:fs");
  const { join } = await import("node:path");
  const { tmpdir } = await import("node:os");
  const file = join(mkdtempSync(join(tmpdir(), "mx-bundle-")), "worker.single.mjs");
  writeFileSync(file, bundle());
  const single = await import(file);
  const e = env();
  const c = await (await single.vipRoute(new Request("https://b/vip/challenge"), e, new URL("https://b/vip/challenge"), T0)).json();
  const d = newDevice();
  const body = { public_key: d.spki, challenge: c.challenge, solution: await solve(c.challenge, d.id, c.bits), install: { android_id: hash64("x"), widevine: hash64("y") } };
  const req = new Request("https://b/vip/register", { method: "POST", body: JSON.stringify(body) });
  const res = await single.vipRoute(req, e, new URL(req.url), T0);
  assert.equal(res.status, 201);
  assert.equal((await res.json()).free_lane, "signals");
}
console.log("vip guard: single-file build passed");

resetRevocationCache();
console.log("telegram bot VIP anti-abuse: all checks passed");
