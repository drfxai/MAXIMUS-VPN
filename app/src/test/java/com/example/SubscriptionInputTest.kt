package com.example

import com.example.vpn.subscription.SubscriptionInput
import com.example.vpn.subscription.SubscriptionSources
import org.junit.Assert.*
import org.junit.Test

class SubscriptionInputTest {
    @Test fun detectsDomainAndSubdomainLinksWithOrWithoutScheme() {
        assertEquals("https://sub.example.com/user/path?allConfigs=true", SubscriptionInput.url("sub.example.com/user/path?allConfigs=true"))
        assertEquals("https://sub.example.com/user/path#name", SubscriptionInput.url("https://sub.example.com/user/path#name"))
        assertEquals("https://sub.example.com", SubscriptionInput.url("sub.example.com"))
        val parsed = SubscriptionSources.parseInput("sub.example.com/path\nhttps://mirror.example.com/path")
        assertEquals("https://sub.example.com/path", parsed.first)
        assertEquals(listOf("https://mirror.example.com/path"), parsed.second)
    }
    @Test fun hiddifyAllConfigurationsUsesOfficialSubEndpointWithoutChangingHostname() {
        val id = "8b7f6b5a-1234-4567-89ab-1234567890ab"
        assertEquals("https://panel.example/UserPath/$id/sub/",
            SubscriptionInput.url("https://panel.example/UserPath/$id/?allConfigs=true"))
        assertEquals("https://panel.example/other?token=keep",
            SubscriptionInput.url("https://panel.example/other?token=keep"))
    }
    @Test fun configsCredentialsAndMultilinePayloadAreNotSubscriptionUrls() {
        for (input in listOf("vless://id@example.com:443", "javascript:alert(1)", "https://u:p@example.com/path", "one two", "[Peer]")) {
            assertNull(input, SubscriptionInput.url(input))
        }
    }
    @Test fun certificateFailureExplainsRepairWithoutEchoingSecretPath() {
        val message = SubscriptionInput.failure(javax.net.ssl.SSLPeerUnverifiedException("Hostname mismatch https://example.com/SecretPath/"))
        assertTrue(message.contains("hostname"))
        assertFalse(message.contains("SecretPath"))
    }

    @Test fun targetFindsTheSubscriptionInPastedTextAndImportLinks() {
        val bare = SubscriptionInput.target("sub.example.com/user/path")!!
        assertEquals("https://sub.example.com/user/path", bare.url)
        assertFalse(bare.embedded)

        val mirrors = SubscriptionInput.target("https://sub.example.com/a\nhttps://mirror.example.net/a")!!
        assertEquals("https://sub.example.com/a", mirrors.url)
        assertEquals(listOf("https://mirror.example.net/a"), mirrors.mirrors)
        assertEquals("https://sub.example.com/a\nhttps://mirror.example.net/a", SubscriptionInput.sourcesText(mirrors))
        assertEquals("https://sub.example.com/a" to listOf("https://mirror.example.net/a"),
            SubscriptionSources.parseInput(SubscriptionInput.sourcesText(mirrors)))

        val message = SubscriptionInput.target("Your link: https://panel.example.com/sub/u1 (30 days)")!!
        assertEquals("https://panel.example.com/sub/u1", message.url)
        assertTrue(message.embedded)

        val clash = SubscriptionInput.target("clash://install-config?url=https%3A%2F%2Fpanel.example.com%2Fs%2F1&name=Panel")!!
        assertEquals("https://panel.example.com/s/1", clash.url)
        assertEquals("Panel", clash.name)

        // The Hiddify "All Configurations" page is rewritten to its machine-readable endpoint here too.
        val id = "8b0e2c4a-9f6d-4c1e-a7b3-2d5f8e1c0a91"
        assertEquals("https://panel.example/UserPath/$id/sub/",
            SubscriptionInput.target("Open https://panel.example/UserPath/$id/?allConfigs=true now")!!.url)

        assertNull(SubscriptionInput.target("vless://11111111-2222-3333-4444-555555555555@a.example:443#n"))
        assertNull(SubscriptionInput.target("hello world"))
        assertNull(SubscriptionInput.target("https://192.168.1.1/sub and more"))
    }
}
