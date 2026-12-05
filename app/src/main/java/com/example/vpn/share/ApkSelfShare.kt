package com.example.vpn.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Share MAXIMUS (Settings › Sharing): the installed APK through the share sheet, with its SHA-256 ([ApkShareModel]).
 * The installed file is copied once per version into the cache's apk-share folder, the only place the FileProvider
 * serves it from; nothing else of the app's storage is exposed.
 */
object ApkSelfShare {
    data class Info(
        val availability: ApkShareModel.Availability,
        val versionName: String?,
        val versionCode: Long,
        val apk: File,
        val lastUpdateTime: Long
    )

    private const val PREFS = "apk_self_share"

    @Suppress("DEPRECATION")
    fun info(context: Context): Info {
        val pm = context.packageManager
        val pkg = pm.getPackageInfo(context.packageName, 0)
        val app = context.applicationInfo
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) pm.getInstallSourceInfo(context.packageName).installingPackageName
            else pm.getInstallerPackageName(context.packageName)
        }.getOrNull()
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkg.longVersionCode else pkg.versionCode.toLong()
        return Info(ApkShareModel.availability(app.splitSourceDirs?.size ?: 0, installer), pkg.versionName, code,
            File(app.sourceDir), pkg.lastUpdateTime)
    }

    /** The installed APK's SHA-256, cached for this install (recomputed after an update). */
    suspend fun sha256(context: Context, info: Info = info(context)): String = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = ApkShareModel.cacheKey(info.lastUpdateTime, info.apk.length())
        prefs.getString(key, null)?.takeIf { it.length == 64 } ?: info.apk.inputStream().use(ApkShareModel::sha256Hex).also { hex ->
            prefs.edit().clear().putString(key, hex).apply()
        }
    }

    /** Copies the installed APK into the share folder (once per version) and returns its content URI. */
    suspend fun prepare(context: Context, info: Info = info(context)): Uri = withContext(Dispatchers.IO) {
        check(info.availability == ApkShareModel.Availability.OK) { "This install cannot be shared as one APK" }
        val dir = File(context.cacheDir, ApkShareModel.DIR).apply { mkdirs() }
        val name = ApkShareModel.fileName(info.versionName, info.versionCode)
        ApkShareModel.stale(dir.list()?.toList().orEmpty(), name).forEach { File(dir, it).delete() }
        val out = File(dir, name)
        // Reuse the copy only if it was made from this very install: same size, made after the install's last update
        // (a rebuilt APK with the same version and size, e.g. re-signed, has a newer update time), and its recorded
        // install key matches. Otherwise copy again so the file sent always matches the hash shown.
        val marker = File(dir, "$name.key")
        val key = ApkShareModel.cacheKey(info.lastUpdateTime, info.apk.length())
        val recorded = runCatching { marker.takeIf { it.isFile }?.readText() }.getOrNull()
        if (!ApkShareModel.reuseCopy(out.isFile, out.length(), out.lastModified(), recorded, info.apk.length(), info.lastUpdateTime)) {
            marker.delete()
            val tmp = File(dir, "$name.part")
            info.apk.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
            out.delete()
            check(tmp.renameTo(out)) { "Could not prepare the APK" }
            marker.writeText(key)
        }
        FileProvider.getUriForFile(context, "${context.packageName}.reports", out)
    }

    /** The share sheet for [uri], with the version and hash as text. */
    fun chooser(uri: Uri, title: String, text: String): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = ApkShareModel.MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, text)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
