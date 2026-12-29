package com.example

import com.example.vpn.subscription.OfficialSigning
import com.example.vpn.subscription.VipAccountProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * VIP accounts, phase 1: the device-signed request headers, the proof of work and the personal manifest's
 * account binding, in the exact format the Worker (tools/telegram-bot) checks.
 */
class VipAccountProtocolTest {
    private fun ecKeys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val official = ecKeys()
    private val officialKey = java.util.Base64.getEncoder().encodeToString(official.public.encoded)
    private val now = System.currentTimeMillis()
    private val account = "0123456789abcdef0123456789abcdef"

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun deviceIdIsTheFirst32HexDigitsOfTheSpkiHash() {
        val device = ecKeys()
        val id = VipAccountProtocol.deviceId(device.public.encoded)
        assertEquals(hex(MessageDigest.getInstance("SHA-256").digest(device.public.encoded)).take(32), id)
        assertTrue(Regex("[0-9a-f]{32}").matches(id))
    }

    @Test fun signedHeadersVerifyWithTheDeviceKeyOverMethodPathTimeNonce() {
        val device = ecKeys()
        val path = "/vip/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA.signed"
        val headers = VipAccountProtocol.signedHeaders("d".repeat(32), "get", path, { data ->
            Signature.getInstance("SHA256withECDSA").run { initSign(device.private); update(data); sign() }
        }, timestamp = 1_800_000_000_000L, nonce = "nonce-000000000001")
        assertEquals(setOf("X-Vip-Device", "X-Vip-Timestamp", "X-Vip-Nonce", "X-Vip-Signature"), headers.keys)
        assertEquals("1800000000000", headers["X-Vip-Timestamp"])
        val message = "GET\n$path\n1800000000000\nnonce-000000000001"
        assertEquals(message, VipAccountProtocol.signingString("get", path, 1_800_000_000_000L, "nonce-000000000001"))
        val sig = java.util.Base64.getDecoder().decode(headers["X-Vip-Signature"])
        assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(device.public); update(message.toByteArray()); verify(sig) })
        // Another path (or method) does not verify with the same signature.
        assertFalse(Signature.getInstance("SHA256withECDSA").run { initVerify(device.public); update(message.replace("GET", "DELETE").toByteArray()); verify(sig) })
    }

    @Test fun noncesAreFreshAndInTheServersFormat() {
        val a = VipAccountProtocol.newNonce()
        val b = VipAccountProtocol.newNonce()
        assertTrue(a != b)
        assertTrue(Regex("[A-Za-z0-9_-]{16,64}").matches(a))
    }

    @Test fun proofOfWorkMatchesTheWorkersHash() {
        // Same vector as computed with Node's crypto for the Worker's powHash().
        val challenge = "v1.1800000600000.8.00112233445566778899aabb.0123456789abcdef0123456789abcdef"
        assertEquals("3cb768fd5cd714a4d6990a30ab080116b628ae05daed945a8357b23bfe3d50f8",
            hex(VipAccountProtocol.powHash(challenge, "0123456789abcdef0123456789abcdef", "42")))
        val solution = VipAccountProtocol.solvePow(challenge, "0123456789abcdef0123456789abcdef", 10)!!
        assertTrue(VipAccountProtocol.leadingZeroBits(VipAccountProtocol.powHash(challenge, "0123456789abcdef0123456789abcdef", solution)) >= 10)
        assertNull(VipAccountProtocol.solvePow(challenge, "x", VipAccountProtocol.MAX_POW_BITS + 1))
        assertNull(VipAccountProtocol.solvePow(challenge, "x", 30))
        assertNull(VipAccountProtocol.solvePow(challenge, "x", 24) { false })
        assertEquals(8, VipAccountProtocol.leadingZeroBits(byteArrayOf(0, 0x80.toByte())))
        assertEquals(15, VipAccountProtocol.leadingZeroBits(byteArrayOf(0, 1)))
    }

    @Test fun registerAnswersParseAndRecoveryCodesAreRecognised() {
        val issued = VipAccountProtocol.parseIssued(JSONObject().put("account_id", account).put("device_id", "d".repeat(32))
            .put("token", "A".repeat(43)).put("recovery_code", "MXR-ABCDE-FGHJK-MNPQR-STVWX").put("plan", "launch_free")
            .put("mode", "free").put("plan_expires", 5L).put("devices", 1).put("device_limit", 3).toString())
        assertEquals(account, issued.accountId)
        assertEquals("MXR-ABCDE-FGHJK-MNPQR-STVWX", issued.recoveryCode)
        assertEquals(3, issued.deviceLimit)
        assertThrows(Exception::class.java) { VipAccountProtocol.parseIssued("""{"account_id":"x","device_id":"d","token":"short"}""") }
        assertTrue(VipAccountProtocol.looksLikeRecoveryCode("mxr-abcde-fghjk-mnpqr-stvwx"))
        assertFalse(VipAccountProtocol.looksLikeRecoveryCode("VIP-1M-1234"))
        assertEquals("codes_not_available" to "Activation codes are not available yet.",
            VipAccountProtocol.errorOf("""{"error":"codes_not_available","message":"Activation codes are not available yet."}"""))
        assertNull(VipAccountProtocol.errorOf("not json"))
    }

    @Test fun ownRecoveryCodeIsRecognisedSoTheSamePhoneAddsNoDevice() {
        val own = "MXR-ABCDE-FGHJK-MNPQR-STVWX"
        assertTrue(VipAccountProtocol.isOwnRecoveryCode(own, own))
        assertTrue(VipAccountProtocol.isOwnRecoveryCode("mxr abcde fghjk mnpqr stvwx", own))
        assertTrue(VipAccountProtocol.isOwnRecoveryCode("ABCDE-FGHJK-MNPQR-STVWX", own))
        assertFalse(VipAccountProtocol.isOwnRecoveryCode("MXR-ABCDE-FGHJK-MNPQR-STVWY", own))
        assertFalse(VipAccountProtocol.isOwnRecoveryCode(own, null))
        assertFalse(VipAccountProtocol.isOwnRecoveryCode("", own))
    }

    @Test fun storeDevicesAndOrderParseFromTheWorker() {
        val store = VipAccountProtocol.parseStore(
            """{"buy_available":true,"card_coming_soon":true,"plans":[
              {"id":"vip_1m","days":30,"unlimited":true,"price_usd":2,"price_ton":2.8},
              {"id":"vip_3m","days":90,"unlimited":true,"price_usd":5,"price_ton":7}],
              "methods":{"usdt":true,"usdt_bep20":true,"ton":true,"card":false}}"""
        )
        assertTrue(store.buyAvailable)
        assertTrue(store.cardComingSoon)
        assertEquals(listOf("vip_1m", "vip_3m"), store.plans.map { it.id })
        assertEquals(2.0, store.plans[0].priceUsd!!, 0.0)
        assertEquals(7.0, store.plans[1].priceTon!!, 0.0)
        assertTrue(store.plans.all { it.unlimited })
        assertEquals(setOf("usdt_bep20", "usdt", "ton"), store.methods)

        val devices = VipAccountProtocol.parseDevices(
            """{"device_limit":3,"devices":[
              {"id":"${"a".repeat(32)}","created_at":1,"last_seen_at":2,"this_device":true},
              {"id":"${"b".repeat(32)}","created_at":3,"last_seen_at":4,"this_device":false},
              {"id":"bad","created_at":5,"last_seen_at":6,"this_device":false}]}"""
        )
        assertEquals(2, devices.size)
        assertTrue(devices[0].thisDevice)
        assertFalse(devices[1].thisDevice)

        val order = VipAccountProtocol.parseOrder(
            """{"order_id":"0123456789ab","plan":"vip_1m","method":"usdt_bep20","amount":2,
              "currency":"USDT","network":"BEP20 (BNB Smart Chain)","address":"0xabc","expires_at":99}"""
        )
        assertEquals("vip_1m", order.plan)
        assertEquals(2.0, order.amount, 0.0)
        assertEquals("BEP20 (BNB Smart Chain)", order.network)
    }

    // ---- the personal manifest's account binding

    private fun envelope(id: String, accountBlock: JSONObject?, sequence: Long = now): String {
        val payload = java.util.Base64.getEncoder().encodeToString("vless://u@198.51.100.1:443?security=reality#a".toByteArray())
        val manifest = JSONObject().put("version", 1).put("id", id).put("sequence", sequence).put("expires", now + 86_400_000L)
            .put("sha256", OfficialSigning.sha256(payload)).apply { accountBlock?.let { put("account", it) } }.toString()
        val sig = java.util.Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA256withECDSA").run { initSign(official.private); update(manifest.toByteArray()); sign() })
        return JSONObject().put("manifest", manifest).put("signature", sig).put("payload", payload).toString()
    }

    private fun block(id: String = account) = JSONObject().put("id", id).put("token_sha256", "ab".repeat(32)).put("device", "d".repeat(32))
        .put("plan", "launch_free").put("status", "active").put("mode", "free").put("plan_started", 1L).put("plan_expires", 2L)
        .put("devices", 2).put("device_limit", 3)

    @Test fun aPersonalManifestMustNameThisAccount() {
        val id = OfficialSigning.personalId(account)
        assertEquals("official-vip:$account", id)
        val ok = OfficialSigning.verify(envelope(id, block()), id, 0, officialKey, now)
        val info = ok.account!!
        assertEquals(account, info.id)
        assertEquals("launch_free", info.plan)
        assertEquals("free", info.mode)
        assertEquals(2, info.devices)
        assertEquals(3, info.deviceLimit)
        assertEquals(2L, info.planExpires)

        // Signed for another account: the id does not match.
        val other = "f".repeat(32)
        assertThrows(OfficialSigning.Refused::class.java) {
            OfficialSigning.verify(envelope(OfficialSigning.personalId(other), block(other)), id, 0, officialKey, now)
        }
        // The id names this account but the signed account block names another: refused.
        assertThrows(OfficialSigning.Refused::class.java) { OfficialSigning.verify(envelope(id, block(other)), id, 0, officialKey, now) }
        // No account block at all: refused.
        assertThrows(OfficialSigning.Refused::class.java) { OfficialSigning.verify(envelope(id, null), id, 0, officialKey, now) }
        // The shared VIP list is not accepted as a personal one, nor the other way round.
        assertThrows(OfficialSigning.Refused::class.java) { OfficialSigning.verify(envelope("official-vip", null), id, 0, officialKey, now) }
        assertThrows(OfficialSigning.Refused::class.java) { OfficialSigning.verify(envelope(id, block()), "official-vip", 0, officialKey, now) }
        // A tampered account block breaks the signature.
        val tampered = JSONObject(envelope(id, block())).let { o ->
            o.put("manifest", o.getString("manifest").replace("\"devices\":2", "\"devices\":1")).toString()
        }
        assertThrows(OfficialSigning.Refused::class.java) { OfficialSigning.verify(tampered, id, 0, officialKey, now) }
    }

    @Test fun theSharedVipListStillVerifiesAsBefore() {
        val shared = OfficialSigning.verify(envelope("official-vip", null), "official-vip", 0, officialKey, now)
        assertNull(shared.account)
        assertEquals("official-vip", OfficialSigning.idFor("https://maximus-bot.drpouriafx.workers.dev/vip"))
    }

    @Test fun v2SignaturesCoverTheBodyAndAreSentOnlyWhenAsked() {
        val device = ecKeys()
        val sign: (ByteArray) -> ByteArray = { data -> Signature.getInstance("SHA256withECDSA").run { initSign(device.private); update(data); sign() } }
        val v1 = VipAccountProtocol.signedHeaders("d".repeat(32), "POST", "/vip/trial", sign, timestamp = 1L, nonce = "nonce-000000000001", body = "{}")
        assertFalse("v1 unless the server said sign_v2", v1.containsKey("X-Vip-Sign"))
        val body = "{\"a\":1}"
        val v2 = VipAccountProtocol.signedHeaders("d".repeat(32), "post", "/vip/trial", sign, timestamp = 1L, nonce = "nonce-000000000002", body = body, v2 = true)
        assertEquals("2", v2["X-Vip-Sign"])
        // Same text as the Worker's vipSigningStringV2 (SHA-256 of {"a":1} from node:crypto).
        val text = "v2\nPOST\n/vip/trial\n1\nnonce-000000000002\n015abd7f5cc57a2dd94b7590f04ad8084273905ee33ec5cebeae62276a97f862"
        assertEquals(text, VipAccountProtocol.signingStringV2("post", "/vip/trial", 1L, "nonce-000000000002", body))
        val sig = java.util.Base64.getDecoder().decode(v2["X-Vip-Signature"])
        assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(device.public); update(text.toByteArray()); verify(sig) })
        assertTrue(VipAccountProtocol.serverSignsV2("{\"sign_v2\":true,\"plan\":\"trial\"}"))
        assertFalse(VipAccountProtocol.serverSignsV2("{\"plan\":\"trial\"}"))
    }

    @Test fun attestationChallengeAndInstallSignalsMatchTheWorker() {
        // Values from node:crypto: sha256("maximus-vip-attest:abc"), sha256("aid:1234").
        assertEquals("ba036c53d91fe2b83f65b706fe5a0aa374fbc5a49f83ebcf0342bf266e9ec358", hex(VipAccountProtocol.attestationChallenge("abc")))
        assertEquals("853ef014e816b1843d8e9a609a930e495c1476f1d8a6bbeb8fc03a3a9e7367d3", VipAccountProtocol.installSignal("aid", "1234"))
        assertNull("a blank id is not a signal", VipAccountProtocol.installSignal("aid", " "))
        assertNull("the shared emulator ANDROID_ID is not a signal", VipAccountProtocol.installSignal("aid", "9774d56d682e549c"))
    }

    @Test fun onlyAccountRefusalsStopTheSharedFallback() {
        assertTrue(VipAccountProtocol.isEntitlementRefusal(402, "{\"error\":\"plan_expired\",\"message\":\"x\"}"))
        assertTrue(VipAccountProtocol.isEntitlementRefusal(403, "{\"error\":\"account_blocked\"}"))
        assertFalse(VipAccountProtocol.isEntitlementRefusal(503, "{\"error\":\"plan_expired\"}"))
        assertFalse(VipAccountProtocol.isEntitlementRefusal(401, "{\"error\":\"bad_signature\"}"))
        assertFalse(VipAccountProtocol.isEntitlementRefusal(500, "oops"))
    }

    @Test fun exactAmountTextSurvivesVerbatim() {
        val o = VipAccountProtocol.parseOrder("{\"order_id\":\"0123456789ab\",\"amount\":2.000437,\"amount_text\":\"2.000437\",\"gift\":true}")
        assertEquals("2.000437", o.exactAmountText)
        assertTrue(o.gift)
        val o2 = VipAccountProtocol.parseOrder("{\"order_id\":\"0123456789ab\",\"amount\":2.8,\"amount_text\":\"2.800000123\"}")
        assertEquals("2.800000123", o2.exactAmountText)
    }

    @Test fun aRotatedKeyNeverMakesThePhoneForgetItsAccount() {
        val old = "a".repeat(32)
        val rotated = "b".repeat(32)
        val unknown = "{\"error\":\"unknown_device\",\"message\":\"This device is not registered (or was removed).\"}"
        val badToken = "{\"error\":\"bad_token\"}"
        // Re-attestation rotated the key while the list request (signed with the old key) was on its way.
        assertEquals(VipAccountProtocol.StaleCredential.RETRY_WITH_CURRENT, VipAccountProtocol.staleCredential(401, unknown, old, rotated))
        assertEquals(VipAccountProtocol.StaleCredential.RETRY_WITH_CURRENT, VipAccountProtocol.staleCredential(401, badToken, old, rotated))
        // The key used is still the current one: the device really was removed.
        assertEquals(VipAccountProtocol.StaleCredential.FORGET, VipAccountProtocol.staleCredential(401, unknown, old, old))
        // Anything else is an ordinary failure that keeps the account.
        assertEquals(VipAccountProtocol.StaleCredential.NONE, VipAccountProtocol.staleCredential(401, "{\"error\":\"stale_timestamp\"}", old, old))
        assertEquals(VipAccountProtocol.StaleCredential.NONE, VipAccountProtocol.staleCredential(403, "{\"error\":\"attestation_failed\"}", old, old))
        assertEquals(VipAccountProtocol.StaleCredential.NONE, VipAccountProtocol.staleCredential(503, "{\"error\":\"no_configs\"}", old, old))
        assertEquals(VipAccountProtocol.StaleCredential.NONE, VipAccountProtocol.staleCredential(401, unknown, old, null))
    }

    @Test fun aRefusedAttestationWaitsADayANetworkErrorFiveMinutes() {
        // The live Worker's answer for an unattested key in require mode (checked 2026-12-26).
        assertTrue(VipAccountProtocol.isDefinitiveAttestRefusal(403, "attestation_failed"))
        assertFalse(VipAccountProtocol.isDefinitiveAttestRefusal(503, "vip_accounts_unavailable"))
        assertFalse(VipAccountProtocol.isDefinitiveAttestRefusal(401, "unsigned"))
        assertEquals(1_000L + 24 * 3_600_000L, VipAccountProtocol.reAttestRetryAt(1_000L, definitive = true))
        assertEquals(1_000L + 5 * 60_000L, VipAccountProtocol.reAttestRetryAt(1_000L, definitive = false))
    }
}
