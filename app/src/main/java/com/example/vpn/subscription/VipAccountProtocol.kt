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
 */
object VipAccountProtocol {
    const val HEADER_DEVICE = "X-Vip-Device"
    const val HEADER_TIMESTAMP = "X-Vip-Timestamp"
    const val HEADER_NONCE = "X-Vip-Nonce"
    const val HEADER_SIGNATURE = "X-Vip-Signature"
    /** A challenge harder than this is refused rather than draining the battery. */
    const val MAX_POW_BITS = 26

    private val random = SecureRandom()

    fun deviceId(spki: ByteArray): String = hex(sha256(spki)).take(32)

    fun signingString(method: String, path: String, timestamp: Long, nonce: String): String =
        "${method.uppercase()}\n$path\n$timestamp\n$nonce"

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
        nonce: String = newNonce()
    ): Map<String, String> {
        val signature = sign(signingString(method, path, timestamp, nonce).toByteArray(Charsets.UTF_8))
        return linkedMapOf(
            HEADER_DEVICE to deviceId,
            HEADER_TIMESTAMP to timestamp.toString(),
            HEADER_NONCE to nonce,
            HEADER_SIGNATURE to java.util.Base64.getEncoder().encodeToString(signature)
        )
    }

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
            planStarted = o.optLong("plan_started", 0L),
            status = o.optString("status", "active").ifBlank { "active" }
        )
    }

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
            o.optBoolean("buy_available"), o.optBoolean("card_coming_soon"), plans, methods,
            trialDays = o.optInt("trial_days", 0).coerceIn(0, 3650),
            trial3Days = o.optInt("trial3_days", 0).coerceIn(0, 30)
        )
    }

    /** An in-app purchase order: pay [amount] [currency] on [network] to [address], then claim with the tx hash. */
    data class Order(
        val id: String, val plan: String, val method: String, val amount: Double,
        val currency: String, val network: String, val address: String, val expiresAt: Long
    )

    fun parseOrder(json: String): Order {
        val o = JSONObject(json)
        val id = o.getString("order_id")
        require(Regex("[0-9a-f]{12}").matches(id)) { "bad order id" }
        return Order(
            id, o.optString("plan"), o.optString("method"), o.optDouble("amount"),
            o.optString("currency"), o.optString("network"), o.optString("address"), o.optLong("expires_at")
        )
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
