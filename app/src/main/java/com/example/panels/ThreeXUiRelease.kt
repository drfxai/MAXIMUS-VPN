package com.example.panels

/**
 * The one 3X-UI release every installer in the app puts on a user's server: Panels (through the
 * project's own install.sh, pinned to the release commit) and Maximus Manager (the release archive,
 * pinned by SHA-256). Keeping both on one constant stops the two paths drifting apart again; until
 * Dec 2026 Panels still installed v3.8.5 (Xray 26.9.9, before Xray v26.10.31 turned MPTCP off by
 * default) while Maximus Manager installed v3.12.0; v3.12.0 was the shared pin until Jan 2027.
 *
 * v3.13.5 (2026-12-30) bundles Xray-core v26.12.22 (checked with `xray version` in the arm64 archive). It fixes the
 * v3.13.0 regressions and, like v3.13.0, verifies the archive before it touches a running panel (a checksum mismatch
 * always fails) and tests a new Xray config before it stops the running core (the v3.12.0 restart deadlock is gone).
 * Xray 26.12.22 changed the XDRIVE and `xmc` wire formats, so clients must be >= 26.12.22 for those (the app's libXray
 * is v26.12.31). Hashes are the `.sha256` files published with the release
 * (https://github.com/MHSanaei/3x-ui/releases/tag/v3.13.5), re-computed from the downloaded archives on 2027-01-02;
 * [INSTALLER_COMMIT] is the commit the v3.13.5 tag points at, so install.sh and the archive come from the same release.
 * Its install.sh keeps the interface the app uses: `XUI_NONINTERACTIVE=1 bash install.sh <version>` and
 * /etc/x-ui/install-result.env (XUI_PANEL_PORT, XUI_USERNAME, XUI_PASSWORD, XUI_WEB_BASE_PATH, XUI_API_TOKEN, ...).
 */
object ThreeXUiRelease {
    const val VERSION = "v3.13.5"
    const val INSTALLER_COMMIT = "8557685aa14feee51c69e1668890678bd0292380"
    const val INSTALLER_URL = "https://raw.githubusercontent.com/MHSanaei/3x-ui/$INSTALLER_COMMIT/install.sh"

    val ARCHIVE_SHA256: Map<String, String> = mapOf(
        "amd64" to "580cb7efc0e9924b4178216aad043a491cc3fd6ca9020ce2f8db38f1ee883543",
        "arm64" to "cfee1e8ee0c6bae670e668fdf67145d85abb127bacac2217124eebc111335189"
    )
}
