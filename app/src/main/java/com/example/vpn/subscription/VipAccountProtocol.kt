package com.example.vpn.subscription

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The wire format of VIP accounts (phase 1), shared with the Worker (`tools/telegram-bot/worker.js`,
 * "VIP accounts"). Pure JVM code: the Android Keystore part lives in [VipAccounts].
 *
 * - A device is an ECDSA P-256 key; its id is the first 32 hex digits of SHA-256 over the key's SPKI bytes.
 * - Register and recover need a proof of work: a number `n` such that SHA-256("challenge:device_id:n") starts
 *   with the challenge's number of zero bits (a few seconds on a phone, solved off the main thread).
 * - Every personal request is signed by the device: SHA256withECDSA over "METHOD\nPATH\nTIMESTAMP\nNONCE",
 *   sent as X-Vip-Device, X-Vip-Timestamp, X-Vip-Nonce and X-Vip-Signature. The server refuses a timestamp
 *   more than 5 minutes off and a nonce it has seen before.
 * - Signing v2 (X-Vip-Sign: 2) also covers the body: "v2\nMETHOD\nPATH\nTIMESTAMP\nNONCE\nSHA256HEX(body)", so
 *   a captured header set cannot be replayed with another body.
 * - Register and recover also send the device key's attestation certificate chain (its challenge is
 *   [attestationChallenge] of the proof-of-work challenge) and two hashed install signals ([installSignal]),
 *   so the server can grant the free period once per phone. The server decides; nothing here is trusted.
 */
object VipAccountProtocol {
    const val HEADER_DEVICE = "X-Vip-Device"
    const val HEADER_TIMESTAMP = "X-Vip-Timestamp"
    const val HEADER_NONCE = "X-Vip-Nonce"
    const val HEADER_SIGNATURE = "X-Vip-Signature"
    const val HEADER_SIGN_VERSION = "X-Vip-Sign"
    /** A challenge harder than this is refused rather than draining the battery. */
    const val MAX_POW_BITS = 26

    private val random = SecureRandom()

    fun deviceId(spki: ByteArray): String = hex(sha256(spki)).take(32)

    fun signingString(method: String, path: String, timestamp: Long, nonce: String): String =
        "${method.uppercase()}\n$path\n$timestamp\n$nonce"

    fun signingStringV2(method: String, path: String, timestamp: Long, nonce: String, body: String?): String =
        "v2\n${method.uppercase()}\n$path\n$timestamp\n$nonce\n${hex(sha256((body ?: "").toByteArray(Charsets.UTF_8)))}"

    /** The attestation challenge for a proof-of-work challenge (the Worker computes the same). */
    fun attestationChallenge(powChallenge: String): ByteArray =
        sha256("maximus-vip-attest:$powChallenge".toByteArray(Charsets.UTF_8))

    /**
     * An install signal as sent to the server: SHA-256 hex of "<kind>:<raw id>". The raw ANDROID_ID or
     * Widevine id never leaves the phone; the server keys the hash again with its own secret.
     */
    fun installSignal(kind: String, raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it != "9774d56d682e549c" } // the old emulator/broken-ROM constant
            ?.let { hex(sha256("$kind:$it".toByteArray(Charsets.UTF_8))) }

    fun newNonce(): String {
        val bytes = ByteArray(18).also(random::nextBytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * The four headers of a device-signed request. [sign] signs bytes with the device key (SHA256withECDSA,
     * DER, as `java.security.Signature` returns it).
     */
    fun signedHeaders(
        deviceId: String,
        method: String,
        path: String,
        sign: (ByteArray) -> ByteArray,
        timestamp: Long = System.currentTimeMillis(),
        nonce: String = newNonce(),
        body: String? = null,
        /** Only when the server said it checks v2 (`sign_v2: true`); older Workers verify v1 only. */
        v2: Boolean = false
    ): Map<String, String> {
        val text = if (v2) signingStringV2(method, path, timestamp, nonce, body) else signingString(method, path, timestamp, nonce)
        val signature = sign(text.toByteArray(Charsets.UTF_8))
        return linkedMapOf(
            HEADER_DEVICE to deviceId,
            HEADER_TIMESTAMP to timestamp.toString(),
            HEADER_NONCE to nonce,
            HEADER_SIGNATURE to java.util.Base64.getEncoder().encodeToString(signature)
        ).apply { if (v2) put(HEADER_SIGN_VERSION, "2") }
    }

    /**
     * Server answers that mean "this account may not have the VIP list" (plan over, blocked). The app must not
     * then fall back to the shared list: that would hand an expired account the VIP servers anyway.
     */
    val ENTITLEMENT_ERRORS = setOf("plan_expired", "account_blocked", "payment_required", "trial_expired")

    fun isEntitlementRefusal(code: Int, body: String?): Boolean =
        (code == 402 || code == 403) && errorOf(body)?.first in ENTITLEMENT_ERRORS

    fun leadingZeroBits(hash: ByteArray): Int {
        var bits = 0
        for (b in hash) {
            val v = b.toInt() and 0xff
            if (v == 0) { bits += 8; continue }
            return bits + Integer.numberOfLeadingZeros(v) - 24
        }
        return bits
    }

    fun powHash(challenge: String, deviceId: String, solution: String): ByteArray =
        sha256("$challenge:$deviceId:$solution".toByteArray(Charsets.UTF_8))

    /** Finds the proof of work, or null when [bits] is out of range or [active] turns false (cancelled). */
    fun solvePow(challenge: String, deviceId: String, bits: Int, active: () -> Boolean = { true }): String? {
        if (bits < 0 || bits > MAX_POW_BITS) return null
        val md = MessageDigest.getInstance("SHA-256")
        val prefix = "$challenge:$deviceId:".toByteArray(Charsets.UTF_8)
        var n = 0L
        while (true) {
            if (n and 0xFFF == 0L && !active()) return null
            md.reset()
            md.update(prefix)
            val hash = md.digest(n.toString().toByteArray(Charsets.UTF_8))
            if (leadingZeroBits(hash) >= bits) return n.toString()
            n++
        }
    }

    /** What the Worker answers on register and recover (the recovery code only on register). */
    data class Issued(
        val accountId: String,
        val deviceId: String,
        val token: String,
        val recoveryCode: String?,
        val plan: String,
        val mode: String,
        val planExpires: Long,
        val devices: Int,
        val deviceLimit: Int,
        val signV2: Boolean = false,
        val attested: Boolean = false,
        val attestationReason: String = "",
        val planStarted: Long = 0L,
        val status: String = "active"
    )

    fun parseIssued(json: String): Issued {
        val o = JSONObject(json)
        val accountId = o.getString("account_id")
        val token = o.getString("token")
        require(Regex("[0-9a-f]{32}").matches(accountId)) { "bad account id" }
        require(Regex("[A-Za-z0-9_-]{32,64}").matches(token)) { "bad token" }
        return Issued(
            accountId = accountId,
            deviceId = o.getString("device_id"),
            token = token,
            recoveryCode = o.optString("recovery_code").takeIf { it.isNotBlank() },
            plan = o.optString("plan", "launch_free"),
            mode = o.optString("mode", "free"),
            planExpires = o.optLong("plan_expires", 0L),
            devices = o.optInt("devices", 1),
            deviceLimit = o.optInt("device_limit", 3),
            signV2 = o.optBoolean("sign_v2", false),
            attested = o.optBoolean("attested", false),
            attestationReason = o.optString("attestation_reason"),
            planStarted = o.optLong("plan_started", 0L),
            status = o.optString("status", "active").ifBlank { "active" }
        )
    }

    /** True when a server answer says it verifies v2 signatures. */
    fun serverSignsV2(body: String?): Boolean = runCatching { JSONObject(body ?: return false).optBoolean("sign_v2", false) }.getOrDefault(false)

    /**
     * The account as the Worker's account view describes it (redeem, order claim and the 72-hour trial answer with
     * it): plan, mode, dates and devices. Fields the answer leaves out keep [previous]'s values.
     */
    data class AccountView(
        val plan: String, val mode: String, val status: String, val planStarted: Long, val planExpires: Long,
        val devices: Int, val deviceLimit: Int
    )

    fun parseAccountView(json: String, previous: AccountView): AccountView {
        val o = JSONObject(json)
        return AccountView(
            plan = o.optString("plan").ifBlank { previous.plan },
            mode = o.optString("mode").ifBlank { previous.mode },
            status = o.optString("status").ifBlank { previous.status },
            planStarted = if (o.has("plan_started") && !o.isNull("plan_started")) o.optLong("plan_started") else previous.planStarted,
            planExpires = if (o.has("plan_expires") && !o.isNull("plan_expires")) o.optLong("plan_expires") else previous.planExpires,
            devices = o.optInt("devices", previous.devices),
            deviceLimit = o.optInt("device_limit", previous.deviceLimit)
        )
    }

    /**
     * What the Worker's POST /vip/trial (the one-time 72-hour test, device-signed) is sent to tell this phone apart:
     * SHA-256 over a fixed label and the app's ANDROID_ID (which Android already scopes to this app's signing key and
     * user), as 64 hex digits. The raw ID never leaves the phone, and the Worker stores only its own hash of this.
     */
    fun trialFingerprint(androidId: String): String =
        hex(sha256("maximus-vip-trial3:v1:${androidId.trim().lowercase()}".toByteArray(Charsets.UTF_8)))

    /** The Worker's JSON error code and message, when the body is one. */
    fun errorOf(body: String?): Pair<String, String>? = runCatching {
        val o = JSONObject(body ?: return null)
        o.getString("error") to o.optString("message")
    }.getOrNull()

    /** What to do after the personal list answered 401 unknown_device / bad_token. */
    enum class StaleCredential { NONE, RETRY_WITH_CURRENT, FORGET }

    /**
     * A 401 unknown_device / bad_token means the server no longer knows the device or token that signed the
     * request. When the record on the phone has changed since the request was signed (the key was rotated by
     * re-attestation, or a recovery ran meanwhile), the answer is about the OLD credentials: retry with the
     * current ones and never forget the account. Only when the credentials used are still the current ones
     * is the account really gone from this phone.
     */
    fun staleCredential(code: Int, body: String?, usedDeviceId: String, currentDeviceId: String?): StaleCredential {
        val err = errorOf(body)?.first
        if (code != 401 || err !in setOf("unknown_device", "bad_token")) return StaleCredential.NONE
        if (currentDeviceId == null) return StaleCredential.NONE
        return if (currentDeviceId != usedDeviceId) StaleCredential.RETRY_WITH_CURRENT else StaleCredential.FORGET
    }

    /**
     * When to try re-attestation again after a failure. A definitive refusal (the server checked the chain
     * and said no, or this phone cannot produce a chain at all) is not retried for a day: the phone will not
     * change its mind in five minutes, and every attempt costs a Keystore key and a proof of work. Network
     * and server trouble is retried after [RETRY_SHORT_MS].
     */
    fun reAttestRetryAt(now: Long, definitive: Boolean): Long = now + if (definitive) RETRY_DEFINITIVE_MS else RETRY_SHORT_MS

    /** A 4xx answer from /vip/attest that will not change on retry (attestation refused, bad key). */
    fun isDefinitiveAttestRefusal(code: Int, error: String?): Boolean =
        code == 403 && error in setOf("attestation_failed", "attestation_required")

    const val RETRY_SHORT_MS = 5 * 60_000L
    const val RETRY_DEFINITIVE_MS = 24 * 3_600_000L

    /** Recovery codes look like MXR-XXXXX-XXXXX-XXXXX-XXXXX. */
    fun looksLikeRecoveryCode(text: String): Boolean =
        text.trim().uppercase().replace(Regex("[^0-9A-Z]"), "").let { it.startsWith("MXR") && it.length == 23 }

    /** The 20 significant characters of a recovery code; case, spaces and dashes do not matter. */
    fun normalizeRecoveryCode(text: String?): String =
        text.orEmpty().uppercase().replace(Regex("[^0-9A-Z]"), "").removePrefix("MXR")

    /**
     * True when [typed] is this install's own recovery code. Re-entering it on the same phone must
     * be a no-op: recovering would mint a new device key and count this phone as an extra device.
     */
    fun isOwnRecoveryCode(typed: String, own: String?): Boolean {
        val a = normalizeRecoveryCode(typed)
        return a.length == 20 && a == normalizeRecoveryCode(own)
    }

    /** One device on the account, as GET /vip/devices lists it. */
    data class DeviceInfo(val id: String, val createdAt: Long, val lastSeenAt: Long, val thisDevice: Boolean)

    fun parseDevices(json: String): List<DeviceInfo> {
        val arr = JSONObject(json).optJSONArray("devices") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id")
            if (!Regex("[0-9a-f]{32}").matches(id)) null
            else DeviceInfo(id, o.optLong("created_at"), o.optLong("last_seen_at"), o.optBoolean("this_device"))
        }
    }

    /** A purchasable plan from GET /vip/store. Prices are live server values, never baked into the app. */
    data class StorePlan(val id: String, val days: Int, val priceUsd: Double?, val priceTon: Double?, val unlimited: Boolean)

    data class Store(
        val buyAvailable: Boolean,
        val cardComingSoon: Boolean,
        val plans: List<StorePlan>,
        val methods: Set<String>,
        val giftAvailable: Boolean = false,
        val giftCodeDays: Int = 30,
        val minAppBuild: Int = 0,
        val updateUrl: String = "",
        /** Free days every new account gets (`trial_days`). */
        val trialDays: Int = 0,
        /** Days of the one-time test (`trial3_days`, 3 = the 72-hour test); 0 when the server offers none. */
        val trial3Days: Int = 0
    ) {
        /** The one-time test in hours (72 for `trial3_days` 3). */
        val trial3Hours: Int get() = trial3Days * 24
    }

    fun parseStore(json: String): Store {
        val o = JSONObject(json)
        val plans = o.optJSONArray("plans")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val p = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = p.optString("id")
                if (id.isBlank()) null else StorePlan(
                    id, p.optInt("days"),
                    p.optDouble("price_usd").takeIf { !it.isNaN() && it > 0 },
                    p.optDouble("price_ton").takeIf { !it.isNaN() && it > 0 },
                    p.optBoolean("unlimited")
                )
            }
        }.orEmpty()
        val m = o.optJSONObject("methods")
        val methods = listOf("usdt_bep20", "usdt", "ton", "card").filter { m?.optBoolean(it) == true }.toSet()
        return Store(
            o.optBoolean("buy_available"), o.optBoolean("card_coming_soon"), plans, methods, o.optBoolean("gift_available"),
            o.optInt("gift_code_days", 30), o.optInt("min_app_build", 0), o.optString("update_url"),
            trialDays = o.optInt("trial_days", 0).coerceIn(0, 3650),
            trial3Days = o.optInt("trial3_days", 0).coerceIn(0, 30)
        )
    }

    /** An in-app purchase order: pay [amount] [currency] on [network] to [address], then claim with the tx hash. */
    data class Order(
        val id: String, val plan: String, val method: String, val amount: Double,
        val currency: String, val network: String, val address: String, val expiresAt: Long,
        val amountText: String = "", val gift: Boolean = false, val recipientAccountId: String = ""
    ) {
        /** Exact amount to pay, verbatim from the server; never reformat the Double. */
        val exactAmountText: String get() = amountText.ifBlank {
            java.math.BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()
        }
    }

    fun parseOrder(json: String): Order {
        val o = JSONObject(json)
        val id = o.getString("order_id")
        require(Regex("[0-9a-f]{12}").matches(id)) { "bad order id" }
        val amountText = o.optString("amount_text").takeIf { Regex("[0-9]+(\\.[0-9]+)?").matches(it) }.orEmpty()
        return Order(
            id, o.optString("plan"), o.optString("method"), o.optDouble("amount"),
            o.optString("currency"), o.optString("network"), o.optString("address"), o.optLong("expires_at"),
            amountText, o.optBoolean("gift"), o.optString("recipient_account_id")
        )
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
