package com.example.vpn.subscription

import android.content.Context
import android.os.Build

/**
 * The random per-install id behind the `x-hwid` header provider panels get with a subscription
 * ([SubscriptionLink.deviceHeaders]). Made on first use and kept in app-private preferences, so a panel that limits
 * a subscription's devices counts this install as one device. It holds no hardware id: a reinstall makes a new one.
 */
object SubscriptionDeviceId {
    private const val PREFS = "subscription_device"
    private const val KEY = "install_id"

    @Synchronized fun installId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.takeIf { SubscriptionLink.isValidInstallId(it) }?.let { return it }
        return SubscriptionLink.newInstallId().also { prefs.edit().putString(KEY, it).apply() }
    }

    /** The device headers for a subscription request to [url]: id, "Android", the Android version and the model. */
    fun headers(context: Context, url: String): Map<String, String> {
        val model = listOf(Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty()).let { (maker, model) ->
            if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
        }
        return SubscriptionLink.deviceHeaders(url, installId(context), "Android", Build.VERSION.RELEASE, model)
    }
}
