// VIP anti-abuse guard: the server-side checks that keep "30 free days per person, plus one 3-day trial"
// from turning into "unlimited free days for anyone with a script". Imported by worker.js; every function
// here is pure or takes the D1 database explicitly, so the live Worker can import the same file.
//
// What it provides:
//   - Android Key Attestation: parses and verifies the device key's certificate chain against Google's
//     pinned hardware attestation roots, checks the revocation list, and reads the attested facts (TEE or
//     StrongBox, verified boot, locked bootloader, the app's package name and signing certificate).
//   - The install identity ledger: free days are granted once per install identity (hashed ANDROID_ID,
//     which survives reinstalling and clearing data, and the hashed Widevine id, which on most phones also
//     survives a factory reset). A new account on a known identity inherits the old free period instead of
//     getting a fresh 30 days.
//   - The one-time 3-day trial, claimed atomically once per account AND once per identity.
//   - A device-add budget, so a recovery code passed around cannot rotate an account between many people.
//   - Client IP buckets (/24 for IPv4, /48 for IPv6) for rate limits, with a signed header for mirrors.
//   - The shared /vip list policy (open | legacy | off) and per-account credentials in VIP links.
//   - 3X-UI panel sync: per-account clients whose expiry the panel itself enforces.
//   - Strict on-chain payment checks (USDT TRC20 / BEP20, TON) bound to one order by a unique amount.
//
// Nothing secret lives in the app (the source is public, AGPL): every decision here is made on the server.

const utf8 = new TextEncoder();
const DAY = 86_400_000;

// ------------------------------------------------------------------ small helpers

export function hexOf(bytes) {
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function fromHex(hex) {
  const clean = String(hex).replace(/^0x/i, "");
  const out = new Uint8Array(clean.length >> 1);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(clean.substr(i * 2, 2), 16);
  return out;
}

export function fromB64(text) {
  const s = String(text).replace(/-/g, "+").replace(/_/g, "/").replace(/\s+/g, "");
  const bin = atob(s + "===".slice((s.length + 3) % 4));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}

async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", typeof bytes === "string" ? utf8.encode(bytes) : bytes));
}

async function hmacHex(keyBytes, message) {
  const key = await crypto.subtle.importKey("raw", keyBytes, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return hexOf(new Uint8Array(await crypto.subtle.sign("HMAC", key, utf8.encode(message))));
}

function equalBytes(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i];
  return d === 0;
}

function intEnv(value, fallback, min, max) {
  const n = Number(value);
  return value !== undefined && value !== "" && Number.isFinite(n) && n >= min && n <= max ? Math.floor(n) : fallback;
}

function wordEnv(value, allowed, fallback) {
  const v = String(value ?? "").trim().toLowerCase();
  return allowed.includes(v) ? v : fallback;
}

// ------------------------------------------------------------------ DER / X.509

/** One DER element: {tag, cls, constructed, number, start, headerLength, length, end, bytes(all), value(content)}. */
export function derRead(buf, pos = 0) {
  if (pos + 2 > buf.length) throw new Error("der: truncated");
  const tag = buf[pos];
  let number = tag & 0x1f;
  let i = pos + 1;
  if (number === 0x1f) {
    number = 0;
    let b;
    do {
      if (i >= buf.length) throw new Error("der: truncated tag");
      b = buf[i++];
      number = number * 128 + (b & 0x7f);
    } while (b & 0x80);
  }
  let length = buf[i++];
  if (length & 0x80) {
    const n = length & 0x7f;
    if (n === 0 || n > 4) throw new Error("der: bad length");
    length = 0;
    for (let k = 0; k < n; k++) length = length * 256 + buf[i++];
  }
  const end = i + length;
  if (end > buf.length) throw new Error("der: element runs past the end");
  return {
    tag, cls: tag >> 6, constructed: !!(tag & 0x20), number, start: pos, headerLength: i - pos, length, end,
    bytes: buf.subarray(pos, end), value: buf.subarray(i, end),
  };
}

export function derChildren(el) {
  const out = [];
  let p = 0;
  while (p < el.value.length) {
    const c = derRead(el.value, p);
    out.push(c);
    p = c.end;
  }
  return out;
}

function derInt(el) {
  // Small non-negative integers (versions, levels, enums, dates as numbers).
  let n = 0;
  for (const b of el.value) n = n * 256 + b;
  return n;
}

function derOid(el) {
  const v = el.value;
  const parts = [Math.floor(v[0] / 40), v[0] % 40];
  let n = 0;
  for (let i = 1; i < v.length; i++) {
    n = n * 128 + (v[i] & 0x7f);
    if (!(v[i] & 0x80)) { parts.push(n); n = 0; }
  }
  return parts.join(".");
}

function derTime(el) {
  const s = new TextDecoder().decode(el.value);
  if (el.number === 23) { // UTCTime YYMMDDHHMMSSZ
    const yy = Number(s.slice(0, 2));
    return Date.UTC(yy < 50 ? 2000 + yy : 1900 + yy, Number(s.slice(2, 4)) - 1, Number(s.slice(4, 6)), Number(s.slice(6, 8)), Number(s.slice(8, 10)), Number(s.slice(10, 12)));
  }
  return Date.UTC(Number(s.slice(0, 4)), Number(s.slice(4, 6)) - 1, Number(s.slice(6, 8)), Number(s.slice(8, 10)), Number(s.slice(10, 12)), Number(s.slice(12, 14)));
}

/** The parts of an X.509 certificate the attestation check needs. */
export function parseCertificate(der) {
  const cert = derRead(der, 0);
  const [tbs, sigAlg, sigBits] = derChildren(cert);
  const t = derChildren(tbs);
  let k = 0;
  if (t[0].cls === 2 && t[0].number === 0) k = 1; // [0] version
  const serial = t[k];
  const issuer = t[k + 2];
  const validity = derChildren(t[k + 3]);
  const subject = t[k + 4];
  const spki = t[k + 5];
  const extensions = new Map();
  for (const el of t.slice(k + 6)) {
    if (el.cls === 2 && el.number === 3) {
      const seq = derChildren(el)[0];
      for (const ext of derChildren(seq)) {
        const parts = derChildren(ext);
        const oid = derOid(parts[0]);
        const value = parts[parts.length - 1].value; // OCTET STRING content
        extensions.set(oid, value);
      }
    }
  }
  let serialBytes = serial.value;
  while (serialBytes.length > 1 && serialBytes[0] === 0) serialBytes = serialBytes.subarray(1);
  const spkiParts = derChildren(spki);
  const algParts = derChildren(spkiParts[0]);
  return {
    der,
    tbs: tbs.bytes,
    signatureAlgorithm: derOid(derChildren(sigAlg)[0]),
    signature: sigBits.value.subarray(1), // drop the "unused bits" byte
    serialHex: hexOf(serialBytes).replace(/^0+(?=.)/, ""),
    issuer: hexOf(issuer.bytes),
    subject: hexOf(subject.bytes),
    notBefore: derTime(validity[0]),
    notAfter: derTime(validity[1]),
    spki: spki.bytes,
    keyAlgorithm: derOid(algParts[0]),
    keyCurve: algParts[1] && algParts[1].number === 6 ? derOid(algParts[1]) : null,
    extensions,
  };
}

const CURVES = { "1.2.840.10045.3.1.7": ["P-256", 32], "1.3.132.0.34": ["P-384", 48], "1.3.132.0.35": ["P-521", 66] };
const SIG_HASH = {
  "1.2.840.113549.1.1.11": ["RSA", "SHA-256"], "1.2.840.113549.1.1.12": ["RSA", "SHA-384"], "1.2.840.113549.1.1.13": ["RSA", "SHA-512"],
  "1.2.840.10045.4.3.2": ["EC", "SHA-256"], "1.2.840.10045.4.3.3": ["EC", "SHA-384"], "1.2.840.10045.4.3.4": ["EC", "SHA-512"],
};

function ecDerToRaw(der, size) {
  const seq = derRead(der, 0);
  const [r, s] = derChildren(seq);
  const fit = (v) => {
    let x = v.value;
    while (x.length > size && x[0] === 0) x = x.subarray(1);
    if (x.length > size) throw new Error("ecdsa: integer too long");
    const out = new Uint8Array(size);
    out.set(x, size - x.length);
    return out;
  };
  const raw = new Uint8Array(size * 2);
  raw.set(fit(r), 0);
  raw.set(fit(s), size);
  return raw;
}

/** Whether `cert` is signed by the key in `issuerSpki` (DER SubjectPublicKeyInfo of the issuer). */
export async function verifyCertSignature(cert, issuer) {
  const alg = SIG_HASH[cert.signatureAlgorithm];
  if (!alg) return false;
  try {
    if (alg[0] === "RSA") {
      if (issuer.keyAlgorithm !== "1.2.840.113549.1.1.1") return false;
      const key = await crypto.subtle.importKey("spki", issuer.spki, { name: "RSASSA-PKCS1-v1_5", hash: alg[1] }, false, ["verify"]);
      return await crypto.subtle.verify("RSASSA-PKCS1-v1_5", key, cert.signature, cert.tbs);
    }
    const curve = CURVES[issuer.keyCurve];
    if (issuer.keyAlgorithm !== "1.2.840.10045.2.1" || !curve) return false;
    const key = await crypto.subtle.importKey("spki", issuer.spki, { name: "ECDSA", namedCurve: curve[0] }, false, ["verify"]);
    return await crypto.subtle.verify({ name: "ECDSA", hash: alg[1] }, key, ecDerToRaw(cert.signature, curve[1]), cert.tbs);
  } catch (_) {
    return false;
  }
}

// ------------------------------------------------------------------ Android Key Attestation

/**
 * SHA-256 of the SubjectPublicKeyInfo of Google's hardware attestation roots, from
 * https://developer.android.com/privacy-and-security/security-key-attestation#root_certificate
 *   - RSA-4096, SERIALNUMBER=f92009e853b6b045 (the 2016 and 2022 root certificates share this key)
 *   - ECDSA P-384, CN=Key Attestation CA1 (2025)
 * The ML-DSA-87 root signs chains for post-quantum keys only; the app makes a P-256 key, so it is not needed.
 */
export const GOOGLE_ATTESTATION_ROOTS = [
  "feb2ea7551ee316ed4bb443c8293b884dbfdea40b603ee3e4f4a897e4580fbae",
  "3ee44512a1af2beb39c889490c60ea3f82e43f5d5a5532f5ab9419f676cd07ec",
];
const OID_KEY_DESCRIPTION = "1.3.6.1.4.1.11129.2.1.17";
const OID_PROVISIONING_INFO = "1.3.6.1.4.1.11129.2.1.30";
const BOOT_STATES = ["verified", "self_signed", "unverified", "failed"];
const SECURITY_LEVELS = ["software", "tee", "strongbox"];

function authorizationList(el) {
  const out = {};
  for (const item of derChildren(el)) {
    if (item.cls !== 2) continue;
    const inner = derChildren(item)[0];
    if (!inner) continue;
    switch (item.number) {
      case 704: { // rootOfTrust
        const r = derChildren(inner);
        out.rootOfTrust = {
          verifiedBootKey: hexOf(r[0].value),
          deviceLocked: r[1].value[0] !== 0,
          verifiedBootState: BOOT_STATES[derInt(r[2])] || "unknown",
          verifiedBootHash: r[3] ? hexOf(r[3].value) : null,
        };
        break;
      }
      case 705: out.osVersion = derInt(inner); break;
      case 706: out.osPatchLevel = derInt(inner); break;
      case 709: { // attestationApplicationId: OCTET STRING holding a SEQUENCE
        const seq = derRead(inner.value, 0);
        const [infos, digests] = derChildren(seq);
        out.packages = derChildren(infos).map((p) => {
          const f = derChildren(p);
          return { name: new TextDecoder().decode(f[0].value), version: derInt(f[1]) };
        });
        out.signatureDigests = derChildren(digests).map((d) => hexOf(d.value));
        break;
      }
      case 718: out.vendorPatchLevel = derInt(inner); break;
      case 719: out.bootPatchLevel = derInt(inner); break;
      default: break;
    }
  }
  return out;
}

/** The KeyDescription extension (attestation version, security levels, challenge, hardware/software lists). */
export function parseKeyDescription(bytes) {
  const seq = derRead(bytes, 0);
  const f = derChildren(seq);
  return {
    attestationVersion: derInt(f[0]),
    attestationSecurityLevel: SECURITY_LEVELS[derInt(f[1])] || "unknown",
    keymasterVersion: derInt(f[2]),
    keymasterSecurityLevel: SECURITY_LEVELS[derInt(f[3])] || "unknown",
    challenge: f[4].value,
    uniqueId: f[5].value,
    softwareEnforced: authorizationList(f[6]),
    hardwareEnforced: authorizationList(f[7]),
  };
}

let revocationCache = { at: 0, entries: null };

/** Google's attestation revocation list (serial hex -> status), cached for an hour in the isolate. */
export async function attestationRevocations(env, now = Date.now()) {
  if (revocationCache.entries && now - revocationCache.at < 3_600_000) return revocationCache.entries;
  const fetchImpl = env.fetchImpl || fetch;
  try {
    const res = await fetchImpl("https://android.googleapis.com/attestation/status", { cf: { cacheTtl: 3600 } });
    if (!res.ok) return revocationCache.entries; // keep the last list we had (maybe null)
    const body = await res.json();
    revocationCache = { at: now, entries: body?.entries || {} };
    return revocationCache.entries;
  } catch (_) {
    return revocationCache.entries;
  }
}

/** For tests. */
export function resetRevocationCache() {
  revocationCache = { at: 0, entries: null };
}

/**
 * Verifies an Android Key Attestation certificate chain (leaf first, Base64 DER each) for a registration.
 * Returns {ok, reason, ...facts}. `ok` means: the chain is signed link by link up to a pinned Google root,
 * no certificate in it is revoked, the attested key IS the device key being registered, the attestation
 * challenge is the one this server issued, the key lives in a TEE or StrongBox, and (when asked) the phone
 * booted a verified, locked system running the official app.
 */
export async function verifyAndroidAttestation(chainB64, opts) {
  const {
    challenge, // Uint8Array the app had to put in setAttestationChallenge
    spki, // Uint8Array: the device key's SubjectPublicKeyInfo
    packageName = "", // e.g. com.drfxai.maximusvpn ("" = do not check)
    certDigests = [], // allowed SHA-256 digests (hex) of the app signing certificate ([] = do not check)
    requireLockedBoot = true,
    roots = GOOGLE_ATTESTATION_ROOTS,
    revoked = null, // {serialHex: {status}} or null when the list could not be read
    now = Date.now(),
  } = opts;
  const fail = (reason, extra = {}) => ({ ok: false, reason, ...extra });
  if (!Array.isArray(chainB64) || chainB64.length < 2 || chainB64.length > 8) return fail("bad_chain");
  let certs;
  try {
    certs = chainB64.map((c) => parseCertificate(fromB64(c)));
  } catch (_) {
    return fail("bad_chain");
  }
  // 1. Each certificate is signed by the next one; the last one is a pinned Google root.
  for (let i = 0; i < certs.length - 1; i++) {
    // Names are not compared byte for byte (some chains encode the same name with different string
    // types); the signature below is what links one certificate to the next.
    if (!(await verifyCertSignature(certs[i], certs[i + 1]))) return fail("chain_signature", { at: i });
  }
  const root = certs[certs.length - 1];
  const rootPin = hexOf(await sha256(root.spki));
  if (!roots.includes(rootPin)) return fail("untrusted_root", { root: rootPin });
  if (!(await verifyCertSignature(root, root))) return fail("chain_signature", { at: certs.length - 1 });
  // 2. Revocation: any revoked or suspended certificate in the chain refuses it.
  if (revoked) {
    for (const c of certs) if (revoked[c.serialHex]) return fail("revoked", { serial: c.serialHex });
  }
  // 3. Remote Key Provisioning chains (they carry the provisioning info extension) must be in date;
  //    expired factory chains stay trusted, as Google's documentation says.
  if (certs.some((c) => c.extensions.has(OID_PROVISIONING_INFO))) {
    for (const c of certs.slice(0, -1)) if (now < c.notBefore - 86_400_000 || now > c.notAfter) return fail("expired");
  }
  // 4. The key description: the first certificate from the root that carries it.
  let idx = -1;
  for (let i = certs.length - 1; i >= 0; i--) if (certs[i].extensions.has(OID_KEY_DESCRIPTION)) { idx = i; break; }
  if (idx < 0) return fail("no_key_description");
  if (idx !== 0) return fail("key_description_not_leaf");
  let kd;
  try {
    kd = parseKeyDescription(certs[0].extensions.get(OID_KEY_DESCRIPTION));
  } catch (_) {
    return fail("bad_key_description");
  }
  const facts = {
    securityLevel: kd.attestationSecurityLevel,
    attestationVersion: kd.attestationVersion,
    bootState: kd.hardwareEnforced.rootOfTrust?.verifiedBootState || "unknown",
    deviceLocked: kd.hardwareEnforced.rootOfTrust?.deviceLocked ?? false,
    verifiedBootKey: kd.hardwareEnforced.rootOfTrust?.verifiedBootKey || null,
    osPatchLevel: kd.hardwareEnforced.osPatchLevel ?? null,
    packages: (kd.softwareEnforced.packages || kd.hardwareEnforced.packages || []).map((p) => p.name),
    signatureDigests: kd.softwareEnforced.signatureDigests || kd.hardwareEnforced.signatureDigests || [],
    rootPin,
  };
  if (spki && !equalBytes(certs[0].spki, spki)) return fail("key_mismatch", facts);
  if (challenge && !equalBytes(kd.challenge, challenge)) return fail("challenge_mismatch", facts);
  if (kd.attestationSecurityLevel !== "tee" && kd.attestationSecurityLevel !== "strongbox") return fail("software_keystore", facts);
  if (requireLockedBoot && (facts.bootState !== "verified" || !facts.deviceLocked)) return fail("unlocked_or_unverified_boot", facts);
  if (packageName && !facts.packages.includes(packageName)) return fail("wrong_package", facts);
  if (certDigests.length && !facts.signatureDigests.some((d) => certDigests.includes(d.toLowerCase()))) return fail("unofficial_app", facts);
  return { ok: true, reason: "ok", ...facts };
}

/** The attestation challenge the app must use for a proof-of-work challenge string: SHA-256 of it. */
export async function attestationChallengeFor(powChallenge) {
  return sha256("maximus-vip-attest:" + powChallenge);
}

/** Settings for the attestation check, from Worker variables. */
export function attestationSettings(env) {
  return {
    mode: wordEnv(env.VIP_ATTESTATION, ["off", "prefer", "require"], "prefer"),
    packageName: String(env.VIP_APP_PACKAGE ?? "com.drfxai.maximusvpn").trim(),
    certDigests: String(env.VIP_APP_CERT_SHA256 || "").toLowerCase().split(/[\s,]+/).map((s) => s.replace(/:/g, "")).filter((s) => /^[0-9a-f]{64}$/.test(s)),
    requireLockedBoot: wordEnv(env.VIP_ATTEST_LOCKED_BOOT, ["on", "off"], "on") === "on",
  };
}

/** Runs the attestation check for a registration body; never throws. */
export async function attestRegistration(env, body, spki, powChallenge, now = Date.now()) {
  const settings = attestationSettings(env);
  if (!Array.isArray(body?.attestation) || !body.attestation.length) return { ok: false, reason: "missing" };
  try {
    return await verifyAndroidAttestation(body.attestation, {
      challenge: await attestationChallengeFor(powChallenge), spki, packageName: settings.packageName,
      certDigests: settings.certDigests, requireLockedBoot: settings.requireLockedBoot,
      revoked: await attestationRevocations(env, now), now,
      // Tests pass their own root here; a Worker variable is always a string, so it cannot replace Google's.
      roots: Array.isArray(env.__attestRoots) ? env.__attestRoots : GOOGLE_ATTESTATION_ROOTS,
    });
  } catch (_) {
    return { ok: false, reason: "error" };
  }
}

// ------------------------------------------------------------------ install identity

const IDENTITY_KINDS = { android_id: "aid", widevine: "wv" };

async function identitySecret(env) {
  const base = env.VIP_IDENTITY_SECRET || env.VIP_POW_SECRET || env.OFFICIAL_SIGNING_KEY || env.WEBHOOK_SECRET || env.BOT_TOKEN;
  return base ? sha256("maximus-vip-identity:" + base) : null;
}

/**
 * Ledger keys for the install signals the app sends ({android_id, widevine}: each the app's SHA-256 hex of
 * the raw id, never the id itself). The server keys them again with a secret, so the database never holds
 * anything that could be matched against another service.
 */
export async function identityKeys(env, install) {
  const secret = await identitySecret(env);
  if (!secret || !install || typeof install !== "object") return [];
  const out = [];
  for (const [field, kind] of Object.entries(IDENTITY_KINDS)) {
    const v = String(install[field] || "").toLowerCase();
    if (!/^[0-9a-f]{64}$/.test(v)) continue;
    out.push({ kind, hash: `${kind}:${(await hmacHex(secret, `${kind}:${v}`)).slice(0, 40)}` });
  }
  return out;
}

// ------------------------------------------------------------------ client IP

/**
 * The client's address bucket: IPv4 /24, IPv6 /48. A mirror Worker in front of this one may forward the
 * real client address in X-Mx-Client-Ip with X-Mx-Client-Sig = HMAC(MIRROR_SECRET, ip); without a valid
 * signature a request that came through another Worker (CF-Worker header) has an unknown bucket.
 */
export async function clientBucket(request, env) {
  const h = (n) => request.headers.get(n) || "";
  let ip = "";
  if (env.MIRROR_SECRET && h("X-Mx-Client-Ip")) {
    const want = await hmacHex(utf8.encode(env.MIRROR_SECRET), h("X-Mx-Client-Ip"));
    if (want === h("X-Mx-Client-Sig").toLowerCase()) ip = h("X-Mx-Client-Ip");
  }
  if (!ip && !h("CF-Worker")) ip = h("CF-Connecting-IP");
  ip = ip.trim();
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) return "v4:" + ip.split(".").slice(0, 3).join(".");
  if (ip.includes(":")) {
    const parts = ip.split("::")[0].split(":");
    while (parts.length < 3) parts.push("0");
    return "v6:" + parts.slice(0, 3).join(":").toLowerCase();
  }
  return null;
}

/** Adds one to an expiring counter; returns the new count. */
export async function bumpCounter(db, key, expiresAt) {
  const row = await db.prepare(
    "INSERT INTO vip_counters (key, count, expires_at) VALUES (?, 1, ?) ON CONFLICT(key) DO UPDATE SET count = count + 1 RETURNING count",
  ).bind(key, expiresAt).first();
  return Number(row?.count ?? 1);
}

async function readCounter(db, key) {
  const row = await db.prepare("SELECT count FROM vip_counters WHERE key = ?").bind(key).first();
  return Number(row?.count ?? 0);
}

/** Per-IP-bucket registrations per hour; false when the bucket is over its limit. */
export async function registerAllowed(db, env, bucket, now) {
  if (!bucket) return true;
  const hour = Math.floor(now / 3_600_000);
  const limit = intEnv(env.VIP_REGISTER_PER_IP_HOUR, 30, 1, 1_000_000);
  return (await bumpCounter(db, `reg-ip:${bucket}:${hour}`, (hour + 2) * 3_600_000)) <= limit;
}

// ------------------------------------------------------------------ free days: one grant per identity

/**
 * Decides and records the free period for a NEW account, atomically. Call it right after the account row
 * exists (plan_expires_at = now, nothing granted yet). Returns {lane, granted_days, free_until, reused}.
 *
 * Lanes:
 *   attested      attestation ok + identity signals: grant once per identity (no IP quota)
 *   signals       identity signals without a passing attestation ("prefer" mode only): once per identity,
 *                 and at most VIP_FREE_UNATTESTED_PER_IP_DAY grants per IP bucket per day
 *   unidentified  no signals at all (apps older than this change), "prefer"/"off" only: at most
 *                 VIP_FREE_UNIDENTIFIED_PER_IP_DAY per bucket per day, VIP_FREE_UNIDENTIFIED_PER_DAY overall
 *   reused        an identity that already had its free period: the account inherits that period
 *   none          nothing granted (refused by policy or quota): the account starts expired and can buy
 */
export async function grantFreePeriod(db, env, { accountId, keys, attestation, bucket, now, days = 30 }) {
  const mode = attestationSettings(env).mode;
  const attested = !!attestation?.ok;
  const day = Math.floor(now / DAY);
  const fresh = now + days * DAY;
  const hashes = keys.map((k) => k.hash);
  const inList = hashes.map(() => "?").join(",");
  let lane;
  if (keys.length) lane = attested ? "attested" : mode === "off" ? "signals_unchecked" : mode === "require" ? "none" : "signals";
  else lane = mode === "require" ? "none" : "unidentified";

  let freeUntil = now;
  let reused = false;
  if (keys.length) {
    // Claim every identity for this account; INSERT OR IGNORE keeps the first owner. D1 runs a batch as one
    // transaction, so two parallel registrations from one phone cannot both win. Identities are claimed
    // even when policy grants nothing, so a known phone is always recognised; they are released again
    // below when this account got nothing and owned nothing before.
    await db.batch([
      ...keys.map((k) => db.prepare(
        "INSERT OR IGNORE INTO vip_identities (hash, kind, account_id, free_until, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?)",
      ).bind(k.hash, k.kind, accountId, now, now, now)),
      ...keys.map((k) => linkRow(db, k.hash, accountId, now)),
    ]);
    const { results } = await db.prepare(`SELECT hash, account_id, free_until FROM vip_identities WHERE hash IN (${inList})`).bind(...hashes).all();
    const others = results.filter((r) => r.account_id !== accountId);
    await db.prepare(`UPDATE vip_identities SET last_seen_at = ? WHERE hash IN (${inList})`).bind(now, ...hashes).run();
    if (others.length) {
      // A phone that had its free period already: the new account inherits it (often already over).
      reused = true;
      lane = "reused";
      freeUntil = Math.min(fresh, Math.max(...others.map((r) => Number(r.free_until))));
    } else if (lane === "signals" && bucket) {
      const limit = intEnv(env.VIP_FREE_UNATTESTED_PER_IP_DAY, 10, 0, 1_000_000);
      if ((await bumpCounter(db, `free-sig:${bucket}:${day}`, (day + 2) * DAY)) > limit) lane = "none";
      else freeUntil = fresh;
    } else if (lane !== "none") {
      freeUntil = fresh;
    }
    if (lane === "none") {
      await db.prepare(`DELETE FROM vip_identities WHERE account_id = ? AND hash IN (${inList})`).bind(accountId, ...hashes).run();
    } else {
      await db.prepare(`UPDATE vip_identities SET free_until = ? WHERE account_id = ? AND hash IN (${inList})`).bind(freeUntil, accountId, ...hashes).run();
    }
  } else if (lane === "unidentified") {
    const perBucket = intEnv(env.VIP_FREE_UNIDENTIFIED_PER_IP_DAY, 3, 0, 1_000_000);
    const overall = intEnv(env.VIP_FREE_UNIDENTIFIED_PER_DAY, 300, 0, 10_000_000);
    const okBucket = bucket ? (await bumpCounter(db, `free-unid:${bucket}:${day}`, (day + 2) * DAY)) <= perBucket : true;
    const okAll = (await bumpCounter(db, `free-unid:all:${day}`, (day + 2) * DAY)) <= overall;
    if (mode === "off" || (okBucket && okAll)) freeUntil = fresh;
    else lane = "none";
  }
  await db.prepare("UPDATE vip_accounts SET plan_expires_at = ?, free_lane = ? WHERE id = ?").bind(freeUntil, lane, accountId).run();
  return { lane, reused, free_until: freeUntil, granted_days: Math.max(0, Math.round((freeUntil - now) / DAY)) };
}

/** Remembers that this account was seen on this identity (kept even when nothing was granted). */
export function linkRow(db, hash, accountId, now) {
  return db.prepare("INSERT OR IGNORE INTO vip_identity_links (hash, account_id, created_at) VALUES (?, ?, ?)").bind(hash, accountId, now);
}

/** Records the attestation verdict for a device (for /vipstats and for the trial check). */
export function attestationRow(db, deviceId, accountId, a, now) {
  return db.prepare(
    "INSERT OR REPLACE INTO vip_attestations (device_id, account_id, verdict, security_level, boot_state, device_locked, package, os_patch, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
  ).bind(deviceId, accountId, a?.ok ? "ok" : String(a?.reason || "missing"), a?.securityLevel || null, a?.bootState || null,
    a?.deviceLocked ? 1 : 0, (a?.packages || [])[0] || null, a?.osPatchLevel ?? null, now);
}

// ------------------------------------------------------------------ the one-time 3-day trial

/**
 * Grants the 3-day trial once per account and once per install identity, atomically: every key is
 * INSERTed (no OR IGNORE) in the same batch as the account update, so if any key was used before the
 * whole batch rolls back and nothing is granted. Parallel claims race on the primary key, and exactly one
 * wins. Days stack on the time the account still has.
 */
export async function claimTrial3(db, env, { account, extraKeys = [], now, days = 3 }) {
  const mode = attestationSettings(env).mode;
  const { results: ids } = await db.prepare("SELECT hash FROM vip_identity_links WHERE account_id = ?").bind(account.id).all();
  const att = await db.prepare("SELECT verdict FROM vip_attestations WHERE account_id = ? AND verdict = 'ok' LIMIT 1").bind(account.id).first();
  if (mode === "require" && !att) return { error: "attestation_required" };
  // Without any identity the "once per phone" half cannot be checked (apps from before this change), so
  // the trial waits for an app that sends one.
  if (mode !== "off" && !ids.length) return { error: "identity_required" };
  const keys = [...new Set([`acct:${account.id}`, ...ids.map((r) => r.hash), ...extraKeys])];
  const base = Math.max(Number(account.plan_expires_at || 0), now);
  const until = base + days * DAY;
  try {
    await db.batch([
      ...keys.map((k) => db.prepare("INSERT INTO vip_trial3_keys (key, account_id, created_at) VALUES (?, ?, ?)").bind(k, account.id, now)),
      db.prepare("UPDATE vip_accounts SET plan_expires_at = ? WHERE id = ?").bind(until, account.id),
    ]);
  } catch (_) {
    return { error: "trial_used" };
  }
  return { ok: true, plan_expires: until, trial_days: days };
}

// ------------------------------------------------------------------ device-add budget

/**
 * New devices added to one account in a rolling 30 days, removals included in nothing: deleting a device
 * and adding another one still spends budget, so a shared recovery code cannot rotate an account through
 * many people. Default 6 (3 devices, plus 3 replacements a month).
 */
export async function deviceAddAllowed(db, env, accountId, now) {
  const limit = intEnv(env.VIP_DEVICE_ADDS_PER_30D, 6, 1, 1000);
  const row = await db.prepare("SELECT COUNT(*) AS n FROM vip_device_log WHERE account_id = ? AND event = 'add' AND at > ?")
    .bind(accountId, now - 30 * DAY).first();
  return Number(row?.n ?? 0) < limit;
}

export function deviceLogRow(db, accountId, deviceId, event, now) {
  return db.prepare("INSERT INTO vip_device_log (account_id, device_id, event, at) VALUES (?, ?, ?, ?)").bind(accountId, deviceId, event, now);
}

// ------------------------------------------------------------------ request signing v2 (covers the body)

/** v2 adds the SHA-256 of the body, so a captured header set cannot carry a different body. */
export function vipSigningStringV2(method, path, timestamp, nonce, bodySha256Hex) {
  return `v2\n${method.toUpperCase()}\n${path}\n${timestamp}\n${nonce}\n${bodySha256Hex}`;
}

export async function bodySha256Hex(text) {
  return hexOf(await sha256(text || ""));
}

// ------------------------------------------------------------------ the shared /vip list

/**
 * The shared, unauthenticated /vip and /vip.signed (what apps before personal accounts read):
 *   open    the paid VIP list, as before (default in free mode)
 *   legacy  only VIP_LEGACY_CONFIGS, a separate list the admin keeps for old apps (default in paid mode)
 *   off     nothing (410)
 * In paid mode the paid list must never be served without an account, or anyone with curl has VIP.
 */
export function sharedVipPolicy(env) {
  const paid = String(env.VIP_MODE || "free").trim().toLowerCase() === "paid";
  return wordEnv(env.VIP_SHARED, ["open", "legacy", "off"], paid ? "legacy" : "open");
}

// ------------------------------------------------------------------ per-account credentials

/**
 * A VIP link may hold placeholders that are filled per account: {{uuid}} (VLESS/VMess id) and {{pass}}
 * (Trojan, Shadowsocks 2022, Hysteria2 password). Both are derived from VIP_CRED_SECRET and the account id,
 * so nothing extra is stored and the panel sync below creates the same client.
 */
export async function accountCredentials(env, accountId) {
  const secret = env.VIP_CRED_SECRET;
  if (!secret) return null;
  const h = await hmacHex(utf8.encode(secret), "cred:" + accountId);
  const u = h.slice(0, 32).split("");
  u[12] = "4"; // version 4
  u[16] = "89ab"[parseInt(u[16], 16) & 3]; // RFC 4122 variant
  const s = u.join("");
  const uuid = `${s.slice(0, 8)}-${s.slice(8, 12)}-${s.slice(12, 16)}-${s.slice(16, 20)}-${s.slice(20, 32)}`;
  const pass = btoa(String.fromCharCode(...fromHex(h.slice(32, 64)))).replace(/[+/=]/g, "").slice(0, 22);
  return { uuid, pass, email: `mx-${accountId.slice(0, 16)}` };
}

// {{uuid}} / {{pass}} (also {{id}}, {{password}}), raw or percent-encoded (%7B%7Buuid%7D%7D) as some editors
// and URL parsers rewrite them, with optional spaces inside the braces.
const TEMPLATE_RE = /(?:\{\{|%7B%7B)(?:\s|%20)*(uuid|id|pass|password)(?:\s|%20)*(?:\}\}|%7D%7D)/gi;

export function isTemplateLink(link) {
  TEMPLATE_RE.lastIndex = 0;
  const hit = TEMPLATE_RE.test(String(link || ""));
  TEMPLATE_RE.lastIndex = 0;
  return hit;
}

/**
 * Fills the placeholders; a template link is dropped when no credential secret is set. Whatever happens,
 * no link that still holds a placeholder leaves here: the app could not read it and would only report it.
 */
export async function personalizeLinks(env, links, accountId) {
  const cred = await accountCredentials(env, accountId);
  const out = [];
  for (const l of links) {
    if (!isTemplateLink(l)) { out.push(l); continue; }
    if (!cred) continue;
    const filled = l.replace(TEMPLATE_RE, (_, name) => (/^(uuid|id)$/i.test(name) ? cred.uuid : encodeURIComponent(cred.pass)));
    if (!isTemplateLink(filled)) out.push(filled);
  }
  return out;
}

// ------------------------------------------------------------------ 3X-UI panel sync

/**
 * VIP_XUI_PANELS (a secret): JSON list of panels, each
 *   {"url": "https://panel.example:2053/secretpath", "username": "...", "password": "...",
 *    "inbounds": [{"id": 3, "protocol": "vless"}, {"id": 4, "protocol": "trojan"}]}
 * For every account the Worker keeps one client per inbound: id/password from accountCredentials, email
 * mx-<account>-<inbound>, expiryTime = the plan's end (the panel cuts the client off by itself), limitIp =
 * the account's device limit, enable = false for a blocked account.
 */
export function xuiPanels(env) {
  try {
    const list = JSON.parse(env.VIP_XUI_PANELS || "[]");
    return Array.isArray(list) ? list.filter((p) => p && /^https:\/\//.test(p.url) && Array.isArray(p.inbounds)) : [];
  } catch (_) {
    return [];
  }
}

function xuiClient(cred, inbound, accountId, expiry, limitIp, enable) {
  const email = `mx-${accountId.slice(0, 16)}-${inbound.id}`;
  const base = { email, limitIp, totalGB: 0, expiryTime: expiry, enable, tgId: "", subId: "", reset: 0 };
  const protocol = String(inbound.protocol || "vless").toLowerCase();
  if (protocol === "vless") return { ...base, id: cred.uuid, flow: inbound.flow || "" };
  if (protocol === "vmess") return { ...base, id: cred.uuid, security: "auto" };
  return { ...base, password: cred.pass }; // trojan, shadowsocks, hysteria2
}

async function xuiLogin(fetchImpl, panel) {
  const res = await fetchImpl(panel.url.replace(/\/$/, "") + "/login", {
    method: "POST", headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ username: panel.username || "", password: panel.password || "" }).toString(),
  });
  const cookie = (res.headers.get("set-cookie") || "").split(";")[0];
  const body = await res.json().catch(() => ({}));
  if (!res.ok || body.success === false || !cookie) throw new Error("xui login failed");
  return cookie;
}

/** Creates or updates this account's clients on every panel. Returns {ok, errors}. */
export async function xuiSyncAccount(env, account, deviceLimit, now = Date.now()) {
  const panels = xuiPanels(env);
  const cred = await accountCredentials(env, account.id);
  if (!panels.length || !cred) return { ok: true, skipped: true, errors: [] };
  const fetchImpl = env.fetchImpl || fetch;
  const paid = String(env.VIP_MODE || "free").trim().toLowerCase() === "paid";
  const expiry = paid ? Number(account.plan_expires_at || now) : 0;
  const enable = account.status === "active" && (!paid || expiry > now);
  const errors = [];
  for (const panel of panels) {
    try {
      const cookie = await xuiLogin(fetchImpl, panel);
      const base = panel.url.replace(/\/$/, "") + "/panel/api/inbounds";
      for (const inbound of panel.inbounds) {
        const client = xuiClient(cred, inbound, account.id, expiry, deviceLimit, enable);
        const key = client.id || client.password;
        const body = JSON.stringify({ id: Number(inbound.id), settings: JSON.stringify({ clients: [client] }) });
        const headers = { "content-type": "application/json", cookie, accept: "application/json" };
        let res = await fetchImpl(`${base}/updateClient/${encodeURIComponent(key)}`, { method: "POST", headers, body });
        let out = await res.json().catch(() => ({}));
        if (!res.ok || out.success === false) {
          res = await fetchImpl(`${base}/addClient`, { method: "POST", headers, body });
          out = await res.json().catch(() => ({}));
          if (!res.ok || out.success === false) errors.push(`${new URL(panel.url).hostname}#${inbound.id}: ${out.msg || res.status}`);
        }
      }
    } catch (e) {
      errors.push(`${(() => { try { return new URL(panel.url).hostname; } catch (_) { return "panel"; } })()}: ${e.message}`);
    }
  }
  return { ok: errors.length === 0, errors, expiry, enable };
}

/** The value a panel should hold for this account now; when it differs from panel_synced_expires, sync. */
export function panelTarget(env, account, now = Date.now()) {
  const paid = String(env.VIP_MODE || "free").trim().toLowerCase() === "paid";
  const expiry = paid ? Number(account.plan_expires_at || now) : 0;
  return account.status === "active" ? expiry : -1;
}

// ------------------------------------------------------------------ crypto payments

export const USDT_TRC20_CONTRACT = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";
export const USDT_BEP20_CONTRACT = "0x55d398326f99059ff775485246999027b3197955";
const ERC20_TRANSFER = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";

/**
 * A unique amount for an order: the plan price plus a few micro-units chosen from the order id, so a
 * payment on the public chain can only ever match the one order it was made for. Without this, anyone
 * watching the receiving address could claim another buyer's transfer for their own order first.
 * Returns the amount in the smallest unit of `decimals` as a BigInt-safe string and as a number.
 */
export function uniqueAmount(price, orderId, decimals, saltDecimals = 6) {
  const base = BigInt(Math.round(Number(price) * 1e6)) * 10n ** BigInt(Math.max(0, decimals - 6));
  const salt = (parseInt(String(orderId).slice(0, 8), 16) % 899) + 101; // 101..999
  const step = 10n ** BigInt(Math.max(0, decimals - saltDecimals));
  const units = base + BigInt(salt) * step;
  const whole = 10n ** BigInt(decimals);
  const text = `${units / whole}.${(units % whole).toString().padStart(decimals, "0")}`.replace(/0+$/, "").replace(/\.$/, "");
  return { units: units.toString(), text, salt };
}

const B58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
/** Tron base58check address -> 21-byte hex (41...). */
export function tronToHex(address) {
  let n = 0n;
  for (const c of String(address)) {
    const i = B58.indexOf(c);
    if (i < 0) return null;
    n = n * 58n + BigInt(i);
  }
  let hex = n.toString(16);
  if (hex.length % 2) hex = "0" + hex;
  return hex.length >= 50 ? hex.slice(0, 42).toLowerCase() : null; // 21 bytes + 4 checksum bytes
}

function sameTron(a, b) {
  const norm = (x) => {
    const s = String(x || "");
    if (/^T[1-9A-HJ-NP-Za-km-z]{33}$/.test(s)) return tronToHex(s);
    const h = s.toLowerCase().replace(/^0x/, "");
    return h.length === 40 ? "41" + h : h;
  };
  return !!a && norm(a) === norm(b);
}

/**
 * USDT on Tron: the transaction is confirmed (solidified), succeeded, called the official USDT contract,
 * paid exactly `units` (6 decimals) to `to`, and was made after the order existed.
 */
export async function verifyTrc20(env, { txHash, to, units, notBefore }) {
  const fetchImpl = env.fetchImpl || fetch;
  const headers = { "content-type": "application/json", ...(env.TRONGRID_API_KEY ? { "TRON-PRO-API-KEY": env.TRONGRID_API_KEY } : {}) };
  const info = await (await fetchImpl("https://api.trongrid.io/walletsolidity/gettransactioninfobyid", {
    method: "POST", headers, body: JSON.stringify({ value: txHash }),
  })).json().catch(() => ({}));
  if (!info?.id) return { ok: false, reason: "not_confirmed" };
  if (info.receipt?.result !== "SUCCESS") return { ok: false, reason: "failed_tx" };
  if (Number(info.blockTimeStamp || 0) < notBefore) return { ok: false, reason: "before_order" };
  if (!sameTron(info.contract_address, USDT_TRC20_CONTRACT)) return { ok: false, reason: "wrong_token" };
  const transfers = (info.log || []).filter((l) => sameTron(l.address, USDT_TRC20_CONTRACT) && ("0x" + String(l.topics?.[0] || "").replace(/^0x/, "")) === ERC20_TRANSFER);
  for (const l of transfers) {
    const toHex = "41" + String(l.topics[2]).replace(/^0x/, "").slice(-40);
    const value = BigInt("0x" + (String(l.data || "").replace(/^0x/, "") || "0"));
    if (sameTron(toHex, to) && value.toString() === String(units)) return { ok: true };
  }
  return { ok: false, reason: "no_matching_transfer" };
}

async function rpc(fetchImpl, url, method, params) {
  const res = await fetchImpl(url, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify({ jsonrpc: "2.0", id: 1, method, params }) });
  const body = await res.json().catch(() => ({}));
  return body.result ?? null;
}

/** USDT on BNB Smart Chain (18 decimals): succeeded, >= 15 confirmations, exact amount to `to`, after the order. */
export async function verifyBep20(env, { txHash, to, units, notBefore, confirmations = 15 }) {
  const fetchImpl = env.fetchImpl || fetch;
  const url = env.BSC_RPC_URL || "https://bsc-dataseed.bnbchain.org";
  const hash = "0x" + String(txHash).replace(/^0x/i, "").toLowerCase();
  const receipt = await rpc(fetchImpl, url, "eth_getTransactionReceipt", [hash]);
  if (!receipt) return { ok: false, reason: "not_found" };
  if (receipt.status !== "0x1") return { ok: false, reason: "failed_tx" };
  const head = await rpc(fetchImpl, url, "eth_blockNumber", []);
  if (!head || BigInt(head) - BigInt(receipt.blockNumber) + 1n < BigInt(confirmations)) return { ok: false, reason: "not_confirmed" };
  const block = await rpc(fetchImpl, url, "eth_getBlockByNumber", [receipt.blockNumber, false]);
  if (!block || Number(BigInt(block.timestamp)) * 1000 < notBefore) return { ok: false, reason: "before_order" };
  const want = String(to).toLowerCase().replace(/^0x/, "");
  for (const l of receipt.logs || []) {
    if (String(l.address).toLowerCase() !== USDT_BEP20_CONTRACT || String(l.topics?.[0]).toLowerCase() !== ERC20_TRANSFER) continue;
    if (String(l.topics[2]).toLowerCase().slice(-40) !== want) continue;
    if (BigInt(l.data).toString() === String(units)) return { ok: true };
  }
  return { ok: false, reason: "no_matching_transfer" };
}

/** TON user-friendly (base64url, 36 bytes) or raw "wc:hex" address -> "wc:hex" lowercase. */
export function tonRaw(address) {
  const s = String(address || "").trim();
  const raw = s.match(/^(-?\d+):([0-9a-fA-F]{64})$/);
  if (raw) return `${raw[1]}:${raw[2].toLowerCase()}`;
  try {
    const b = fromB64(s);
    if (b.length !== 36) return null;
    const wc = b[1] === 0xff ? -1 : b[1];
    return `${wc}:${hexOf(b.subarray(2, 34))}`;
  } catch (_) {
    return null;
  }
}

/** TON (9 decimals) via toncenter v3: succeeded, exact amount to `to`, after the order. */
export async function verifyTon(env, { txHash, to, units, notBefore }) {
  const fetchImpl = env.fetchImpl || fetch;
  const base = env.TONCENTER_URL || "https://toncenter.com/api/v3";
  const headers = env.TONCENTER_API_KEY ? { "X-API-Key": env.TONCENTER_API_KEY } : {};
  const body = await (await fetchImpl(`${base}/transactions?hash=${encodeURIComponent(txHash)}&limit=1`, { headers })).json().catch(() => ({}));
  const tx = body?.transactions?.[0];
  if (!tx) return { ok: false, reason: "not_found" };
  if (tonRaw(tx.account) !== tonRaw(to)) return { ok: false, reason: "wrong_address" };
  if (tx.description?.aborted || tx.description?.compute_ph?.success === false) return { ok: false, reason: "failed_tx" };
  if (Number(tx.now || 0) * 1000 < notBefore) return { ok: false, reason: "before_order" };
  if (!tx.in_msg?.source) return { ok: false, reason: "not_incoming" };
  if (String(tx.in_msg.value) !== String(units)) return { ok: false, reason: "wrong_amount" };
  return { ok: true };
}
