package com.example.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Build 197 Iran test: the Engine updates inventory agrees with the "Downloadable engines" list. */
class EngineInventoryStateTest {
    @Test fun downloadedWinsOverNotDownloaded() {
        // After the download the program is a pinned downloaded file: never "Not downloaded" again.
        assertEquals(EngineInventoryState.DOWNLOADED,
            engineInventoryState(downloaded = true, onPhone = true, downloadable = true, downloading = false))
    }

    @Test fun everyOtherState() {
        assertEquals(EngineInventoryState.INCLUDED,
            engineInventoryState(downloaded = false, onPhone = true, downloadable = false, downloading = false))
        assertEquals(EngineInventoryState.DOWNLOADING,
            engineInventoryState(downloaded = false, onPhone = false, downloadable = true, downloading = true))
        assertEquals(EngineInventoryState.NOT_DOWNLOADED,
            engineInventoryState(downloaded = false, onPhone = false, downloadable = true, downloading = false))
        assertEquals(EngineInventoryState.UNAVAILABLE,
            engineInventoryState(downloaded = false, onPhone = false, downloadable = false, downloading = false))
    }
}
