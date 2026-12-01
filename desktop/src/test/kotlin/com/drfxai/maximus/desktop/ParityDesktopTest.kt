package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.ipc.ConnectionMode
import com.drfxai.maximus.core.routing.RouteAction
import com.drfxai.maximus.core.routing.RouteRule
import com.drfxai.maximus.core.routing.RoutingSettings
import com.drfxai.maximus.desktop.ui.AndroidStrings
import com.drfxai.maximus.desktop.ui.SettingsPage
import com.drfxai.maximus.desktop.ui.UpdateUi
import com.drfxai.maximus.desktop.ui.engineInventory
import com.drfxai.maximus.desktop.ui.hubText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Android-parity Settings: hub summaries, reset, the light theme setting and the shared Android strings. */
class ParityDesktopTest {
    private val idle = UpdateUi(checking = false, hasUpdate = false, checkFailed = false, checked = false, latestVersion = null)

    @Test fun hubSummariesFollowTheSettings() {
        val s = DesktopSettings(mode = ConnectionMode.SYSTEM_PROXY, killSwitch = true, preflight = true, gatewayEnabled = true,
            psiphonRegion = "DE", cdnEdgeIps = "104.16.12.7 172.64.33.81", darkTheme = false,
            routing = RoutingSettings(iranDirect = true, rules = listOf(RouteRule("ads.example.com", RouteAction.BLOCK))))
        assertEquals("Windows System Proxy · Smart Connect", hubText(s, SettingsPage.CONNECTION, idle, "Smart Connect", "en"))
        assertEquals("Iranian sites direct · Custom rules: 1", hubText(s, SettingsPage.ROUTING_DNS, idle, "", "en"))
        assertEquals("LAN gateway on", hubText(s, SettingsPage.SHARING, idle, "", "en"))
        assertEquals("Kill Switch · Real-page check", hubText(s, SettingsPage.PRIVACY, idle, "", "en"))
        assertEquals("Psiphon exit: DE · 2 CDN edge IPs", hubText(s, SettingsPage.ANTI_CENSORSHIP, idle, "", "en"))
        assertEquals("Light theme · فارسی", hubText(s, SettingsPage.APPEARANCE, idle, "", "en"))
        assertEquals("Standard protection", hubText(DesktopSettings(preflight = false), SettingsPage.PRIVACY, idle, "", "en"))
        assertEquals("پوسته تیره · English", hubText(DesktopSettings(language = "en"), SettingsPage.APPEARANCE, idle, "", "fa"))
        assertTrue(hubText(s, SettingsPage.UPDATES, idle.copy(hasUpdate = true, checked = true, latestVersion = "1.0.2"), "", "en").startsWith("Update available"))
        assertEquals("Up to date · v${BuildInfo.VERSION}", hubText(s, SettingsPage.UPDATES, idle.copy(checked = true), "", "en"))
    }

    @Test fun resetKeepsLanguageThemeAndPick() {
        val s = DesktopSettings(language = "en", darkTheme = false, killSwitch = true, gatewayEnabled = true, selection = "psiphon",
            mode = ConnectionMode.SYSTEM_PROXY, wizardDone = true, cdnEdgeIps = "104.16.12.7")
        val r = s.reset()
        assertEquals("en", r.language); assertFalse(r.darkTheme); assertEquals("psiphon", r.selection); assertTrue(r.wizardDone)
        assertFalse(r.killSwitch); assertFalse(r.gatewayEnabled); assertEquals(ConnectionMode.TUN, r.mode); assertEquals("", r.cdnEdgeIps)
    }

    @Test fun darkThemeIsTheDefaultAndOldSettingsFilesStillLoad() {
        assertTrue(DesktopSettings().darkTheme)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString(DesktopSettings.serializer(), """{"language":"en","killSwitch":true}""")
        assertTrue(old.darkTheme); assertEquals("en", old.language)
    }

    @Test fun sharedAndroidStringsArriveInBothLanguages() {
        assertEquals("Settings", AndroidStrings.UI_SETTINGS.en); assertEquals("تنظیمات", AndroidStrings.UI_SETTINGS.fa)
        assertEquals("Routing & DNS", AndroidStrings.UI_ROUTING_DNS.en)
        assertEquals("Maximus VPN · v1.0.1", String.format(AndroidStrings.UI_MAXIMUS_VPN_V.en, "1.0.1"))
    }

    @Test fun engineInventoryListsEveryWindowsEngine() {
        assertEquals(listOf("sing-box", "Lantern / Radiance", "Psiphon", "Shir o Khorshid", "wintun"), engineInventory().map { it.first })
    }
}
