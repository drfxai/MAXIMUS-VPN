package com.example.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** What the AI Agent sends to a model, how big a photo gets, which files are refused and which voice reads a reply. */
class AiChatPolicyTest {
    private fun user(t: String) = ChatMessage(sender = MessageSender.USER, text = t)
    private fun agent(t: String, error: Boolean = false, local: Boolean = false) =
        ChatMessage(sender = MessageSender.AGENT, text = t, isError = error, localOnly = local)

    @Test fun historyLeavesOutTheWelcomeErrorsAndBlankMessages() {
        val chat = listOf(
            agent("welcome", local = true),
            user("hi"),
            agent("❌ Connection error", error = true),
            user(""),
            ChatMessage(sender = MessageSender.SYSTEM, text = "system"),
            user("is my VPN up?"),
            agent("Yes, it is.")
        )
        assertEquals(listOf("hi", "is my VPN up?", "Yes, it is."), AiChatPolicy.history(chat).map { it.text })
        val long = (1..20).map { user("q$it") }
        assertEquals((13..20).map { "q$it" }, AiChatPolicy.history(long).map { it.text })
    }

    @Test fun theScreenHistoryIsBoundedAndKeepsTheWelcome() {
        val chat = listOf(agent("welcome", local = true)) + (1..300).map { user("m$it") }
        val trimmed = AiChatPolicy.trim(chat)
        assertEquals(AiChatPolicy.MAX_MESSAGES, trimmed.size)
        assertEquals("welcome", trimmed.first().text)
        assertEquals("m300", trimmed.last().text)
        assertEquals(chat.take(5), AiChatPolicy.trim(chat.take(5)))
    }

    @Test fun photosAreSampledAndScaledToAtMost1280() {
        assertEquals(1, AiChatPolicy.sampleSize(1200, 800))
        assertEquals(2, AiChatPolicy.sampleSize(4000, 3000))
        assertEquals(4, AiChatPolicy.sampleSize(8160, 6120))
        // The sample never drops below the target: 8160/4 = 2040 >= 1280.
        assertTrue(8160 / AiChatPolicy.sampleSize(8160, 6120) >= 1280)
        assertEquals(1280 to 960, AiChatPolicy.scaledSize(4000, 3000))
        assertEquals(720 to 1280, AiChatPolicy.scaledSize(1080, 1920))
        assertEquals(800 to 600, AiChatPolicy.scaledSize(800, 600))
    }

    @Test fun binaryFilesAreNotText() {
        assertFalse(AiChatPolicy.looksBinary("2026-12-25 VPN connected\nping 40 ms\n"))
        assertFalse(AiChatPolicy.looksBinary("سلام دنیا\tvless://example"))
        assertTrue(AiChatPolicy.looksBinary("PK\u0003\u0004\u0000\u0000binary"))
        assertTrue(AiChatPolicy.looksBinary("\uFFFD\uFFFD\uFFFD\uFFFDab"))
    }

    @Test fun repliesAreReadInTheirOwnLanguage() {
        assertEquals("fa", AiChatPolicy.speechLocale("اتصال شما برقرار است. سرور آلمان را امتحان کنید.").language)
        assertEquals("ru", AiChatPolicy.speechLocale("Подключение установлено, попробуйте сервер в Германии.").language)
        assertEquals(Locale.US, AiChatPolicy.speechLocale("Your connection is up. Try the German server."))
        // Mostly Persian with a few Latin words (protocol names) is still Persian.
        assertEquals("fa", AiChatPolicy.speechLocale("برای بازی از پروتکل Hysteria2 استفاده کنید و سرور نزدیک را انتخاب کنید").language)
    }
}
