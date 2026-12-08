package com.example.ui.settings

/**
 * The Settings › Engine updates inventory line for one engine.
 *
 * Build 197 Iran test: after Lantern was downloaded the "Downloadable engines" row said "Downloaded" while this
 * inventory row still said "Not downloaded". Both now come from the same facts (the program file and
 * [com.example.vpn.sidecar.EngineDownloads.progress]) and the page re-reads them on every
 * [com.example.vpn.sidecar.EngineDownloads.changes] bump.
 */
internal enum class EngineInventoryState { DOWNLOADED, INCLUDED, DOWNLOADING, NOT_DOWNLOADED, UNAVAILABLE }

internal fun engineInventoryState(
    /** The engine's program is a downloaded (pinned) file. */
    downloaded: Boolean,
    /** The engine's program is on this phone at all (inside the APK or downloaded). */
    onPhone: Boolean,
    /** This build can download the engine for this phone. */
    downloadable: Boolean,
    /** A download of it is running now. */
    downloading: Boolean
): EngineInventoryState = when {
    downloaded -> EngineInventoryState.DOWNLOADED
    onPhone -> EngineInventoryState.INCLUDED
    downloading -> EngineInventoryState.DOWNLOADING
    downloadable -> EngineInventoryState.NOT_DOWNLOADED
    else -> EngineInventoryState.UNAVAILABLE
}
