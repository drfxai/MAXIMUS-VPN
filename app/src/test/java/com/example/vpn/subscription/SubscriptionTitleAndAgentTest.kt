package com.example.vpn.subscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The panel's title names a subscription nobody named; title, support link and User-Agent are kept per subscription. */
class SubscriptionTitleAndAgentTest {
    @Test fun onlyANameNobodyChoseIsReplacedByTheTitle() {
        val url = "https://panel.example.com:2096/sub/abc"
        assertTrue(SubscriptionManager.autoNamed("", url))
        assertTrue(SubscriptionManager.autoNamed(SubscriptionManager.DEFAULT_NAME, url))
        assertTrue(SubscriptionManager.autoNamed("Imported Subscription", url))
        assertTrue(SubscriptionManager.autoNamed("panel.example.com", url))
        assertFalse(SubscriptionManager.autoNamed("My provider", url))
    }

    @Test fun titleAndSupportSurviveTheStoreAndLaterAnswersWithoutThem() {
        val first = SubscriptionHealth.afterSuccess(SubscriptionHealth.State(), null, null, 3, 3, 1000, title = "VIP", supportUrl = "https://t.me/help")
        val back = SubscriptionHealth.fromJson(SubscriptionHealth.toJson(first))
        assertEquals("VIP", back.title)
        assertEquals("https://t.me/help", back.supportUrl)
        val later = SubscriptionHealth.afterSuccess(back, null, null, 4, 1, 2000)
        assertEquals("VIP", later.title)
        assertNull(SubscriptionHealth.fromJson(SubscriptionHealth.toJson(SubscriptionHealth.State())).title)
    }

    @Test fun userInfoParsingIsTheSharedOne() {
        val u = SubscriptionHealth.parseUserInfo("upload=1; download=2; total=3; expire=4")!!
        assertEquals(SubscriptionHealth.Usage(1, 2, 3, 4), u)
        assertEquals(6, SubscriptionHealth.parseUpdateInterval("6"))
    }

    @Test fun userAgentStoreFallsBackToTheDefault() {
        val store = SubscriptionUserAgentStore.InMemory()
        assertNull(store.get("s"))
        store.put("s", "ClashMeta/1.18")
        assertEquals("ClashMeta/1.18", store.get("s"))
        store.put("s", " ")
        assertNull(store.get("s"))
        assertEquals(SubscriptionLink.DEFAULT_USER_AGENT, SubscriptionLink.userAgent(store.get("s")))
    }
}
