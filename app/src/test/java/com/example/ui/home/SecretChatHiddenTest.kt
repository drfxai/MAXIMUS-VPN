package com.example.ui.home

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.vpn.lab.LabFlags
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Secret Chat is not end-to-end encrypted, so Home offers it only behind LAB → Developer (Dec 22 review):
 * the switch is off by default, persists, and both Home entry points (GOD mode button, promo card) follow it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class SecretChatHiddenTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clean() {
        context.getSharedPreferences(LabFlags.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        LabFlags.resetForTest()
    }

    @After
    fun reset() = LabFlags.resetForTest()

    @Test
    fun offByDefault() {
        assertFalse(LabFlags.SECRET_CHAT_ON_HOME_DEFAULT)
        assertFalse(LabFlags.secretChatOnHome(context).value)
    }

    @Test
    fun switchPersistsAndUpdatesTheFlow() {
        val flow = LabFlags.secretChatOnHome(context)
        LabFlags.setSecretChatOnHome(context, true)
        assertTrue(flow.value)
        assertTrue(context.getSharedPreferences(LabFlags.PREFS, Context.MODE_PRIVATE).getBoolean(LabFlags.KEY_SECRET_CHAT_ON_HOME, false))

        LabFlags.resetForTest()
        assertTrue("read back from storage", LabFlags.secretChatOnHome(context).value)

        LabFlags.setSecretChatOnHome(context, false)
        assertFalse(LabFlags.secretChatOnHome(context).value)
    }

    @Test
    fun promoCarouselLeavesOutSecretChatUnlessSwitchedOn() {
        assertEquals("hardened_tools", SECRET_CHAT_PROMO_ID)
        assertFalse(showsPromo(SECRET_CHAT_PROMO_ID, showSecretChat = false))
        assertTrue(showsPromo(SECRET_CHAT_PROMO_ID, showSecretChat = true))
        for (id in listOf("vless_reality", "god_mode", "ai_agent")) {
            assertTrue(id, showsPromo(id, showSecretChat = false))
        }
    }

    @Test
    fun homeButtonIsBehindTheSwitch() {
        val src = listOf(File("src/main/java/com/example/ui/home/HomeScreen.kt"), File("app/src/main/java/com/example/ui/home/HomeScreen.kt"))
            .first { it.exists() }.readText()
        val gate = src.indexOf("if (secretChatOnHome) {")
        val button = src.indexOf("onClick = onNavigateToSecretChat")
        assertTrue("Home must read the LAB switch", src.contains("LabFlags.secretChatOnHome(context)"))
        assertTrue("the Secret Chat button must sit inside if (secretChatOnHome)", gate >= 0 && button > gate)
        assertEquals("only one Secret Chat entry on Home", 1, Regex("onNavigateToSecretChat\\b(?!:)").findAll(src).count())
    }
}
