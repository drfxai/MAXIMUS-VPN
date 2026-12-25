// MAXIMUS VPN distribution bot: a Cloudflare Worker that hands out subscription addresses and
// working configurations over Telegram, for users who cannot reach any web address yet (Telegram
// often stays reachable, or is reached through its own built-in proxy).
//
// Settings (Worker variables; BOT_TOKEN and WEBHOOK_SECRET as encrypted secrets):
//   BOT_TOKEN       token from @BotFather
//   WEBHOOK_SECRET  any long random string; Telegram sends it back on every update
//   SUB_URLS        subscription addresses, one per line, best first
//   CONFIGS         optional extra free links (vless://, trojan://, hysteria2://, ...), one per line
//   VIP_CONFIGS     optional extra VIP links, one per line
//   APP_URL         optional download page for the app
//   MAX_CONFIGS     optional, default 20
//   ADMIN_ID        your numeric Telegram ID; lets you change the lists from Telegram (send /admin)
//   SUB_MAX         optional, most configurations served at /sub, default 300
//   GEMINI_API_KEY  optional secret; or send /setkey to the bot (or use the panel). Lets the admin manage
//                   everything by writing normally (Persian or English). Config links never reach Gemini.
//   KEY_ENCRYPTION_SECRET  optional, recommended: encrypts the saved Gemini key (otherwise derived from BOT_TOKEN)
//   GH_TOKEN        optional secret: a GitHub token allowed to run Actions, for /refreshfree and the panel
//   FREE_REPO       optional, default drfxai/MAXIMUS-VPN (where the free-configs branch lives)
//   VIP_MODE        optional, "free" (default) or "paid": whether a VIP account's plan expiry is enforced
//   VIP_POW_SECRET  optional secret for the VIP proof-of-work challenges (otherwise derived from other secrets)
//   VIP_POW_BITS    optional, proof-of-work difficulty in leading zero bits, default 20 (a few seconds on a phone)
//   VIP_SALES       "on" sells VIP in the bot (/buy); anything else keeps sales closed (see "VIP sales" below)
//   VIP_PRICE_1M_USD / VIP_PRICE_3M_USD / VIP_PRICE_1M_TON / VIP_PRICE_3M_TON / VIP_PRICE_1M_TOMAN / VIP_PRICE_3M_TOMAN
//   PAY_USDT_TRC20_ADDRESS / PAY_USDT_BEP20_ADDRESS / PAY_TON_ADDRESS / PAY_CARD_NUMBER / PAY_CARD_NAME
// Binding (optional, needed for the admin commands): a KV namespace named STORE.
// Binding (optional, needed for personal VIP accounts): a D1 database named VIP_DB (schema in migrations/).
//
// Anti-abuse settings for VIP (all optional; see vip-guard.js):
//   VIP_ATTESTATION        off | prefer (default) | require: Android Key Attestation for the free period
//   VIP_APP_CERT_SHA256    SHA-256 of the official app signing certificate (attested apps must match)
//   VIP_SHARED             open | legacy | off: the unauthenticated /vip list (default: legacy in paid mode)
//   VIP_LEGACY_CONFIGS     the separate list /vip serves in legacy mode (old apps only)
//   VIP_IDENTITY_SECRET    secret that keys the install identity ledger (never rotate it)
//   VIP_CRED_SECRET        secret for per-account credentials ({{uuid}} / {{pass}} in VIP links)
//   VIP_XUI_PANELS         secret JSON: 3X-UI panels that get one client per account (expiry enforced there)
//   MIRROR_SECRET          secret a mirror Worker uses to forward the client address (X-Mx-Client-Ip/-Sig)
//   VIP_REQUIRE_SIGN_V2    "on": refuse device signatures that do not cover the request body
//
// Routes: POST /webhook (Telegram), GET /setup?secret=WEBHOOK_SECRET (registers the webhook),
// GET /sub (the app's free subscription: the admin's subscription links plus free configs, Base64),
// GET /vip (the app's VIP subscription: the admin's VIP configs, Base64),
// /vip/* (personal VIP accounts: register, recover, the personal signed list; see "VIP accounts" below),
// GET /status?secret=WEBHOOK_SECRET (what is set up and Telegram's last delivery error; no secrets).
// GET /admin (the admin panel, a Telegram Mini App; holds no data), /api/* (the panel's data; every call
// needs init data signed by Telegram for the ADMIN_ID account).

import {
  attestRegistration, attestationRow, identityKeys, clientBucket, registerAllowed, grantFreePeriod,
  claimTrial3, deviceAddAllowed, deviceLogRow, vipSigningStringV2, bodySha256Hex, sharedVipPolicy,
  personalizeLinks, isTemplateLink, xuiPanels, xuiSyncAccount, panelTarget, attestationSettings,
  uniqueAmount, verifyTrc20, verifyBep20, verifyTon,
} from "./vip-guard.js";

// Only what the app runs (TUIC is refused at import).
const LINK = /^(vless|vmess|trojan|ss|hysteria2|hy2|wireguard):\/\/\S+$/i;
const TELEGRAM_LIMIT = 3800;
const RATE_WINDOW_MS = 60_000;
const RATE_MAX = 6;
const recent = new Map();

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/setup") return setup(url, env);
    if (request.method === "GET" && url.pathname === "/status") return status(url, env);
    if (request.method === "GET" && url.pathname === "/sub") return subscription(env);
    if (request.method === "GET" && url.pathname === "/vip") return sharedVip(env, false);
    if (request.method === "GET" && url.pathname === "/sub.signed") return signedSubscription(env);
    if (request.method === "GET" && url.pathname === "/vip.signed") return sharedVip(env, true);
    // Personal VIP accounts. /vip and /vip.signed above are the shared list for older apps (see sharedVip).
    if (url.pathname.startsWith("/vip/")) return vipRoute(request, env, url);
    if (request.method === "GET" && url.pathname === "/admin") return adminPage();
    if (url.pathname.startsWith("/api/")) return api(request, env);
    if (request.method === "POST" && url.pathname === "/webhook") {
      if (!env.WEBHOOK_SECRET || request.headers.get("X-Telegram-Bot-Api-Secret-Token") !== env.WEBHOOK_SECRET) {
        return new Response("forbidden", { status: 403 });
      }
      const update = await request.json().catch(() => null);
      // Answer Telegram at once; AI replies can take a few seconds and Telegram retries slow webhooks.
      const work = processUpdate(update, env).catch((e) => logError(env, "update", e));
      if (ctx?.waitUntil) ctx.waitUntil(work);
      else await work;
      return new Response("ok");
    }
    return new Response("not found", { status: 404 });
  },
  // Optional cron trigger: keeps 3X-UI clients in step with plans that changed
  // or ran out without the app asking for its list.
  async scheduled(_event, env, ctx) {
    const work = syncPanelsSweep(env).catch((e) => logError(env, "panels", e));
    if (ctx?.waitUntil) ctx.waitUntil(work);
    else await work;
  },
};

/**
 * The shared, unauthenticated VIP list (/vip, /vip.signed). In paid mode it must not hand out the paid
 * configs to anyone with the address, so by default it serves only VIP_LEGACY_CONFIGS (a separate list
 * for apps from before personal accounts) or nothing. Template links ({{uuid}}) are never served here.
 * The get/go mirrors forward to this Worker, so they inherit the same policy.
 */
export async function sharedVip(env, signed, now = Date.now()) {
  const policy = sharedVipPolicy(env);
  if (policy === "off") {
    return new Response("The shared VIP list is closed. Update MAXIMUS to use your personal VIP link.", { status: 410, headers: { "cache-control": "public, max-age=300" } });
  }
  if (policy === "open") {
    const sharedOnly = { ...env, __sharedOnly: true };
    return signed ? signedSubscription(sharedOnly, "vip", now) : subscription(sharedOnly, "vip");
  }
  // Legacy (old apps, expired users): FREE configs only, never VIP. An explicit legacy list wins;
  // otherwise the normal free list is served. Either way VIP links/credentials are filtered out.
  const explicit = [...lines(env.VIP_LEGACY_CONFIGS), ...(env.STORE ? lines(await env.STORE.get("vip_legacy_configs")) : [])];
  const configs = await withoutVip(env, explicit.length ? explicit : await collectConfigs({ ...env, MAX_CONFIGS: env.SUB_MAX || 300 }));
  return configListResponse(env, configs, signed, now);
}

function linkCredential(link) {
  const m = String(link).match(/^[a-z0-9]+:\/\/([^@/?#]+)@/i);
  if (m) return decodeURIComponent(m[1]);
  if (String(link).startsWith("vmess://")) {
    try { return String(JSON.parse(atob(String(link).slice(8).split("#")[0])).id || ""); } catch (_) { return ""; }
  }
  return "";
}

/** Drops every VIP link, template and any link reusing a VIP credential: the zero-leak filter. */
export async function withoutVip(env, configs) {
  const vip = await tierConfigs(env, "vip");
  const vipLinks = new Set(vip);
  const vipCreds = new Set(vip.map(linkCredential).filter(Boolean));
  return [...new Set(configs)].filter((l) => LINK.test(l) && !isTemplateLink(l) && !vipLinks.has(l) && !vipCreds.has(linkCredential(l)));
}

/** The free list with the zero-leak filter applied (expired VIP falls back to this). */
export async function freeConfigsSafe(env) {
  return withoutVip(env, await collectConfigs({ ...env, MAX_CONFIGS: env.SUB_MAX || 300 }));
}

async function configListResponse(env, configs, signed, now) {
  const payload = b64Lines(configs);
  if (!configs.length) return new Response(payload, { status: 503, headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "public, max-age=300", "profile-title": "MAXIMUS", "profile-update-interval": "6" } });
  if (!signed) return new Response(payload, { headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "public, max-age=300", "profile-title": "MAXIMUS", "profile-update-interval": "6" } });
  if (!env.OFFICIAL_SIGNING_KEY) return new Response("signing is not configured", { status: 503 });
  const manifest = JSON.stringify({ version: 1, id: "official-vip", sequence: now, expires: now + SIGNED_TTL_MS, sha256: await sha256Hex(payload), bytes: new TextEncoder().encode(payload).length, tier: "free" });
  const signature = await signManifest(manifest, env.OFFICIAL_SIGNING_KEY);
  return new Response(JSON.stringify({ manifest, signature, payload }), { headers: { "content-type": "application/json; charset=utf-8", "cache-control": "public, max-age=300" } });
}

/** In legacy mode the admin's KV VIP list is not read: only VIP_LEGACY_CONFIGS (and KV vip_legacy_configs). */
function legacyStore(env) {
  if (!env.STORE) return undefined;
  return {
    get: async (key, type) => (key === "vip_configs" ? env.STORE.get("vip_legacy_configs", type) : env.STORE.get(key, type)),
    put: async () => { throw new Error("read-only"); },
    delete: async () => { throw new Error("read-only"); },
  };
}

/**
 * The app's subscriptions as standard Base64. Free: everything the admin's links and free configs hold.
 * VIP: only the configs the admin added with /addvip.
 */
export async function subscription(env, tier = "free") {
  const vip = tier === "vip";
  const configs = vip
    ? (await tierConfigs(env, "vip")).filter((l) => LINK.test(l) && !(env.__sharedOnly && isTemplateLink(l)))
    : await collectConfigs({ ...env, MAX_CONFIGS: env.SUB_MAX || 300 });
  const bytes = new TextEncoder().encode(configs.join("\n"));
  let binary = "";
  for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
  const body = btoa(binary);
  return new Response(body, {
    status: configs.length ? 200 : 503,
    headers: {
      "content-type": "text/plain; charset=utf-8",
      "cache-control": "public, max-age=300",
      "profile-title": vip ? "MAXIMUS VIP" : "MAXIMUS",
      "profile-update-interval": "6",
    },
  });
}

/** How long a signed copy stays valid; mirrors must refresh their copy before it runs out. */
export const SIGNED_TTL_MS = 7 * 24 * 3_600_000;

/**
 * The subscription as one signed envelope: {manifest, signature, payload}. Built from a single snapshot,
 * so payload and signature always match, and any mirror can serve the file unchanged (the app checks
 * the signature, the subscription id, the SHA-256, the expiry and that the sequence never goes back).
 * Signed with OFFICIAL_SIGNING_KEY, an ECDSA P-256 private key in PKCS#8 PEM form (a Worker secret).
 */
export async function signedSubscription(env, tier = "free", now = Date.now()) {
  if (!env.OFFICIAL_SIGNING_KEY) return new Response("signing is not configured", { status: 503 });
  const plain = await subscription(env, tier);
  if (plain.status !== 200) return plain;
  const payload = await plain.text();
  const manifest = JSON.stringify({
    version: 1,
    id: tier === "vip" ? "official-vip" : "official-sub",
    sequence: now,
    expires: now + SIGNED_TTL_MS,
    sha256: await sha256Hex(payload),
    bytes: new TextEncoder().encode(payload).length,
  });
  const signature = await signManifest(manifest, env.OFFICIAL_SIGNING_KEY);
  return new Response(JSON.stringify({ manifest, signature, payload }), {
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "public, max-age=300" },
  });
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/** ECDSA P-256 / SHA-256 over the manifest's UTF-8 bytes, DER-encoded and Base64, as Java's SHA256withECDSA expects. */
export async function signManifest(manifest, pem) {
  const der = Uint8Array.from(atob(pem.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "")), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey("pkcs8", der, { name: "ECDSA", namedCurve: "P-256" }, false, ["sign"]);
  const raw = new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, key, new TextEncoder().encode(manifest)));
  let binary = "";
  for (const b of rawToDer(raw)) binary += String.fromCharCode(b);
  return btoa(binary);
}

/** WebCrypto returns r||s (64 bytes); DER is SEQUENCE { INTEGER r, INTEGER s }. */
function rawToDer(raw) {
  const int = (bytes) => {
    let i = 0;
    while (i < bytes.length - 1 && bytes[i] === 0) i++;
    let v = bytes.slice(i);
    if (v[0] & 0x80) v = Uint8Array.from([0, ...v]);
    return [0x02, v.length, ...v];
  };
  const body = [...int(raw.slice(0, 32)), ...int(raw.slice(32))];
  return Uint8Array.from([0x30, body.length, ...body]);
}

async function processUpdate(update, env) {
  const message = update?.message;
  if (message?.chat?.id && Array.isArray(message.photo) && message.photo.length && vipSalesOn(env)) {
    if (await receiptPhoto(message, env)) return;
  }
  if (message?.chat?.id && typeof message.text === "string") {
    return handle(message.chat.id, message.text.trim(), env, Date.now(), { messageId: message.message_id });
  }
  if (update?.callback_query) return onButton(update.callback_query, env);
}

// Telegram accepts only these characters in the webhook secret.
const SECRET_OK = /^[A-Za-z0-9_-]{1,256}$/;

function plain(text, statusCode = 200) {
  return new Response(text, { status: statusCode, headers: { "content-type": "text/plain; charset=utf-8" } });
}

async function setup(url, env) {
  if (!env.WEBHOOK_SECRET || url.searchParams.get("secret") !== env.WEBHOOK_SECRET) {
    return new Response("forbidden", { status: 403 });
  }
  if (!SECRET_OK.test(env.WEBHOOK_SECRET)) {
    return plain("WEBHOOK_SECRET may only contain letters, digits, _ and -. Telegram rejects anything else, " +
      "so the bot never receives messages. Change it in the Worker's settings, deploy, and open /setup again.", 400);
  }
  if (!env.BOT_TOKEN) return plain("BOT_TOKEN is not set in the Worker's settings.", 400);
  const res = await telegram(env, "setWebhook", {
    url: `${url.origin}/webhook`,
    secret_token: env.WEBHOOK_SECRET,
    allowed_updates: ["message", "callback_query"],
    drop_pending_updates: true,
  });
  await telegram(env, "setMyCommands", {
    commands: [
      { command: "configs", description: "Working configurations / کانفیگ‌ها" },
      { command: "sub", description: "Subscription addresses / لینک اشتراک" },
      { command: "app", description: "Download the app / دانلود برنامه" },
      { command: "help", description: "How to use / راهنما" },
    ],
  });
  if (env.ADMIN_ID) {
    // The admin's own chat also lists the management commands and opens the panel from the menu button.
    const chatId = Number(String(env.ADMIN_ID).trim());
    await telegram(env, "setMyCommands", {
      scope: { type: "chat", chat_id: chatId },
      commands: ADMIN_MENU.map(([command, description]) => ({ command: command.slice(1), description })),
    });
    await telegram(env, "setChatMenuButton", { chat_id: chatId, menu_button: { type: "web_app", text: "Admin", web_app: { url: `${url.origin}/admin` } } });
  }
  if (env.STORE) await env.STORE.put("origin", url.origin);
  return new Response(JSON.stringify(res), { headers: { "content-type": "application/json" } });
}

/** What is set up, and Telegram's own view of the webhook. Never shows a secret. */
async function status(url, env) {
  if (!env.WEBHOOK_SECRET || url.searchParams.get("secret") !== env.WEBHOOK_SECRET) {
    return new Response("forbidden", { status: 403 });
  }
  const info = env.BOT_TOKEN ? await telegram(env, "getWebhookInfo", {}) : null;
  const hook = info?.result || {};
  const body = {
    bot_token: Boolean(env.BOT_TOKEN),
    bot_token_accepted: info ? info.ok === true : false,
    webhook_secret_valid: SECRET_OK.test(env.WEBHOOK_SECRET),
    admin_id: Boolean(env.ADMIN_ID),
    storage_bound: Boolean(env.STORE),
    ai_key: Boolean(await aiKey(env)),
    ai_model: await aiModel(env),
    webhook_registered: hook.url === `${url.origin}/webhook`,
    pending_updates: hook.pending_update_count ?? null,
    last_error: hook.last_error_message || null,
    last_error_at: hook.last_error_date ? new Date(hook.last_error_date * 1000).toISOString() : null,
  };
  return new Response(JSON.stringify(body, null, 2), { headers: { "content-type": "application/json" } });
}

const ADMIN_MENU = [
  ["/admin", "Admin help"],
  ["/list", "Overview of everything"],
  ["/addfree", "Add free configs"],
  ["/listfree", "Show free configs"],
  ["/delfree", "Delete free configs by number"],
  ["/clearfree", "Delete all free configs"],
  ["/addvip", "Add VIP configs"],
  ["/listvip", "Show VIP configs"],
  ["/delvip", "Delete VIP configs by number"],
  ["/clearvip", "Delete all VIP configs"],
  ["/vipstats", "VIP accounts, devices and today's active"],
  ["/gencode", "Create VIP activation codes"],
  ["/revoke", "Block a VIP account or revoke a code"],
  ["/unrevoke", "Unblock a VIP account"],
  ["/sales", "VIP sales status"],
  ["/addsub", "Add a free subscription link"],
  ["/editsub", "Replace a subscription link"],
  ["/delsub", "Delete a subscription link"],
  ["/ai", "AI assistant status"],
  ["/setkey", "Save the Gemini API key"],
  ["/delkey", "Remove the Gemini API key"],
  ["/model", "Show or change the Gemini model"],
  ["/reset", "Forget the AI conversation"],
  ["/panel", "Open the admin panel"],
  ["/statusfree", "Published free list status"],
  ["/refreshfree", "Rebuild the free list now"],
  ["/sources", "Free list sources"],
  ["/health", "Bot and free list health"],
  ["/iranstatus", "What is known about Iran"],
  ["/diagnostics", "Recent problems"],
];
// /addconfig and /clearconfigs are the older names of /addfree and /clearfree.
const ALIASES = { "/addconfig": "/addfree", "/clearconfigs": "/clearfree" };
const ADMIN_COMMANDS = [...ADMIN_MENU.map(([c]) => c), ...Object.keys(ALIASES)];
// KV keys and variables per tier. "configs" keeps the free list saved by older versions.
const TIERS = {
  free: { key: "configs", env: "CONFIGS", label: "Free" },
  vip: { key: "vip_configs", env: "VIP_CONFIGS", label: "VIP" },
};
const MAX_STORED = 200;

export async function handle(chatId, text, env, now = Date.now(), meta = {}) {
  const command = text.split(/[\s@]/)[0].toLowerCase();
  if (ADMIN_COMMANDS.includes(command)) return admin(chatId, command, text, env, meta);
  if (command === "/buy") return buyCommand(chatId, env, text.split(/\s+/)[1] || "");
  if (command === "/gift") return buyCommand(chatId, env, text.split(/\s+/)[1] || "", true);
  if (command === "/giftcode") return buyCommand(chatId, env, "unbound", true);
  if (vipSalesOn(env) && /^[0-9a-fA-F]{32}$/.test(text.trim()) && env.STORE && (await env.STORE.get(`await_buy_account:${chatId}`))) {
    const gift = (await env.STORE.get(`await_buy_gift:${chatId}`)) === "1";
    return buyCommand(chatId, env, text.trim(), gift);
  }
  if (command === "/paid") return cryptoPaid(chatId, text.split(/\s+/)[1] || "", env, now);
  if (vipSalesOn(env) && /^[0-9a-fA-F]{64}$/.test(text.trim().replace(/^0x/i, "")) && !isAdmin(env, chatId)) {
    return cryptoPaid(chatId, text.trim(), env, now);
  }
  // The admin can simply write; everyone else gets the fixed commands.
  if (!command.startsWith("/") && isAdmin(env, chatId)) {
    // /setkey tapped from the menu arrives without the key: the next message is the key.
    if (env.STORE && (await env.STORE.get("await_key"))) {
      await env.STORE.delete("await_key");
      return aiCommand(chatId, "/setkey", [text.trim()], env, meta);
    }
    return aiChat(chatId, text, env);
  }
  if (!["/start", "/help", "/sub", "/configs", "/app", "/buy"].includes(command)) {
    return send(env, chatId, helpText(env));
  }
  if (limited(chatId, now)) {
    return send(env, chatId, "Too many requests, try again in a minute.\nدرخواست زیاد است، یک دقیقه دیگر دوباره امتحان کنید.");
  }
  if (command === "/sub") {
    const subs = await subUrls(env);
    if (subs.length === 0) return send(env, chatId, "No subscription is published yet.\nهنوز اشتراکی منتشر نشده است.");
    const all = [...new Set(subs.flatMap((s) => [s, ...gitHubMirrors(s)]))];
    return sendChunks(env, chatId, "Add one of these in MAXIMUS → Subscriptions (paste them all: the rest become mirrors).\n" +
      "یکی از این‌ها را در بخش اشتراک‌ها اضافه کنید (همه را با هم بچسبانید تا بقیه پشتیبان شوند).", all);
  }
  if (command === "/configs") {
    const configs = await collectConfigs(env);
    if (configs.length === 0) return send(env, chatId, "No configuration could be fetched right now. Try /sub.\nالان کانفیگی در دسترس نیست. /sub را امتحان کنید.");
    return sendChunks(env, chatId, "Copy all, then in MAXIMUS tap + → Paste.\nهمه را کپی کنید و در برنامه + ← چسباندن را بزنید.", configs);
  }
  if (command === "/app") {
    return send(env, chatId, env.APP_URL ? `Download: ${env.APP_URL}` : "The download link is not set yet.");
  }
  return send(env, chatId, helpText(env));
}

function helpText(env = {}) {
  return [
    "MAXIMUS VPN",
    "/configs: working configurations to paste into the app",
    "/sub: subscription addresses with mirrors",
    "/app: download the app",
    ...(vipSalesOn(env) ? ["/buy: buy VIP / خرید VIP", "/gift: buy VIP for a friend / خرید VIP برای دوست"] : []),
    "",
    "/configs: کانفیگ‌های آماده برای چسباندن در برنامه",
    "/sub: لینک‌های اشتراک با آدرس‌های پشتیبان",
    "/app: دانلود برنامه",
  ].join("\n");
}

export async function collectConfigs(env, fetchImpl = env.fetchImpl || fetch) {
  const max = Number(env.MAX_CONFIGS || 20);
  const out = [...(await extraConfigs(env)).filter((l) => LINK.test(l))];
  for (const sub of await subUrls(env)) {
    if (out.length >= max) break;
    for (const source of [sub, ...gitHubMirrors(sub)]) {
      try {
        const res = await fetchImpl(source, { headers: { "User-Agent": "Maximus-VPN-Bot/1.0" }, cf: { cacheTtl: 300 } });
        if (!res.ok) continue;
        const found = extractLinks(await res.text());
        if (found.length === 0) continue;
        out.push(...found);
        break;
      } catch (_) {
        // next source
      }
    }
  }
  return [...new Set(out)].slice(0, max);
}

export function extractLinks(body) {
  let text = body.trim();
  if (!text.includes("://")) {
    try {
      text = new TextDecoder().decode(Uint8Array.from(atob(text.replace(/\s+/g, "")), (c) => c.charCodeAt(0)));
    } catch (_) {
      return [];
    }
  }
  return text.split(/\r?\n/).map((l) => l.trim()).filter((l) => LINK.test(l));
}

/** The same mirrors the app derives (SubscriptionSources.derivedMirrors). */
export function gitHubMirrors(url) {
  let u;
  try { u = new URL(url); } catch (_) { return []; }
  if (u.protocol !== "https:" || u.search) return [];
  const p = u.pathname.split("/").filter(Boolean);
  const file = (owner, repo, rest) => {
    if (rest.length >= 4 && rest[0] === "refs" && (rest[1] === "heads" || rest[1] === "tags")) return [owner, repo, rest[2], rest.slice(3).join("/")];
    if (rest.length >= 2) return [owner, repo, rest[0], rest.slice(1).join("/")];
    return null;
  };
  let f = null;
  if (u.hostname === "raw.githubusercontent.com" && p.length >= 4) f = file(p[0], p[1], p.slice(2));
  else if (u.hostname === "github.com" && p.length >= 5 && (p[2] === "raw" || p[2] === "blob")) f = file(p[0], p[1], p.slice(3));
  else if (u.hostname.endsWith("jsdelivr.net") && p.length >= 4 && p[0] === "gh" && p[2].includes("@")) {
    const [repo, ref] = p[2].split("@");
    if (ref) f = [p[1], repo, ref, p.slice(3).join("/")];
  }
  if (!f) return [];
  const [o, r, ref, path] = f;
  return [
    `https://raw.githubusercontent.com/${o}/${r}/${ref}/${path}`,
    `https://cdn.jsdelivr.net/gh/${o}/${r}@${ref}/${path}`,
    `https://fastly.jsdelivr.net/gh/${o}/${r}@${ref}/${path}`,
    `https://gcore.jsdelivr.net/gh/${o}/${r}@${ref}/${path}`,
    `https://testingcf.jsdelivr.net/gh/${o}/${r}@${ref}/${path}`,
    `https://cdn.statically.io/gh/${o}/${r}@${ref}/${path}`,
    `https://raw.githack.com/${o}/${r}/${ref}/${path}`,
  ].filter((m) => m !== url);
}

async function stored(env, key) {
  if (!env.STORE) return [];
  return lines(await env.STORE.get(key));
}

async function subUrls(env) {
  return [...new Set([...lines(env.SUB_URLS), ...(await stored(env, "subs"))])];
}

async function extraConfigs(env) {
  return tierConfigs(env, "free");
}

async function tierConfigs(env, tier) {
  const t = TIERS[tier];
  return [...new Set([...lines(env[t.env]), ...(await stored(env, t.key))])];
}

/** "1. VLESS · Germany fast · 203.0.113.7:443" for the admin lists. */
export function describe(link, n) {
  const scheme = link.slice(0, link.indexOf("://")).toUpperCase();
  let name = "";
  let host = "";
  if (scheme === "VMESS") {
    try {
      const j = JSON.parse(atob(link.slice(8).split("#")[0]));
      name = j.ps || "";
      host = j.add ? `${j.add}:${j.port}` : "";
    } catch (_) {}
  } else {
    const hash = link.indexOf("#");
    if (hash >= 0) {
      try { name = decodeURIComponent(link.slice(hash + 1)); } catch (_) { name = link.slice(hash + 1); }
    }
    const m = link.match(/^[a-z0-9]+:\/\/(?:[^@/?#]*@)?([^/?#]+)/i);
    host = m ? m[1] : "";
  }
  return `${n}. ${scheme}${name ? ` · ${name.slice(0, 40)}` : ""}${host ? ` · ${host}` : ""}`;
}

/** "2 5-7" → [2, 5, 6, 7], keeping only 1..max. */
export function pickNumbers(args, max) {
  const out = new Set();
  for (const a of args) {
    const m = a.match(/^(\d+)(?:-(\d+))?$/);
    if (!m) continue;
    const from = Number(m[1]);
    const to = Number(m[2] || m[1]);
    for (let n = Math.min(from, to); n <= Math.max(from, to) && n <= max; n++) if (n >= 1) out.add(n);
  }
  return [...out];
}

async function tierCommand(chatId, action, tier, text, args, env) {
  const t = TIERS[tier];
  const current = await stored(env, t.key);
  if (action === "add") {
    const found = extractLinks(text.split(/\s+/).slice(1).join("\n"));
    if (found.length === 0) return send(env, chatId, `Usage: /add${tier} vless://... (one or more links, one per line)`);
    const next = [...new Set([...current, ...found])].slice(-MAX_STORED);
    await env.STORE.put(t.key, next.join("\n"));
    const added = next.length - current.length;
    return send(env, chatId, `${t.label}: ${added} added, ${next.length} in total. Apps pick it up on their next refresh.`);
  }
  if (action === "list") {
    if (current.length === 0) return send(env, chatId, `No ${t.label} configs yet. Add some with /add${tier}.`);
    return sendChunks(env, chatId, `${t.label} configs (${current.length}). Delete with /del${tier} N (for example /del${tier} 2 5-7).`,
      current.map((l, i) => describe(l, i + 1)));
  }
  if (action === "del") {
    const numbers = pickNumbers(args, current.length);
    if (numbers.length === 0) return send(env, chatId, `Usage: /del${tier} N (numbers from /list${tier}, for example 2 5-7)`);
    return confirm(env, chatId, { kind: "del", tier, numbers });
  }
  if (action === "clear") {
    if (current.length === 0) return send(env, chatId, `There are no ${t.label} configs.`);
    return confirm(env, chatId, { kind: "clear", tier });
  }
}

// ---------------------------------------------------------------- changes that delete something

/** One line per item an operation would remove, for the confirmation message. */
async function describeOp(env, op) {
  if (op.kind === "refresh") return ["The free list is rebuilt on GitHub now. The current list stays until the new one is published."];
  if (op.kind === "delsub") {
    const subs = await stored(env, "subs");
    return op.numbers.filter((n) => n <= subs.length).map((n) => `${n}. ${hostOf(subs[n - 1])}`);
  }
  const t = TIERS[op.tier];
  const current = await stored(env, t.key);
  const numbers = op.kind === "clear" ? current.map((_, i) => i + 1) : op.numbers.filter((n) => n <= current.length);
  return numbers.map((n) => describe(current[n - 1], n));
}

function opTitle(op) {
  if (op.kind === "refresh") return "Rebuild the free list now?";
  if (op.kind === "delsub") return "Delete these subscription links?";
  const label = TIERS[op.tier].label;
  return op.kind === "clear" ? `Delete ALL ${label} configs?` : `Delete these ${label} configs?`;
}

/** Asks with Yes/No buttons; the change waits in storage for 10 minutes. */
async function confirm(env, chatId, op) {
  const items = await describeOp(env, op);
  if (items.length === 0) return send(env, chatId, "Nothing matches those numbers. Check the list first.");
  const id = Math.random().toString(36).slice(2, 10);
  await env.STORE.put("pending", JSON.stringify({ id, op, at: Date.now() }));
  const shown = items.length > 30 ? [...items.slice(0, 30), `… and ${items.length - 30} more`] : items;
  await send(env, chatId, {
    text: `${opTitle(op)}\n\n${shown.join("\n")}`,
    reply_markup: { inline_keyboard: [[{ text: op.kind === "refresh" ? "Yes, rebuild" : "Yes, delete", callback_data: `ok:${id}` }, { text: "No", callback_data: `no:${id}` }]] },
  });
  return items;
}

async function runOp(env, op) {
  if (op.kind === "refresh") return (await dispatchRefresh(env)).message;
  if (op.kind === "delsub") {
    const subs = await stored(env, "subs");
    const next = subs.filter((_, i) => !op.numbers.includes(i + 1));
    await env.STORE.put("subs", next.join("\n"));
    return `Deleted ${subs.length - next.length}. ${next.length} subscription link(s) left.`;
  }
  const t = TIERS[op.tier];
  const current = await stored(env, t.key);
  const next = op.kind === "clear" ? [] : current.filter((_, i) => !op.numbers.includes(i + 1));
  await env.STORE.put(t.key, next.join("\n"));
  return `${t.label}: ${current.length - next.length} deleted, ${next.length} left.` +
    (next.length ? ` Numbers have shifted, check /list${op.tier}.` : "");
}

const BUTTON_COMMANDS = ["/list", "/listfree", "/listvip", "/ai", "/admin", "/statusfree", "/health"];

export async function onButton(query, env) {
  const chatId = query.message?.chat?.id;
  if (String(query.data || "").startsWith("buy:")) return buyCallback(query, env);
  if (String(query.data || "").startsWith("sale:")) return saleCallback(query, env);
  await telegram(env, "answerCallbackQuery", { callback_query_id: query.id });
  const data = String(query.data || "");
  if (data === "admin:code1m") {
    // One tap in the admin menu mints a single-use 1-month VIP code for the admin alone.
    // Both the pressing account and the chat must be the admin's private chat, so the
    // code can never be created by a normal user or delivered into a group.
    if (!chatId || !isAdmin(env, query.from?.id) || !isAdmin(env, chatId)) return;
    return salesAdmin(chatId, "/gencode", ["vip_1m", "1"], env);
  }
  if (!chatId || !isAdmin(env, query.from?.id) || !env.STORE) return;
  if (data.startsWith("cmd:") && BUTTON_COMMANDS.includes(data.slice(4))) return admin(chatId, data.slice(4), data.slice(4), env);
  const m = data.match(/^(ok|no):(\w+)$/);
  if (!m) return;
  const pending = JSON.parse((await env.STORE.get("pending")) || "null");
  const fresh = pending && pending.id === m[2] && Date.now() - pending.at < 10 * 60_000;
  await telegram(env, "editMessageReplyMarkup", { chat_id: chatId, message_id: query.message.message_id, reply_markup: { inline_keyboard: [] } });
  if (!fresh) return send(env, chatId, "That question has expired. Ask again.");
  await env.STORE.delete("pending");
  if (m[1] === "no") return send(env, chatId, pending.op.kind === "refresh" ? "Cancelled. Nothing was started." : "Cancelled. Nothing was deleted.");
  return send(env, chatId, await runOp(env, pending.op));
}

function isAdmin(env, id) {
  return Boolean(env.ADMIN_ID) && String(id) === String(env.ADMIN_ID).trim();
}

function hostOf(url) {
  try { return new URL(url).hostname; } catch (_) { return "link"; }
}

function adminHelp() {
  return ["Admin commands", "",
    "Free (everyone, MAXIMUS subscription):",
    "/addfree LINKS · /listfree · /delfree N · /clearfree", "",
    "VIP (the app's VIP section, MAXIMUS VIP subscription):",
    "/addvip LINKS · /listvip · /delvip N · /clearvip", "/vipstats: VIP accounts, devices and today's active",
    "/gencode vip_1m|vip_3m [count] · /revoke <account_id>|code <code> · /unrevoke <account_id> · /sales",
    "Or tap the green button below to get your own 1-month VIP activation code.", "",
    "Free subscription links:",
    "/addsub URL · /editsub N URL · /delsub N", "",
    "/list shows everything. N can be several numbers or a range: /delvip 2 5-7", "",
    "Published free list: /statusfree · /sources · /iranstatus · /refreshfree",
    "Bot: /health · /diagnostics · /panel (admin panel)", "",
    "AI assistant (Gemini): /setkey KEY · /delkey · /model · /ai · /reset",
    "With a key saved, just write what you want, for example: add these to VIP, or delete the German free servers."].join("\n");
}

const ADMIN_BUTTONS = {
  inline_keyboard: [
    [{ text: "🎟 Get 1-month VIP code", callback_data: "admin:code1m", style: "success" }],
    [{ text: "Overview", callback_data: "cmd:/list" }, { text: "Free list", callback_data: "cmd:/listfree" }],
    [{ text: "VIP list", callback_data: "cmd:/listvip" }, { text: "AI status", callback_data: "cmd:/ai" }],
    [{ text: "Free list status", callback_data: "cmd:/statusfree" }, { text: "Health", callback_data: "cmd:/health" }],
  ],
};

async function admin(chatId, command, text, env, meta = {}) {
  if (!isAdmin(env, chatId)) return send(env, chatId, helpText());
  if (command === "/vipstats") return send(env, chatId, await vipStatsText(env));
  if (["/gencode", "/revoke", "/unrevoke", "/sales"].includes(command)) {
    return salesAdmin(chatId, command, text.split(/\s+/).slice(1).filter(Boolean), env);
  }
  if (!env.STORE) return send(env, chatId, "Add a KV namespace binding named STORE to the Worker first.");
  command = ALIASES[command] || command;
  const args = text.split(/\s+/).slice(1).filter(Boolean);
  if (command === "/admin") return send(env, chatId, { text: adminHelp(), reply_markup: ADMIN_BUTTONS });
  if (["/ai", "/setkey", "/delkey", "/model", "/reset"].includes(command)) return aiCommand(chatId, command, args, env, meta);
  if (["/statusfree", "/sources", "/iranstatus", "/health", "/diagnostics"].includes(command)) return opsCommand(chatId, command, env);
  if (command === "/refreshfree") return confirm(env, chatId, { kind: "refresh" });
  if (command === "/panel") {
    const origin = await env.STORE.get("origin");
    if (!origin) return send(env, chatId, "Open /setup once in the browser first, so the bot knows its own address.");
    return send(env, chatId, { text: "MAXIMUS admin panel. Only your Telegram account can use it.", reply_markup: { inline_keyboard: [[{ text: "Open admin panel", web_app: { url: `${origin}/admin` } }]] } });
  }
  const tiered = command.match(/^\/(add|list|del|clear)(free|vip)$/);
  if (tiered) return tierCommand(chatId, tiered[1], tiered[2], text, args, env);
  if (command === "/list") {
    const subs = await stored(env, "subs");
    const free = await stored(env, TIERS.free.key);
    const vip = await stored(env, TIERS.vip.key);
    const numbered = subs.map((u, i) => `${i + 1}. ${u}`).join("\n") || "none";
    return send(env, chatId, `Free subscription links (${subs.length}):\n${numbered}\n\n` +
      `Free configs: ${free.length} (/listfree)\nVIP configs: ${vip.length} (/listvip)\n\nAll commands: /admin`);
  }
  if (command === "/addsub") {
    const urls = args.filter((a) => /^https:\/\/\S+$/i.test(a));
    if (urls.length === 0) return send(env, chatId, "Usage: /addsub https://...");
    const next = [...new Set([...(await stored(env, "subs")), ...urls])];
    await env.STORE.put("subs", next.join("\n"));
    return send(env, chatId, `Saved. ${next.length} subscription(s). Apps pick it up on their next refresh.`);
  }
  if (command === "/editsub") {
    const current = await stored(env, "subs");
    const n = Number(args[0]);
    if (!Number.isInteger(n) || n < 1 || n > current.length || !/^https:\/\/\S+$/i.test(args[1] || "")) {
      return send(env, chatId, "Usage: /editsub N https://... (N from /list)");
    }
    current[n - 1] = args[1];
    await env.STORE.put("subs", [...new Set(current)].join("\n"));
    return send(env, chatId, `Subscription ${n} replaced.`);
  }
  if (command === "/delsub") {
    const current = await stored(env, "subs");
    const numbers = [...new Set([...pickNumbers(args, current.length), ...current.map((u, i) => (args.includes(u) ? i + 1 : 0)).filter(Boolean)])];
    if (numbers.length === 0) return send(env, chatId, "Usage: /delsub N (from /list) or /delsub https://...");
    return confirm(env, chatId, { kind: "delsub", numbers });
  }
  return send(env, chatId, adminHelp());
}

// ---------------------------------------------------------------- AI assistant (admin only)

const DEFAULT_MODEL = "gemini-3.8-flash";
const GEMINI = "https://generativelanguage.googleapis.com/v1beta/models";
const HISTORY_TURNS = 12;
const MAX_TOOL_ROUNDS = 6;

// ---- The Gemini key: stored only encrypted (AES-GCM) in KV, never shown, logged or sent to a page.
// The encryption key comes from the KEY_ENCRYPTION_SECRET secret (or, without it, from BOT_TOKEN),
// so a copy of the KV data alone does not reveal the Gemini key.
const KEY_ENC = "gemini_key_enc";
const KEY_META = "gemini_key_meta";
const LEGACY_KEY = "gemini_key";
const KEY_FORMAT = /^(?:AQ\.[A-Za-z0-9_-]{17,197}|[A-Za-z0-9_-]{20,200})$/;

/**
 * A pasted key often carries characters nobody can see: spaces or line breaks from copying, and on
 * phones set to Persian or Arabic, direction marks (U+200E/U+200F and friends) or zero-width spaces.
 * They are removed before the key is checked, so only real typos are refused.
 */
export function cleanKey(raw) {
  return String(raw || "").replace(/[\s\u00AD\u061C\u180E\u200B-\u200F\u202A-\u202E\u2060-\u2064\u2066-\u206F\uFEFF"'`]/g, "");
}

/** Why a cleaned key was refused, without repeating any of it. */
function keyProblem(key) {
  if (!key) return "The key field was empty. Paste the key and press Save again.";
  if (key.length < 20) return `That is only ${key.length} characters; a Gemini API key from AI Studio is commonly an AQ. auth key or an older AIza standard key.`;
  if (key.length > 200) return `That is ${key.length} characters, longer than a supported Gemini API key. Copy only the complete key from AI Studio.`;
  return "The key contains unsupported characters. Gemini Auth keys start with AQ. (a dot after AQ); older standard keys may start with AIza. Copy the complete key from aistudio.google.com.";
}
const utf8 = new TextEncoder();

function b64(bytes) {
  let s = "";
  for (const b of new Uint8Array(bytes)) s += String.fromCharCode(b);
  return btoa(s);
}

function unb64(s) {
  return Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
}

async function sealingKey(env) {
  const secret = env.KEY_ENCRYPTION_SECRET || env.BOT_TOKEN;
  if (!secret) throw new Error("no encryption secret");
  const base = await crypto.subtle.importKey("raw", utf8.encode(secret), "HKDF", false, ["deriveKey"]);
  return crypto.subtle.deriveKey(
    { name: "HKDF", hash: "SHA-256", salt: utf8.encode("maximus-gemini-key"), info: utf8.encode("v1") },
    base, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
}

export async function seal(env, text) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: utf8.encode(KEY_ENC) }, await sealingKey(env), utf8.encode(text));
  return `v1.${b64(iv)}.${b64(ct)}`;
}

export async function unseal(env, sealed) {
  const [v, iv, ct] = String(sealed).split(".");
  if (v !== "v1" || !iv || !ct) throw new Error("unknown format");
  const pt = await crypto.subtle.decrypt({ name: "AES-GCM", iv: unb64(iv), additionalData: utf8.encode(KEY_ENC) }, await sealingKey(env), unb64(ct));
  return new TextDecoder().decode(pt);
}

async function readMeta(env) {
  return JSON.parse((env.STORE && (await env.STORE.get(KEY_META))) || "{}");
}

async function saveKey(env, key) {
  await env.STORE.put(KEY_ENC, await seal(env, key));
  await env.STORE.put(KEY_META, JSON.stringify({ last4: key.slice(-4), savedAt: Date.now() }));
  await env.STORE.delete(LEGACY_KEY);
}

async function deleteKey(env) {
  await env.STORE.delete(KEY_ENC);
  await env.STORE.delete(KEY_META);
  await env.STORE.delete(LEGACY_KEY);
}

/** The saved key: "" when none, null when it can no longer be decrypted (the secret changed). */
async function savedKey(env) {
  if (!env.STORE) return "";
  // Older versions stored the key as plain text: encrypt it and remove the plain copy.
  const legacy = await env.STORE.get(LEGACY_KEY);
  if (legacy) {
    await saveKey(env, legacy);
    return legacy;
  }
  const sealed = await env.STORE.get(KEY_ENC);
  if (!sealed) return "";
  try { return await unseal(env, sealed); } catch (_) { return null; }
}

/** The key saved from Telegram or the panel wins, so saving always takes effect; the GEMINI_API_KEY secret is the fallback. */
async function aiKey(env) {
  return (await savedKey(env)) || env.GEMINI_API_KEY || "";
}

/** What anyone may see about the key: whether it is set, where from, and its last four characters. */
export async function keyStatus(env) {
  const saved = await savedKey(env);
  const meta = await readMeta(env);
  const key = saved || env.GEMINI_API_KEY || "";
  return {
    configured: Boolean(key),
    source: saved ? "saved" : key ? "cloudflare-secret" : null,
    mask: key ? `••••${saved ? meta.last4 || key.slice(-4) : key.slice(-4)}` : null,
    unreadable: saved === null,
    encryption: env.KEY_ENCRYPTION_SECRET ? "KEY_ENCRYPTION_SECRET" : "derived from BOT_TOKEN",
    validatedAt: meta.validatedAt || null,
    valid: meta.valid ?? null,
    message: meta.message || null,
    model: await aiModel(env),
    modelChecked: meta.modelChecked || null,
  };
}

async function aiModel(env) {
  return (env.STORE && (await env.STORE.get("gemini_model"))) || env.GEMINI_MODEL || DEFAULT_MODEL;
}

/** "Gemini 3.8 Flash" or "models/gemini-3.8-flash" → "gemini-3.8-flash". */
export function normalizeModel(name) {
  return String(name || "").trim().toLowerCase().replace(/^models\//, "").replace(/\s+/g, "-");
}

/** Google's model list for a key: proves the key works and says which models it may use. */
async function listModels(env, key) {
  const fetchImpl = env.fetchImpl || fetch;
  const models = [];
  let page = "";
  for (let i = 0; i < 5; i++) {
    let res;
    try {
      res = await fetchImpl(`${GEMINI}?pageSize=1000${page ? `&pageToken=${encodeURIComponent(page)}` : ""}`, { headers: { "x-goog-api-key": key } });
    } catch (_) {
      return { ok: false, message: "Could not reach Google. Try again in a moment." };
    }
    const body = await res.json().catch(() => ({}));
    if (!res.ok) return { ok: false, status: res.status, message: geminiError(res.status, body) };
    for (const m of body.models || []) {
      if (!(m.supportedGenerationMethods || []).includes("generateContent")) continue;
      models.push({ id: normalizeModel(m.name), name: String(m.displayName || m.name).slice(0, 60) });
    }
    page = body.nextPageToken || "";
    if (!page) break;
  }
  return { ok: true, models };
}

/** Checks the key with Google and records the result (time, yes/no, message) next to it. */
export async function validateKey(env) {
  const key = await aiKey(env);
  if (!key) return { ok: false, message: "No key is configured." };
  const r = await listModels(env, key);
  const model = await aiModel(env);
  const meta = await readMeta(env);
  meta.validatedAt = Date.now();
  meta.valid = r.ok;
  meta.message = r.ok ? "Google accepted the key." : r.message;
  if (r.ok) meta.modelChecked = r.models.some((m) => m.id === model) ? "available" : "unavailable";
  await env.STORE.put(KEY_META, JSON.stringify(meta));
  if (r.ok) await env.STORE.put("gemini_models", JSON.stringify(r.models.slice(0, 200)));
  return { ...r, model, modelAvailable: r.ok ? meta.modelChecked === "available" : null };
}

/** Changes the model only when Google lists it for this key. Never substitutes another one. */
export async function setModel(env, raw) {
  const id = normalizeModel(raw);
  if (!/^gemini-[a-z0-9.-]{2,60}$/.test(id)) return { ok: false, message: "Model names look like gemini-3.8-flash." };
  const key = await aiKey(env);
  if (!key) return { ok: false, message: "Save a key first: the model is checked against Google's list for that key." };
  const r = await listModels(env, key);
  if (!r.ok) return { ok: false, message: r.message };
  if (!r.models.some((m) => m.id === id)) {
    const flash = r.models.map((m) => m.id).filter((m) => m.includes("flash")).slice(0, 6);
    return { ok: false, message: `Google does not offer ${id} for this key. The model was not changed.${flash.length ? ` Available, for example: ${flash.join(", ")}` : ""}` };
  }
  await env.STORE.put("gemini_model", id);
  await env.STORE.put("gemini_models", JSON.stringify(r.models.slice(0, 200)));
  const meta = await readMeta(env);
  meta.modelChecked = "available";
  await env.STORE.put(KEY_META, JSON.stringify(meta));
  await activity(env, `Gemini model set to ${id}`);
  return { ok: true, model: id };
}

/** Saves a new key encrypted and checks it with Google straight away. */
export async function storeKey(env, key) {
  key = cleanKey(key);
  if (!KEY_FORMAT.test(key)) return { ok: false, message: keyProblem(key) };
  await saveKey(env, key);
  await activity(env, "Gemini key saved");
  const v = await validateKey(env);
  return { ok: true, valid: v.ok, message: v.message || (v.ok ? "Google accepted the key." : ""), modelAvailable: v.modelAvailable, model: v.model };
}

async function aiCommand(chatId, command, args, env, meta) {
  if (command === "/setkey") {
    // The key must not stay in the chat history: delete the admin's message first.
    if (meta.messageId) await telegram(env, "deleteMessage", { chat_id: chatId, message_id: meta.messageId });
    if (!args[0]) {
      await env.STORE.put("await_key", "1", { expirationTtl: 300 });
      return send(env, chatId, "Send the Gemini API key as your next message. I will delete it from the chat right away.");
    }
    const r = await storeKey(env, args[0]);
    if (!r.ok) return send(env, chatId, `${r.message} Send /setkey followed by the key.`);
    const mask = (await keyStatus(env)).mask;
    return send(env, chatId, `Key saved encrypted (${mask}) and your message deleted. ` +
      (r.valid ? `Google accepted it${r.modelAvailable === false ? `, but model ${r.model} is not available for it: pick another with /model` : `; model ${r.model} is available`}. Now just write what you want, for example: show the VIP list.`
        : `Google did not accept it yet: ${r.message}`));
  }
  if (command === "/delkey") {
    await deleteKey(env);
    await activity(env, "Gemini key deleted");
    return send(env, chatId, env.GEMINI_API_KEY ? "Saved key removed. The GEMINI_API_KEY secret in Cloudflare is used instead; delete it there to turn the assistant off." : "Key removed. The AI assistant is off.");
  }
  if (command === "/model") {
    if (args[0]) {
      const r = await setModel(env, args.join(" "));
      if (!r.ok) return send(env, chatId, r.message);
    }
    return send(env, chatId, `Model: ${await aiModel(env)}${args[0] ? " (checked with Google)" : `\nChange it with /model NAME (default ${DEFAULT_MODEL}).`}`);
  }
  if (command === "/reset") {
    await env.STORE.delete("ai_history");
    return send(env, chatId, "Conversation forgotten.");
  }
  const s = await keyStatus(env);
  if (s.unreadable) return send(env, chatId, "The saved key can no longer be decrypted (BOT_TOKEN or KEY_ENCRYPTION_SECRET changed). Save it again with /setkey.");
  return send(env, chatId, s.configured
    ? `AI assistant: on (key ${s.mask}${s.source === "cloudflare-secret" ? ", from the Cloudflare secret" : ", stored encrypted"}), model ${s.model}.` +
      (s.validatedAt ? `\nLast check: ${s.valid ? "accepted" : "rejected"} ${new Date(s.validatedAt).toISOString().slice(0, 16).replace("T", " ")} UTC.` : "") +
      "\nWrite normally to manage configs. Config links are hidden from Gemini. Gemini only suggests; deleting always needs your Yes."
    : "AI assistant: off. Send /setkey followed by your Gemini API key to turn it on.");
}

/**
 * Replaces config links and web addresses with [LINK1], [URL1]... so Gemini never sees servers or
 * subscription addresses. The tools turn the placeholders back into the real links.
 */
export function redact(text) {
  const refs = {};
  let links = 0;
  let urls = 0;
  const out = text
    .replace(/\b(?:vless|vmess|trojan|ss|hysteria2|hy2|wireguard|tuic):\/\/\S+/gi, (m) => { const k = `LINK${++links}`; refs[k] = m; return `[${k}]`; })
    .replace(/\bhttps?:\/\/\S+/gi, (m) => { const k = `URL${++urls}`; refs[k] = m; return `[${k}]`; });
  return { text: out, refs };
}

const TIER_ARG = { type: "string", enum: ["free", "vip"], description: "free = everyone (MAXIMUS subscription), vip = the app's VIP section" };
const NUMBERS_ARG = { type: "array", items: { type: "integer" }, description: "Item numbers as shown by the list tool" };
const TOOLS = [{
  functionDeclarations: [
    { name: "get_overview", description: "Counts of free configs, VIP configs and subscription links.", parameters: { type: "object", properties: {} } },
    { name: "list_configs", description: "Numbered configs of one tier with protocol and display name.", parameters: { type: "object", properties: { tier: TIER_ARG }, required: ["tier"] } },
    { name: "add_configs", description: "Adds config links the admin sent, by their placeholders like LINK1.", parameters: { type: "object", properties: { tier: TIER_ARG, refs: { type: "array", items: { type: "string" } } }, required: ["tier", "refs"] } },
    { name: "move_configs", description: "Moves configs between free and VIP by number.", parameters: { type: "object", properties: { from: TIER_ARG, to: TIER_ARG, numbers: NUMBERS_ARG }, required: ["from", "to", "numbers"] } },
    { name: "delete_configs", description: "Asks the admin to confirm deleting configs by number. Nothing is deleted until they press Yes.", parameters: { type: "object", properties: { tier: TIER_ARG, numbers: NUMBERS_ARG }, required: ["tier", "numbers"] } },
    { name: "clear_configs", description: "Asks the admin to confirm deleting every config of a tier.", parameters: { type: "object", properties: { tier: TIER_ARG }, required: ["tier"] } },
    { name: "list_subscriptions", description: "Numbered free subscription links, by host name.", parameters: { type: "object", properties: {} } },
    { name: "add_subscriptions", description: "Adds subscription links the admin sent, by their placeholders like URL1.", parameters: { type: "object", properties: { refs: { type: "array", items: { type: "string" } } }, required: ["refs"] } },
    { name: "delete_subscriptions", description: "Asks the admin to confirm deleting subscription links by number.", parameters: { type: "object", properties: { numbers: NUMBERS_ARG }, required: ["numbers"] } },
  ],
}];

const SYSTEM = [
  "You are the admin assistant of the MAXIMUS VPN Telegram bot. Only the bot's owner talks to you.",
  "Answer in the language the admin writes in (usually Persian or English). Be short and plain.",
  "Use the tools to read and change the free and VIP config lists and the free subscription links. Never invent numbers or names: list first when unsure.",
  "Config links and web addresses in the admin's messages are replaced by placeholders such as [LINK1] or [URL1]; pass those names to the tools. You never see the real links.",
  "Deleting always needs the admin's confirmation: the delete tools show Yes/No buttons. Tell the admin to press one; never claim something was deleted.",
  "Free configs go to every user; VIP configs appear only in the app's VIP section.",
].join("\n");

function tierOf(v) {
  return v === "vip" ? "vip" : "free";
}

function summary(link, n) {
  const d = describe(link, n);
  // The list tool shows protocol and name only: no server address leaves the Worker.
  const scheme = link.slice(0, link.indexOf("://")).toUpperCase();
  const name = d.replace(/^\d+\. [A-Z0-9]+( · )?/, "").split(" · ")[0];
  return { n, protocol: scheme, name: name.includes(":") ? "" : name };
}

async function runTool(env, chatId, name, args, refs) {
  const nums = (a) => (Array.isArray(a) ? a.map(Number).filter((n) => Number.isInteger(n) && n > 0) : []);
  if (name === "get_overview") {
    return { free_configs: (await stored(env, TIERS.free.key)).length, vip_configs: (await stored(env, TIERS.vip.key)).length, subscription_links: (await stored(env, "subs")).length };
  }
  if (name === "list_configs") {
    const t = TIERS[tierOf(args.tier)];
    return { tier: tierOf(args.tier), items: (await stored(env, t.key)).map((l, i) => summary(l, i + 1)) };
  }
  if (name === "add_configs") {
    const t = TIERS[tierOf(args.tier)];
    const found = extractLinks((args.refs || []).map((r) => refs[String(r).replace(/[[\]]/g, "")] || "").join("\n"));
    if (found.length === 0) return { error: "No valid config link matches those placeholders." };
    const current = await stored(env, t.key);
    const next = [...new Set([...current, ...found])].slice(-MAX_STORED);
    await env.STORE.put(t.key, next.join("\n"));
    return { added: next.length - current.length, total: next.length };
  }
  if (name === "move_configs") {
    const from = TIERS[tierOf(args.from)];
    const to = TIERS[tierOf(args.to)];
    if (from === to) return { error: "from and to are the same list." };
    const src = await stored(env, from.key);
    const picked = nums(args.numbers).filter((n) => n <= src.length);
    if (picked.length === 0) return { error: "No such numbers." };
    const moving = picked.map((n) => src[n - 1]);
    await env.STORE.put(to.key, [...new Set([...(await stored(env, to.key)), ...moving])].slice(-MAX_STORED).join("\n"));
    await env.STORE.put(from.key, src.filter((_, i) => !picked.includes(i + 1)).join("\n"));
    return { moved: moving.length, note: "Numbers in both lists have shifted." };
  }
  if (name === "delete_configs" || name === "clear_configs" || name === "delete_subscriptions") {
    const op = name === "delete_subscriptions" ? { kind: "delsub", numbers: nums(args.numbers) }
      : name === "clear_configs" ? { kind: "clear", tier: tierOf(args.tier) }
      : { kind: "del", tier: tierOf(args.tier), numbers: nums(args.numbers) };
    const items = await confirm(env, chatId, op);
    return Array.isArray(items) ? { status: "Yes/No buttons shown to the admin; nothing deleted yet.", count: items.length } : { error: "Nothing matches those numbers." };
  }
  if (name === "list_subscriptions") {
    return { items: (await stored(env, "subs")).map((u, i) => ({ n: i + 1, host: hostOf(u) })) };
  }
  if (name === "add_subscriptions") {
    const urls = (args.refs || []).map((r) => refs[String(r).replace(/[[\]]/g, "")] || "").filter((u) => /^https:\/\/\S+$/i.test(u));
    if (urls.length === 0) return { error: "No https link matches those placeholders." };
    const current = await stored(env, "subs");
    const next = [...new Set([...current, ...urls])];
    await env.STORE.put("subs", next.join("\n"));
    return { added: next.length - current.length, total: next.length };
  }
  return { error: `Unknown tool ${name}` };
}

function geminiError(statusCode, body) {
  const msg = String(body?.error?.message || "");
  if (/location is not supported/i.test(msg)) return "Gemini is not available from this Cloudflare location. Try again later.";
  if (statusCode === 400 && /api key/i.test(msg) || statusCode === 401 || statusCode === 403) return "Gemini rejected the key. Send a new one with /setkey.";
  if (statusCode === 404) return "Gemini does not know that model. Change it with /model gemini-3.8-flash.";
  if (statusCode === 429) return "The Gemini quota is used up for now. Try again later.";
  return `Gemini error ${statusCode}. Try again in a moment.`;
}

export async function aiChat(chatId, text, env) {
  if (!env.STORE) return send(env, chatId, "Add a KV namespace binding named STORE to the Worker first.");
  const key = await aiKey(env);
  if (!key) return send(env, chatId, { text: "Send /setkey followed by a Gemini API key to talk to me normally, or use the buttons.\n\n" + adminHelp(), reply_markup: ADMIN_BUTTONS });
  const fetchImpl = env.fetchImpl || fetch;
  await telegram(env, "sendChatAction", { chat_id: chatId, action: "typing" });
  const { text: safe, refs } = redact(text);
  const history = JSON.parse((await env.STORE.get("ai_history")) || "[]");
  const contents = [...history, { role: "user", parts: [{ text: safe }] }];
  const model = await aiModel(env);
  let answer = "";
  for (let round = 0; round < MAX_TOOL_ROUNDS; round++) {
    let res;
    try {
      res = await fetchImpl(`${GEMINI}/${encodeURIComponent(model)}:generateContent`, {
        method: "POST",
        headers: { "content-type": "application/json", "x-goog-api-key": key },
        body: JSON.stringify({ systemInstruction: { parts: [{ text: SYSTEM }] }, contents, tools: TOOLS }),
      });
    } catch (_) {
      return send(env, chatId, "Could not reach Gemini. Try again in a moment.");
    }
    const body = await res.json().catch(() => ({}));
    if (!res.ok) {
      await logError(env, "gemini", `HTTP ${res.status}`);
      return send(env, chatId, geminiError(res.status, body));
    }
    const content = body?.candidates?.[0]?.content;
    if (!content?.parts?.length) return send(env, chatId, "Gemini sent an empty answer. Try rephrasing.");
    // Sent back unchanged: newer models need their own parts (with thought signatures) returned as is.
    contents.push(content);
    const calls = content.parts.filter((p) => p.functionCall);
    if (calls.length === 0) {
      answer = content.parts.filter((p) => typeof p.text === "string" && !p.thought).map((p) => p.text).join("").trim();
      break;
    }
    const replies = [];
    for (const { functionCall } of calls) {
      const result = await runTool(env, chatId, functionCall.name, functionCall.args || {}, refs).catch((e) => ({ error: String(e?.message || e) }));
      replies.push({ functionResponse: { name: functionCall.name, response: { result } } });
    }
    contents.push({ role: "user", parts: replies });
  }
  if (!answer) answer = "Done.";
  const kept = [...history, { role: "user", parts: [{ text: safe }] }, { role: "model", parts: [{ text: answer }] }].slice(-HISTORY_TURNS);
  await env.STORE.put("ai_history", JSON.stringify(kept));
  return send(env, chatId, answer.slice(0, TELEGRAM_LIMIT));
}

function limited(chatId, now) {
  const times = (recent.get(chatId) || []).filter((t) => now - t < RATE_WINDOW_MS);
  times.push(now);
  recent.set(chatId, times);
  if (recent.size > 5000) recent.clear();
  return times.length > RATE_MAX;
}

function lines(value) {
  return String(value || "").split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
}

async function sendChunks(env, chatId, intro, items) {
  await send(env, chatId, intro);
  let chunk = [];
  let size = 0;
  for (const item of items) {
    if (size + item.length + 1 > TELEGRAM_LIMIT && chunk.length) {
      await send(env, chatId, code(chunk));
      chunk = [];
      size = 0;
    }
    chunk.push(item);
    size += item.length + 1;
  }
  if (chunk.length) await send(env, chatId, code(chunk));
}

function code(items) {
  const escaped = items.join("\n").replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
  return { text: `<pre>${escaped}</pre>`, parse_mode: "HTML" };
}

function send(env, chatId, message) {
  const body = typeof message === "string" ? { text: message } : message;
  return telegram(env, "sendMessage", { chat_id: chatId, disable_web_page_preview: true, ...body });
}

async function telegram(env, method, payload) {
  const res = await (env.fetchImpl || fetch)(`https://api.telegram.org/bot${env.BOT_TOKEN}/${method}`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(payload),
  });
  return res.json().catch(() => ({ ok: false }));
}

// ---------------------------------------------------------------- free list status, logs, refresh

const FREE_REPO = "drfxai/MAXIMUS-VPN";
const FREE_FILE_TTL_MS = 5 * 60_000;
const freeCache = new Map();
const LOG_MAX = 50;

/** A file of the published free list (free-configs branch), through the same CDN mirrors the app uses. */
async function freeFile(env, name, now = Date.now()) {
  const raw = `https://raw.githubusercontent.com/${env.FREE_REPO || FREE_REPO}/free-configs/${name}`;
  const hit = freeCache.get(raw);
  if (hit && now - hit.at < FREE_FILE_TTL_MS && !env.fetchImpl) return hit.text;
  let missing = false;
  for (const url of [raw, ...gitHubMirrors(raw)]) {
    try {
      const res = await (env.fetchImpl || fetch)(url, { headers: { "User-Agent": "Maximus-VPN-Bot/1.0" }, cf: { cacheTtl: 300 } });
      if (res.status === 404) missing = true;
      if (!res.ok) continue;
      const text = await res.text();
      freeCache.set(raw, { at: now, text });
      return text;
    } catch (_) {
      // next mirror
    }
  }
  // Every copy that answered says the file does not exist (an older build without it, or nothing published yet).
  if (missing) return null;
  throw new Error(`could not download ${name}`);
}

async function freeJson(env, name) {
  const text = await freeFile(env, name);
  return text ? JSON.parse(text) : null;
}

/** The free list builder runs at minute 17 of every sixth hour (free-configs.yml). */
export function nextBuild(now = Date.now()) {
  const d = new Date(now);
  d.setUTCMinutes(17, 0, 0);
  while (d.getTime() <= now || d.getUTCHours() % 6 !== 0) d.setUTCHours(d.getUTCHours() + 1);
  return d.getTime();
}

/** Everything the admin may know about the published free list. No server address or credential. */
export async function freeStatus(env, now = Date.now()) {
  const manifest = await freeJson(env, "manifest.json");
  if (!manifest) return { published: false };
  const configs = await freeJson(env, "configs.json").catch(() => null);
  const sig = ((await freeFile(env, "manifest.sig").catch(() => "")) || "").trim();
  const report = manifest.report || {};
  const meta = report.source_meta || [];
  const rejected = report.rejected || {};
  const records = configs?.configs || [];
  const count = (key) => records.reduce((m, r) => ({ ...m, [r[key]]: (m[r[key]] || 0) + 1 }), {});
  const created = Date.parse(manifest.created);
  return {
    published: true,
    count: manifest.count ?? 0,
    created: manifest.created,
    ageHours: Number.isFinite(created) ? Math.round((now - created) / 360_000) / 10 : null,
    nextBuild: new Date(nextBuild(now)).toISOString(),
    signed: sig.length > 0,
    candidates: meta.reduce((n, m) => n + (m.candidate_count || 0), 0) || null,
    rejectedTotal: Object.values(rejected).reduce((a, b) => a + b, 0),
    rejected,
    sources: Object.entries(report.sources || {}).map(([name, state]) => {
      const m = meta.find((x) => x.source_name === name) || {};
      return { name, state, fetch: m.fetch_status || null, candidates: m.candidate_count ?? null, valid: m.valid_count ?? null };
    }),
    diversity: report.diversity || null,
    detailed: Boolean(configs),
    iran: records.length ? count("iran_status") : { UNKNOWN_IRAN_STATUS: manifest.count ?? 0 },
    lifecycle: records.length ? count("lifecycle") : null,
    evidence: manifest.evidence || { global: "tested from a GitHub Actions runner", iran: "UNKNOWN_IRAN_STATUS" },
  };
}

/** Bot tokens, API keys, links and long tokens never reach a log. */
export function scrub(text) {
  return redact(String(text || "")).text
    .replace(/\b\d{6,12}:[A-Za-z0-9_-]{30,}/g, "[BOT_TOKEN]")
    .replace(/\bAQ\.[A-Za-z0-9_-]{17,197}\b/g, "[API_KEY]")
    .replace(/AIza[0-9A-Za-z_-]{20,}/g, "[API_KEY]")
    .replace(/\b[A-Za-z0-9_+/-]{32,}={0,2}/g, "[TOKEN]")
    .slice(0, 300);
}

async function pushLog(env, key, entry) {
  if (!env.STORE) return;
  try {
    const list = JSON.parse((await env.STORE.get(key)) || "[]");
    list.push(entry);
    await env.STORE.put(key, JSON.stringify(list.slice(-LOG_MAX)));
  } catch (_) {
    // a log must never break the request
  }
}

export function logError(env, where, error) {
  return pushLog(env, "errors", { at: Date.now(), where, message: scrub(error?.message || error) });
}

function activity(env, text) {
  return pushLog(env, "activity", { at: Date.now(), text: scrub(text) });
}

async function readLog(env, key) {
  return env.STORE ? JSON.parse((await env.STORE.get(key)) || "[]") : [];
}

/** Starts the free list builder on GitHub. Needs a GH_TOKEN secret allowed to run Actions. */
async function dispatchRefresh(env) {
  if (!env.GH_TOKEN) return { ok: false, message: "Add a GH_TOKEN secret (a GitHub token allowed to run Actions on the repository) to start builds from here." };
  const repo = env.FREE_REPO || FREE_REPO;
  let res;
  try {
    res = await (env.fetchImpl || fetch)(`https://api.github.com/repos/${repo}/actions/workflows/free-configs.yml/dispatches`, {
      method: "POST",
      headers: { authorization: `Bearer ${env.GH_TOKEN}`, accept: "application/vnd.github+json", "user-agent": "Maximus-VPN-Bot/1.0", "content-type": "application/json" },
      body: JSON.stringify({ ref: "main" }),
    });
  } catch (e) {
    await logError(env, "refresh", e);
    return { ok: false, message: "Could not reach GitHub. Try again in a moment." };
  }
  if (res.status !== 204) {
    await logError(env, "refresh", `GitHub answered ${res.status}`);
    return { ok: false, message: `GitHub refused the build (${res.status}). Check that GH_TOKEN may run Actions.` };
  }
  freeCache.clear();
  await activity(env, "Free list rebuild started by the admin");
  return { ok: true, message: "Build started on GitHub. The new list is published in a few minutes; the current one stays until then." };
}

/** The bot's own parts: what is set up and Telegram's view of the webhook. */
async function health(env, origin) {
  const info = env.BOT_TOKEN ? await telegram(env, "getWebhookInfo", {}) : null;
  const hook = info?.result || {};
  return {
    botToken: Boolean(env.BOT_TOKEN),
    botTokenAccepted: info ? info.ok === true : false,
    webhookSecretValid: SECRET_OK.test(env.WEBHOOK_SECRET || ""),
    webhookRegistered: origin ? hook.url === `${origin}/webhook` : Boolean(hook.url),
    pendingUpdates: hook.pending_update_count ?? null,
    lastError: hook.last_error_message ? scrub(hook.last_error_message) : null,
    lastErrorAt: hook.last_error_date ? new Date(hook.last_error_date * 1000).toISOString() : null,
    adminId: Boolean(env.ADMIN_ID),
    storage: Boolean(env.STORE),
    keyEncryptionSecret: Boolean(env.KEY_ENCRYPTION_SECRET),
    refreshToken: Boolean(env.GH_TOKEN),
  };
}

function utc(iso) {
  return iso ? String(iso).slice(0, 16).replace("T", " ") + " UTC" : "unknown";
}

function iranLine(iran, total) {
  const unknown = iran.UNKNOWN_IRAN_STATUS || 0;
  const known = Object.entries(iran).filter(([k]) => k !== "UNKNOWN_IRAN_STATUS");
  return `${unknown} of ${total} unknown` + (known.length ? `, ${known.map(([k, v]) => `${v} ${k}`).join(", ")}` : "") +
    ". The list is built on GitHub's servers outside Iran, so it cannot say what works inside Iran; phones keep their own results private.";
}

/** /statusfree, /sources, /iranstatus, /health, /diagnostics */
async function opsCommand(chatId, command, env) {
  if (command === "/health" || command === "/diagnostics") {
    const h = await health(env, await env.STORE.get("origin"));
    const k = await keyStatus(env);
    if (command === "/health") {
      let free = "unknown";
      try {
        const f = await freeStatus(env);
        free = f.published ? `${f.count} configs, built ${f.ageHours} h ago${f.ageHours > 12 ? " (late: the builder may be failing)" : ""}` : "not published";
      } catch (e) { free = "could not download the status"; }
      return send(env, chatId, [
        `Webhook: ${h.webhookRegistered ? "registered" : "NOT registered (open /setup)"}, ${h.pendingUpdates ?? "?"} waiting` + (h.lastError ? `, last error: ${h.lastError} (${utc(h.lastErrorAt)})` : ""),
        `Storage: ${h.storage ? "bound" : "missing"} · Gemini: ${k.configured ? `configured ${k.mask}` : "not configured"}${k.unreadable ? " (saved key unreadable)" : ""}`,
        `Free list: ${free}`,
        `Rebuild from Telegram: ${h.refreshToken ? "ready" : "add a GH_TOKEN secret"}`,
      ].join("\n"));
    }
    const errors = (await readLog(env, "errors")).slice(-10).reverse();
    return send(env, chatId, errors.length
      ? `Last ${errors.length} problems (newest first):\n` + errors.map((e) => `${utc(new Date(e.at).toISOString())} · ${e.where}: ${e.message}`).join("\n")
      : "No problems recorded.");
  }
  let f;
  try {
    f = await freeStatus(env);
  } catch (e) {
    await logError(env, command, e);
    return send(env, chatId, "Could not download the free list's status from GitHub or its mirrors. Try again in a moment.");
  }
  if (!f.published) return send(env, chatId, "No free list has been published yet.");
  if (command === "/statusfree") {
    const top = Object.entries(f.rejected).sort((a, b) => b[1] - a[1]).slice(0, 5).map(([k, v]) => `${k} ${v}`).join(", ");
    return send(env, chatId, [
      `Free list: ${f.count} configs, built ${utc(f.created)} (${f.ageHours} h ago), ${f.signed ? "signed" : "NOT signed"}.`,
      f.candidates ? `${f.candidates} candidates from ${f.sources.length} sources.` : `${f.sources.length} sources.`,
      `Rejected ${f.rejectedTotal}${top ? `: ${top}` : ""}.`,
      f.lifecycle ? `Lifecycle: ${Object.entries(f.lifecycle).map(([k, v]) => `${v} ${k}`).join(", ")}.` : "",
      `Next scheduled build: ${utc(f.nextBuild)}. Rebuild now: /refreshfree`,
    ].filter(Boolean).join("\n"));
  }
  if (command === "/sources") {
    return sendChunks(env, chatId, `Sources of the free list (build ${utc(f.created)}):`,
      f.sources.map((s) => `${s.name}: ${s.state}${s.candidates != null ? ` · ${s.candidates} candidates, ${s.valid ?? 0} kept` : ""}`));
  }
  if (command === "/iranstatus") return send(env, chatId, `Iran status: ${iranLine(f.iran, f.count)}`);
}

// ---------------------------------------------------------------- admin mini app (Telegram Web App)

const INIT_MAX_AGE_S = 3600;

async function hmac(key, data) {
  const k = await crypto.subtle.importKey("raw", typeof key === "string" ? utf8.encode(key) : key, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return new Uint8Array(await crypto.subtle.sign("HMAC", k, utf8.encode(data)));
}

function hex(bytes) {
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Telegram's Web App check: the hash is HMAC-SHA256 of the sorted fields under a key derived from the
 * bot token, so only Telegram can produce it. Then the data must be fresh and the user the admin.
 */
export async function verifyInitData(env, initData, now = Date.now()) {
  if (!env.BOT_TOKEN || !initData) return { ok: false, status: 401, error: "Open this page from the bot's Admin button in Telegram." };
  const params = new URLSearchParams(initData);
  const hash = params.get("hash") || "";
  params.delete("hash");
  const check = [...params.entries()].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)).map(([k, v]) => `${k}=${v}`).join("\n");
  const expected = hex(await hmac(await hmac("WebAppData", env.BOT_TOKEN), check));
  let diff = expected.length ^ hash.length;
  for (let i = 0; i < expected.length; i++) diff |= expected.charCodeAt(i) ^ (hash.charCodeAt(i) || 0);
  if (diff !== 0) return { ok: false, status: 401, error: "This request was not signed by Telegram." };
  const authDate = Number(params.get("auth_date"));
  if (!Number.isFinite(authDate) || now / 1000 - authDate > INIT_MAX_AGE_S || authDate - now / 1000 > 60) {
    return { ok: false, status: 401, error: "The session expired. Close the panel and open it again from the bot." };
  }
  let user = null;
  try { user = JSON.parse(params.get("user") || "null"); } catch (_) {}
  if (!user?.id || !isAdmin(env, user.id)) return { ok: false, status: 403, error: "Only the bot's admin can use this panel." };
  return { ok: true, userId: user.id };
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
}

/** A stable id per link, so deleting works by identity and never hits a shifted number. */
async function linkId(link) {
  return hex(new Uint8Array(await crypto.subtle.digest("SHA-256", utf8.encode(link)))).slice(0, 12);
}

/** Protocol, name, transport and security of a link; never its address or credentials. */
async function linkView(link, n) {
  const protocol = link.slice(0, link.indexOf("://")).toUpperCase();
  let name = "";
  let transport = "";
  let security = "";
  const q = link.indexOf("?");
  const hash = link.indexOf("#");
  if (protocol === "VMESS") {
    try {
      const j = JSON.parse(atob(link.slice(8).split("#")[0]));
      name = j.ps || "";
      transport = j.net || "";
      security = j.tls || "";
    } catch (_) {}
  } else if (hash >= 0) {
    try { name = decodeURIComponent(link.slice(hash + 1)); } catch (_) { name = link.slice(hash + 1); }
  }
  if (protocol !== "VMESS" && q > 0) {
    const p = new URLSearchParams(link.slice(q + 1).split("#")[0]);
    transport = p.get("type") || "";
    security = p.get("security") || "";
  }
  // A name that is itself an address (host:port) is not shown.
  name = name.slice(0, 60);
  if (/^[\w.-]+:\d+$/.test(name) || /^\d{1,3}(\.\d{1,3}){3}$/.test(name)) name = "";
  return { id: await linkId(link), n, protocol, name, transport, security };
}

async function apiOverview(env, origin, now) {
  const [free, vip, subs] = await Promise.all([stored(env, TIERS.free.key), stored(env, TIERS.vip.key), stored(env, "subs")]);
  let list = null;
  let listError = null;
  try { list = await freeStatus(env, now); } catch (e) { listError = "Could not download the free list's status."; }
  const h = await health(env, origin);
  return {
    list, listError,
    vip: vip.length, botFree: free.length, subs: subs.length,
    gemini: await keyStatus(env),
    webhook: { ok: h.webhookRegistered && !h.lastError, registered: h.webhookRegistered, pending: h.pendingUpdates, lastError: h.lastError, lastErrorAt: h.lastErrorAt },
    activity: (await readLog(env, "activity")).slice(-8).reverse(),
  };
}

/** /api/*: every call needs Telegram-signed init data from the admin's account. */
export async function api(request, env, now = Date.now()) {
  const url = new URL(request.url);
  const auth = request.headers.get("authorization") || "";
  const v = await verifyInitData(env, auth.startsWith("tma ") ? auth.slice(4) : "", now);
  if (!v.ok) return json({ error: v.error }, v.status);
  if (!env.STORE) return json({ error: "Add a KV namespace binding named STORE to the Worker first." }, 500);
  const route = url.pathname.slice(5);
  const body = request.method === "POST" ? await request.json().catch(() => ({})) : {};
  const confirmed = body.confirm === true;
  try {
    if (request.method === "GET") {
      if (route === "overview") return json(await apiOverview(env, url.origin, now));
      if (route === "configs") {
        const tier = tierOf(url.searchParams.get("tier"));
        const links = await stored(env, TIERS[tier].key);
        return json({ tier, items: await Promise.all(links.map((l, i) => linkView(l, i + 1))) });
      }
      if (route === "sources") {
        const subs = await stored(env, "subs");
        let list = null;
        try { list = await freeStatus(env, now); } catch (_) {}
        return json({ list: list && { sources: list.sources, created: list.created }, subscriptions: subs.map((u, i) => ({ n: i + 1, host: hostOf(u) })) });
      }
      if (route === "validation" || route === "iran") return json(await freeStatus(env, now));
      if (route === "diagnostics") return json({ health: await health(env, url.origin), errors: (await readLog(env, "errors")).slice(-30).reverse() });
      if (route === "gemini") return json({ ...(await keyStatus(env)), models: JSON.parse((await env.STORE.get("gemini_models")) || "[]") });
    }
    if (request.method === "POST") {
      if (route === "configs/add") {
        const tier = tierOf(body.tier);
        const t = TIERS[tier];
        const current = await stored(env, t.key);
        const found = extractLinks(String(body.text || ""));
        if (!found.length) return json({ error: "No vless://, vmess://, trojan://, ss://, hysteria2:// or wireguard:// links found." }, 400);
        const next = [...new Set([...current, ...found])].slice(-MAX_STORED);
        await env.STORE.put(t.key, next.join("\n"));
        await activity(env, `${t.label}: ${next.length - current.length} added from the panel`);
        return json({ added: next.length - current.length, total: next.length });
      }
      if (route === "configs/delete" || route === "configs/clear") {
        if (!confirmed) return json({ error: "Deleting needs confirmation." }, 400);
        const tier = tierOf(body.tier);
        const t = TIERS[tier];
        const current = await stored(env, t.key);
        const ids = new Set(Array.isArray(body.ids) ? body.ids.map(String) : []);
        const keep = [];
        for (const l of current) if (route === "configs/delete" && !ids.has(await linkId(l))) keep.push(l);
        await env.STORE.put(t.key, keep.join("\n"));
        await activity(env, `${t.label}: ${current.length - keep.length} deleted from the panel`);
        return json({ deleted: current.length - keep.length, total: keep.length });
      }
      if (route === "configs/link") {
        // Only on an explicit tap: the full link holds the server's credentials.
        const links = await stored(env, TIERS[tierOf(body.tier)].key);
        for (const l of links) if ((await linkId(l)) === String(body.id)) return json({ link: l });
        return json({ error: "That config no longer exists." }, 404);
      }
      if (route === "refresh") {
        if (!confirmed) return json({ error: "Starting a build needs confirmation." }, 400);
        const r = await dispatchRefresh(env);
        return json(r, r.ok ? 200 : 400);
      }
      if (route === "gemini/key") {
        const r = await storeKey(env, body.key);
        return r.ok ? json({ ...r, status: await keyStatus(env) }) : json({ error: r.message }, 400);
      }
      if (route === "gemini/validate") {
        const r = await validateKey(env);
        return json({ ok: r.ok, message: r.message || "Google accepted the key.", modelAvailable: r.modelAvailable, status: await keyStatus(env) });
      }
      if (route === "gemini/delete") {
        if (!confirmed) return json({ error: "Deleting needs confirmation." }, 400);
        await deleteKey(env);
        await activity(env, "Gemini key deleted from the panel");
        return json({ status: await keyStatus(env) });
      }
      if (route === "gemini/model") {
        const r = await setModel(env, body.model);
        return r.ok ? json({ ...r, status: await keyStatus(env) }) : json({ error: r.message }, 400);
      }
    }
  } catch (e) {
    await logError(env, `api ${route}`, e);
    return json({ error: "Something went wrong on the server. It was recorded under Diagnostics." }, 500);
  }
  return json({ error: "Unknown request." }, 404);
}

/** The panel page. It holds no secret: every piece of data comes from /api with Telegram-signed init data. */
function adminPage() {
  return new Response(ADMIN_HTML, {
    headers: {
      "content-type": "text/html; charset=utf-8",
      "cache-control": "no-store",
      "content-security-policy": "default-src 'none'; script-src 'unsafe-inline' https://telegram.org; style-src 'unsafe-inline'; connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'",
      "referrer-policy": "no-referrer",
      "x-content-type-options": "nosniff",
    },
  });
}

const ADMIN_HTML = `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>MAXIMUS Admin</title><script src="https://telegram.org/js/telegram-web-app.js"></script>
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:Inter,Roboto,system-ui,sans-serif;color:#F3F4F8;background:#090A0F;min-height:100vh}
.app{min-height:100vh;padding-bottom:24px;background:radial-gradient(120% 35% at 20% 0%,#2a2150 0%,#090A0F 60%)}
.top{text-align:center;padding:12px 16px 2px;font-size:15px;font-weight:700}.top small{display:block;font-weight:500;color:#989AA8;font-size:12px}
.wrap{padding:14px 16px;max-width:640px;margin:0 auto}
.card{background:#161720;border:1px solid #262837;border-radius:16px;padding:14px;margin-bottom:10px}
.row{display:flex;align-items:center;gap:8px}.sp{justify-content:space-between}
.h{font-size:11px;font-weight:700;letter-spacing:1px;color:#686A7A;margin:14px 2px 8px}
.k{font-size:24px;font-weight:800}.k2{font-size:17px;font-weight:800;margin:5px 0}.s{font-size:11.5px;color:#989AA8;line-height:1.45}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-bottom:10px}.grid .card{margin:0}
.pill{font-size:10.5px;font-weight:700;padding:3px 7px;border-radius:7px;white-space:nowrap;background:#282A38;color:#989AA8}
.pill.ok{background:#1d2a22;color:#4ADE80}.pill.err{background:#3a1f24;color:#F87171}.pill.warn{background:#2a2410;color:#FBBF24}
.ok{color:#4ADE80}.warn{color:#FBBF24}.err{color:#F87171}.pri{color:#D0BCFF}
button{font:inherit;border:0;cursor:pointer;display:inline-flex;align-items:center;justify-content:center;gap:6px;font-size:13px;font-weight:700;padding:10px 14px;border-radius:12px;background:#1E202B;color:#D0BCFF}
button.main{background:#4F378B;color:#E8DEF8}button.danger{background:#2a1b1e;color:#F87171;border:1px solid #5b2a2f}button:disabled{opacity:.5}
.tabs{display:flex;gap:6px;overflow-x:auto;padding:10px 16px 0;scrollbar-width:none}
.tab{font-size:12px;padding:7px 11px;border-radius:10px;background:#161720;border:1px solid #262837;color:#989AA8;white-space:nowrap}
.tab.on{background:#4F378B;color:#E8DEF8;border-color:#4F378B}.tab.gold.on{background:#2a2410;color:#FBBF24;border-color:#4a3f17}
textarea,input,select{width:100%;font:inherit;font-size:14px;color:#F3F4F8;background:#14151D;border:1px solid #383B4E;border-radius:12px;padding:11px 12px}
textarea{min-height:70px;resize:vertical}
.li{display:flex;align-items:center;gap:10px;padding:10px 0;border-top:1px solid #262837}.li:first-child{border:0}
.bar{height:6px;border-radius:3px;background:#262837;margin-top:4px}.bar i{display:block;height:6px;border-radius:3px;background:#D0BCFF}
</style></head><body><div class="app">
<div class="top">MAXIMUS Admin<small id="who">checking access…</small></div>
<div class="tabs" id="tabs"></div><div class="wrap" id="main"></div></div>
<script>
var tg = window.Telegram && Telegram.WebApp; if (tg) { tg.ready(); tg.expand(); }
var TABS = [["dash","Dashboard"],["configs","Configs"],["sources","Sources"],["validation","Validation"],["iran","Iran Health"],["gemini","Gemini AI"],["diag","Diagnostics"],["settings","Settings"]];
var tab = "dash", tier = "vip";
function $(id) { return document.getElementById(id); }
function h(tag, props) {
  var e = document.createElement(tag), kids = [].slice.call(arguments, 2);
  Object.keys(props || {}).forEach(function (k) { var v = props[k]; if (k === "on") e.onclick = v; else if (k === "cls") e.className = v; else if (k === "style") e.style.cssText = v; else e.setAttribute(k, v); });
  (function add(list) { list.forEach(function (c) { if (Array.isArray(c)) add(c); else if (c != null && c !== false) e.append(c.nodeType ? c : String(c)); }); })(kids);
  return e;
}
function api(path, body) {
  return fetch("/api/" + path, { method: body ? "POST" : "GET", headers: { authorization: "tma " + (tg ? tg.initData : ""), "content-type": "application/json" }, body: body ? JSON.stringify(body) : undefined })
    .then(function (r) { return r.json().catch(function () { return { error: "Bad answer from the server." }; }).then(function (j) { if (!r.ok) throw new Error(j.error || ("Error " + r.status)); $("who").textContent = "mini app · verified admin"; return j; }); });
}
function ask(text) { return new Promise(function (res) { if (tg && tg.showConfirm) tg.showConfirm(text, res); else res(confirm(text)); }); }
function note(text) { if (tg && tg.showAlert) tg.showAlert(text); else alert(text); }
function ago(t) { if (!t) return "never"; var m = Math.round((Date.now() - new Date(t).getTime()) / 60000); return m < 1 ? "just now" : m < 60 ? m + " min ago" : m < 1440 ? Math.round(m / 60) + " h ago" : Math.round(m / 1440) + " d ago"; }
function card() { return h("div", { cls: "card" }, [].slice.call(arguments)); }
function pill(text, kind) { return h("span", { cls: "pill " + (kind || "") }, text); }
function stat(v, label, cls) { return h("div", null, h("div", { cls: "k " + (cls || "") }, v), h("div", { cls: "s" }, label)); }
function act(btn, fn) { return function () { btn.disabled = true; Promise.resolve().then(fn).catch(function (e) { note(e.message); }).then(function () { btn.disabled = false; }); }; }
function button(text, cls, fn) { var b = h("button", { cls: cls || "" }, text); b.onclick = act(b, fn); return b; }
function renderTabs() { $("tabs").replaceChildren.apply($("tabs"), TABS.map(function (t) { return h("span", { cls: "tab" + (t[0] === tab ? " on" : ""), on: function () { show(t[0]); } }, t[1]); })); }
function show(name) {
  tab = name; renderTabs(); var main = $("main"); main.replaceChildren(h("div", { cls: "s" }, "Loading…"));
  return Promise.resolve().then(VIEWS[name]).then(function (els) { main.replaceChildren.apply(main, [].concat(els).flat(Infinity).filter(Boolean)); })
    .catch(function (e) { main.replaceChildren(card(h("b", { cls: "err" }, "Could not load"), h("div", { cls: "s", style: "margin-top:6px" }, e.message))); });
}
function iranUnknown(i) { return i ? (i.UNKNOWN_IRAN_STATUS || 0) : 0; }
var VIEWS = {
  dash: function () { return api("overview").then(function (o) {
    var l = o.list, g = o.gemini, w = o.webhook;
    return [
      card(h("div", { cls: "row sp" }, h("b", null, "Free list"), l && l.published ? pill((l.signed ? "✓ Signed " : "Unsigned ") + ago(l.created), l.signed ? "ok" : "err") : pill(o.listError ? "Unreachable" : "Not published", "warn")),
        l && l.published ? [h("div", { cls: "row", style: "gap:18px;margin-top:10px" }, stat(l.count, "published"), l.candidates != null ? stat(l.candidates, "candidates") : null, stat(l.rejectedTotal, "rejected", "err")),
          h("div", { cls: "s", style: "margin-top:10px" }, "Next build " + new Date(l.nextBuild).toUTCString().slice(17, 22) + " UTC · " + l.sources.length + " sources")] : h("div", { cls: "s", style: "margin-top:8px" }, o.listError || "")),
      h("div", { cls: "grid" },
        card(h("div", { cls: "s" }, "VIP configs"), h("div", { cls: "k" }, o.vip), h("div", { cls: "s" }, "served at /vip")),
        card(h("div", { cls: "s" }, "Iran status"), h("div", { cls: "k warn" }, l && l.published ? iranUnknown(l.iran) : "–"), h("div", { cls: "s" }, "unknown · built outside Iran; phones keep their results private")),
        card(h("div", { cls: "s" }, "Gemini AI"), h("div", { cls: "k2" }, g.configured ? "Configured" : "Not configured"), h("div", { cls: "s" }, g.configured ? "key " + g.mask + " · " + g.model + (g.modelChecked === "available" ? " ✓" : "") : "advisory only")),
        card(h("div", { cls: "s" }, "Bot webhook"), h("div", { cls: "k2 " + (w.ok ? "ok" : "err") }, w.ok ? "Healthy" : w.registered ? "Errors" : "Not set"), h("div", { cls: "s" }, w.lastError ? "last error " + ago(w.lastErrorAt) : (w.pending || 0) + " waiting"))),
      h("div", { cls: "h" }, "RECENT ACTIVITY"),
      card(o.activity.length ? o.activity.map(function (a) { return h("div", { cls: "li" }, h("span", { cls: "pri" }, "●"), h("div", { style: "flex:1;font-size:13px" }, a.text, h("div", { cls: "s" }, ago(a.at)))); }) : h("div", { cls: "s" }, "Nothing yet.")),
      h("div", { cls: "row", style: "margin-top:6px" },
        button("↻ Refresh free list", "main", function () { return ask("Start a free list rebuild on GitHub now? The current list stays until the new one is published.").then(function (y) { if (y) return api("refresh", { confirm: true }).then(function (r) { note(r.message); }); }); }),
        button("Diagnostics", "", function () { return show("diag"); }))
    ];
  }); },
  configs: function () { return api("configs?tier=" + tier).then(function (c) {
    var label = tier === "vip" ? "VIP" : "Free (bot)";
    var input = h("textarea", { placeholder: "Paste vless:// trojan:// ss:// links to add" });
    return [
      h("div", { cls: "row", style: "margin-bottom:10px" },
        h("span", { cls: "tab gold" + (tier === "vip" ? " on" : ""), on: function () { tier = "vip"; show("configs"); } }, "VIP"),
        h("span", { cls: "tab" + (tier === "free" ? " on" : ""), on: function () { tier = "free"; show("configs"); } }, "Free (bot)")),
      input,
      h("div", { style: "margin:8px 0 12px" }, button("Add to " + label, "main", function () { return api("configs/add", { tier: tier, text: input.value }).then(function (r) { note(r.added + " added, " + r.total + " in total."); return show("configs"); }); })),
      card(c.items.length ? c.items.map(function (it) {
        var del = button("🗑", "danger", function () { return ask("Delete " + (it.name || it.protocol) + "? Phones lose it at their next refresh.").then(function (y) { if (y) return api("configs/delete", { tier: tier, ids: [it.id], confirm: true }).then(function () { return show("configs"); }); }); });
        del.onclick = (function (f) { return function (e) { e.stopPropagation(); f(); }; })(del.onclick);
        return h("div", { cls: "li", on: function () { ask("Copy this config's link? It contains the server's credentials.").then(function (y) { if (y) api("configs/link", { tier: tier, id: it.id }).then(function (r) { return navigator.clipboard.writeText(r.link); }).then(function () { note("Copied."); }).catch(function (e) { note(e.message); }); }); } },
          h("div", { style: "flex:1;min-width:0" }, h("div", { style: "font-size:13.5px;font-weight:700;overflow:hidden;text-overflow:ellipsis;white-space:nowrap" }, it.n + ". " + (it.name || it.protocol)),
            h("div", { cls: "s" }, [it.protocol, it.transport, it.security].filter(Boolean).join(" · "))), del);
      }) : h("div", { cls: "s" }, "No " + label + " configs.")),
      h("div", { cls: "s", style: "margin:4px 2px 12px" }, "Server addresses and credentials are never shown here; tap a row to copy its link."),
      c.items.length ? button("Clear " + label + " list…", "danger", function () { return ask("Clear all " + c.items.length + " " + label + " configs? Phones lose them at their next refresh. This cannot be undone.").then(function (y) { if (y) return api("configs/clear", { tier: tier, confirm: true }).then(function () { return show("configs"); }); }); }) : null
    ];
  }); },
  sources: function () { return api("sources").then(function (s) {
    return [h("div", { cls: "h" }, "FREE LIST SOURCES" + (s.list ? " · BUILD " + ago(s.list.created).toUpperCase() : "")),
      card(s.list && s.list.sources.length ? s.list.sources.map(function (x) { return h("div", { cls: "li" }, h("div", { style: "flex:1" }, h("div", { style: "font-size:13.5px;font-weight:700" }, x.name), h("div", { cls: "s" }, x.state + (x.candidates != null ? " · " + x.candidates + " candidates, " + (x.valid || 0) + " kept" : ""))), pill(x.fetch && x.fetch.indexOf("failed") === 0 ? "Failed" : "OK", x.fetch && x.fetch.indexOf("failed") === 0 ? "err" : "ok")); }) : h("div", { cls: "s" }, "No build report yet.")),
      h("div", { cls: "h" }, "BOT SUBSCRIPTION LINKS"),
      card(s.subscriptions.length ? s.subscriptions.map(function (x) { return h("div", { cls: "li" }, h("div", { cls: "s" }, x.n + ". " + x.host)); }) : h("div", { cls: "s" }, "None. Add them with /addsub in the bot."))];
  }); },
  validation: function () { return api("validation").then(function (v) {
    if (!v.published) return card(h("div", { cls: "s" }, "No free list has been published yet."));
    var max = Math.max.apply(null, [1].concat(Object.values(v.rejected)));
    var rows = Object.entries(v.rejected).sort(function (a, b) { return b[1] - a[1]; });
    var div = v.diversity;
    return [card(h("div", { cls: "row sp" }, h("b", null, "Last build"), pill(v.signed ? "✓ Signed" : "Unsigned", v.signed ? "ok" : "err")), h("div", { cls: "row", style: "gap:18px;margin-top:10px" }, stat(v.count, "kept"), stat(v.rejectedTotal, "rejected", "err")), h("div", { cls: "s", style: "margin-top:8px" }, "Built " + ago(v.created) + ". Every config was tested from a GitHub Actions runner, outside Iran.")),
      h("div", { cls: "h" }, "WHY CONFIGS WERE REJECTED"),
      card(rows.map(function (r) { return h("div", { style: "margin:6px 0" }, h("div", { cls: "row sp s" }, h("span", null, r[0]), h("span", null, r[1])), h("div", { cls: "bar" }, h("i", { style: "width:" + Math.round(r[1] / max * 100) + "%" }))); })),
      div ? [h("div", { cls: "h" }, "DIVERSITY"), card(h("div", { cls: "s" }, "Kinds: " + Object.entries(div.kinds || {}).map(function (e) { return e[0] + " " + e[1]; }).join(", ")), h("div", { cls: "s" }, "CDN: " + Object.entries(div.cdn || {}).map(function (e) { return e[0] + " " + e[1]; }).join(", ")), h("div", { cls: "s" }, div.failure_domains + " failure domains, the largest holds " + div.largest_failure_domain))] : null];
  }); },
  iran: function () { return api("iran").then(function (v) {
    if (!v.published) return card(h("div", { cls: "s" }, "No free list has been published yet."));
    return [card(h("div", { cls: "s" }, "Iran status"), h("div", { cls: "k warn" }, iranUnknown(v.iran) + " of " + v.count + " unknown"),
        h("div", { cls: "s", style: "margin-top:8px" }, "The list is built and tested on GitHub's servers outside Iran, so it cannot say what works inside Iran. Phones test configs themselves and keep those results private; nothing is reported back.")),
      v.lifecycle ? card(h("b", null, "Lifecycle"), h("div", { cls: "s", style: "margin-top:6px" }, Object.entries(v.lifecycle).map(function (e) { return e[1] + " " + e[0]; }).join(" · "))) : null];
  }); },
  gemini: function () { return api("gemini").then(function (g) {
    var keyInput = h("input", { type: "password", autocomplete: "off", placeholder: "Paste your key from aistudio.google.com" });
    var save = button(g.configured ? "Save new key" : "Save and validate", "main", function () { var k = keyInput.value.replace(/[\\s\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]/g, ""); keyInput.value = ""; return api("gemini/key", { key: k }).then(function (r) { note(r.valid ? "Saved encrypted. Google accepted the key." : "Saved encrypted, but Google did not accept it: " + r.message); return show("gemini"); }); });
    var box = h("div", { style: "margin-top:12px;display:" + (g.configured ? "none" : "block") }, keyInput, h("div", { style: "margin-top:10px" }, save));
    var select = h("select", null, (g.models.length ? g.models : [{ id: g.model, name: g.model }]).map(function (m) { var o = h("option", { value: m.id }, m.name + " (" + m.id + ")"); if (m.id === g.model) o.setAttribute("selected", ""); return o; }));
    return [
      card(h("div", { cls: "row sp" }, h("b", null, "API key"), pill(g.configured ? "✓ Configured" : "Not configured", g.configured ? "ok" : "")),
        g.configured ? h("div", { style: "margin-top:12px;letter-spacing:2px", cls: "card" }, "••••••••" + g.mask) : null,
        g.unreadable ? h("div", { cls: "s err", style: "margin-top:8px" }, "The saved key can no longer be decrypted. Save it again.") : null,
        h("div", { cls: "s", style: "margin-top:8px" }, g.source === "cloudflare-secret" ? "From the GEMINI_API_KEY secret in Cloudflare. A key saved here takes its place." : "Stored encrypted on the server. It is never sent to this page, the app or the bot chat."),
        g.configured ? h("div", { cls: "row", style: "margin-top:12px" },
          button("Validate", "", function () { return api("gemini/validate", {}).then(function (r) { note(r.ok ? "Google accepted the key." + (r.modelAvailable === false ? " The selected model is not available for it." : "") : r.message); return show("gemini"); }); }),
          button("Replace", "", function () { box.style.display = "block"; keyInput.focus(); }),
          g.source === "saved" ? button("Delete", "danger", function () { return ask("Delete the saved Gemini key? The AI assistant stops until a new key is saved.").then(function (y) { if (y) return api("gemini/delete", { confirm: true }).then(function () { return show("gemini"); }); }); }) : null) : null,
        g.validatedAt ? h("div", { cls: "s", style: "margin-top:10px" }, h("span", { cls: g.valid ? "ok" : "err" }, g.valid ? "✓ " : "✕ "), "Validated " + ago(g.validatedAt) + " · " + (g.message || "")) : null,
        box),
      card(h("b", null, "Model"), h("div", { style: "margin-top:12px" }, select),
        h("div", { cls: "s", style: "margin-top:8px" }, g.modelChecked === "available" ? h("span", { cls: "ok" }, "✓ Available for this key (checked against Google's model list)") : g.modelChecked === "unavailable" ? h("span", { cls: "err" }, "✕ Not available for this key: pick another") : "Not checked yet: validate the key."),
        h("div", { cls: "s", style: "margin-top:6px" }, "If a model is not available you get an error, never a different model."),
        h("div", { style: "margin-top:10px" }, button("Use this model", "", function () { return api("gemini/model", { model: select.value }).then(function (r) { note("Model set to " + r.model + "."); return show("gemini"); }); }))),
      h("div", { cls: "card", style: "border-color:#4a3f17;background:#1a1710" }, h("b", { cls: "warn" }, "Advisory only"), h("div", { cls: "s", style: "margin-top:6px" }, "Gemini explains and suggests. It never decides which configs are published or deleted; the scoring rules and you do."))
    ];
  }); },
  diag: function () { return api("diagnostics").then(function (d) {
    var w = d.health;
    return [card(h("b", null, "Webhook"), h("div", { cls: "s", style: "margin-top:6px" }, (w.webhookRegistered ? "Registered" : "Not registered: open /setup") + " · " + (w.pendingUpdates == null ? "?" : w.pendingUpdates) + " updates waiting"),
        w.lastError ? h("div", { cls: "s err" }, "Telegram's last delivery error " + ago(w.lastErrorAt) + ": " + w.lastError) : null),
      h("div", { cls: "h" }, "RECENT PROBLEMS"),
      card(d.errors.length ? d.errors.map(function (e) { return h("div", { cls: "li" }, h("span", { cls: "err" }, "●"), h("div", { style: "flex:1;font-size:13px" }, e.where + ": " + e.message, h("div", { cls: "s" }, ago(e.at)))); }) : h("div", { cls: "s" }, "No problems recorded."))];
  }); },
  settings: function () { return api("diagnostics").then(function (d) {
    var w = d.health;
    function item(ok, text, hint) { return h("div", { cls: "li" }, h("span", { cls: ok ? "ok" : "warn" }, ok ? "✓" : "!"), h("div", { style: "flex:1;font-size:13px" }, text, ok ? null : h("div", { cls: "s" }, hint))); }
    return [card(
      item(w.botToken && w.botTokenAccepted, "BOT_TOKEN accepted by Telegram", "Set BOT_TOKEN in the Worker's Variables and Secrets."),
      item(w.webhookSecretValid, "WEBHOOK_SECRET uses only allowed characters", "Letters, digits, _ and - only."),
      item(w.adminId, "ADMIN_ID set", "Your numeric Telegram ID, as a secret."),
      item(w.storage, "STORE storage bound", "Add a KV namespace binding named STORE."),
      item(w.keyEncryptionSecret, "KEY_ENCRYPTION_SECRET set", "Optional but recommended: without it the Gemini key is encrypted with a key derived from BOT_TOKEN, and changing the token means saving the Gemini key again."),
      item(w.refreshToken, "GH_TOKEN set (refresh from the panel)", "A GitHub token allowed to run Actions on the repository.")),
      h("div", { cls: "s", style: "margin:4px 2px" }, "Secrets are changed in Cloudflare, never here. Storage changes can take up to a minute to reach every Cloudflare location.")];
  }); }
};
show("dash");
</script></body></html>`;

// ---------------------------------------------------------------- VIP accounts (phase 1)
//
// Every install gets an anonymous account and a personal, signed VIP link. Nothing personal is stored: an
// account is a device's public key (ECDSA P-256, made in the phone's Android Keystore), a plan and dates.
// Accounts, devices, tokens, activation codes, used nonces, counters and the daily totals live in Cloudflare
// D1 (binding VIP_DB, schema in migrations/). KV keeps only the admin's VIP config list. Without VIP_DB the
// routes below answer 503 and the old /vip and /vip.signed keep working for every app.
//
//   GET    /vip/challenge          a proof-of-work challenge for register/recover
//   POST   /vip/register           {public_key, challenge, solution} -> account, token, recovery code (once)
//   POST   /vip/recover            {recovery_code, public_key, challenge, solution[, replace_device_id]}
//   GET    /vip/<token>.signed     the personal signed manifest (device-signed headers required)
//   GET    /vip/devices            the account's devices (signed)
//   DELETE /vip/devices/<id>       removes one of the account's devices (signed by any of its devices)
//   POST   /vip/redeem             redeem an activation code onto this account (signed)
//   POST   /vip/trial              claim the one-time 3-day free trial (signed, device fingerprint)
//   GET    /vip/store              sales flag, plans and prices for the app's buy button
//
// Signed requests carry X-Vip-Device, X-Vip-Timestamp (ms), X-Vip-Nonce and X-Vip-Signature: SHA256withECDSA
// (DER or raw r||s, Base64) by the device's key over "METHOD\nPATH\nTIMESTAMP\nNONCE". A timestamp more than
// 5 minutes off and a nonce seen before are refused. Limits are per device and per account, never per IP
// (whole Iranian networks share one address behind carrier NAT).
//
// VIP_MODE: "free" (default) ignores the plan's expiry; "paid" refuses an account whose plan has expired.

export const VIP_PLANS = {
  launch_free: { days: 30, devices: 3 },
  launch_gift: { days: 30, devices: 3 },
  trial: { days: 30, devices: 3 },
  trial3: { days: 3, devices: 3 },
  vip_1m: { days: 30, devices: 3 },
  vip_3m: { days: 90, devices: 3 },
};
export const VIP_DEVICE_LIMIT = 3;
export const VIP_MAX_SKEW_MS = 5 * 60_000;
const VIP_NONCE_TTL_MS = 2 * VIP_MAX_SKEW_MS;
const VIP_CHALLENGE_TTL_MS = 10 * 60_000;
const VIP_DEFAULT_POW_BITS = 20;
const VIP_TOKEN_PATH = /^\/vip\/([A-Za-z0-9_-]{32,64})\.signed$/;
const VIP_DEVICE_PATH = /^\/vip\/devices\/([0-9a-f]{32})$/;
const VIP_NONCE = /^[A-Za-z0-9_-]{16,64}$/;
const RECOVERY_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"; // Crockford base32: no I, L, O, U

function vipError(status, error, message, extra = {}) {
  return json({ error, message, ...extra }, status);
}

export function vipMode(env) {
  return String(env.VIP_MODE || "free").trim().toLowerCase() === "paid" ? "paid" : "free";
}

function vipInt(value, fallback, min, max) {
  const n = Number(value);
  return Number.isFinite(n) && n >= min && n <= max ? Math.floor(n) : fallback;
}

function powBits(env) {
  return vipInt(env.VIP_POW_BITS, VIP_DEFAULT_POW_BITS, 1, 32);
}

function utcDay(now) {
  return new Date(now).toISOString().slice(0, 10);
}

function randomBytes(n) {
  return crypto.getRandomValues(new Uint8Array(n));
}

function b64url(bytes) {
  return b64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function sha256Bytes(bytes) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
}

/** The raw token is returned once; only this hash is stored. */
export async function vipTokenHash(token) {
  return hex(await sha256Bytes(utf8.encode(token)));
}

/** Recovery codes look like MXR-XXXXX-XXXXX-XXXXX-XXXXX (100 random bits); case, spaces and dashes do not matter. */
export function normalizeRecovery(code) {
  return String(code || "").toUpperCase().replace(/^MXR/, "").replace(/[^0-9A-Z]/g, "");
}

function newRecoveryCode() {
  const chars = [...randomBytes(20)].map((b) => RECOVERY_ALPHABET[b & 31]).join("");
  return "MXR-" + chars.match(/.{5}/g).join("-");
}

export async function recoveryHash(code) {
  return hex(await sha256Bytes(utf8.encode("mxr:" + normalizeRecovery(code))));
}

/** The device id: the first 32 hex digits of SHA-256 over the key's SPKI bytes (the app computes the same). */
export async function vipDeviceId(spki) {
  return hex(await sha256Bytes(spki)).slice(0, 32);
}

async function importDeviceKey(publicKeyB64) {
  if (typeof publicKeyB64 !== "string" || publicKeyB64.length < 80 || publicKeyB64.length > 400) return null;
  try {
    const spki = unb64(publicKeyB64.replace(/-/g, "+").replace(/_/g, "/").replace(/\s+/g, ""));
    const key = await crypto.subtle.importKey("spki", spki, { name: "ECDSA", namedCurve: "P-256" }, false, ["verify"]);
    return { key, spki, id: await vipDeviceId(spki), b64: b64(spki) };
  } catch (_) {
    return null;
  }
}

/** DER SEQUENCE { INTEGER r, INTEGER s } (Java's SHA256withECDSA) to the r||s WebCrypto verifies. */
export function derToRaw(der) {
  if (der.length === 64) return der;
  if (der[0] !== 0x30) return null;
  let i = 2;
  if (der[1] & 0x80) i = 2 + (der[1] & 0x7f);
  const part = () => {
    if (der[i] !== 0x02) return null;
    const len = der[i + 1];
    let v = der.slice(i + 2, i + 2 + len);
    i += 2 + len;
    while (v.length > 32 && v[0] === 0) v = v.slice(1);
    if (v.length > 32) return null;
    const out = new Uint8Array(32);
    out.set(v, 32 - v.length);
    return out;
  };
  const r = part();
  const s = part();
  if (!r || !s) return null;
  const raw = new Uint8Array(64);
  raw.set(r, 0);
  raw.set(s, 32);
  return raw;
}

async function verifyDeviceSignature(key, message, signatureB64) {
  try {
    const raw = derToRaw(unb64(signatureB64));
    if (!raw) return false;
    return await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, key, raw, utf8.encode(message));
  } catch (_) {
    return false;
  }
}

/** What a device signs for one request. */
export function vipSigningString(method, path, timestamp, nonce) {
  return `${method.toUpperCase()}\n${path}\n${timestamp}\n${nonce}`;
}

// ---- proof of work: a stateless challenge, MACed by the Worker, used once

async function powSecret(env) {
  const base = env.VIP_POW_SECRET || env.OFFICIAL_SIGNING_KEY || env.WEBHOOK_SECRET || env.BOT_TOKEN;
  if (!base) return null;
  return sha256Bytes(utf8.encode("maximus-vip-pow:" + base));
}

export async function vipChallenge(env, now = Date.now()) {
  const secret = await powSecret(env);
  if (!secret) return null;
  const bits = powBits(env);
  const expires = now + VIP_CHALLENGE_TTL_MS;
  const body = `v1.${expires}.${bits}.${hex(randomBytes(12))}`;
  const mac = hex(await hmac(secret, body)).slice(0, 32);
  return { challenge: `${body}.${mac}`, bits, expires };
}

/** Leading zero bits of a hash. */
function zeroBits(bytes) {
  let n = 0;
  for (const b of bytes) {
    if (b === 0) { n += 8; continue; }
    return n + Math.clz32(b) - 24;
  }
  return n;
}

/** The work: SHA-256("<challenge>:<device_id>:<solution>") must start with `bits` zero bits. */
export async function powHash(challenge, deviceId, solution) {
  return sha256Bytes(utf8.encode(`${challenge}:${deviceId}:${solution}`));
}

async function checkPow(env, challenge, solution, deviceId, now) {
  if (typeof challenge !== "string" || challenge.length > 200) return { error: "bad_challenge" };
  const parts = challenge.split(".");
  if (parts.length !== 5 || parts[0] !== "v1") return { error: "bad_challenge" };
  const [, exp, bitsText, rand, mac] = parts;
  const secret = await powSecret(env);
  if (!secret) return { error: "unavailable" };
  const want = hex(await hmac(secret, parts.slice(0, 4).join("."))).slice(0, 32);
  if (want !== mac) return { error: "bad_challenge" };
  if (Number(exp) < now) return { error: "challenge_expired" };
  const bits = Number(bitsText);
  if (!/^[0-9]{1,20}$/.test(String(solution ?? ""))) return { error: "bad_solution" };
  if (zeroBits(await powHash(challenge, deviceId, solution)) < bits) return { error: "bad_solution" };
  return { ok: true, key: "pow:" + rand, expires: Number(exp) };
}

// ---- D1 helpers

async function d1First(db, sql, ...args) {
  return (await db.prepare(sql).bind(...args).first()) ?? null;
}

/** Adds one to a counter that expires on its own; returns the new count. */
async function bump(db, key, expiresAt) {
  const row = await d1First(db,
    "INSERT INTO vip_counters (key, count, expires_at) VALUES (?, 1, ?) ON CONFLICT(key) DO UPDATE SET count = count + 1 RETURNING count",
    key, expiresAt);
  return Number(row?.count ?? 1);
}

/** Records a one-time key (a nonce or a used challenge); false when it was already used. */
async function useOnce(db, key, deviceId, now, expiresAt) {
  const r = await db.prepare("INSERT OR IGNORE INTO vip_nonces (key, device_id, created_at, expires_at) VALUES (?, ?, ?, ?)")
    .bind(key, deviceId, now, expiresAt).run();
  return Number(r?.meta?.changes ?? 0) === 1;
}

async function statsBump(db, now, column) {
  // One row per day, upserted; never a write per plain request.
  await db.prepare(`INSERT INTO vip_stats_daily (day, ${column}) VALUES (?, 1) ON CONFLICT(day) DO UPDATE SET ${column} = ${column} + 1`)
    .bind(utcDay(now)).run();
}

/** Drops expired nonces and counters. Runs now and then on its own, and from /vipstats. */
export async function cleanupVip(env, now = Date.now()) {
  const db = env.VIP_DB;
  if (!db) return;
  await db.batch([
    db.prepare("DELETE FROM vip_nonces WHERE expires_at < ?").bind(now),
    db.prepare("DELETE FROM vip_counters WHERE expires_at < ?").bind(now),
  ]);
}

async function deviceCount(db, accountId) {
  return Number((await d1First(db, "SELECT COUNT(*) AS n FROM vip_devices WHERE account_id = ?", accountId))?.n ?? 0);
}

function accountView(env, account, devices) {
  const plan = VIP_PLANS[account.plan] || VIP_PLANS.launch_free;
  return {
    account_id: account.id,
    plan: account.plan,
    status: account.status,
    mode: vipMode(env),
    plan_started: account.plan_started_at,
    plan_expires: account.plan_expires_at,
    devices,
    device_limit: plan.devices,
    sign_v2: true, // this Worker verifies body-covering v2 device signatures (X-Vip-Sign: 2)
    sales: vipSalesOn(env),
    buy_available: vipStore(env).buy_available,
  };
}

// ---- routes

export async function vipRoute(request, env, url, now = Date.now()) {
  const db = env.VIP_DB;
  if (!db) return vipError(503, "vip_accounts_unavailable", "VIP accounts are not set up on this server yet. The shared VIP list still works.");
  try {
    if (Math.random() < 0.02) await cleanupVip(env, now).catch(() => {});
    const path = url.pathname;
    if (request.method === "GET" && path === "/vip/store") return json(vipStore(env));
    if (request.method === "GET" && path === "/vip/challenge") {
      const c = await vipChallenge(env, now);
      return c ? json(c) : vipError(503, "vip_accounts_unavailable", "The server has no secret to issue challenges with.");
    }
    if (request.method === "POST" && path === "/vip/register") return vipRegister(request, env, now);
    if (request.method === "POST" && path === "/vip/recover") return vipRecover(request, env, now);
    if (request.method === "POST" && path === "/vip/attest") return vipAttest(request, env, url, now);
    const token = path.match(VIP_TOKEN_PATH);
    if (request.method === "GET" && token) return vipManifest(request, env, url, token[1], now);
    if (request.method === "GET" && path === "/vip/devices") return vipDevices(request, env, url, now);
    const removal = path.match(VIP_DEVICE_PATH);
    if (request.method === "DELETE" && removal) return vipRemoveDevice(request, env, url, removal[1], now);
    if (request.method === "POST" && path === "/vip/redeem") return vipRedeem(request, env, url, now);
    if (request.method === "POST" && path === "/vip/trial") return vipTrial(request, env, url, now);
    if (request.method === "GET" && path === "/vip/referral") return vipReferral(request, env, url, now);
    if (request.method === "POST" && path === "/vip/referral/claim") return vipReferralClaim(request, env, url, now);
    if (request.method === "POST" && path === "/vip/orders") return vipCreateOrder(request, env, url, now);
    const claim = path.match(/^\/vip\/orders\/([0-9a-f]{12})\/claim$/);
    if (request.method === "POST" && claim) return vipClaimOrder(request, env, url, claim[1], now);
    return vipError(404, "not_found", "Unknown VIP route.");
  } catch (e) {
    logError(env, "vip", e);
    return vipError(500, "server_error", "Something went wrong on the server. Try again later.");
  }
}

async function readJson(request, max = 4096) {
  const text = await request.text().catch(() => "");
  if (text.length > max) return null;
  try { return JSON.parse(text); } catch (_) { return null; }
}

/** A new key plus a solved challenge, shared by register and recover. */
async function newDevice(request, env, now) {
  // Register and recover may carry the key's attestation certificate chain (a few KB).
  const body = await readJson(request, 32_768);
  if (!body) return { response: vipError(400, "bad_request", "Send JSON.") };
  const device = await importDeviceKey(body.public_key);
  if (!device) return { response: vipError(400, "bad_public_key", "public_key must be an ECDSA P-256 key in SPKI form, Base64.") };
  const pow = await checkPow(env, body.challenge, body.solution, device.id, now);
  if (pow.error === "unavailable") return { response: vipError(503, "vip_accounts_unavailable", "The server has no secret to check challenges with.") };
  if (pow.error) return { response: vipError(400, pow.error, "Get a new challenge from /vip/challenge and solve it.") };
  if (!(await useOnce(env.VIP_DB, pow.key, device.id, now, pow.expires))) {
    return { response: vipError(409, "challenge_used", "This challenge was used already. Get a new one.") };
  }
  const existing = await d1First(env.VIP_DB, "SELECT account_id FROM vip_devices WHERE id = ?", device.id);
  if (existing) return { response: vipError(409, "device_registered", "This device key is registered already.") };
  return { body, device, challenge: body.challenge };
}

async function issueToken(db, accountId, deviceId, now) {
  const token = b64url(randomBytes(32));
  return { token, stmt: db.prepare("INSERT INTO vip_tokens (hash, account_id, device_id, created_at) VALUES (?, ?, ?, ?)").bind(await vipTokenHash(token), accountId, deviceId, now) };
}

async function vipRegister(request, env, now) {
  const db = env.VIP_DB;
  const got = await newDevice(request, env, now);
  if (got.response) return got.response;
  const { device, body } = got;
  const hourly = vipInt(env.VIP_REGISTER_PER_HOUR, 2000, 1, 1_000_000);
  const hour = Math.floor(now / 3_600_000);
  const bucket = await clientBucket(request, env);
  if (!(await registerAllowed(db, env, bucket, now))) {
    return vipError(429, "busy", "Too many new accounts from this network this hour. The app tries again later.", { retry_after: 3600 - Math.floor((now % 3_600_000) / 1000) });
  }
  if ((await bump(db, `register:${hour}`, (hour + 2) * 3_600_000)) > hourly) {
    return vipError(429, "busy", "Too many new accounts this hour. The app tries again later.", { retry_after: 3600 - Math.floor((now % 3_600_000) / 1000) });
  }
  // Who is asking: the key's attestation (a genuine phone running the official app?) and the install
  // identity (has this phone had its free period already?). Both are decided here, never by the app.
  // The free period is once per phone: a new account on a known phone inherits the old end date
  // instead of getting a fresh 30 days (grantFreePeriod, vip-guard.js).
  const attestation = await attestRegistration(env, body, device.spki, got.challenge, now);
  const keys = await identityKeys(env, body.install);
  const accountId = hex(randomBytes(16));
  const planId = vipMode(env) === "paid" ? "trial" : "launch_free";
  const plan = VIP_PLANS[planId];
  const recovery = newRecoveryCode();
  const { token, stmt } = await issueToken(db, accountId, device.id, now);
  // The account starts with no free time; grantFreePeriod below decides it in one place.
  await db.batch([
    db.prepare("INSERT INTO vip_accounts (id, plan, status, created_at, plan_started_at, plan_expires_at, recovery_hash) VALUES (?, ?, 'active', ?, ?, ?, ?)")
      .bind(accountId, planId, now, now, now, await recoveryHash(recovery)),
    db.prepare("INSERT INTO vip_devices (id, account_id, public_key, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?)")
      .bind(device.id, accountId, device.b64, now, now),
    stmt,
    attestationRow(db, device.id, accountId, attestation, now),
    deviceLogRow(db, accountId, device.id, "add", now),
  ]);
  const free = await grantFreePeriod(db, env, { accountId, keys, attestation, bucket, now, days: plan.days });
  const referral = body.invite_code ? await applyReferral(env, { refereeId: accountId, inviteCode: body.invite_code, keys, attestation, free, now }).catch(() => ({ status: "error" })) : null;
  await statsBump(db, now, "registrations");
  const account = await d1First(db, "SELECT * FROM vip_accounts WHERE id = ?", accountId);
  return json({
    ...accountView(env, account, 1), device_id: device.id, token, recovery_code: recovery,
    free_days: free.granted_days, free_lane: free.lane, attested: !!attestation.ok,
    attestation_reason: attestation.ok ? "" : String(attestation.reason || "missing"), referral,
  }, 201);
}

async function vipRecover(request, env, now) {
  const db = env.VIP_DB;
  const got = await newDevice(request, env, now);
  if (got.response) return got.response;
  const { body, device } = got;
  const hour = Math.floor(now / 3_600_000);
  if ((await bump(db, `recover:${hour}`, (hour + 2) * 3_600_000)) > vipInt(env.VIP_RECOVER_PER_HOUR, 500, 1, 1_000_000)) {
    return vipError(429, "busy", "Too many recoveries this hour. Try again later.");
  }
  const account = normalizeRecovery(body.recovery_code).length === 20
    ? await d1First(db, "SELECT * FROM vip_accounts WHERE recovery_hash = ?", await recoveryHash(body.recovery_code))
    : null;
  if (!account) return vipError(404, "unknown_recovery_code", "That recovery code does not belong to any account.");
  if (account.status !== "active") return vipError(403, "account_blocked", "This account is blocked.");
  const day = Math.floor(now / 86_400_000);
  if ((await bump(db, `recover:${account.id}:${day}`, (day + 2) * 86_400_000)) > 5) {
    return vipError(429, "too_many_recoveries", "This account was recovered too often today. Try again tomorrow.");
  }
  const limit = (VIP_PLANS[account.plan] || VIP_PLANS.launch_free).devices;
  const statements = [];
  let count = await deviceCount(db, account.id);
  // Re-entering this account's recovery code on a phone that is already one of its devices must
  // replace that device, never add another one. The app sends its current device id; honour it
  // whenever it belongs to this account, not only when the account is already at the limit.
  const replace = typeof body.replace_device_id === "string" ? body.replace_device_id.toLowerCase() : "";
  const owned = replace && replace !== device.id &&
    (await d1First(db, "SELECT id FROM vip_devices WHERE id = ? AND account_id = ?", replace, account.id));
  if (owned) {
    statements.push(db.prepare("DELETE FROM vip_tokens WHERE device_id = ?").bind(replace),
      db.prepare("DELETE FROM vip_devices WHERE id = ?").bind(replace));
    count--;
  } else if (count >= limit) {
    const { results } = await db.prepare("SELECT id, created_at, last_seen_at FROM vip_devices WHERE account_id = ? ORDER BY last_seen_at").bind(account.id).all();
    return vipError(409, "device_limit", `This account already has ${count} of ${limit} devices. Remove one from another device, or send replace_device_id with one of these.`, { device_limit: limit, devices: results });
  }
  // Every device added spends budget (removals never refund it), so a recovery code passed
  // around cannot rotate one account through many people.
  if (!(await deviceAddAllowed(db, env, account.id, now))) {
    return vipError(429, "device_swaps_exhausted", "This account added too many devices in the last 30 days. Try again later or keep using a phone that is already on it.");
  }
  const attestation = await attestRegistration(env, body, device.spki, got.challenge, now);
  const { token, stmt } = await issueToken(db, account.id, device.id, now);
  statements.push(db.prepare("INSERT INTO vip_devices (id, account_id, public_key, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?)")
    .bind(device.id, account.id, device.b64, now, now), stmt,
  attestationRow(db, device.id, account.id, attestation, now), deviceLogRow(db, account.id, device.id, "add", now));
  if (owned) statements.push(deviceLogRow(db, account.id, replace, "replace", now));
  await db.batch(statements);
  await statsBump(db, now, "recoveries");
  return json({ ...accountView(env, account, count + 1), device_id: device.id, token,
    attested: !!attestation.ok, attestation_reason: attestation.ok ? "" : String(attestation.reason || "missing") });
}

/**
 * Re-attestation for an existing account: accounts created before attestation was required hold a
 * plain device key that can never be attested after the fact. Signed by the old key, the app sends a
 * fresh attested key (challenge + proof of work, like register); the device row and token rotate in
 * place, so the account, plan and device count do not change and no data clear is needed. In
 * "require" mode a failed attestation changes nothing and says why.
 */
async function vipAttest(request, env, url, now) {
  const db = env.VIP_DB;
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  const { device: oldDevice, account } = auth;
  if (account.status !== "active") return vipError(403, "account_blocked", "This account is blocked.");
  const body = await readJson(request, 32_768);
  if (!body) return vipError(400, "bad_request", "Send JSON.");
  const device = await importDeviceKey(body.public_key);
  if (!device) return vipError(400, "bad_public_key", "public_key must be an ECDSA P-256 key in SPKI form, Base64.");
  if (device.id === oldDevice.id) return vipError(400, "same_device", "Send a fresh key to attest.");
  const pow = await checkPow(env, body.challenge, body.solution, device.id, now);
  if (pow.error === "unavailable") return vipError(503, "vip_accounts_unavailable", "The server has no secret to check challenges with.");
  if (pow.error) return vipError(400, pow.error, "Get a new challenge from /vip/challenge and solve it.");
  if (!(await useOnce(db, pow.key, device.id, now, pow.expires))) {
    return vipError(409, "challenge_used", "This challenge was used already. Get a new one.");
  }
  const existing = await d1First(db, "SELECT account_id FROM vip_devices WHERE id = ?", device.id);
  if (existing) return vipError(409, "device_registered", "This device key is registered already.");
  const attestation = await attestRegistration(env, body, device.spki, body.challenge, now);
  if (attestationSettings(env).mode === "require" && !attestation.ok) {
    return vipError(403, "attestation_failed",
      `Attestation was not accepted (${String(attestation.reason || "missing")}). Nothing was changed.`,
      { attested: false, attestation_reason: String(attestation.reason || "missing") });
  }
  const { token, stmt } = await issueToken(db, account.id, device.id, now);
  await db.batch([
    db.prepare("DELETE FROM vip_tokens WHERE device_id = ?").bind(oldDevice.id),
    db.prepare("DELETE FROM vip_attestations WHERE device_id = ?").bind(oldDevice.id),
    db.prepare("UPDATE vip_devices SET id = ?, public_key = ?, last_seen_at = ? WHERE id = ?")
      .bind(device.id, device.b64, now, oldDevice.id),
    stmt,
    attestationRow(db, device.id, account.id, attestation, now),
    deviceLogRow(db, account.id, device.id, "replace", now),
  ]);
  // An account that got nothing only because attestation was missing gets its free period now,
  // once per phone identity (grantFreePeriod); an account with time left is never touched.
  let free = null;
  const expired = account.plan_expires_at == null || Number(account.plan_expires_at) <= now;
  if (attestation.ok && expired && (!account.free_lane || account.free_lane === "none")) {
    const keys = await identityKeys(env, body.install);
    const bucket = await clientBucket(request, env);
    const plan = VIP_PLANS[account.plan] || VIP_PLANS.launch_free;
    free = await grantFreePeriod(db, env, { accountId: account.id, keys, attestation, bucket, now, days: plan.days });
  }
  const fresh = await d1First(db, "SELECT * FROM vip_accounts WHERE id = ?", account.id);
  const devices = await deviceCount(db, account.id);
  return json({
    ...accountView(env, fresh, devices), device_id: device.id, token,
    attested: !!attestation.ok,
    attestation_reason: attestation.ok ? "" : String(attestation.reason || "missing"),
    free_days: free ? free.granted_days : 0, free_lane: free ? free.lane : (fresh.free_lane || ""),
  });
}

/** Checks a device-signed request: known device, fresh timestamp, unused nonce, valid signature, per-device rate. */
export async function authenticateDevice(request, env, url, now = Date.now()) {
  const db = env.VIP_DB;
  const h = (n) => request.headers.get(n) || "";
  const deviceId = h("X-Vip-Device").toLowerCase();
  const timestamp = h("X-Vip-Timestamp");
  const nonce = h("X-Vip-Nonce");
  const signature = h("X-Vip-Signature");
  if (!/^[0-9a-f]{32}$/.test(deviceId) || !/^[0-9]{10,16}$/.test(timestamp) || !VIP_NONCE.test(nonce) || !signature) {
    return { response: vipError(401, "unsigned", "This request needs the device's signature headers.") };
  }
  if (Math.abs(now - Number(timestamp)) > VIP_MAX_SKEW_MS) {
    return { response: vipError(401, "stale_timestamp", "The request's time is more than 5 minutes off. Check the phone's clock.", { server_time: now }) };
  }
  const device = await d1First(db, "SELECT * FROM vip_devices WHERE id = ?", deviceId);
  if (!device) return { response: vipError(401, "unknown_device", "This device is not registered (or was removed).") };
  const key = await importDeviceKey(device.public_key);
  // v2 signatures also cover the body (SHA-256), so a captured header set cannot be sent with another body.
  const v2 = h("X-Vip-Sign") === "2";
  if (!v2 && String(env.VIP_REQUIRE_SIGN_V2 || "").toLowerCase() === "on") {
    return { response: vipError(401, "unsigned", "This request needs a v2 device signature. Update the app.") };
  }
  const message = v2
    ? vipSigningStringV2(request.method, url.pathname, timestamp, nonce, await bodySha256Hex(await request.clone().text().catch(() => "")))
    : vipSigningString(request.method, url.pathname, timestamp, nonce);
  if (!key || !(await verifyDeviceSignature(key.key, message, signature))) {
    return { response: vipError(401, "bad_signature", "The device signature does not match.") };
  }
  const perWindow = vipInt(env.VIP_REQUESTS_PER_10MIN, 60, 1, 100_000);
  const recent = await d1First(db, "SELECT COUNT(*) AS n FROM vip_nonces WHERE device_id = ? AND created_at > ? AND key LIKE 'n:%'", deviceId, now - 10 * 60_000);
  if (Number(recent?.n ?? 0) >= perWindow) return { response: vipError(429, "rate_limited", "Too many requests from this device. Try again in a few minutes.") };
  if (!(await useOnce(db, `n:${deviceId}:${nonce}`, deviceId, now, now + VIP_NONCE_TTL_MS))) {
    return { response: vipError(401, "replayed", "This request was already used.") };
  }
  const account = await d1First(db, "SELECT * FROM vip_accounts WHERE id = ?", device.account_id);
  if (!account) return { response: vipError(401, "unknown_device", "This device's account no longer exists.") };
  return { device, account };
}

async function vipManifest(request, env, url, token, now) {
  const db = env.VIP_DB;
  if (!env.OFFICIAL_SIGNING_KEY) return vipError(503, "signing_unavailable", "Signing is not configured.");
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  const { device, account } = auth;
  const tokenHash = await vipTokenHash(token);
  const row = await d1First(db, "SELECT account_id, device_id FROM vip_tokens WHERE hash = ?", tokenHash);
  if (!row || row.account_id !== account.id || row.device_id !== device.id) {
    return vipError(401, "bad_token", "This link does not belong to this device.");
  }
  if (account.status !== "active") return vipError(403, "account_blocked", "This account is blocked.");
  const mode = vipMode(env);
  const expired = mode === "paid" && account.plan_expires_at != null && Number(account.plan_expires_at) < now;
  // Expired VIP automatically falls back to the FREE configs (zero VIP leak via withoutVip);
  // active VIP gets per-account credentials: template links ({{uuid}}, {{pass}}) filled for this
  // account only, and the 3X-UI panels hold a client whose expiry the panel enforces by itself.
  const vipLinks = expired ? [] : (await tierConfigs(env, "vip")).filter((l) => LINK.test(l));
  const links = expired ? await freeConfigsSafe(env) : await personalizeLinks(env, vipLinks, account.id);
  // Template links ({{uuid}}/{{pass}}) are dropped when VIP_CRED_SECRET is missing. Say so plainly, in the
  // app and in the Worker log, instead of sending a shorter list (or none) with no reason.
  const droppedTemplates = env.VIP_CRED_SECRET ? 0 : vipLinks.filter(isTemplateLink).length;
  if (droppedTemplates > 0) { try { await logError(env, "vip", new Error(`${droppedTemplates} VIP template link(s) dropped: VIP_CRED_SECRET is not set`)); } catch (_) {} }
  if (!links.length) {
    if (droppedTemplates > 0) return vipError(503, "vip_credentials_unavailable", "The VIP servers need per-account credentials, but VIP_CRED_SECRET is not set on the server.");
    return vipError(503, "no_configs", expired ? "No free servers are available right now." : "No VIP servers are available right now.");
  }
  const payload = b64Lines(links);
  await syncPanelsFor(env, account, now);
  // Daily active: the first fetch of the day per device writes once, then nothing more that day.
  const today = utcDay(now);
  if (device.last_active_day !== today) {
    await db.prepare("UPDATE vip_devices SET last_active_day = ?, last_seen_at = ? WHERE id = ?").bind(today, now, device.id).run();
    await statsBump(db, now, "active");
  }
  const devices = await deviceCount(db, account.id);
  const view = accountView(env, account, devices);
  const manifest = JSON.stringify({
    version: 1,
    id: `official-vip:${account.id}`,
    sequence: now,
    expires: now + SIGNED_TTL_MS,
    sha256: await sha256Hex(payload),
    bytes: utf8.encode(payload).length,
    account: {
      id: account.id,
      token_sha256: tokenHash,
      device: device.id,
      plan: view.plan,
      tier: expired ? "free" : "vip",
      expired,
      status: view.status,
      mode,
      plan_started: view.plan_started,
      plan_expires: view.plan_expires,
      devices,
      device_limit: view.device_limit,
    },
  });
  const signature = await signManifest(manifest, env.OFFICIAL_SIGNING_KEY);
  return new Response(JSON.stringify({ manifest, signature, payload }), {
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "private, no-store" },
  });
}


// ---- referral gift: share the app, both sides get +30 days, once per pair
export function normalizeInvite(code){return String(code||"").toUpperCase().replace(/^MXI/,"").replace(/[^0-9A-Z]/g,"");}
async function inviteHash(code){return hex(await sha256Bytes(utf8.encode("mxi:"+normalizeInvite(code))));}
async function inviteCodeFor(env, accountId){
  const secret=await powSecret(env); if(!secret) return null;
  const mac=await hmac(secret,"maximus-vip-invite:"+accountId);
  const chars=[...mac.slice(0,15)].map(b=>RECOVERY_ALPHABET[b&31]).join("");
  return "MXI-"+chars.match(/.{5}/g).join("-");
}
async function ensureInvite(env, accountId){
  const code=await inviteCodeFor(env,accountId); if(!code) return null;
  await env.VIP_DB.prepare("UPDATE vip_accounts SET invite_hash=? WHERE id=?").bind(await inviteHash(code),accountId).run().catch(()=>{});
  return code;
}
async function applyReferral(env,{refereeId,inviteCode,keys,attestation,free,now}){
  const db=env.VIP_DB;
  if(normalizeInvite(inviteCode).length!==15) return {status:"bad_code"};
  const referrer=await d1First(db,"SELECT * FROM vip_accounts WHERE invite_hash=?",await inviteHash(inviteCode)).catch(()=>null);
  if(!referrer) return {status:"unknown_code"};
  if(referrer.id===refereeId) return {status:"self"};
  if(referrer.status!=="active") return {status:"referrer_blocked"};
  // Referee phone must be genuinely new: identity present, not reused lane.
  if(!keys?.length || free?.reused || free?.lane==="reused") return {status:"not_new_phone"};
  const identityHash=keys[0].hash;
  // Same phone as referrer = self-referral.
  const samePhone=await d1First(db,"SELECT hash FROM vip_identity_links WHERE account_id=? AND hash IN ("+keys.map(()=>"?").join(",")+") LIMIT 1",referrer.id,...keys.map(k=>k.hash)).catch(()=>null);
  if(samePhone) return {status:"self"};
  const day=Math.floor(now/86_400_000);
  if((await bump(db,`referral:${referrer.id}:${day}`,(day+2)*86_400_000))>vipInt(env.VIP_REFERRAL_PER_DAY,5,1,1000)) return {status:"rate_limited"};
  const attested=!!attestation?.ok;
  const requireAtt=String(env.VIP_REFERRAL_REQUIRE_ATTESTATION||"on").toLowerCase()!=="off";
  const status=(!requireAtt||attested)?"rewarded":"pending";
  const existing=await d1First(db,"SELECT * FROM vip_referrals WHERE referee_account_id=?",refereeId).catch(()=>null);
  if(existing){
    if(existing.status!=="pending"||existing.referrer_account_id!==referrer.id) return {status:"already_claimed"};
    if(status!=="rewarded") return {status:"pending_attestation",days:30};
    const upd=await db.prepare("UPDATE vip_referrals SET status='rewarded',rewarded_at=? WHERE referee_account_id=? AND status='pending'").bind(now,refereeId).run();
    if(Number(upd.meta?.changes??0)!==1) return {status:"already_claimed"};
  } else {
    const ins=await db.prepare("INSERT OR IGNORE INTO vip_referrals (referrer_account_id,referee_account_id,referee_identity_hash,status,created_at,rewarded_at) VALUES (?,?,?,?,?,?)")
      .bind(referrer.id,refereeId,identityHash,status,now,status==="rewarded"?now:null).run().catch(()=>null);
    if(!ins||Number(ins.meta?.changes??0)!==1) return {status:"already_claimed"};
  }
  if(status!=="rewarded") return {status:"pending_attestation",days:30};
  const add=30*86_400_000;
  await db.batch([
    db.prepare("UPDATE vip_accounts SET plan_expires_at=CASE WHEN plan_expires_at>? THEN plan_expires_at+? ELSE ? END WHERE id=?").bind(now,add,now+add,referrer.id),
    db.prepare("UPDATE vip_accounts SET plan_expires_at=CASE WHEN plan_expires_at>? THEN plan_expires_at+? ELSE ? END WHERE id=?").bind(now,add,now+add,refereeId),
  ]);
  return {status:"rewarded",days:30};
}
async function vipReferral(request,env,url,now){
  const auth=await authenticateDevice(request,env,url,now); if(auth.response) return auth.response;
  const code=await ensureInvite(env,auth.account.id);
  const row=await d1First(env.VIP_DB,"SELECT COUNT(*) AS n FROM vip_referrals WHERE referrer_account_id=? AND status='rewarded'",auth.account.id).catch(()=>null);
  return json({invite_code:code,invite_link:code?`https://get.drfxai.top/app?invite=${encodeURIComponent(code)}`:null,share_url:"https://get.drfxai.top/app",referral_days:30,rewarded_count:Number(row?.n??0),per_day_limit:vipInt(env.VIP_REFERRAL_PER_DAY,5,1,1000)});
}
async function vipReferralClaim(request,env,url,now){
  const auth=await authenticateDevice(request,env,url,now); if(auth.response) return auth.response;
  const body=await readJson(request,32768); if(!body) return vipError(400,"bad_request","Send JSON.");
  const keys=await identityKeys(env,body.install);
  const attestation=await attestRegistration(env,body,auth.device.spki,body.challenge||"",now).catch(()=>({ok:false}));
  const acct=auth.account;
  const free={reused:acct.free_lane==="reused",lane:acct.free_lane};
  const r=await applyReferral(env,{refereeId:acct.id,inviteCode:body.invite_code,keys,attestation,free,now});
  return json({referral:r});
}

async function vipDevices(request, env, url, now) {
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  const { results } = await env.VIP_DB.prepare("SELECT id, created_at, last_seen_at FROM vip_devices WHERE account_id = ? ORDER BY created_at")
    .bind(auth.account.id).all();
  const limit = (VIP_PLANS[auth.account.plan] || VIP_PLANS.launch_free).devices;
  return json({ device_limit: limit, sign_v2: true, devices: results.map((d) => ({ ...d, this_device: d.id === auth.device.id })) });
}

async function vipRemoveDevice(request, env, url, target, now) {
  const db = env.VIP_DB;
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  if (target === auth.device.id) {
    return vipError(409, "this_device", "This phone cannot remove itself. Remove one of the other devices instead.");
  }
  const owned = await d1First(db, "SELECT id FROM vip_devices WHERE id = ? AND account_id = ?", target, auth.account.id);
  if (!owned) return vipError(404, "unknown_device", "That device is not on this account.");
  await db.batch([db.prepare("DELETE FROM vip_tokens WHERE device_id = ?").bind(target), db.prepare("DELETE FROM vip_devices WHERE id = ?").bind(target),
    deviceLogRow(db, auth.account.id, target, "remove", now)]);
  return json({ removed: target, devices: await deviceCount(db, auth.account.id) });
}


// ---- one-time 3-day trial: locked to account + device key + device fingerprint
//
// The claim row's unique keys are the lock: one claim per account, per device key and per
// fingerprint hash, enforced by the database in one atomic insert. Deleting the app, making a
// new account on the same phone, or replaying the request cannot grant a second trial, because
// the fingerprint survives reinstalls (the app sends a stable device fingerprint, e.g. a hash of
// the Android ID and device model) and only its peppered SHA-256 is stored. Attempts are logged
// and rate-limited per account, per device and per fingerprint.

async function fingerprintHash(env, fingerprint) {
  const secret = await powSecret(env);
  if (!secret) return null;
  return hex(await hmac(secret, "maximus-vip-fingerprint:" + fingerprint));
}

async function trialAttempt(db, accountId, deviceId, fpHash, result, now) {
  await db.prepare("INSERT INTO vip_trial_attempts (account_id, device_id, fingerprint_hash, result, created_at) VALUES (?, ?, ?, ?, ?)")
    .bind(accountId, deviceId, fpHash, result, now).run().catch(() => {});
}

export async function claimTrial(env, account, device, fingerprint, now = Date.now()) {
  const db = env.VIP_DB;
  // The fingerprint is required only for accounts with no install identity (apps from
  // before the guard); identity-linked accounts are locked by claimTrial3 below.
  const linkedEarly = await d1First(db, "SELECT hash FROM vip_identity_links WHERE account_id = ? LIMIT 1", account.id).catch(() => null);
  const hasFp = typeof fingerprint === "string" && fingerprint.length >= 16 && fingerprint.length <= 256;
  if (!hasFp && !linkedEarly) {
    await trialAttempt(db, account.id, device.id, null, "bad_fingerprint", now);
    return { error: "bad_fingerprint", status: 400 };
  }
  const fpHash = await fingerprintHash(env, hasFp ? fingerprint : "identity-only:" + account.id);
  if (!fpHash) return { error: "vip_accounts_unavailable", status: 503 };
  if (account.status !== "active") {
    await trialAttempt(db, account.id, device.id, fpHash, "account_blocked", now);
    return { error: "account_blocked", status: 403 };
  }
  const day = Math.floor(now / 86_400_000);
  const perDay = vipInt(env.VIP_TRIAL_ATTEMPTS_PER_DAY, 5, 1, 1000);
  for (const key of [`trial:acct:${account.id}:${day}`, `trial:dev:${device.id}:${day}`, `trial:fp:${fpHash}:${day}`]) {
    if ((await bump(db, key, (day + 2) * 86_400_000)) > perDay) {
      await trialAttempt(db, account.id, device.id, fpHash, "rate_limited", now);
      return { error: "rate_limited", status: 429 };
    }
  }
  const base = Number(account.plan_expires_at || 0) > now ? Number(account.plan_expires_at) : now;
  const expires = base + VIP_PLANS.trial3.days * 86_400_000;
  try {
    await db.prepare("INSERT INTO vip_trial_claims (account_id, device_id, fingerprint_hash, claimed_at, expires_at) VALUES (?, ?, ?, ?, ?)")
      .bind(account.id, device.id, fpHash, now, expires).run();
  } catch (_) {
    // Unique account/device/fingerprint: this trial was already taken.
    await trialAttempt(db, account.id, device.id, fpHash, "trial_used", now);
    return { error: "trial_used", status: 409 };
  }
  // Once per phone as well as once per account: when this account registered with an install
  // identity, claimTrial3 atomically locks acct + every identity hash + the fingerprint, so a
  // new account on the same phone cannot take the trial again. Accounts from before the guard
  // (no identity links) keep the fingerprint lock above, so existing users keep their one trial.
  const linked = await d1First(db, "SELECT hash FROM vip_identity_links WHERE account_id = ? LIMIT 1", account.id).catch(() => null);
  if (linked) {
    const guard = await claimTrial3(db, env, {
      account, extraKeys: hasFp ? ["fp:" + fpHash.slice(0, 40)] : [], now, days: VIP_PLANS.trial3.days,
    });
    if (guard.error) {
      // Nothing was granted; release the fingerprint claim so a later valid claim can proceed.
      await db.prepare("DELETE FROM vip_trial_claims WHERE account_id = ? AND fingerprint_hash = ?")
        .bind(account.id, fpHash).run().catch(() => {});
      await trialAttempt(db, account.id, device.id, fpHash, guard.error, now);
      return { error: guard.error, status: guard.error === "trial_used" ? 409 : 403 };
    }
  }
  const paid = VIP_SALE_PLANS.includes(account.plan) && Number(account.plan_expires_at || 0) > now;
  await db.prepare("UPDATE vip_accounts SET plan = ?, status = 'active', plan_expires_at = ? WHERE id = ?")
    .bind(paid ? account.plan : "trial3", expires, account.id).run();
  await trialAttempt(db, account.id, device.id, fpHash, "granted", now);
  return { plan: paid ? account.plan : "trial3", plan_expires: expires, trial_days: VIP_PLANS.trial3.days };
}

async function vipTrial(request, env, url, now) {
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  const body = await readJson(request);
  const result = await claimTrial(env, auth.account, auth.device, body?.device_fingerprint, now);
  if (result.error) return vipError(result.status, result.error, "This 3-day trial cannot be claimed.");
  const account = await d1First(env.VIP_DB, "SELECT * FROM vip_accounts WHERE id = ?", auth.account.id);
  await syncPanelsFor(env, account, now);
  return json({ ...accountView(env, account, await deviceCount(env.VIP_DB, account.id)), trial_days: result.trial_days });
}

/** Base64 of the links, one per line (the subscription format). */
function b64Lines(links) {
  const bytes = utf8.encode(links.join("\n"));
  let binary = "";
  for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
  return btoa(binary);
}

/** Brings this account's 3X-UI clients in step when its plan, status or the VIP mode changed. Never throws. */
async function syncPanelsFor(env, account, now) {
  if (!account || !xuiPanels(env).length || !env.VIP_CRED_SECRET) return;
  const target = panelTarget(env, account, now);
  if (account.panel_synced_expires != null && Number(account.panel_synced_expires) === target) return;
  try {
    const limit = (VIP_PLANS[account.plan] || VIP_PLANS.launch_free).devices;
    const r = await xuiSyncAccount(env, account, limit, now);
    if (r.ok) await env.VIP_DB.prepare("UPDATE vip_accounts SET panel_synced_expires = ? WHERE id = ?").bind(target, account.id).run();
    else logError(env, "panels", new Error(r.errors.join("; ")));
  } catch (e) {
    logError(env, "panels", e);
  }
}

/** Cron: accounts whose panel clients are out of step (plan changed, expired, blocked, mode switched). */
export async function syncPanelsSweep(env, now = Date.now(), limit = 200) {
  const db = env.VIP_DB;
  if (!db || !xuiPanels(env).length || !env.VIP_CRED_SECRET) return 0;
  const paid = vipMode(env) === "paid";
  const { results } = await db.prepare(paid
    ? "SELECT * FROM vip_accounts WHERE panel_synced_expires IS NULL OR (status = 'active' AND panel_synced_expires != plan_expires_at) OR (status != 'active' AND panel_synced_expires != -1) LIMIT ?"
    : "SELECT * FROM vip_accounts WHERE panel_synced_expires IS NULL OR (status = 'active' AND panel_synced_expires != 0) OR (status != 'active' AND panel_synced_expires != -1) LIMIT ?").bind(limit).all();
  for (const account of results) await syncPanelsFor(env, account, now);
  return results.length;
}

/** /vipstats for the admin: accounts, devices and today's totals, without anything personal. */
export async function vipStatsText(env, now = Date.now()) {
  const db = env.VIP_DB;
  if (!db) return "VIP accounts are not set up: bind a D1 database as VIP_DB and apply tools/telegram-bot/migrations (see the README).";
  await cleanupVip(env, now).catch(() => {});
  const accounts = await d1First(db, "SELECT COUNT(*) AS n FROM vip_accounts");
  const devices = await d1First(db, "SELECT COUNT(*) AS n FROM vip_devices");
  const today = (await d1First(db, "SELECT * FROM vip_stats_daily WHERE day = ?", utcDay(now))) || {};
  return [
    `VIP accounts (mode: ${vipMode(env)})`,
    `Accounts: ${Number(accounts?.n ?? 0)}`,
    `Devices: ${Number(devices?.n ?? 0)}`,
    `Today (${utcDay(now)} UTC): ${Number(today.active ?? 0)} active, ${Number(today.registrations ?? 0)} new, ${Number(today.recoveries ?? 0)} recovered`,
    ...(await guardStatsLines(env, now)),
  ].join("\n");
}

/** Anti-abuse lines for /vipstats: free-period lanes in the last 24 h, attestation verdicts, list exposure. */
async function guardStatsLines(env, now) {
  const db = env.VIP_DB;
  try {
    const { results: lanes } = await db.prepare("SELECT COALESCE(free_lane, 'before-guard') AS lane, COUNT(*) AS n FROM vip_accounts WHERE created_at > ? GROUP BY 1 ORDER BY 2 DESC").bind(now - 86_400_000).all();
    const { results: verdicts } = await db.prepare("SELECT verdict, COUNT(*) AS n FROM vip_attestations WHERE created_at > ? GROUP BY 1 ORDER BY 2 DESC LIMIT 6").bind(now - 86_400_000).all();
    const vip = (await tierConfigs(env, "vip")).filter((l) => LINK.test(l));
    const shared = vip.filter((l) => !isTemplateLink(l)).length;
    return [
      `Free period, last 24 h: ${lanes.map((r) => `${r.lane} ${r.n}`).join(", ") || "none"}`,
      `Attestation (mode ${attestationSettings(env).mode}), last 24 h: ${verdicts.map((r) => `${r.verdict} ${r.n}`).join(", ") || "none"}`,
      `Shared /vip list: ${sharedVipPolicy(env)}. VIP links: ${vip.length - shared} per-account, ${shared} shared by everyone${shared ? " (anyone who gets one keeps using it: switch them to {{uuid}} links)" : ""}.`,
    ];
  } catch (_) {
    return ["Anti-abuse tables missing: apply migrations/0004_vip_antiabuse.sql."];
  }
}


// ---------------------------------------------------------------- VIP sales (phase 2)
//
// Activation codes, admin /gencode and /revoke, and selling codes in the Telegram bot:
// USDT (TRC20 and BEP20) and TON are verified on-chain automatically, card-to-card is approved by the
// admin from the receipt photo. Everything is gated by VIP_SALES ("on" sells, anything else
// does not) and VIP_MODE ("paid" enforces plan expiry). Prices and payment destinations are
// Worker variables, so turning sales on or off is one variable change, never a deploy:
//   VIP_SALES            "on" | "off"
//   VIP_PRICE_1M_USD / VIP_PRICE_3M_USD       USDT price of vip_1m / vip_3m
//   VIP_PRICE_1M_TON / VIP_PRICE_3M_TON       TON price
//   VIP_PRICE_1M_TOMAN / VIP_PRICE_3M_TOMAN   card-to-card price in toman
//   PAY_USDT_TRC20_ADDRESS, PAY_USDT_BEP20_ADDRESS, PAY_TON_ADDRESS, PAY_CARD_NUMBER, PAY_CARD_NAME
//   PAY_CARD_COMING_SOON  "on" shows card-to-card as coming soon and takes no card payment
// A method whose price or destination is unset is simply not offered.

export const VIP_SALE_PLANS = ["vip_1m", "vip_3m"];
const USDT_TRC20_CONTRACT = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";
const USDT_BEP20_CONTRACT = "0x55d398326f99059ff775485246999027b3197955";
const ERC20_TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
const BSC_RPCS = ["https://bsc-dataseed.binance.org", "https://bsc-dataseed1.binance.org", "https://bsc-dataseed2.binance.org"];
const ORDER_TTL_MS = 24 * 3_600_000;

export function vipSalesOn(env) {
  return String(env.VIP_SALES || "off").trim().toLowerCase() === "on";
}

function priceNum(value) {
  const n = Number(value);
  return Number.isFinite(n) && n > 0 ? n : 0;
}

export function vipPrices(env) {
  return {
    vip_1m: { days: VIP_PLANS.vip_1m.days, usd: priceNum(env.VIP_PRICE_1M_USD), ton: priceNum(env.VIP_PRICE_1M_TON), toman: priceNum(env.VIP_PRICE_1M_TOMAN) },
    vip_3m: { days: VIP_PLANS.vip_3m.days, usd: priceNum(env.VIP_PRICE_3M_USD), ton: priceNum(env.VIP_PRICE_3M_TON), toman: priceNum(env.VIP_PRICE_3M_TOMAN) },
  };
}

export function cardComingSoon(env) {
  return String(env.PAY_CARD_COMING_SOON || "").trim().toLowerCase() === "on";
}

/** Which payment methods can actually take money right now (price and destination both set). */
export function paymentMethods(env) {
  const p = vipPrices(env);
  const cardSoon = cardComingSoon(env);
  return {
    usdt: Boolean(env.PAY_USDT_TRC20_ADDRESS) && VIP_SALE_PLANS.every((id) => p[id].usd > 0),
    usdt_bep20: Boolean(env.PAY_USDT_BEP20_ADDRESS) && VIP_SALE_PLANS.every((id) => p[id].usd > 0),
    ton: Boolean(env.PAY_TON_ADDRESS) && VIP_SALE_PLANS.every((id) => p[id].ton > 0),
    card: !cardSoon && Boolean(env.PAY_CARD_NUMBER) && VIP_SALE_PLANS.every((id) => p[id].toman > 0),
    card_coming_soon: cardSoon,
  };
}

/** Public store description for the app: the buy button appears only when sales is on. */
export function vipStore(env) {
  const prices = vipPrices(env);
  const methods = paymentMethods(env);
  return {
    sales: vipSalesOn(env),
    mode: vipMode(env),
    buy_available: vipSalesOn(env) && (methods.usdt || methods.usdt_bep20 || methods.ton || methods.card),
    card_coming_soon: methods.card_coming_soon,
    trial_days: VIP_PLANS.trial.days,
    trial3_days: VIP_PLANS.trial3.days,
    gift_available: vipSalesOn(env),
    gift_code_days: 30,
    referral_available: true,
    referral_days: 30,
    share_url: env.VIP_SHARE_URL || "https://get.drfxai.top/app",
    // Forced-update gate for VIP/purchase UX only; entitlement is always decided server-side.
    min_app_build: Number(env.VIP_MIN_APP_BUILD || 0) || 0,
    update_url: env.VIP_UPDATE_URL || "https://github.com/drfxai/MAXIMUS-VPN/releases/latest",
    plans: VIP_SALE_PLANS.map((id) => ({ id, days: prices[id].days, unlimited: true, traffic: "unlimited download and upload", price_usd: prices[id].usd || null, price_ton: prices[id].ton || null, price_toman: prices[id].toman || null })),
    methods,
  };
}

// ---- activation codes: MXV-XXXXX-XXXXX-XXXXX-XXXXX, only the SHA-256 is stored

export function normalizeCode(code) {
  return String(code || "").toUpperCase().replace(/^MXV/, "").replace(/[^0-9A-Z]/g, "");
}

export async function codeHash(code) {
  return hex(await sha256Bytes(utf8.encode("mxv:" + normalizeCode(code))));
}

function newActivationCode() {
  const chars = [...randomBytes(20)].map((b) => RECOVERY_ALPHABET[b & 31]).join("");
  return "MXV-" + chars.match(/.{5}/g).join("-");
}

/** Creates one unused code for a plan; returns the raw code once (only its hash is kept). */
export async function createActivationCode(env, plan, now = Date.now(), expiresAt = null, boundAccountId = null) {
  if (!VIP_SALE_PLANS.includes(plan)) throw new Error("unknown plan");
  const code = newActivationCode();
  await env.VIP_DB.prepare("INSERT INTO vip_codes (hash, plan, status, created_at, expires_at, bound_account_id) VALUES (?, ?, 'unused', ?, ?, ?)")
    .bind(await codeHash(code), plan, now, expiresAt, boundAccountId).run();
  return code;
}

/**
 * Redeems a code onto an account: the code is consumed atomically (one use, its own plan only),
 * and the plan time stacks on top of any paid time the account still has.
 */
export async function redeemCode(env, account, code, now = Date.now()) {
  const db = env.VIP_DB;
  if (normalizeCode(code).length !== 20) return { error: "bad_code", status: 400 };
  const hash = await codeHash(code);
  const row = await d1First(db, "SELECT * FROM vip_codes WHERE hash = ?", hash);
  if (!row) return { error: "unknown_code", status: 404 };
  if (row.bound_account_id && row.bound_account_id !== account.id) return { error: "code_bound_other", status: 403 };
  if (row.status === "redeemed") return { error: "code_used", status: 409 };
  if (row.status !== "unused") return { error: "code_revoked", status: 409 };
  if (row.expires_at != null && Number(row.expires_at) < now) return { error: "code_expired", status: 410 };
  const used = await db.prepare("UPDATE vip_codes SET status = 'redeemed', redeemed_by = ?, redeemed_at = ? WHERE hash = ? AND status = 'unused'")
    .bind(account.id, now, hash).run();
  if (Number(used?.meta?.changes ?? 0) !== 1) return { error: "code_used", status: 409 };
  const days = (VIP_PLANS[row.plan] || VIP_PLANS.vip_1m).days;
  const paidUntil = VIP_SALE_PLANS.includes(account.plan) && Number(account.plan_expires_at || 0) > now
    ? Number(account.plan_expires_at) : now;
  const expires = paidUntil + days * 86_400_000;
  await db.prepare("UPDATE vip_accounts SET plan = ?, status = 'active', plan_started_at = ?, plan_expires_at = ? WHERE id = ?")
    .bind(row.plan, Math.min(Number(account.plan_started_at || now), now), expires, account.id).run();
  return { plan: row.plan, plan_expires: expires };
}

async function vipRedeem(request, env, url, now) {
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  const day = Math.floor(now / 86_400_000);
  if ((await bump(env.VIP_DB, `redeem:${auth.account.id}:${day}`, (day + 2) * 86_400_000)) > vipInt(env.VIP_REDEEM_PER_DAY, 10, 1, 1000)) {
    return vipError(429, "rate_limited", "Too many activation attempts today. Try again tomorrow.");
  }
  const body = await readJson(request);
  const result = await redeemCode(env, auth.account, body?.code, now);
  if (result.error) return vipError(result.status, result.error, "This activation code cannot be used.");
  const account = await d1First(env.VIP_DB, "SELECT * FROM vip_accounts WHERE id = ?", auth.account.id);
  await syncPanelsFor(env, account, now);
  return json({ ...accountView(env, account, await deviceCount(env.VIP_DB, account.id)), redeemed: result.plan });
}


// ---- in-app purchase orders: the app buys directly, no Telegram round-trip
//
// POST /vip/orders {plan, method} (device-signed) creates an order bound to this account and
// returns the exact amount, network and receiving address. POST /vip/orders/<id>/claim
// {tx_hash} verifies the payment on-chain and applies the plan to the same account at once:
// no transferable activation code is issued, and one transaction can pay for one order only.
// Card-to-card stays "coming soon" here until receipt upload exists in the app.

function orderPayment(env, plan, method) {
  const prices = vipPrices(env)[plan];
  if (!prices) return null;
  if (method === "usdt") return { amount: prices.usd, currency: "USDT", network: "TRC20 (Tron)", address: env.PAY_USDT_TRC20_ADDRESS || "" };
  if (method === "usdt_bep20") return { amount: prices.usd, currency: "USDT", network: "BEP20 (BNB Smart Chain)", address: env.PAY_USDT_BEP20_ADDRESS || "" };
  if (method === "ton") return { amount: prices.ton, currency: "TON", network: "TON", address: env.PAY_TON_ADDRESS || "" };
  return null;
}

function orderView(env, order) {
  const pay = orderPayment(env, order.plan, order.method) || {};
  return {
    order_id: order.id, plan: order.plan, method: order.method, status: order.status,
    // amount is the exact unique amount for this order (price + small salt); the app must
    // show amount_text verbatim and the buyer must send exactly that, not the round price.
    amount: Number(order.amount), amount_text: order.amount_text || String(order.amount),
    currency: order.currency, network: pay.network || "",
    address: pay.address || "", unlimited: true, expires_at: Number(order.created_at) + ORDER_TTL_MS,
    gift: Boolean(order.gift), recipient_account_id: order.recipient_account_id || null,
  };
}

const METHOD_DECIMALS = { usdt: 6, usdt_bep20: 18, ton: 9 };

/**
 * Creates a pending order. Crypto orders get a unique exact amount (uniqueAmount): the
 * payment can then only ever match this order, so a stranger who sees the transaction
 * hash cannot claim it first. The pending-amount unique index (migration 0005) makes
 * collisions impossible; on a collision a fresh order id (fresh salt) is tried.
 */
async function createOrderRow(env, { chatId, plan, method, accountId, now, gift = false, buyerAccountId = null, recipientAccountId = null }) {
  const pay = orderPayment(env, plan, method);
  const prices = vipPrices(env)[plan];
  const baseAmount = method === "card" ? prices.toman : pay.amount;
  const currency = method === "card" ? "TOMAN" : pay.currency;
  for (let attempt = 0; attempt < 20; attempt++) {
    const id = hex(randomBytes(6));
    const unique = METHOD_DECIMALS[method] ? uniqueAmount(baseAmount, id, METHOD_DECIMALS[method]) : null;
    const order = {
      id, chat_id: chatId, plan, method, currency, status: "pending", created_at: now,
      account_id: accountId, gift: gift ? 1 : 0, buyer_account_id: buyerAccountId,
      recipient_account_id: recipientAccountId, amount: unique ? Number(unique.text) : baseAmount,
      amount_units: unique ? unique.units : null, amount_text: unique ? unique.text : String(baseAmount),
    };
    try {
      await env.VIP_DB.prepare("INSERT INTO vip_orders (id, chat_id, plan, method, amount, currency, status, created_at, account_id, amount_units, gift, buyer_account_id, recipient_account_id) VALUES (?, ?, ?, ?, ?, ?, 'pending', ?, ?, ?, ?, ?, ?)")
        .bind(id, chatId, plan, method, order.amount, currency, now, accountId, order.amount_units, order.gift, buyerAccountId, recipientAccountId).run();
      return order;
    } catch (e) {
      if (!/unique|constraint/i.test(String(e?.message || e))) throw e;
    }
  }
  throw new Error("could not allocate a unique order amount");
}

/** Exact amount text for a stored order, rebuilt from amount_units (for bot messages). */
function orderAmountText(order) {
  const decimals = METHOD_DECIMALS[order.method];
  if (!decimals || !order.amount_units) return String(order.amount);
  const units = BigInt(order.amount_units);
  const whole = 10n ** BigInt(decimals);
  return `${units / whole}.${(units % whole).toString().padStart(decimals, "0")}`.replace(/0+$/, "").replace(/\.$/, "");
}

async function vipCreateOrder(request, env, url, now) {
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  if (!vipSalesOn(env)) return vipError(503, "sales_off", "VIP sales are not open right now.");
  const body = await readJson(request);
  const plan = String(body?.plan || "");
  const method = String(body?.method || "");
  if (!VIP_SALE_PLANS.includes(plan)) return vipError(400, "bad_plan", "Choose the 1-month or 3-month plan.");
  if (method === "card") return vipError(503, "card_coming_soon", "Card-to-card payment is coming soon. Please pay with USDT or TON.");
  const methods = paymentMethods(env);
  if (!methods[method]) return vipError(503, "method_unavailable", "That payment method is not available right now.");
  const gift = body?.gift === true;
  let recipient = null;
  if (gift && body?.recipient_account_id) {
    recipient = String(body.recipient_account_id).trim().toLowerCase();
    if (!/^[0-9a-f]{32}$/.test(recipient)) return vipError(400, "bad_recipient", "That recipient account ID is not valid.");
    if (recipient === auth.account.id) return vipError(400, "bad_recipient", "Buy for yourself without the gift option.");
    const row = await d1First(env.VIP_DB, "SELECT id, status FROM vip_accounts WHERE id = ?", recipient);
    if (!row || row.status !== "active") return vipError(404, "unknown_recipient", "That recipient account was not found.");
  }
  const day = Math.floor(now / 86_400_000);
  if ((await bump(env.VIP_DB, `orders:${auth.account.id}:${day}`, (day + 2) * 86_400_000)) > vipInt(env.VIP_ORDERS_PER_DAY, 20, 1, 1000)) {
    return vipError(429, "rate_limited", "Too many orders today. Try again tomorrow.");
  }
  if (gift && (await bump(env.VIP_DB, `gift-orders:${auth.account.id}:${day}`, (day + 2) * 86_400_000)) > vipInt(env.VIP_GIFT_ORDERS_PER_DAY, 10, 1, 1000)) {
    return vipError(429, "rate_limited", "Too many gift orders today. Try again tomorrow.");
  }
  // Reuse a still-pending order for the same plan, method and gift target instead of piling up orders.
  const pending = await d1First(env.VIP_DB,
    "SELECT * FROM vip_orders WHERE account_id = ? AND plan = ? AND method = ? AND gift = ? AND COALESCE(recipient_account_id, '') = ? AND status = 'pending' AND created_at > ? ORDER BY created_at DESC",
    auth.account.id, plan, method, gift ? 1 : 0, recipient || "", now - ORDER_TTL_MS);
  if (pending && pending.amount_units) return json(orderView(env, { ...pending, amount_text: orderAmountText(pending) }));
  const order = await createOrderRow(env, { chatId: 0, plan, method, accountId: auth.account.id, now,
    gift, buyerAccountId: auth.account.id, recipientAccountId: recipient });
  return json(orderView(env, order), 201);
}

/** Applies a paid plan to an account, stacking on paid time still left (trial time does not stack). */
async function applyPaidPlan(env, account, plan, now) {
  const days = (VIP_PLANS[plan] || VIP_PLANS.vip_1m).days;
  const paidUntil = VIP_SALE_PLANS.includes(account.plan) && Number(account.plan_expires_at || 0) > now
    ? Number(account.plan_expires_at) : now;
  const expires = paidUntil + days * 86_400_000;
  await env.VIP_DB.prepare("UPDATE vip_accounts SET plan = ?, status = 'active', plan_started_at = ?, plan_expires_at = ? WHERE id = ?")
    .bind(plan, Math.min(Number(account.plan_started_at || now), now), expires, account.id).run();
  return expires;
}

async function vipClaimOrder(request, env, url, orderId, now) {
  const auth = await authenticateDevice(request, env, url, now);
  if (auth.response) return auth.response;
  if (auth.account.status !== "active") return vipError(403, "account_blocked", "This account is blocked.");
  const day = Math.floor(now / 86_400_000);
  if ((await bump(env.VIP_DB, `claim:${auth.account.id}:${day}`, (day + 2) * 86_400_000)) > vipInt(env.VIP_CLAIMS_PER_DAY, 20, 1, 1000)) {
    return vipError(429, "rate_limited", "Too many payment checks today. Try again tomorrow.");
  }
  const order = await d1First(env.VIP_DB, "SELECT * FROM vip_orders WHERE id = ? AND (account_id = ? OR buyer_account_id = ?)", orderId, auth.account.id, auth.account.id);
  if (!order) return vipError(404, "unknown_order", "That order does not belong to this account.");
  if (order.status === "paid") {
    const account = await d1First(env.VIP_DB, "SELECT * FROM vip_accounts WHERE id = ?", auth.account.id);
    // A gift code is shown exactly once, at payment time; only its hash is stored.
    return json({ ...accountView(env, account, await deviceCount(env.VIP_DB, auth.account.id)), order_id: order.id, paid: true,
      gift: Boolean(order.gift), recipient_account_id: order.recipient_account_id || null, gift_code: null });
  }
  if (order.status !== "pending" || now - Number(order.created_at) > ORDER_TTL_MS) {
    return vipError(410, "order_expired", "This order has expired. Create a new order and pay again.");
  }
  const body = await readJson(request);
  const txHash = String(body?.tx_hash || "").trim().replace(/^0x/i, "").toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(txHash)) return vipError(400, "bad_tx_hash", "Send the transaction hash (64 hex characters).");
  const seen = await d1First(env.VIP_DB, "SELECT id FROM vip_orders WHERE tx_hash = ?", txHash);
  if (seen) return vipError(409, "tx_used", "That transaction was already used for an order.");
  if (!(await verifyCryptoPayment(env, order, txHash))) {
    return vipError(402, "payment_not_found", "Payment not found yet, or the amount, network or address does not match. Wait a minute and check again.");
  }
  let marked;
  try {
    marked = await env.VIP_DB.prepare("UPDATE vip_orders SET status = 'paid', paid_at = ?, tx_hash = ? WHERE id = ? AND status = 'pending'")
      .bind(now, txHash, order.id).run();
  } catch (_) {
    return vipError(409, "tx_used", "That transaction was already used for an order.");
  }
  if (Number(marked?.meta?.changes ?? 0) !== 1) return vipError(409, "order_not_pending", "This order is no longer pending.");
  if (order.gift) {
    const code = newActivationCode();
    const giftExpires = now + 30 * 86_400_000;
    await env.VIP_DB.prepare("INSERT INTO vip_codes (hash, plan, status, created_at, expires_at, bound_account_id) VALUES (?, ?, 'unused', ?, ?, ?)")
      .bind(await codeHash(code), order.plan, now, giftExpires, order.recipient_account_id || null).run();
    await env.VIP_DB.prepare("UPDATE vip_orders SET code_hash = ? WHERE id = ?").bind(await codeHash(code), order.id).run();
    const account = await d1First(env.VIP_DB, "SELECT * FROM vip_accounts WHERE id = ?", auth.account.id);
    return json({ ...accountView(env, account, await deviceCount(env.VIP_DB, auth.account.id)), order_id: order.id, paid: true,
      gift: true, recipient_account_id: order.recipient_account_id || null, gift_code: code, gift_code_expires_at: giftExpires });
  }
  await applyPaidPlan(env, auth.account, order.plan, now);
  const account = await d1First(env.VIP_DB, "SELECT * FROM vip_accounts WHERE id = ?", auth.account.id);
  await syncPanelsFor(env, account, now);
  return json({ ...accountView(env, account, await deviceCount(env.VIP_DB, auth.account.id)), order_id: order.id, paid: true });
}

// ---- admin commands: /gencode, /revoke, /unrevoke, /sales

async function salesAdmin(chatId, command, args, env, now = Date.now()) {
  const db = env.VIP_DB;
  if (!db) return send(env, chatId, "VIP accounts are not set up: bind a D1 database as VIP_DB first.");
  if (command === "/gencode") {
    const plan = args[0];
    const count = Math.min(Math.max(Number(args[1]) || 1, 1), 50);
    if (!VIP_SALE_PLANS.includes(plan)) return send(env, chatId, "Usage: /gencode vip_1m [count] or /gencode vip_3m [count]");
    const bound = /^[0-9a-f]{32}$/.test(String(args[2] || "").toLowerCase()) ? String(args[2]).toLowerCase() : null;
    const codes = [];
    for (let i = 0; i < count; i++) codes.push(await createActivationCode(env, plan, now, null, bound));
    return sendChunks(env, chatId, `${count} activation code(s) for ${plan} (${VIP_PLANS[plan].days} days). Each works once${bound ? ` and only on account ${bound}` : ""}; keep them private.`, codes);
  }
  if (command === "/revoke" && args[0] === "code") {
    const hash = await codeHash(args[1] || "");
    const r = await db.prepare("UPDATE vip_codes SET status = 'revoked' WHERE hash = ? AND status = 'unused'").bind(hash).run();
    return send(env, chatId, Number(r?.meta?.changes ?? 0) === 1 ? "Code revoked. It can no longer be redeemed." : "No unused code matches that.");
  }
  if (command === "/revoke" || command === "/unrevoke") {
    const id = String(args[0] || "").toLowerCase();
    if (!/^[0-9a-f]{32}$/.test(id)) return send(env, chatId, `Usage: ${command} <account_id> or /revoke code <code>`);
    const account = await d1First(db, "SELECT id, plan, status FROM vip_accounts WHERE id = ?", id);
    if (!account) return send(env, chatId, "No VIP account with that id.");
    if (command === "/revoke") {
      await db.batch([
        db.prepare("UPDATE vip_accounts SET status = 'blocked' WHERE id = ?").bind(id),
        db.prepare("DELETE FROM vip_tokens WHERE account_id = ?").bind(id),
      ]);
      await syncPanelsFor(env, await d1First(db, "SELECT * FROM vip_accounts WHERE id = ?", id), now);
      return send(env, chatId, `Account ${id} blocked and its links revoked. Other accounts are untouched.`);
    }
    await db.prepare("UPDATE vip_accounts SET status = 'active' WHERE id = ?").bind(id).run();
    await syncPanelsFor(env, await d1First(db, "SELECT * FROM vip_accounts WHERE id = ?", id), now);
    return send(env, chatId, `Account ${id} is active again (plan ${account.plan}).`);
  }
  if (command === "/sales") {
    const store = vipStore(env);
    const orders = await d1First(db, "SELECT COUNT(*) AS n, SUM(status = 'paid') AS paid FROM vip_orders").catch(() => null);
    const codes = await d1First(db, "SELECT SUM(status = 'unused') AS unused, SUM(status = 'redeemed') AS redeemed FROM vip_codes");
    const methods = paymentMethods(env);
    return send(env, chatId, [
      `VIP sales: ${store.sales ? "ON" : "OFF"} · mode: ${store.mode}`,
      `Methods ready: USDT-TRC20 ${methods.usdt ? "yes" : "no"} · USDT-BEP20 ${methods.usdt_bep20 ? "yes" : "no"} · TON ${methods.ton ? "yes" : "no"} · card ${methods.card ? "yes" : methods.card_coming_soon ? "coming soon" : "no"}`,
      `Orders: ${Number(orders?.n ?? 0)} total, ${Number(orders?.paid ?? 0)} paid`,
      `Codes: ${Number(codes?.unused ?? 0)} unused, ${Number(codes?.redeemed ?? 0)} redeemed`,
    ].join("\n"));
  }
  return send(env, chatId, adminHelp());
}

// ---- selling in the bot: /buy -> plan -> method -> pay -> code

const PLAN_LABEL = { vip_1m: "VIP 1 month · unlimited download and upload", vip_3m: "VIP 3 months · unlimited download and upload" };

async function buyCommand(chatId, env, accountId = "", gift = false) {
  if (!vipSalesOn(env)) {
    return send(env, chatId, "VIP is free right now; no payment is needed.\nدر حال حاضر VIP رایگان است و نیازی به پرداخت نیست.");
  }
  const methods = paymentMethods(env);
  if (!methods.usdt && !methods.usdt_bep20 && !methods.ton && !methods.card) {
    return send(env, chatId, "VIP sales are being set up; payment is not open yet. VIP stays free until then.\nفروش VIP در حال آماده‌سازی است و هنوز پرداخت باز نشده است.");
  }
  const bound = String(accountId || "").trim().toLowerCase();
  const unboundGift = gift && bound === "unbound";
  if (!unboundGift && !/^[0-9a-f]{32}$/.test(bound)) {
    if (env.STORE) {
      await env.STORE.put(`await_buy_account:${chatId}`, "1", { expirationTtl: 3600 });
      await env.STORE.put(`await_buy_gift:${chatId}`, gift ? "1" : "0", { expirationTtl: 3600 });
    }
    return send(env, chatId, gift
      ? "🎁 Buy VIP for a friend: send your friend's VIP account ID from MAXIMUS → VIP, and the gift code will work only on that account. Or send /giftcode to get a one-time gift code you can share with anyone (valid 30 days).\n🎁 خرید VIP برای دوست: شناسه حساب VIP دوستتان را بفرستید تا کد فقط روی همان حساب کار کند؛ یا /giftcode را بفرستید تا کد هدیه یک‌بارمصرف بگیرید (۳۰ روز اعتبار)."
      : "Send your VIP account ID from MAXIMUS → VIP first. The activation code is bound to that account and cannot be transferred.\nاول شناسه حساب VIP خود را از برنامه، بخش VIP بفرستید؛ کد فعال‌سازی فقط روی همان حساب کار می‌کند و قابل انتقال نیست.");
  }
  if (!unboundGift) {
    const account = await d1First(env.VIP_DB, "SELECT id, status FROM vip_accounts WHERE id = ?", bound);
    if (!account || account.status !== "active") {
      return send(env, chatId, "That VIP account ID was not found. Check it in MAXIMUS → VIP and send it again.\nاین شناسه حساب پیدا نشد؛ از بخش VIP برنامه بررسی و دوباره ارسال کنید.");
    }
  }
  if (env.STORE) {
    await env.STORE.put(`buy_account:${chatId}`, unboundGift ? "unbound" : bound, { expirationTtl: 86_400 });
    await env.STORE.put(`buy_gift:${chatId}`, gift ? "1" : "0", { expirationTtl: 86_400 });
    await env.STORE.delete(`await_buy_account:${chatId}`).catch(() => {});
    await env.STORE.delete(`await_buy_gift:${chatId}`).catch(() => {});
  }
  const prices = vipPrices(env);
  // Telegram Bot API button styles: "primary" (blue), "success" (green), "danger" (red).
  // Blue = standard choice, green = best value; no custom colours exist in the Bot API.
  const PLAN_BUTTON = {
    vip_1m: { icon: "⭐", style: "primary", tag: "" },
    vip_3m: { icon: "👑", style: "success", tag: " · BEST VALUE 🔥" },
  };
  const label = (id) => `${PLAN_BUTTON[id].icon} VIP ${id === "vip_1m" ? "1 month" : "3 months"} · ${prices[id].days} days` +
    (prices[id].usd ? ` · ${prices[id].usd} USDT` : "") +
    (prices[id].toman ? ` · ${prices[id].toman.toLocaleString("en-US")} تومان` : "") +
    ` · ♾️ Unlimited${PLAN_BUTTON[id].tag}`;
  return send(env, chatId, {
    text: (gift ? "🎁 Gift VIP for a friend\n" : "👑 MAXIMUS VIP\n") + "♾️ Unlimited download and upload on every plan.\nChoose your VIP plan:\n\nپلن VIP را انتخاب کنید؛ حجم دانلود و آپلود نامحدود است:",
    reply_markup: { inline_keyboard: [
      ...VIP_SALE_PLANS.map((id) => [{ text: label(id), callback_data: `buy:plan:${id}`, style: PLAN_BUTTON[id].style }]),
      ...(gift ? [] : [[{ text: "🎁 Buy for a friend · خرید برای دوست", callback_data: "buy:giftstart:vip_1m", style: "primary" }]]),
    ] },
  });
}

async function buyCallback(query, env, now = Date.now()) {
  const chatId = query.message?.chat?.id;
  const data = String(query.data || "");
  if (!chatId || !data.startsWith("buy:")) return false;
  await telegram(env, "answerCallbackQuery", { callback_query_id: query.id });
  if (!vipSalesOn(env) || !env.VIP_DB) {
    await send(env, chatId, "VIP is free right now; no payment is needed.");
    return true;
  }
  const [, step, plan, method] = data.split(":");
  if (step === "giftstart") { await buyCommand(chatId, env, "", true); return true; }
  if (!VIP_SALE_PLANS.includes(plan)) return true;
  const methods = paymentMethods(env);
  if (step === "plan") {
    // Green highlights the lowest-fee route (BEP20); blue is the standard choice.
    // Card-to-card stays unstyled (neutral) while it is coming soon: red means danger in Telegram.
    const buttons = [];
    if (methods.usdt_bep20) buttons.push([{ text: "⚡ USDT (BEP20) · lowest fee", callback_data: `buy:method:${plan}:usdt_bep20`, style: "success" }]);
    if (methods.usdt) buttons.push([{ text: "🟢 USDT (TRC20)", callback_data: `buy:method:${plan}:usdt`, style: "primary" }]);
    if (methods.ton) buttons.push([{ text: "💎 TON", callback_data: `buy:method:${plan}:ton`, style: "primary" }]);
    if (methods.card) buttons.push([{ text: "💳 کارت‌به‌کارت · Card-to-card", callback_data: `buy:method:${plan}:card`, style: "primary" }]);
    else if (methods.card_coming_soon) buttons.push([{ text: "💳 کارت‌به‌کارت (به‌زودی) · Card-to-card (coming soon) ⏳", callback_data: `buy:method:${plan}:card` }]);
    await send(env, chatId, { text: `${plan === "vip_3m" ? "👑" : "⭐"} ${PLAN_LABEL[plan]}\n💳 How do you want to pay?\nروش پرداخت را انتخاب کنید:`, reply_markup: { inline_keyboard: buttons } });
    return true;
  }
  if (step === "method" && method === "card" && methods.card_coming_soon) {
    await send(env, chatId, "Card-to-card payment is coming soon; no card payment is taken yet. Please pay with USDT or TON.\nکارت‌به‌کارت به‌زودی فعال می‌شود؛ فعلاً پرداخت کارت‌به‌کارت گرفته نمی‌شود. لطفاً با USDT یا TON پرداخت کنید.");
    return true;
  }
  if (step !== "method" || !methods[method]) return true;
  const prices = vipPrices(env)[plan];
  const amount = method === "usdt" || method === "usdt_bep20" ? prices.usd : method === "ton" ? prices.ton : prices.toman;
  const currency = method === "usdt" || method === "usdt_bep20" ? "USDT" : method === "ton" ? "TON" : "TOMAN";
  const boundAccount = env.STORE ? await env.STORE.get(`buy_account:${chatId}`) : null;
  const gift = env.STORE ? (await env.STORE.get(`buy_gift:${chatId}`)) === "1" : false;
  const recipient = gift && boundAccount && /^[0-9a-f]{32}$/.test(boundAccount) ? boundAccount : null;
  if (!gift && (!boundAccount || !/^[0-9a-f]{32}$/.test(boundAccount))) {
    await send(env, chatId, "Start again with /buy and send your VIP account ID first; the code is bound to that account.");
    return true;
  }
  if (gift && boundAccount !== "unbound" && !recipient) {
    await send(env, chatId, "Start again with /gift and send your friend's VIP account ID, or /giftcode for a shareable one-time code.");
    return true;
  }
  const order = await createOrderRow(env, { chatId, plan, method, accountId: recipient, now, gift, recipientAccountId: recipient });
  const orderId = order.id;
  const exactAmount = order.amount_text;
  if (env.STORE) await env.STORE.put(`pending_pay:${chatId}`, orderId, { expirationTtl: 86_400 });
  if (method === "card") {
    await send(env, chatId, [
      `Order ${orderId}: ${PLAN_LABEL[plan]}`,
      `مبلغ: ${amount.toLocaleString("en-US")} تومان`,
      `شماره کارت: ${env.PAY_CARD_NUMBER}`,
      env.PAY_CARD_NAME ? `به نام: ${env.PAY_CARD_NAME}` : "",
      "بعد از پرداخت، عکس رسید را همین‌جا بفرستید تا پس از تأیید، کد فعال‌سازی ارسال شود.",
    ].filter(Boolean).join("\n"));
  } else {
    const address = method === "usdt" ? env.PAY_USDT_TRC20_ADDRESS : method === "usdt_bep20" ? env.PAY_USDT_BEP20_ADDRESS : env.PAY_TON_ADDRESS;
    const network = method === "usdt" ? "TRC20 (Tron)" : method === "usdt_bep20" ? "BEP20 (BNB Smart Chain)" : "TON";
    await send(env, chatId, [
      `Order ${orderId}: ${PLAN_LABEL[plan]}`,
      `Send exactly ${exactAmount} ${currency} on ${network} to:`,
      address,
      "The exact amount identifies your order; a round amount will not be accepted. Then send the transaction hash here and your activation code is delivered automatically.",
      `دقیقاً ${exactAmount} ${currency} روی شبکه ${network} به آدرس بالا بفرستید و هش تراکنش را همین‌جا ارسال کنید. مبلغ دقیق، سفارش شما را مشخص می‌کند؛ مبلغ رند پذیرفته نمی‌شود.`,
    ].join("\n"));
  }
  return true;
}

async function pendingOrder(env, chatId) {
  if (!env.VIP_DB) return null;
  const id = env.STORE ? await env.STORE.get(`pending_pay:${chatId}`) : null;
  const order = id
    ? await d1First(env.VIP_DB, "SELECT * FROM vip_orders WHERE id = ? AND chat_id = ? AND status = 'pending'", id, chatId)
    : await d1First(env.VIP_DB, "SELECT * FROM vip_orders WHERE chat_id = ? AND status = 'pending' ORDER BY created_at DESC", chatId);
  if (!order) return null;
  if (Date.now() - Number(order.created_at) > ORDER_TTL_MS) {
    await env.VIP_DB.prepare("UPDATE vip_orders SET status = 'expired' WHERE id = ?").bind(order.id).run();
    return null;
  }
  return order;
}

/** Base58check (Tron addresses) to the 21-byte hex form explorers also use. */
function tronAddressHex(address) {
  const alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
  let n = 0n;
  for (const ch of String(address || "")) {
    const i = alphabet.indexOf(ch);
    if (i < 0) return "";
    n = n * 58n + BigInt(i);
  }
  return n.toString(16).padStart(50, "0").slice(0, 42);
}

/**
 * Checks a crypto payment on-chain with the guard verifiers: official USDT contract,
 * exact unique amount for this order, our destination, confirmed, and made after the
 * order was created (2 minutes of chain-clock skew allowed; the exact amount is only
 * revealed to the buyer, so this cannot be pre-claimed). Orders without amount_units
 * predate the hardening and are refused; the buyer creates a fresh order.
 */
export async function verifyCryptoPayment(env, order, txHash, fetchImpl = env.fetchImpl || fetch) {
  try {
    if (!order.amount_units) return false;
    const notBefore = Number(order.created_at || 0) - 120_000;
    const guardEnv = { ...env, fetchImpl };
    if (order.method === "usdt") {
      const r = await verifyTrc20(guardEnv, { txHash, to: env.PAY_USDT_TRC20_ADDRESS, units: order.amount_units, notBefore });
      return !!r.ok;
    }
    if (order.method === "usdt_bep20") {
      const rpcs = env.BSC_RPC_URL ? [env.BSC_RPC_URL] : BSC_RPCS;
      for (const rpc of rpcs) {
        const r = await verifyBep20({ ...guardEnv, BSC_RPC_URL: rpc }, { txHash, to: env.PAY_USDT_BEP20_ADDRESS, units: order.amount_units, notBefore }).catch(() => null);
        if (r?.ok) return true;
        if (r && r.reason !== "not_found") return false;
      }
      return false;
    }
    if (order.method === "ton") {
      const r = await verifyTon(guardEnv, { txHash, to: env.PAY_TON_ADDRESS, units: order.amount_units, notBefore });
      return !!r.ok;
    }
  } catch (_) {
    return false;
  }
  return false;
}

/** Marks an order paid exactly once and delivers its code; a repeated payment never makes a second code. */
async function deliverOrder(env, order, now = Date.now()) {
  if (!order.gift && !order.account_id) return null; // unbound orders never deliver a transferable code
  const code = newActivationCode();
  const hash = await codeHash(code);
  const r = await env.VIP_DB.prepare("UPDATE vip_orders SET status = 'paid', paid_at = ?, code_hash = ? WHERE id = ? AND status = 'pending'")
    .bind(now, hash, order.id).run();
  if (Number(r?.meta?.changes ?? 0) !== 1) return null;
  const giftExpires = order.gift ? now + 30 * 86_400_000 : null;
  const boundTo = order.gift ? (order.recipient_account_id || null) : order.account_id;
  await env.VIP_DB.prepare("INSERT INTO vip_codes (hash, plan, status, created_at, expires_at, bound_account_id) VALUES (?, ?, 'unused', ?, ?, ?)")
    .bind(hash, order.plan, now, giftExpires, boundTo).run();
  if (env.STORE) await env.STORE.delete(`pending_pay:${order.chat_id}`).catch(() => {});
  await send(env, order.chat_id, order.gift ? [
    `🎁 Payment confirmed. Your gift ${PLAN_LABEL[order.plan]} code:`,
    code,
    boundTo
      ? "Share it with your friend; it works once and only on their account. Valid 30 days."
      : "Share it with a friend; whoever enters it first in MAXIMUS → VIP gets the plan. It works once. Valid 30 days.",
    "🎁 پرداخت تأیید شد. کد هدیه را برای دوستتان بفرستید؛ یک بار کار می‌کند و ۳۰ روز اعتبار دارد.",
  ].join("\n") : [
    `Payment confirmed. Your ${PLAN_LABEL[order.plan]} activation code:`,
    code,
    "Enter it in MAXIMUS → VIP → activation code. It works once and only on your account.",
    "پرداخت تأیید شد. کد فعال‌سازی را در برنامه، بخش VIP وارد کنید.",
  ].join("\n"));
  return code;
}

async function cryptoPaid(chatId, txHash, env, now = Date.now()) {
  const order = await pendingOrder(env, chatId);
  if (!order || order.method === "card") {
    return send(env, chatId, "No pending crypto order. Start with /buy.");
  }
  const clean = String(txHash || "").trim().replace(/^0x/i, "").toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(clean)) return send(env, chatId, "Send the transaction hash (64 hex characters).");
  const seen = await d1First(env.VIP_DB, "SELECT id FROM vip_orders WHERE tx_hash = ?", clean);
  if (seen) return send(env, chatId, "That transaction was already used for an order.");
  if (!(await verifyCryptoPayment(env, order, clean))) {
    return send(env, chatId, "Payment not found yet or amount/address does not match. Wait a minute and send the hash again.\nپرداخت هنوز پیدا نشد؛ کمی صبر کنید و دوباره هش را بفرستید.");
  }
  try {
    await env.VIP_DB.prepare("UPDATE vip_orders SET tx_hash = ? WHERE id = ? AND status = 'pending'").bind(clean, order.id).run();
  } catch (_) {
    return send(env, chatId, "That transaction was already used for an order.");
  }
  await deliverOrder(env, order, now);
}

/** Card-to-card receipt photo: forwarded to the admin with approve/reject buttons. */
async function receiptPhoto(message, env) {
  const chatId = message.chat.id;
  const order = await pendingOrder(env, chatId);
  if (!order || order.method !== "card") return false;
  if (cardComingSoon(env)) {
    await send(env, chatId, "Card-to-card payment is coming soon; no card payment is taken yet. Please pay with USDT or TON.\nکارت‌به‌کارت به‌زودی فعال می‌شود؛ فعلاً پرداخت کارت‌به‌کارت گرفته نمی‌شود. لطفاً با USDT یا TON پرداخت کنید.");
    return true;
  }
  const photo = message.photo[message.photo.length - 1];
  await telegram(env, "sendPhoto", {
    chat_id: Number(String(env.ADMIN_ID).trim()),
    photo: photo.file_id,
    caption: `Card payment receipt\nOrder ${order.id}: ${PLAN_LABEL[order.plan]}, ${Number(order.amount).toLocaleString("en-US")} تومان\nBuyer chat: ${chatId}`,
    reply_markup: { inline_keyboard: [[
      { text: "Approve and send code", callback_data: `sale:ok:${order.id}` },
      { text: "Reject", callback_data: `sale:no:${order.id}` },
    ]] },
  });
  await send(env, chatId, "رسید دریافت شد؛ پس از تأیید مدیر کد فعال‌سازی ارسال می‌شود.");
  return true;
}

async function saleCallback(query, env, now = Date.now()) {
  const data = String(query.data || "");
  if (!data.startsWith("sale:")) return false;
  await telegram(env, "answerCallbackQuery", { callback_query_id: query.id });
  if (!isAdmin(env, query.from?.id) || !env.VIP_DB) return true;
  const [, action, orderId] = data.split(":");
  const order = await d1First(env.VIP_DB, "SELECT * FROM vip_orders WHERE id = ? AND status = 'pending'", orderId);
  if (!order) {
    await send(env, query.message.chat.id, "That order is no longer pending.");
    return true;
  }
  if (action === "ok" && order.method === "card" && cardComingSoon(env)) {
    await send(env, query.message.chat.id, "Card-to-card is coming soon; card orders cannot be approved yet.");
    return true;
  }
  if (action === "no") {
    await env.VIP_DB.prepare("UPDATE vip_orders SET status = 'rejected' WHERE id = ?").bind(order.id).run();
    await send(env, order.chat_id, "رسید پرداخت تأیید نشد. اگر پرداختی انجام داده‌اید با پشتیبانی در تماس باشید.");
    await send(env, query.message.chat.id, `Order ${order.id} rejected.`);
    return true;
  }
  await deliverOrder(env, order, now);
  await send(env, query.message.chat.id, `Order ${order.id} approved; code sent to the buyer.`);
  return true;
}
