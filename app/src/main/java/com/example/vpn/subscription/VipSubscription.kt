package com.example.vpn.subscription

/**
 * The VIP servers, served by the Telegram bot's Worker (`tools/telegram-bot`, route `/vip`). The admin
 * adds and removes them with /addvip and /delvip; the VIP screen adds the subscription on first open.
 *
 * Since VIP accounts (phase 1) the subscription keeps this address as its identity, but once this install
 * has an anonymous account ([VipAccounts]) it is downloaded from the personal, device-signed link
 * [personalPath] first; the shared `/vip.signed` is only the fallback, so nobody is ever locked out.
 *
 * [URL] stays the subscription's identity (saved servers point at it), but every request goes through [VipMirrors]:
 * get.drfxai.top, go.drfxai.top, then [BASE] (workers.dev, often filtered in Iran).
 */
object VipSubscription {
    const val NAME = "MAXIMUS VIP"
    const val BASE = "https://maximus-bot.drpouriafx.workers.dev"
    const val URL = "$BASE/vip"

    /** The path of this account's personal signed list; the token is a secret and never logged. */
    fun personalPath(token: String): String = "/vip/$token.signed"
}
