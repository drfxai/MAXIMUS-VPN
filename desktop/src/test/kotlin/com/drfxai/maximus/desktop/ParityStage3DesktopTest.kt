package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.desktop.ui.S3
import com.drfxai.maximus.desktop.ui.Screen
import com.drfxai.maximus.desktop.ui.bytesText
import com.drfxai.maximus.desktop.ui.credentialLabel
import com.drfxai.maximus.desktop.ui.durationText
import com.drfxai.maximus.desktop.ui.editorError
import com.drfxai.maximus.desktop.ui.qrMatrix
import com.drfxai.maximus.desktop.ui.workedRecently
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android parity stage 3 on the desktop: texts, navigation, share QR codes, settings defaults and the screens' helpers. */
class ParityStage3DesktopTest {
    private val placeholder = Regex("%(\\d\\$)?[sd]")

    @Test fun everyStage3TextHasBothLanguagesWithTheSamePlaceholders() {
        S3.entries.forEach { s ->
            assertTrue(s.en.isNotBlank() && s.fa.isNotBlank(), s.name)
            assertEquals(placeholder.findAll(s.en).map { it.value }.sorted().toList(), placeholder.findAll(s.fa).map { it.value }.sorted().toList(), s.name)
        }
        // Persian texts are Persian (at least one Arabic-script letter) unless they are names or codes.
        val exempt = setOf("ED_UUID_PASSWORD")
        S3.entries.filter { it.name !in exempt && it.en.any(Char::isLetter) }.forEach { s ->
            assertTrue(s.fa.any { it in '\u0600'..'\u06FF' } || s.fa == s.en, "${s.name} has no Persian text")
        }
    }

    @Test fun stage3ScreensSitUnderTheirAndroidParents() {
        assertTrue(Screen.LAB.inSidebar)
        assertEquals(Screen.LAB, Screen.PROTOCOLS.parent)
        listOf(Screen.EDITOR, Screen.SCAN, Screen.FREE, Screen.VIP).forEach { assertEquals(Screen.NODES, it.parent, it.name) }
        listOf(Screen.ANALYTICS, Screen.CHAT, Screen.BROWSER).forEach { assertEquals(Screen.HOME, it.parent, it.name) }
        // No Servers, Panels or AI agent destinations on Windows.
        assertTrue(Screen.entries.none { it.name.contains("PANEL") || it.name.contains("SERVER") || it.name.contains("AI") })
    }

    @Test fun shareCodesDecodeBackToTheSameLink() {
        val link = "vless://11111111-2222-3333-4444-555555555555@edge.example.com:443?type=ws&security=tls&sni=cdn.example.com#Sample"
        val m = assertNotNull(qrMatrix(link))
        val scale = 4
        val img = BufferedImage(m.width * scale, m.height * scale, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until img.width) for (y in 0 until img.height) img.setRGB(x, y, if (m[x / scale, y / scale]) 0x000000 else 0xFFFFFF)
        assertEquals(listOf(link), QrImage.decode(img))
        assertNull(qrMatrix("x".repeat(5000)), "too long for one code")
    }

    @Test fun shareWorkingMeansAPassingTestInTheLastDay() {
        val now = 100_000_000_000L
        val n = Node("n", "Sample", NodeProtocol.VLESS, "edge.example.com", 443, "{}", lastTestOk = true, lastTestAt = now - 3_600_000L)
        assertTrue(n.workedRecently(now))
        assertFalse(n.copy(lastTestAt = now - 2 * 86_400_000L).workedRecently(now))
        assertFalse(n.copy(lastTestOk = false).workedRecently(now))
    }

    @Test fun stage3SettingsDefaultsAndOlderFilesStillLoad() {
        val s = DesktopSettings()
        assertTrue(s.freeConfigs); assertFalse(s.browserAppWindow); assertFalse(s.labAutomation)
        val old = DesktopSettings.parse("""{"language":"en","languageChosen":true}""")
        assertTrue(old.freeConfigs); assertFalse(old.labAutomation)
        val set = DesktopSettings.parse("""{"language":"fa","languageChosen":true,"freeConfigs":false,"browserAppWindow":true,"labAutomation":true}""")
        assertFalse(set.freeConfigs); assertTrue(set.browserAppWindow); assertTrue(set.labAutomation)
    }

    @Test fun editorAndAnalyticsTexts() {
        assertEquals(S3.ED_ERR_ADDRESS.fa, editorError("Address is required.", "fa"))
        assertEquals(S3.ED_ERR_PBK.en, editorError("REALITY needs the server's public key (pbk).", "en"))
        assertTrue(editorError("unsupported transport", "en").contains("unsupported transport"))
        assertEquals("", editorError(null, "en"))
        assertEquals(S3.ED_PRIVATE_KEY.en, credentialLabel("wireguard", "en"))
        assertEquals("12.4 MB", bytesText(12_400_000)); assertEquals("830 KB", bytesText(830_000)); assertEquals("512 B", bytesText(512))
        assertEquals("02:05", durationText(125)); assertEquals("1:00:01", durationText(3601))
    }
}
