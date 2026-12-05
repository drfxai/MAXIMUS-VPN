package com.example.vpn.share

import com.example.vpn.share.ApkShareModel.Availability
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

/** Phase A UX: Settings › Sharing › Share MAXIMUS. */
class ApkShareModelTest {
    @Test fun `only a single-file install that did not come from Play is shared`() {
        assertEquals(Availability.OK, ApkShareModel.availability(0, null))
        assertEquals(Availability.OK, ApkShareModel.availability(0, "com.google.android.packageinstaller"))
        assertEquals(Availability.SPLIT_APKS, ApkShareModel.availability(2, null))
        assertEquals(Availability.PLAY_INSTALL, ApkShareModel.availability(0, "com.android.vending"))
    }

    @Test fun `file name carries the version and nothing unsafe`() {
        assertEquals("MAXIMUS-VPN-1.0.5-190.apk", ApkShareModel.fileName("1.0.5", 190))
        assertEquals("MAXIMUS-VPN-1.0.5beta-7.apk", ApkShareModel.fileName("1.0.5 beta/../", 7))
        assertEquals("MAXIMUS-VPN-app-1.apk", ApkShareModel.fileName(null, 1))
    }

    @Test fun `older copies are cleaned, the current one kept`() {
        assertEquals(listOf("MAXIMUS-VPN-1.0.4-184.apk", "MAXIMUS-VPN-1.0.5-189.apk"),
            ApkShareModel.stale(listOf("MAXIMUS-VPN-1.0.4-184.apk", "MAXIMUS-VPN-1.0.5-190.apk", "MAXIMUS-VPN-1.0.5-190.apk.key", "MAXIMUS-VPN-1.0.5-189.apk", "notes.txt"),
                "MAXIMUS-VPN-1.0.5-190.apk"))
    }

    @Test fun `sha256 of a known input and its grouped form`() {
        val hex = ApkShareModel.sha256Hex(ByteArrayInputStream("abc".toByteArray()))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex)
        assertEquals("ba7816bf 8f01cfea 414140de 5dae2223\nb00361a3 96177a9c b410ff61 f20015ad", ApkShareModel.grouped(hex))
        // Larger than one read block.
        val big = ByteArray(200_000) { (it % 251).toByte() }
        assertEquals(64, ApkShareModel.sha256Hex(ByteArrayInputStream(big)).length)
    }

    @Test fun `cached copy is reused only for the same install`() {
        val key = ApkShareModel.cacheKey(1000, 500)
        assertEquals(true, ApkShareModel.reuseCopy(true, 500, 2000, key, 500, 1000))
        // Missing file, different size, missing or different install key, copy older than the install.
        assertEquals(false, ApkShareModel.reuseCopy(false, 500, 2000, key, 500, 1000))
        assertEquals(false, ApkShareModel.reuseCopy(true, 499, 2000, key, 500, 1000))
        assertEquals(false, ApkShareModel.reuseCopy(true, 500, 2000, null, 500, 1000))
        // Same version and size, rebuilt and reinstalled later: new update time, so the old copy is replaced.
        assertEquals(false, ApkShareModel.reuseCopy(true, 500, 2000, key, 500, 3000))
        assertEquals(false, ApkShareModel.reuseCopy(true, 500, 4000, key, 500, 3000))
    }

    @Test fun `share text and cache key`() {
        assertEquals("MAXIMUS VPN 1.0.5\nSHA-256: ab", ApkShareModel.shareText("1.0.5", "ab"))
        assertEquals("10:20", ApkShareModel.cacheKey(10, 20))
    }
}
