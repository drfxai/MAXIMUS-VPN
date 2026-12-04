package com.example.vpn.panelsservers

import com.example.data.model.SubscriptionInfo
import com.example.vpn.subscription.SubscriptionHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Subscription usage/expiry headers, broken-link backoff and the refresh-when-due rule. */
class SubscriptionHealthTest {
    @Test fun userInfoHeaderIsParsed() {
        val u = SubscriptionHealth.parseUserInfo("upload=1073741824; download=2147483648; total=10737418240; expire=1767225600")!!
        assertEquals(3221225472L, u.used)
        assertEquals(7516192768L, u.remaining)
        assertEquals(1767225600000L, u.expiresAtMs)
        assertEquals("3.0 GB of 10.0 GB used · 7.0 GB left", SubscriptionHealth.usageLine(u))
        assertEquals("expires in 3 days", SubscriptionHealth.expiryLine(u, 1767225600000L - 3 * 86_400_000L))
        assertEquals("expired 2 days ago", SubscriptionHealth.expiryLine(u, 1767225600000L + 2 * 86_400_000L))
        assertTrue(SubscriptionHealth.exhausted(u, 1767225600000L + 1))
    }

    @Test fun unlimitedAndMissingHeaders() {
        assertNull(SubscriptionHealth.parseUserInfo(null))
        assertNull(SubscriptionHealth.parseUserInfo("nothing here"))
        val u = SubscriptionHealth.parseUserInfo("upload=0;download=5000;total=0;expire=0")!!
        assertTrue(u.unlimited)
        assertEquals("4.9 KB used · unlimited", SubscriptionHealth.usageLine(u))
        assertNull(SubscriptionHealth.expiryLine(u, 0))
        assertEquals(12, SubscriptionHealth.parseUpdateInterval("12"))
        assertNull(SubscriptionHealth.parseUpdateInterval("0"))
    }

    @Test fun brokenLinksBackOffExponentially() {
        assertEquals(0L, SubscriptionHealth.backoffMs(1, permanent = true))
        assertEquals(30 * 60_000L, SubscriptionHealth.backoffMs(2, permanent = true))
        assertEquals(60 * 60_000L, SubscriptionHealth.backoffMs(3, permanent = true))
        assertEquals(SubscriptionHealth.PERMANENT_MAX_MS, SubscriptionHealth.backoffMs(40, permanent = true))
        assertEquals(5 * 60_000L, SubscriptionHealth.backoffMs(2, permanent = false))
        assertEquals(SubscriptionHealth.TRANSIENT_MAX_MS, SubscriptionHealth.backoffMs(40, permanent = false))
    }

    @Test fun onlyAllPermanentAnswersMakeABrokenLink() {
        assertEquals(404, SubscriptionHealth.codeOf(listOf("a" to "HTTP 404", "b" to "HTTP 410")))
        assertNull("a mirror timing out says nothing about the link", SubscriptionHealth.codeOf(listOf("a" to "HTTP 404", "b" to "Connection reset")))
        assertEquals(503, SubscriptionHealth.codeOf(listOf("a" to "HTTP 503: unavailable", "b" to "HTTP 404")))
        assertEquals(404, SubscriptionHealth.httpCode("HTTP 404"))
    }

    @Test fun a404IsRetriedOnceThenWaits() {
        val sub = SubscriptionInfo(name = "s", url = "https://sub.example.org/x", lastUpdated = 1_000, lastError = "HTTP 404")
        var st = SubscriptionHealth.State()
        assertTrue("failed before this record existed: retried once", SubscriptionHealth.isDue(sub, st, 2_000))
        st = SubscriptionHealth.afterFailure(st, 404, "HTTP 404", 10_000)
        assertFalse(st.broken)
        assertTrue(SubscriptionHealth.isDue(sub, st, 10_001))
        st = SubscriptionHealth.afterFailure(st, 404, "HTTP 404", 20_000)
        assertTrue(st.broken)
        assertFalse("not on every connect", SubscriptionHealth.isDue(sub, st, 20_000 + 29 * 60_000L))
        assertTrue(SubscriptionHealth.isDue(sub, st, 20_000 + 30 * 60_000L))
    }

    @Test fun aHealthySubscriptionFollowsItsInterval() {
        val usage = SubscriptionHealth.parseUserInfo("upload=1;download=2;total=100")
        val st = SubscriptionHealth.afterSuccess(SubscriptionHealth.State(failures = 3, lastCode = 404), usage, 12, 5, 3, 3_000_000)
        assertEquals(0, st.failures)
        assertFalse(st.broken)
        val sub = SubscriptionInfo(name = "s", url = "https://sub.example.org/x", lastUpdated = 3_000_000)
        // The source asks for 12 h and the user kept the default: 12 h.
        assertFalse(SubscriptionHealth.isDue(sub, st, 3_000_000 + 11 * 3_600_000L))
        assertTrue(SubscriptionHealth.isDue(sub, st, 3_000_000 + 12 * 3_600_000L))
        // The user's own interval wins.
        assertFalse(SubscriptionHealth.isDue(sub.copy(refreshIntervalMinutes = 2880), st, 3_000_000 + 13 * 3_600_000L))
        assertEquals(st, SubscriptionHealth.fromJson(SubscriptionHealth.toJson(st)))
    }
}
