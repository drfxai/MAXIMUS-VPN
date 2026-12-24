package com.example.vpn.subscription

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaDrm
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.util.UUID

/**
 * The two install signals the VIP Worker uses to give the free period once per phone, not once per install:
 *
 * - ANDROID_ID: on Android 8+ it is per app signing key and per user, and it survives reinstalling the app and
 *   clearing its data (it changes on a factory reset).
 * - The Widevine DRM device id: on most phones it survives a factory reset as well.
 *
 * Only a SHA-256 of each ([VipAccountProtocol.installSignal]) leaves the phone, and the server keys that again
 * with its own secret. These are signals, not proof: a modified app can send anything, which is why the server
 * pairs them with Android Key Attestation (a genuine, locked phone running the official app).
 */
object VipInstallIdentity {
    private val WIDEVINE = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    /** {"android_id": "<sha256 hex>", "widevine": "<sha256 hex>"} with whichever could be read, or null. */
    fun signals(context: Context): JSONObject? {
        val out = JSONObject()
        VipAccountProtocol.installSignal("aid", androidId(context))?.let { out.put("android_id", it) }
        VipAccountProtocol.installSignal("wv", widevineId())?.let { out.put("widevine", it) }
        return out.takeIf { it.length() > 0 }
    }

    @SuppressLint("HardwareIds") // hashed before it leaves the phone; used only to recognise a reinstall
    private fun androidId(context: Context): String? =
        runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()

    private fun widevineId(): String? = runCatching {
        val drm = MediaDrm(WIDEVINE)
        try {
            drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID).joinToString("") { "%02x".format(it) }
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) drm.close() else @Suppress("DEPRECATION") drm.release()
        }
    }.getOrNull()
}

/** The server refused the personal VIP list because of the account itself (plan over, blocked). */
class VipEntitlementRefused(val error: String, val serverMessage: String) :
    java.io.IOException("VIP list refused: $error")
