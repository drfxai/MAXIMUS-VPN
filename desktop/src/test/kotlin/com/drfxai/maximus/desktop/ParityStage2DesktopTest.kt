package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.bench.Benchmark
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.quality.QualitySample
import com.drfxai.maximus.desktop.ui.AndroidStrings
import com.drfxai.maximus.desktop.ui.S
import com.drfxai.maximus.desktop.ui.Screen
import com.drfxai.maximus.desktop.ui.agoText
import com.drfxai.maximus.desktop.ui.previewImport
import com.drfxai.maximus.desktop.ui.rankedMetrics
import com.drfxai.maximus.desktop.ui.subscriptionShares
import com.drfxai.maximus.desktop.ui.subscriptionStatus
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Android parity stage 2 on the desktop: first-launch settings, QR import, the import preview and the config tools' texts. */
class ParityStage2DesktopTest {
    @Test fun aNewProfileGetsTheLanguagePickerAnExistingOneDoesNot() {
        assertFalse(DesktopSettings().languageChosen)
        val existing = DesktopSettings.parse("""{"language":"en","wizardDone":true}""")
        assertTrue(existing.languageChosen); assertTrue(existing.tourSeen); assertEquals("en", existing.language)
        val fresh = DesktopSettings.parse("""{"language":"fa","languageChosen":false,"tourSeen":false}""")
        assertFalse(fresh.languageChosen); assertFalse(fresh.tourSeen)
        val r = DesktopSettings(languageChosen = true, tourSeen = true, communityHidden = true, updateSnoozedVersion = "1.0.2").reset()
        assertTrue(r.languageChosen && r.tourSeen && r.communityHidden); assertEquals("", r.updateSnoozedVersion)
    }

    private fun qrPng(text: String, dir: File): File {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 360, 360)
        val img = BufferedImage(m.width, m.height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until m.width) for (y in 0 until m.height) img.setRGB(x, y, if (m[x, y]) 0x000000 else 0xFFFFFF)
        return File(dir, "qr.png").also { ImageIO.write(img, "png", it) }
    }

    @Test fun qrCodeImagesDecodeToTheirShareLink() {
        val dir = kotlin.io.path.createTempDirectory("qr").toFile()
        val link = "vless://00000000-0000-4000-8000-000000000000@de1.example.com:443?security=reality&sni=www.example.com&fp=chrome&pbk=AAAA&type=tcp#Example"
        assertEquals(listOf(link), QrImage.decode(qrPng(link, dir)))
        val blank = File(dir, "blank.png").also { ImageIO.write(BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB), "png", it) }
        assertEquals(emptyList(), QrImage.decode(blank))
        val notImage = File(dir, "x.png").also { it.writeText("not an image") }
        assertTrue(runCatching { QrImage.decode(notImage) }.isFailure)
        dir.deleteRecursively()
    }

    @Test fun importPreviewCountsWhatWouldBeAdded() {
        val p = previewImport("trojan://secret@fi3.example.com:443?sni=fi3.example.com#FI\nnot a link\nss://YWVzLTI1Ni1nY206cGFzcw@198.51.100.7:8388#SS")
        assertEquals(2, p.total); assertFalse(p.subscriptionUrl)
        assertEquals(setOf("Trojan", "Shadowsocks"), p.byProtocol.map { it.first }.toSet())
        assertTrue(previewImport("https://sub.example.com/link").subscriptionUrl)
    }

    @Test fun configToolTextsAndFigures() {
        assertEquals(listOf(75, 25, 0), subscriptionShares(listOf(30, 10, 0)))
        assertEquals(listOf(0), subscriptionShares(listOf(0)))
        val now = 10_000_000_000L
        assertEquals("5 min", agoText(now - 5 * 60_000, now, "en")); assertEquals("3 h", agoText(now - 3 * 3_600_000, now, "en"))
        assertEquals("۱۰ برتر", AndroidStrings.NAV_TOP10.fa)
        assertTrue(subscriptionStatus(Subscription("s", "Example", "https://sub.example.com/x", lastError = "HTTP 404"), false, "en").startsWith("Update failed"))
        assertEquals(S.SUBS_UPDATING.en, subscriptionStatus(Subscription("s", "Example", "https://sub.example.com/x"), true, "en"))
        val r = Benchmark.Result("n", Benchmark.Mode.BALANCED, 1, listOf(QualitySample(true, 700, 2_000_000, 84)))
        assertEquals("2.0 MB/s", rankedMetrics(r, Benchmark.Category.FASTEST, "en").first.filter { it != '\u2066' && it != '\u2069' })
        assertEquals("84 ms", rankedMetrics(r, Benchmark.Category.LOWEST_PING, "en").first.filter { it != '\u2066' && it != '\u2069' })
    }

    @Test fun toolScreensStayUnderPersonalConfigsInTheSidebar() {
        assertEquals(listOf(Screen.HOME, Screen.ENGINES, Screen.NODES, Screen.TOP10, Screen.LAB, Screen.FINDER, Screen.ROUTING, Screen.LOGS, Screen.SETTINGS),
            Screen.entries.filter { it.inSidebar })
        assertEquals(Screen.NODES, Screen.BENCHMARK.parent)
    }
}
