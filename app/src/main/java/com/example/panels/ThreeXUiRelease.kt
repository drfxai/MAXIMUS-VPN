package com.example.panels

/**
 * The one 3X-UI release every installer in the app puts on a user's server: Panels (through the
 * project's own install.sh, pinned to the release commit) and Maximus Manager (the release archive,
 * pinned by SHA-256). Keeping both on one constant stops the two paths drifting apart again; until
 * Dec 2026 Panels still installed v3.8.5 (Xray 26.9.9, before Xray v26.10.31 turned MPTCP off by
 * default) while Maximus Manager installed v3.12.0.
 *
 * v3.12.0 (2026-11-29) bundles Xray-core v26.11.9. Hashes are the `.sha256` files published with the
 * release (https://github.com/MHSanaei/3x-ui/releases/tag/v3.12.0); [INSTALLER_COMMIT] is the commit
 * the v3.12.0 tag points at, so install.sh and the archive come from the same release.
 */
object ThreeXUiRelease {
    const val VERSION = "v3.12.0"
    const val INSTALLER_COMMIT = "0ed4e0355cf1fe94a396d60cb637745a2ded28ec"
    const val INSTALLER_URL = "https://raw.githubusercontent.com/MHSanaei/3x-ui/$INSTALLER_COMMIT/install.sh"

    val ARCHIVE_SHA256: Map<String, String> = mapOf(
        "amd64" to "1ec662ba9339c97e827e8f6ddf6f3487421203dc95151bb587f68399416bafd2",
        "arm64" to "0c86dbb958849a92f0c80203267b74055cb1783066fba5570784ab30b82d10c3"
    )
}
