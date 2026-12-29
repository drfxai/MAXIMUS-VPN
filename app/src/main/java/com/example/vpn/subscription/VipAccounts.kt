package com.example.vpn.subscription

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.data.security.SecureStorage
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

/** Downloads this install's personal signed VIP list; null when the install has no VIP account. */
interface VipPersonalSource {
    /** The account id and the signed envelope, or null without an account; throws on a network or server error. */
    fun fetch(): Pair<String, String>?

    /** The account as the verified manifest describes it (plan, devices). */
    fun verified(info: OfficialSigning.AccountInfo)
}

/**
 * This install's anonymous VIP account (phase 1, free during launch): no email or phone, only a device key made
 * in the Android Keystore. On the first VIP open the app gets a proof-of-work challenge, solves it off the main
 * thread, registers the key and keeps the account id, the personal token and the recovery code encrypted with
 * the Keystore-backed [SecureStorage]. Every personal request is signed by the device key.
 *
 * Nothing here can lock the user out: when registering fails (no network, server not set up yet) the VIP list
 * keeps coming from the shared `/vip.signed` and the next VIP open tries again.
 */
class VipAccounts private constructor(context: Context) : VipPersonalSource {

    data class Record(
        val accountId: String,
        val deviceId: String,
        val token: String,
        val recoveryCode: String?,
        val keyAlias: String,
        val plan: String,
        val mode: String,
        val planExpires: Long,
        val devices: Int,
        val deviceLimit: Int,
        /** The server verifies body-covering v2 signatures (it said `sign_v2: true`). */
        val signV2: Boolean = false,
        /** Signed-manifest tier: "vip" while the plan runs, "free" after expiry. */
        val tier: String = "",
        val expired: Boolean = false,
        /** The server verified this device key's Android attestation. */
        val attested: Boolean = false,
        val planStarted: Long = 0L,
        /** "active", or "blocked" by the admin. */
        val accountStatus: String = "active",
        /** The one-time 72-hour test was granted to (or already used by) this account or phone. */
        val trial72hClaimed: Boolean = false
    ) {
        /** Active VIP: free configs are cut/hidden so beginners only see the VIP list. */
        fun isVipActive(now: Long): Boolean = tier == "vip" && !expired && (planExpires == 0L || planExpires > now)

        fun toJson(): String = JSONObject().put("account_id", accountId).put("device_id", deviceId).put("token", token)
            .put("recovery_code", recoveryCode ?: "").put("key_alias", keyAlias).put("plan", plan).put("mode", mode)
            .put("plan_expires", planExpires).put("devices", devices).put("device_limit", deviceLimit)
            .put("sign_v2", signV2).put("tier", tier).put("expired", expired).put("attested", attested)
            .put("plan_started", planStarted).put("status", accountStatus).put("trial72h", trial72hClaimed).toString()

        val view: VipAccountProtocol.AccountView
            get() = VipAccountProtocol.AccountView(plan, mode, accountStatus, planStarted, planExpires, devices, deviceLimit)

        fun with(v: VipAccountProtocol.AccountView): Record = copy(
            plan = v.plan, mode = v.mode, accountStatus = v.status, planStarted = v.planStarted,
            planExpires = v.planExpires, devices = v.devices, deviceLimit = v.deviceLimit
        )

        companion object {
            fun fromJson(text: String): Record? = runCatching {
                val o = JSONObject(text)
                Record(o.getString("account_id"), o.getString("device_id"), o.getString("token"),
                    o.optString("recovery_code").takeIf { it.isNotBlank() }, o.getString("key_alias"),
                    o.optString("plan", "launch_free"), o.optString("mode", "free"), o.optLong("plan_expires", 0L),
                    o.optInt("devices", 1), o.optInt("device_limit", 3), o.optBoolean("sign_v2", false),
                    o.optString("tier"), o.optBoolean("expired", false), o.optBoolean("attested", false),
                    o.optLong("plan_started", 0L), o.optString("status", "active").ifBlank { "active" },
                    o.optBoolean("trial72h", false))
            }.getOrNull()
        }
    }

    enum class Status { NONE, REGISTERING, READY, OFFLINE }

    data class State(val status: Status = Status.NONE, val record: Record? = null, val error: String? = null)

    /** The outcome of an activation or recovery code typed on the VIP screen. */
    sealed class CodeResult {
        object NotAvailableYet : CodeResult()
        object Recovered : CodeResult()
        /** The account's own recovery code typed on this phone: already here, no new device. */
        object AlreadyOnThisDevice : CodeResult()
        object Activated : CodeResult()
        data class Failed(val error: String, val message: String) : CodeResult()
    }

    /** The outcome of a device/store/order call from the VIP sheet. */
    data class ActionResult(
        val ok: Boolean,
        val error: String = "",
        val message: String = "",
        val order: VipAccountProtocol.Order? = null,
        val giftCode: String = "",
        val giftCodeExpiresAt: Long = 0L
    )

    private val app = context.applicationContext
    private val secure = SecureStorage(app)
    private val lock = Mutex()
    private val _state = MutableStateFlow(State(record = load()).let { if (it.record != null) it.copy(status = Status.READY) else it })
    val state: StateFlow<State> = _state.asStateFlow()
    @Volatile private var lastFailedAt = 0L
    /** Server time minus this phone's clock, learned from a "stale timestamp" answer. */
    @Volatile private var clockOffsetMs = 0L

    /** One attempt per address ([VipMirrors.ATTEMPT_TIMEOUT_MS]); [mirrors] moves on to the next address. */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(VipMirrors.ATTEMPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(VipMirrors.ATTEMPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(VipMirrors.ATTEMPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .apply { runCatching { com.example.RayApplication.instance.subscriptionManager.managedPanelDns() }.getOrNull()?.let { dns(it) } }
            .build()
    }

    /** get.drfxai.top, go.drfxai.top, then workers.dev; the last one that answered first. */
    private val mirrors = VipMirrorClient(VipMirrorMemory.shared(), log = { XrayLogManager.w("VIP", it) })

    private fun load(): Record? = Record.fromJson(secure.getAndDecrypt(STORE_KEY))

    private fun save(record: Record?, error: String? = null) {
        val kept = record?.let { if (serverSignsV2 && !it.signV2) it.copy(signV2 = true) else it }
        secure.encryptAndSave(STORE_KEY, kept?.toJson().orEmpty())
        _state.value = State(if (kept != null) Status.READY else Status.NONE, kept, error)
    }

    /** Learned from any server answer: this Worker verifies v2 signatures (the body is covered too). */
    @Volatile private var serverSignsV2 = false

    /**
     * Registers this install once. Safe to call on every VIP open: it returns at once when the account exists,
     * and waits [RETRY_AFTER_MS] after a failure before trying the network again.
     */
    suspend fun ensureRegistered(now: Long = System.currentTimeMillis()): Record? = lock.withLock {
        // An existing account is returned at once. Re-attestation is NOT done here: it runs separately
        // ([reAttestIfNeeded]) after the VIP list refresh, so a slow or refused attestation can never hold
        // up or block an otherwise valid account's list.
        _state.value.record?.let { return@withLock it }
        if (now - lastFailedAt < RETRY_AFTER_MS) return@withLock null
        // This phone was dropped from its account (device removed elsewhere, or a link the server no longer
        // knows). Do not open a new, empty account behind the user's back: say how to rejoin with the recovery
        // code. Removing a device stays the owner's decision, so nothing rejoins automatically. After
        // [LOST_HOLD_MS] a new account is set up as before.
        lostRecovery(now)?.let { code ->
            _state.value = State(Status.NONE, null,
                "This phone is no longer on its VIP account. If you did not remove it, enter the recovery code $code in the VIP sheet to bring it back.")
            return@withLock null
        }
        _state.value = _state.value.copy(status = Status.REGISTERING, error = null)
        val alias = newAlias()
        try {
            val pendingInvite = app.getSharedPreferences("vip_referral", Context.MODE_PRIVATE).getString("pending_invite", null)
            val issued = withContext(Dispatchers.IO) { issue("/vip/register", alias, JSONObject().apply { pendingInvite?.let { put("invite_code", it) } }) }
            val record = Record(issued.accountId, issued.deviceId, issued.token, issued.recoveryCode, alias, issued.plan,
                issued.mode, issued.planExpires, issued.devices, issued.deviceLimit, issued.signV2,
                attested = issued.attested, planStarted = issued.planStarted, accountStatus = issued.status)
            save(record, error = if (issued.attested) null else
                "VIP attestation was not accepted (${issued.attestationReason.ifBlank { "missing" }}); free and no-config modes remain available.")
            XrayLogManager.i("VIP", "VIP account ready; the VIP list now comes from this device's personal signed link.")
            record
        } catch (e: kotlinx.coroutines.CancellationException) {
            deleteKey(alias)
            _state.value = _state.value.copy(status = Status.NONE)
            throw e
        } catch (e: Exception) {
            deleteKey(alias)
            lastFailedAt = now
            XrayLogManager.w("VIP", "VIP account not set up yet (${e.message}); the shared VIP list stays in use.")
            _state.value = State(Status.OFFLINE, null, e.message)
            null
        }
    }

    /**
     * Rotates this account's device key to a fresh attested key (POST /vip/attest, signed by the old
     * key). The account, plan and device count do not change; only device id and token are replaced.
     */
    private suspend fun reAttest(existing: Record): Record {
        val alias = newAlias()
        try {
            val (code, text) = withContext(Dispatchers.IO) {
                mirrors.call { base -> call(Request.Builder().url(base + "/vip/challenge").get()) }
            }
            if (code != 200) throw refused(code, text)
            val challenge = JSONObject(text)
            val spki = createKey(alias, VipAccountProtocol.attestationChallenge(challenge.getString("challenge")))
            val chain = attestationChain(alias) ?: throw NoAttestationChain()
            val newDeviceId = VipAccountProtocol.deviceId(spki)
            val ctx = currentCoroutineContext()
            val solution = withContext(Dispatchers.Default) {
                VipAccountProtocol.solvePow(challenge.getString("challenge"), newDeviceId, challenge.getInt("bits")) { ctx.isActive }
            } ?: throw java.io.IOException("proof of work refused")
            val body = JSONObject()
                .put("public_key", java.util.Base64.getEncoder().encodeToString(spki))
                .put("challenge", challenge.getString("challenge"))
                .put("solution", solution)
                .put("attestation", chain)
            VipInstallIdentity.signals(app)?.let { body.put("install", it) }
            val (code2, text2) = withContext(Dispatchers.IO) { signedCall(existing, "POST", "/vip/attest", body.toString()) }
            if (code2 !in 200..299) throw refused(code2, text2)
            if (VipAccountProtocol.serverSignsV2(text2)) serverSignsV2 = true
            val issued = VipAccountProtocol.parseIssued(text2)
            // A 2xx means the server HAS rotated the device: the old key and token are gone there. The new
            // ones must be kept even when the attestation itself was not accepted ("prefer" mode), or the
            // phone would hold a dead device and lose the account on the next request.
            val next = existing.copy(
                deviceId = issued.deviceId, token = issued.token, keyAlias = alias,
                plan = issued.plan, mode = issued.mode, planExpires = issued.planExpires,
                devices = issued.devices, deviceLimit = issued.deviceLimit, attested = issued.attested
            )
            save(next, error = if (issued.attested) null else
                "VIP attestation was not accepted (${issued.attestationReason.ifBlank { "missing" }}); the VIP account itself is unchanged.")
            deleteKey(existing.keyAlias)
            XrayLogManager.i("VIP", "VIP device key rotated on the same account (attested: ${issued.attested}).")
            return next
        } catch (e: Exception) {
            if (_state.value.record?.keyAlias != alias) deleteKey(alias)
            throw e
        }
    }

    /** Result of [reAttestIfNeeded]. */
    enum class ReAttest { NOT_NEEDED, WAITING, ROTATED, FAILED }

    /**
     * Re-attests an account made before attestation was required (its key is plain). Called after the VIP
     * list refresh, never in front of it: the account keeps working with its current key whatever happens
     * here. A refusal is shown in the account sheet and not retried for a day ([VipAccountProtocol.reAttestRetryAt]).
     */
    suspend fun reAttestIfNeeded(now: Long = System.currentTimeMillis()): ReAttest = lock.withLock {
        val existing = _state.value.record ?: return@withLock ReAttest.NOT_NEEDED
        if (existing.attested) return@withLock ReAttest.NOT_NEEDED
        val prefs = app.getSharedPreferences(ATTEST_PREFS, Context.MODE_PRIVATE)
        if (now < prefs.getLong("retry_at", 0L)) return@withLock ReAttest.WAITING
        try {
            val next = reAttest(existing)
            prefs.edit().remove("retry_at").remove("reason").apply()
            if (next.deviceId != existing.deviceId) ReAttest.ROTATED else ReAttest.NOT_NEEDED
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val definitive = (e is ServerRefused && VipAccountProtocol.isDefinitiveAttestRefusal(e.code, e.error)) ||
                e is NoAttestationChain
            val why = (e as? ServerRefused)?.let { "${it.error}: ${it.serverMessage}" } ?: (e.message ?: e.javaClass.simpleName)
            prefs.edit().putLong("retry_at", VipAccountProtocol.reAttestRetryAt(now, definitive)).putString("reason", why).apply()
            XrayLogManager.w("VIP", "VIP re-attestation failed ($why); the account keeps its current key and its VIP list.")
            // Only a note: the record and the list are untouched.
            _state.value = _state.value.copy(error = "VIP attestation failed: $why. The VIP account and list are not affected.")
            ReAttest.FAILED
        }
    }

    private class NoAttestationChain : java.io.IOException("this phone did not produce an attestation certificate chain")

    /**
     * An activation code, or, for a code that looks like MXR-…, a recovery: this phone joins the
     * account the code belongs to. This account's own recovery code on this phone is a no-op, so
     * the phone is never counted as an extra device.
     */
    suspend fun submitCode(code: String): CodeResult = lock.withLock {
        val text = code.trim()
        if (text.uppercase().startsWith("MXI")) {
            val record = _state.value.record ?: return@withLock CodeResult.NotAvailableYet
            return@withLock try {
                val body = JSONObject().put("invite_code", text)
                VipInstallIdentity.signals(app)?.let { body.put("install", it) }
                val (c, b) = withContext(Dispatchers.IO) { signedCall(record, "POST", "/vip/referral/claim", body.toString()) }
                val status = runCatching { JSONObject(b).getJSONObject("referral").getString("status") }.getOrDefault("")
                if (c in 200..299 && status == "rewarded") CodeResult.Activated
                else CodeResult.Failed(status.ifBlank { "referral" }, "Invite: $status")
            } catch (e: Exception) { CodeResult.Failed("network", e.message ?: "network") }
        }
        if (VipAccountProtocol.isOwnRecoveryCode(text, _state.value.record?.recoveryCode)) {
            return@withLock CodeResult.AlreadyOnThisDevice
        }
        if (VipAccountProtocol.looksLikeRecoveryCode(text)) return@withLock recover(text)
        val record = _state.value.record ?: return@withLock CodeResult.Failed("no_account", "")
        withContext(Dispatchers.IO) {
            runCatching {
                val (code2, body) = signedCall(record, "POST", "/vip/redeem", JSONObject().put("code", text).toString())
                val err = VipAccountProtocol.errorOf(body)
                when {
                    code2 == 501 || err?.first == "codes_not_available" -> CodeResult.NotAvailableYet
                    err != null -> CodeResult.Failed(err.first, err.second)
                    code2 in 200..299 -> {
                        save(record.with(VipAccountProtocol.parseAccountView(body, record.view)))
                        CodeResult.Activated
                    }
                    else -> CodeResult.Failed("unexpected", "HTTP $code2")
                }
            }.getOrElse { CodeResult.Failed("network", it.message.orEmpty()) }
        }
    }

    private suspend fun recover(code: String): CodeResult {
        val alias = newAlias()
        return try {
            // Name this phone's current device so the server replaces it instead of adding a
            // second device for the same phone when the code belongs to this account.
            val body = JSONObject().put("recovery_code", code)
            _state.value.record?.deviceId?.let { body.put("replace_device_id", it) }
            val issued = withContext(Dispatchers.IO) { issue("/vip/recover", alias, body) }
            val previous = _state.value.record
            save(Record(issued.accountId, issued.deviceId, issued.token, code.trim().uppercase(), alias, issued.plan,
                issued.mode, issued.planExpires, issued.devices, issued.deviceLimit, issued.signV2,
                attested = issued.attested, planStarted = issued.planStarted, accountStatus = issued.status,
                trial72hClaimed = previous?.takeIf { it.accountId == issued.accountId }?.trial72hClaimed ?: false),
                error = if (issued.attested) null else
                    "VIP attestation was not accepted (${issued.attestationReason.ifBlank { "missing" }}).")
            previous?.let { if (it.keyAlias != alias) deleteKey(it.keyAlias) }
            clearLostRecoveryCode()
            CodeResult.Recovered
        } catch (e: kotlinx.coroutines.CancellationException) {
            deleteKey(alias)
            throw e
        } catch (e: ServerRefused) {
            deleteKey(alias)
            CodeResult.Failed(e.error, e.serverMessage)
        } catch (e: Exception) {
            deleteKey(alias)
            CodeResult.Failed("network", e.message.orEmpty())
        }
    }

    /** The account's devices from the server (this phone flagged), or null when it cannot be read. */
    suspend fun loadDevices(): List<VipAccountProtocol.DeviceInfo>? = lock.withLock {
        val record = _state.value.record ?: return@withLock null
        withContext(Dispatchers.IO) {
            runCatching {
                val (code, body) = signedCall(record, "GET", "/vip/devices", null)
                if (code !in 200..299) return@runCatching null
                VipAccountProtocol.parseDevices(body).also { devices ->
                    if (devices.isNotEmpty() && devices.size != record.devices) {
                        save(record.copy(devices = devices.size))
                    }
                }
            }.getOrNull()
        }
    }

    /** Removes one of the account's other devices. This phone can never remove itself. */
    suspend fun removeDevice(deviceId: String): ActionResult = lock.withLock {
        val record = _state.value.record ?: return@withLock ActionResult(false, "no_account")
        if (deviceId == record.deviceId) return@withLock ActionResult(false, "this_device")
        withContext(Dispatchers.IO) {
            runCatching {
                val path = "/vip/devices/$deviceId"
                val (code, body) = signedCall(record, "DELETE", path, null)
                val err = VipAccountProtocol.errorOf(body)
                if (err != null) ActionResult(false, err.first, err.second)
                else if (code in 200..299) {
                    save(record.copy(devices = JSONObject(body).optInt("devices", (record.devices - 1).coerceAtLeast(1))))
                    ActionResult(true)
                } else ActionResult(false, "unexpected", "HTTP $code")
            }.getOrElse { ActionResult(false, "network", it.message.orEmpty()) }
        }
    }

    /** This account's invite code/link for sharing MAXIMUS (both sides +30 days). */
    suspend fun referral(): Pair<String, String>? = lock.withLock {
        val record = _state.value.record ?: return@withLock null
        try {
            val (code, body) = withContext(Dispatchers.IO) { signedCall(record, "GET", "/vip/referral", null) }
            if (code !in 200..299) return@withLock null
            val o = JSONObject(body)
            o.optString("invite_code") to o.optString("invite_link")
        } catch (e: Exception) { null }
    }

    /** Live plans, prices and payment methods from GET /vip/store, or null when unreachable. */
    suspend fun loadStore(): VipAccountProtocol.Store? = withContext(Dispatchers.IO) {
        runCatching {
            val (code, body) = mirrors.call { base -> call(Request.Builder().url(base + "/vip/store").get()) }
            if (code in 200..299) VipAccountProtocol.parseStore(body) else null
        }.getOrNull()
    }

    /** Creates (or reuses) an in-app purchase order bound to this account. */
    suspend fun createOrder(plan: String, method: String, gift: Boolean = false, recipientAccountId: String = ""): ActionResult = lock.withLock {
        val record = _state.value.record ?: return@withLock ActionResult(false, "no_account")
        withContext(Dispatchers.IO) {
            runCatching {
                val jsonObj = JSONObject().put("plan", plan).put("method", method)
                if (gift) { jsonObj.put("gift", true); if (recipientAccountId.isNotBlank()) jsonObj.put("recipient_account_id", recipientAccountId.trim()) }
                val json = jsonObj.toString()
                val (code, body) = signedCall(record, "POST", "/vip/orders", json)
                val err = VipAccountProtocol.errorOf(body)
                when {
                    err != null -> ActionResult(false, err.first, err.second)
                    code in 200..299 -> ActionResult(true, order = VipAccountProtocol.parseOrder(body))
                    else -> ActionResult(false, "unexpected", "HTTP $code")
                }
            }.getOrElse { ActionResult(false, "network", it.message.orEmpty()) }
        }
    }

    /** Verifies the payment on-chain; on success the plan is already applied to this account. */
    suspend fun claimOrder(orderId: String, txHash: String): ActionResult = lock.withLock {
        val record = _state.value.record ?: return@withLock ActionResult(false, "no_account")
        withContext(Dispatchers.IO) {
            runCatching {
                val path = "/vip/orders/$orderId/claim"
                val json = JSONObject().put("tx_hash", txHash.trim()).toString()
                val (code, body) = signedCall(record, "POST", path, json)
                val err = VipAccountProtocol.errorOf(body)
                when {
                    err != null -> ActionResult(false, err.first, err.second)
                    code in 200..299 -> {
                        val o = JSONObject(body)
                        if (o.optBoolean("gift")) return@runCatching ActionResult(true, giftCode = o.optString("gift_code"), giftCodeExpiresAt = o.optLong("gift_code_expires_at"))
                        save(record.with(VipAccountProtocol.parseAccountView(body, record.view)))
                        ActionResult(true)
                    }
                    else -> ActionResult(false, "unexpected", "HTTP $code")
                }
            }.getOrElse { ActionResult(false, "network", it.message.orEmpty()) }
        }
    }

    /**
     * The one-time 72-hour test (POST /vip/trial, device-signed, body `device_fingerprint`): the Worker grants it once
     * per account, device key and phone, and adds its days to the plan. "trial_used" is remembered so the card stops
     * offering it.
     */
    suspend fun claimTrial(fingerprint: String): ActionResult = lock.withLock {
        val record = _state.value.record ?: return@withLock ActionResult(false, "no_account")
        if (record.trial72hClaimed) return@withLock ActionResult(false, "trial_used")
        withContext(Dispatchers.IO) {
            runCatching {
                val json = JSONObject().put("device_fingerprint", fingerprint).toString()
                val (code, body) = signedCall(record, "POST", "/vip/trial", json)
                val err = VipAccountProtocol.errorOf(body)
                when {
                    err != null -> {
                        if (err.first == "trial_used") save(record.copy(trial72hClaimed = true))
                        ActionResult(false, err.first, err.second)
                    }
                    code in 200..299 -> {
                        save(record.with(VipAccountProtocol.parseAccountView(body, record.view)).copy(trial72hClaimed = true))
                        ActionResult(true)
                    }
                    else -> ActionResult(false, if (code == 404) "not_found" else "unexpected", "HTTP $code")
                }
            }.getOrElse { ActionResult(false, "network", it.message.orEmpty()) }
        }
    }

    // ---- VipPersonalSource (called by SubscriptionManager on the IO thread)

    override fun fetch(): Pair<String, String>? = fetchWith(_state.value.record ?: return null, retried = false)

    private fun fetchWith(record: Record, retried: Boolean): Pair<String, String> {
        val (code, body) = signedCall(record, "GET", VipSubscription.personalPath(record.token), null)
        if (code == 200) return record.accountId to body
        val err = VipAccountProtocol.errorOf(body)
        when (VipAccountProtocol.staleCredential(code, body, record.deviceId, _state.value.record?.deviceId)) {
            // The key was rotated (re-attestation or recovery) while this request was on its way: the answer is
            // about the old key. Ask again with the current one; never forget the account for it.
            VipAccountProtocol.StaleCredential.RETRY_WITH_CURRENT -> {
                val current = _state.value.record
                if (!retried && current != null) return fetchWith(current, retried = true)
            }
            // This device was removed or its link revoked: forget the device, but keep the recovery code so the
            // user can rejoin the same account instead of silently getting an empty new one.
            VipAccountProtocol.StaleCredential.FORGET -> {
                XrayLogManager.w("VIP", "This device's VIP link is no longer valid (${err?.first}); the recovery code is kept so the same account can be rejoined.")
                record.recoveryCode?.let { rememberLostRecoveryCode(it) }
                deleteKey(record.keyAlias)
                if (_state.value.record?.deviceId == record.deviceId) {
                    save(null, error = "This phone is no longer on its VIP account (${err?.first}).")
                }
            }
            VipAccountProtocol.StaleCredential.NONE -> Unit
        }
        // The server says this account may not have the list (plan over, blocked): say so, so the caller does
        // not fall back to the shared list.
        if (VipAccountProtocol.isEntitlementRefusal(code, body)) throw VipEntitlementRefused(err?.first.orEmpty(), err?.second.orEmpty())
        throw java.io.IOException("HTTP $code${err?.let { ": ${it.first}${if (it.second.isNotBlank()) " (${it.second})" else ""}" }.orEmpty()}")
    }

    /** The recovery code of the account this phone was dropped from, while it is still offered. */
    private fun lostRecovery(now: Long): String? {
        val parts = secure.getAndDecrypt(LOST_KEY).split('|')
        val code = parts.getOrNull(0)?.takeIf { VipAccountProtocol.looksLikeRecoveryCode(it) } ?: return null
        val at = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        if (now - at > LOST_HOLD_MS) { clearLostRecoveryCode(); return null }
        return code
    }
    private fun rememberLostRecoveryCode(code: String) = secure.encryptAndSave(LOST_KEY, "$code|${System.currentTimeMillis()}")
    private fun clearLostRecoveryCode() = secure.encryptAndSave(LOST_KEY, "")

    override fun verified(info: OfficialSigning.AccountInfo) {
        val record = _state.value.record ?: return
        if (record.accountId != info.id) return
        val next = record.copy(plan = info.plan.ifBlank { record.plan }, mode = info.mode, planExpires = info.planExpires,
            devices = info.devices, deviceLimit = info.deviceLimit, tier = info.tier, expired = info.expired,
            planStarted = info.planStarted.takeIf { it > 0L } ?: record.planStarted,
            accountStatus = info.status.ifBlank { record.accountStatus })
        if (next != record) save(next)
    }

    // ---- network

    private class ServerRefused(val error: String, val serverMessage: String, val code: Int) :
        java.io.IOException("HTTP $code: $error")

    /** Challenge, proof of work and register/recover with a new Keystore key under [alias]. */
    private suspend fun issue(path: String, alias: String, body: JSONObject): VipAccountProtocol.Issued {
        // The challenge comes first: the new key is attested against it, so the server knows the attestation
        // was made for this registration and not replayed from another phone.
        val (code, text) = mirrors.call { base -> call(Request.Builder().url(base + "/vip/challenge").get()) }
        if (code != 200) throw refused(code, text)
        val challenge = JSONObject(text)
        val spki = createKey(alias, VipAccountProtocol.attestationChallenge(challenge.getString("challenge")))
        val deviceId = VipAccountProtocol.deviceId(spki)
        val chain = attestationChain(alias)
        if (chain == null) {
            XrayLogManager.w("VIP", "No attestation certificate chain on this phone; the server may refuse the free VIP period.")
        } else body.put("attestation", chain)
        VipInstallIdentity.signals(app)?.let { body.put("install", it) }
        val bits = challenge.getInt("bits")
        val ctx = currentCoroutineContext()
        val solution = withContext(Dispatchers.Default) {
            VipAccountProtocol.solvePow(challenge.getString("challenge"), deviceId, bits) { ctx.isActive }
        } ?: throw java.io.IOException("proof of work refused (difficulty $bits)")
        body.put("public_key", java.util.Base64.getEncoder().encodeToString(spki))
            .put("challenge", challenge.getString("challenge")).put("solution", solution)
        val (code2, text2) = mirrors.call { base -> call(Request.Builder().url(base + path).post(body.toString().toRequestBody(JSON))) }
        if (code2 !in 200..299) throw refused(code2, text2)
        if (VipAccountProtocol.serverSignsV2(text2)) serverSignsV2 = true
        return VipAccountProtocol.parseIssued(text2)
    }

    private fun refused(code: Int, body: String): java.io.IOException =
        VipAccountProtocol.errorOf(body)?.let { ServerRefused(it.first, it.second, code) } ?: java.io.IOException("HTTP $code")

    /** A device-signed request; retried once with the server's clock when this phone's clock is off. */
    private fun signedCall(record: Record, method: String, path: String, json: String?): Pair<Int, String> {
        val key = privateKey(record.keyAlias) ?: throw java.io.IOException("the VIP device key is missing")
        // Signed again for every address (fresh timestamp and nonce); the signature covers the path, not the host.
        fun attempt(): Pair<Int, String> = mirrors.call { base ->
            val headers = VipAccountProtocol.signedHeaders(record.deviceId, method, path, { data ->
                Signature.getInstance("SHA256withECDSA").run { initSign(key); update(data); sign() }
            }, timestamp = System.currentTimeMillis() + clockOffsetMs, body = json, v2 = record.signV2 || serverSignsV2)
            val builder = Request.Builder().url(base + path).header("Accept", "application/json")
            headers.forEach { (k, v) -> builder.header(k, v) }
            builder.method(method, json?.toRequestBody(JSON))
            call(builder)
        }
        val first = attempt()
        if (VipAccountProtocol.serverSignsV2(first.second)) serverSignsV2 = true
        val err = VipAccountProtocol.errorOf(first.second)
        if (first.first == 401 && err?.first == "stale_timestamp") {
            val serverTime = runCatching { JSONObject(first.second).getLong("server_time") }.getOrNull() ?: return first
            clockOffsetMs = serverTime - System.currentTimeMillis()
            return attempt()
        }
        return first
    }

    private fun call(builder: Request.Builder): Pair<Int, String> {
        builder.header("User-Agent", SubscriptionManager.APP_USER_AGENT)
        client.newCall(builder.build()).execute().use { res ->
            val body = res.body ?: return res.code to ""
            if (body.contentLength() > MAX_BODY) throw java.io.IOException("answer too large")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val stream = body.byteStream()
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                if (total > MAX_BODY) throw java.io.IOException("answer too large")
                out.write(buffer, 0, read)
            }
            return res.code to out.toString(Charsets.UTF_8.name())
        }
    }

    // ---- Android Keystore

    private fun newAlias(): String = KEY_PREFIX + java.util.UUID.randomUUID().toString().replace("-", "").take(12)

    /**
     * A new non-exportable P-256 signing key; returns its public key as SPKI bytes. With [attestationChallenge]
     * the Keystore also signs a certificate chain about the key (Android Key Attestation); a phone whose
     * Keystore cannot attest still gets a plain key.
     */
    private fun createKey(alias: String, attestationChallenge: ByteArray? = null): ByteArray {
        fun generate(challenge: ByteArray?): ByteArray {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
            generator.initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .apply { if (challenge != null) setAttestationChallenge(challenge) }
                    .build()
            )
            return generator.generateKeyPair().public.encoded
        }
        if (attestationChallenge == null) return generate(null)
        return try {
            generate(attestationChallenge)
        } catch (e: Exception) {
            XrayLogManager.w("VIP", "Key attestation is not available on this phone (${e.javaClass.simpleName}); using a plain key.")
            deleteKey(alias)
            generate(null)
        }
    }

    /** The key's attestation certificate chain (leaf first), Base64 DER, or null when there is none. */
    private fun attestationChain(alias: String): org.json.JSONArray? = runCatching {
        val chain = KeyStore.getInstance(KEYSTORE).apply { load(null) }.getCertificateChain(alias) ?: return null
        if (chain.size < 2) return null
        org.json.JSONArray().apply { chain.forEach { put(java.util.Base64.getEncoder().encodeToString(it.encoded)) } }
    }.getOrNull()

    private fun privateKey(alias: String): PrivateKey? = runCatching {
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.getKey(alias, null) as? PrivateKey
    }.getOrNull()

    private fun deleteKey(alias: String) {
        runCatching { KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(alias) }
    }

    companion object {
        private const val STORE_KEY = "vip_account_v1"
        /** The recovery code of an account this phone was dropped from, so it can rejoin the same account. */
        private const val LOST_KEY = "vip_account_lost_recovery_v1"
        private const val ATTEST_PREFS = "vip_attest"
        private const val LOST_HOLD_MS = 7 * 24 * 3_600_000L
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_PREFIX = "maximus_vip_device_"
        private const val RETRY_AFTER_MS = 5 * 60_000L
        private const val MAX_BODY = 5L * 1024 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()

        @Volatile private var instance: VipAccounts? = null

        fun get(context: Context): VipAccounts =
            instance ?: synchronized(this) { instance ?: VipAccounts(context).also { instance = it } }
    }
}
