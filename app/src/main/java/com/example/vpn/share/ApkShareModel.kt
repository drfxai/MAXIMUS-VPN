package com.example.vpn.share

import java.io.InputStream
import java.security.MessageDigest

/**
 * Settings › Sharing › Share MAXIMUS: the installed app's own APK, handed to the share sheet with its SHA-256 shown,
 * so a friend on a filtered network can get the app from a phone that has it (Bluetooth, Quick Share, a messenger)
 * and check it against the hash published with the release.
 *
 * Pure (java only), so the rules are unit-tested; [ApkSelfShare] does the Android work.
 */
object ApkShareModel {
    const val MIME = "application/vnd.android.package-archive"
    /** Under the app's cache dir, served by the FileProvider (res/xml/diagnostic_paths.xml, cache-path apk_share). */
    const val DIR = "apk-share"
    /** Google Play's installer package. */
    const val PLAY_INSTALLER = "com.android.vending"

    enum class Availability { OK, SPLIT_APKS, PLAY_INSTALL }

    /**
     * Whether the installed copy can be shared as one file: a split install (App Bundle) cannot be rebuilt from its
     * base APK alone, and an install that came from Google Play does not offer sideloading (Play policy). This build
     * has no Play flavor; the installer check keeps the rule if the app is ever published there.
     */
    fun availability(splitCount: Int, installer: String?): Availability = when {
        splitCount > 0 -> Availability.SPLIT_APKS
        installer == PLAY_INSTALLER -> Availability.PLAY_INSTALL
        else -> Availability.OK
    }

    /** "MAXIMUS-VPN-1.0.5-190.apk": the version is in the name, so an older copy in the share cache is never sent. */
    fun fileName(versionName: String?, versionCode: Long): String {
        val v = versionName.orEmpty().filter { it.isLetterOrDigit() || it == '.' || it == '-' }.trim('.', '-').take(32).ifEmpty { "app" }
        return "MAXIMUS-VPN-$v-$versionCode.apk"
    }

    /** Files in the share cache that are not [keep] or its install marker (older versions), to delete before copying. */
    fun stale(names: List<String>, keep: String): List<String> =
        names.filter { it != keep && it != "$keep.key" && (it.endsWith(".apk") || it.endsWith(".apk.key") || it.endsWith(".apk.part")) }

    /**
     * Whether the copy already in the share cache can be sent as is: it must exist, have the installed file's size,
     * carry the same install key ([cacheKey]) and be newer than the install's last update. A same-version, same-size
     * rebuild (re-signed CI build, debug vs release) changes the update time, so the stale copy is replaced.
     */
    fun reuseCopy(exists: Boolean, copySize: Long, copyModified: Long, recordedKey: String?, apkSize: Long, lastUpdateTime: Long): Boolean =
        exists && copySize == apkSize && copyModified >= lastUpdateTime && recordedKey == cacheKey(lastUpdateTime, apkSize)

    /** The SHA-256 of [input] as lower-case hex; reads it to the end in 64 KiB blocks. */
    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** The hash in groups of eight, two groups per line, so it fits a phone screen and can be read out. */
    fun grouped(hex: String): String = hex.chunked(8).chunked(4).joinToString("\n") { it.joinToString(" ") }

    /** The text sent along with the file. */
    fun shareText(versionName: String?, sha256: String): String =
        "MAXIMUS VPN ${versionName.orEmpty()}\nSHA-256: $sha256".trim()

    /** The cached hash is reused only for the same installed file (same update time and size). */
    fun cacheKey(lastUpdateTime: Long, size: Long): String = "$lastUpdateTime:$size"
}
