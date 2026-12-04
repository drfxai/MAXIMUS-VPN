package com.example.vpn.panelsservers

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.database.AppDatabase
import com.example.data.model.SubscriptionInfo
import com.example.data.repository.ServerRepository
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.subscription.SubscriptionHealthStore
import com.example.vpn.subscription.SubscriptionManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** Build 190 diagnostic: a subscription answering HTTP 404 was fetched after every connect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubscriptionBackoffManagerTest {
    private lateinit var db: AppDatabase
    private lateinit var servers: ServerRepository
    private lateinit var subscriptions: SubscriptionRepository
    private val health = SubscriptionHealthStore.InMemory()
    private var now = 1_000_000L
    private var downloads = 0

    private fun manager() = SubscriptionManager(subscriptions, servers,
        download = { downloads++; throw IOException("HTTP 404") }, staggerMs = 10, health = health, clock = { now })

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ServerRepository(db.serverProfileDao())
        subscriptions = SubscriptionRepository(db.subscriptionDao())
    }

    @After fun tearDown() = db.close()

    @Test fun aBrokenLinkIsNotRetriedOnEveryConnect() = runBlocking {
        val sub = SubscriptionInfo(id = "dns", name = "DNS", url = "https://sub.example.org/s/gone")
        subscriptions.insertOrUpdate(sub)
        val m = manager()
        m.syncSubscription(sub)
        assertEquals(1, health.get("dns").failures)
        // First failure: the next connect tries once more.
        assertEquals(1, m.refreshDue(now).size)
        assertTrue(health.get("dns").broken)
        val after = downloads
        // Later connects within the backoff do not download it again.
        repeat(5) { now += 60_000L; assertEquals(0, m.refreshDue(now).size) }
        assertEquals(after, downloads)
        // Once the backoff ends it is tried again.
        now += 30 * 60_000L
        assertEquals(1, m.refreshDue(now).size)
        assertEquals(3, health.get("dns").failures)
    }
}
