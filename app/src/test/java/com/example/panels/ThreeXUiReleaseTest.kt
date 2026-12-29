package com.example.panels

import com.example.manager.install.MmInstallScripts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Panels and Maximus Manager install one 3X-UI release (Panels was left on v3.8.5 / Xray 26.9.9 until Dec 2026). */
class ThreeXUiReleaseTest {

    @Test fun panelsAndManagerShareOneRelease() {
        assertEquals("v3.12.0", ThreeXUiRelease.VERSION)
        assertEquals(ThreeXUiRelease.VERSION, PanelProvisioner.XUI_VERSION)
        assertEquals(ThreeXUiRelease.VERSION, MmInstallScripts.XUI_VERSION)
    }

    @Test fun installerAndArchivesArePinned() {
        assertTrue(ThreeXUiRelease.INSTALLER_COMMIT.matches(Regex("[0-9a-f]{40}")))
        assertTrue(ThreeXUiRelease.INSTALLER_URL.contains("/${ThreeXUiRelease.INSTALLER_COMMIT}/install.sh"))
        assertEquals(setOf("amd64", "arm64"), ThreeXUiRelease.ARCHIVE_SHA256.keys)
        ThreeXUiRelease.ARCHIVE_SHA256.values.forEach { assertTrue(it.matches(Regex("[0-9a-f]{64}"))) }
        for (arch in listOf("amd64", "arm64")) {
            val pinned = MmInstallScripts.xuiRelease(arch)
            assertTrue(pinned.url.endsWith("/releases/download/${ThreeXUiRelease.VERSION}/x-ui-linux-$arch.tar.gz"))
            assertEquals(ThreeXUiRelease.ARCHIVE_SHA256.getValue(arch), pinned.sha256)
        }
    }
}
