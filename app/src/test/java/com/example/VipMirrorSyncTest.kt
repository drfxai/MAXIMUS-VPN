package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.database.AppDatabase
import com.example.data.repository.ServerRepository
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.subscription.OfficialSequences
import com.example.vpn.subscription.OfficialSigning
import com.example.vpn.subscription.SubscriptionManager
import com.example.vpn.subscription.VipMirrorMemory
import com.example.vpn.subscription.VipMirrors
import com.example.vpn.subscription.VipSubscription
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The shared VIP list through the mirrors: get.drfxai.top first, the last good address next time, a copy that does
 * not verify refused from every address, and the servers already saved kept when every address fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VipMirrorSyncTest {
    private fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val official = ec()
    private val forger = ec()
    private val publicKey = java.util.Base64.getEncoder().encodeToString(official.public.encoded)
    private val now = System.currentTimeMillis()

    private lateinit var db: AppDatabase
    private lateinit var servers: ServerRepository
    private lateinit var subscriptions: SubscriptionRepository
    private val served = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val asked: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private val memory = VipMirrorMemory.InMemory()

    private val get = "${VipMirrors.PRIMARY}/vip.signed"
    private val go = "${VipMirrors.SECONDARY}/vip.signed"
    private val legacy = "${VipSubscription.URL}${OfficialSigning.SUFFIX}"

    private fun link(n: Int) =
        "vless://11111111-1111-1111-1111-111111111111@198.51.100.$n:443?security=reality&sni=www.example.com&pbk=abc&sid=ab&type=tcp#VIP%20$n"

    private fun envelope(range: IntRange, signer: KeyPair = official, sequence: Long = now): String {
        val payload = java.util.Base64.getEncoder().encodeToString(range.joinToString("\n") { link(it) }.toByteArray())
        val manifest = JSONObject().put("version", 1).put("id", "official-vip").put("sequence", sequence).put("expires", now + 86_400_000L)
            .put("sha256", OfficialSigning.sha256(payload)).toString()
        val sig = java.util.Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA256withECDSA").run { initSign(signer.private); update(manifest.toByteArray()); sign() })
        return JSONObject().put("manifest", manifest).put("signature", sig).put("payload", payload).toString()
    }

    private fun manager() = SubscriptionManager(
        subscriptions, servers,
        download = { url -> asked += url; served[url] ?: throw java.net.SocketTimeoutException("timeout") },
        staggerMs = 10,
        freeListEnabled = { true },
        lastKnownGood = { null },
        inUseIds = { emptySet() },
        retainedStore = null,
        intelSink = null,
        officialKey = publicKey,
        officialSequences = OfficialSequences.InMemory(),
        officialMirrorBases = "",
        vipPersonal = { null },
        vipMirrorMemory = memory,
        // A failing address hands over at once; a working one answers well within this.
        vipStaggerMs = 5_000
    )

    private suspend fun vip() = servers.getProfilesBySubscription(VipSubscription.URL).first()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ServerRepository(db.serverProfileDao())
        subscriptions = SubscriptionRepository(db.subscriptionDao())
    }

    @After fun tearDown() = db.close()

    @Test fun theFirstMirrorServesTheListAndIsRemembered() = runBlocking {
        served[get] = envelope(1..3)
        served[legacy] = envelope(1..2)
        val result = manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(3, vip().size)
        assertEquals(get, asked.first())
        assertEquals(VipMirrors.PRIMARY, memory.lastGood())
    }

    @Test fun aFilteredMirrorFallsThroughInOrder() = runBlocking {
        served[legacy] = envelope(1..2)
        val result = manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(listOf(get, go, legacy), asked.take(3))
        assertEquals(VipMirrors.LEGACY, memory.lastGood())
    }

    @Test fun theLastGoodMirrorIsTriedFirst() = runBlocking {
        memory.remember(VipMirrors.SECONDARY)
        served[get] = envelope(1..3)
        served[go] = envelope(1..4)
        val result = manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(go, asked.first())
        assertEquals(4, vip().size)
    }

    @Test fun aForgedListIsRefusedFromEveryMirror() = runBlocking {
        served[get] = envelope(1..6, signer = forger)
        served[go] = envelope(1..6, signer = forger)
        served[legacy] = envelope(1..6, signer = forger)
        val result = manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertFalse(result.isSuccess)
        assertTrue(vip().isEmpty())
        assertEquals(null, memory.lastGood())
    }

    @Test fun theSavedListStaysWhenEveryMirrorFails() = runBlocking {
        served[get] = envelope(1..3)
        val first = manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(first.errorMessage, first.isSuccess)
        assertEquals(3, vip().size)
        served.clear()
        val down = manager().syncSubscription(subscriptions.getSubscriptionByUrl(VipSubscription.URL)!!)
        assertFalse(down.isSuccess)
        assertEquals(3, vip().size)
        // A forged copy after that does not replace or empty it either.
        served[get] = envelope(1..1, signer = forger, sequence = now + 1)
        manager().syncSubscription(subscriptions.getSubscriptionByUrl(VipSubscription.URL)!!)
        assertEquals(3, vip().size)
    }
}
