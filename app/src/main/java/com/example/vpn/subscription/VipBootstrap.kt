package com.example.vpn.subscription

/**
 * First-install rescue for the VIP list ("اتصال اولیه"): when this install has no VIP servers yet and every VIP
 * address ([VipMirrors]) failed without a VPN, the list can be fetched once through a small, rate- and volume-limited
 * bootstrap tunnel, after which the user connects to a real VIP server and the bootstrap is dropped.
 *
 * BOOTSTRAP CONFIG - ROTATE HERE. The config is never committed (this repository is public). It comes only from the
 * build: the `VIP_BOOTSTRAP_CONFIG` environment variable or Gradle property, filled in the release workflow from the
 * repository secret of the same name, and lands in [com.example.BuildConfig.VIP_BOOTSTRAP_CONFIG] base64-encoded.
 * Empty (the default, and every CI/test build) switches the bootstrap path off: the screen goes straight to the
 * Telegram help state. To rotate a leaked or abused config, change the secret and publish a new release; the config
 * belongs to a separate limited user, so nothing else has to change. It is only for fetching the list: it is never
 * saved as a server, never shown in the server list and never used for normal traffic.
 */
object VipBootstrap {

    /** What the VIP screen shows while it has no servers. */
    enum class Step {
        /** Servers are on the phone: show them (a failed refresh never hides them). */
        SHOW_LIST,
        /** Still fetching, or nothing tried yet: the loading card. */
        LOADING,
        /** Every VIP address failed and a bootstrap tunnel is available: offer "اتصال اولیه". */
        OFFER_BOOTSTRAP,
        /** Nothing automatic is left: point to Telegram for an activation code or subscription link. */
        HELP
    }

    /**
     * The step for the VIP screen. The bootstrap is offered only when the list is empty, the mirrors all failed,
     * a config is built in, the tunnel can run on this build, and it was not tried (and failed) already.
     */
    fun decide(
        hasServers: Boolean,
        fetching: Boolean,
        mirrorsAllFailed: Boolean,
        configured: Boolean,
        runnerAvailable: Boolean,
        bootstrapTried: Boolean
    ): Step = when {
        hasServers -> Step.SHOW_LIST
        fetching || !mirrorsAllFailed -> Step.LOADING
        configured && runnerAvailable && !bootstrapTried -> Step.OFFER_BOOTSTRAP
        else -> Step.HELP
    }

    /**
     * The bootstrap share link from the build (base64 of e.g. a `vless://` link), or null when the build has none
     * or it is not a share link. Never logged.
     */
    fun config(encoded: String = buildConfig()): String? {
        val text = encoded.trim().takeIf { it.isNotEmpty() } ?: return null
        val decoded = runCatching { String(java.util.Base64.getDecoder().decode(text), Charsets.UTF_8).trim() }.getOrNull() ?: return null
        val scheme = decoded.substringBefore("://", "").lowercase()
        return decoded.takeIf { scheme.isNotEmpty() && scheme.all { it.isLetterOrDigit() } && !decoded.contains('\n') }
    }

    fun configured(encoded: String = buildConfig()): Boolean = config(encoded) != null

    private fun buildConfig(): String = runCatching { com.example.BuildConfig.VIP_BOOTSTRAP_CONFIG }.getOrDefault("")

    /**
     * Brings the bootstrap tunnel up, fetches the VIP list through it and tears it down. Returns true when a verified
     * VIP list arrived (it is saved by the normal signed-list path, so signature checks are unchanged).
     */
    interface Runner {
        /** Whether this build can run the bootstrap tunnel at all. */
        val available: Boolean
        suspend fun fetchListThroughBootstrap(config: String): Boolean
    }

    /**
     * TODO(vip-bootstrap): the tunnel itself is not wired yet. Running a config today means a saved profile and the
     * full VPN service (permission prompt, smart failover over saved servers, server list), which would put the
     * bootstrap where users see it. The intended runner starts the config in a private, app-only Xray instance with a
     * local SOCKS inbound (no VpnService, nothing saved), points the VIP list download at that proxy through the
     * mirrors, then stops it. Until then [available] is false, so [decide] goes straight to the help state.
     */
    object NotWired : Runner {
        override val available: Boolean = false
        override suspend fun fetchListThroughBootstrap(config: String): Boolean = false
    }

    /** The runner this build uses. */
    val runner: Runner get() = NotWired

    /** Where the help state sends the user for an activation code or a subscription link (the project's Telegram). */
    fun telegramUrl(override: String = runCatching { com.example.BuildConfig.VIP_TELEGRAM_URL }.getOrDefault("")): String =
        override.trim().takeIf { it.startsWith("https://t.me/") } ?: DEFAULT_TELEGRAM

    /** The project's Telegram, as linked from Settings and the community pop-up. */
    const val DEFAULT_TELEGRAM = "https://t.me/DrFXAi"
}
