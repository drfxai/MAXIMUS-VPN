package com.example.manager.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.R
import com.example.manager.cloud.MmCloudflare
import com.example.manager.core.MmHealth
import com.example.manager.core.MmSsh
import com.example.manager.core.MmStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Optional background checks of the user's servers (SSH sign-in plus the units of what the manager
 * installed) and deployed panels (`/api/state`). Two failures in a row raise a local notification;
 * the next pass that succeeds clears it. Nothing leaves the phone except the checks themselves.
 */
object MmHealthAlerts {
    private const val WORK = "maximus-manager-health"
    private const val PREFS = "maximus_manager_health"
    private const val CHANNEL = "maximus_manager_health"
    private const val INTERVAL_MIN = 60L

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("enabled", on).apply()
        val wm = WorkManager.getInstance(context.applicationContext)
        if (on) {
            val req = PeriodicWorkRequestBuilder<MmHealthWorker>(INTERVAL_MIN, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork(WORK)
            prefs(context).edit().remove("fails").apply()
        }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun loadFails(context: Context): Map<String, Int> = runCatching {
        val o = JSONObject(prefs(context).getString("fails", "{}").orEmpty())
        o.keys().asSequence().associateWith { o.optInt(it) }
    }.getOrDefault(emptyMap())

    internal fun saveFails(context: Context, fails: Map<String, Int>) =
        prefs(context).edit().putString("fails", JSONObject(fails as Map<*, *>).toString()).apply()

    /** One pass over every saved server and deployed panel. */
    internal fun checkAll(context: Context): List<MmHealth.Check> {
        val snapshot = MmStore.forContext(context).load()
        val checks = mutableListOf<MmHealth.Check>()
        for (server in snapshot.servers.filter { it.hostKeySha256.isNotBlank() && it.canSignIn }) {
            val units = server.installs.flatMap { it.units }
            checks += try {
                MmSsh.connect(server, timeoutMs = 20_000).use { s ->
                    val r = s.run(MmHealth.serverScript(units), 60_000)
                    val down = MmHealth.downUnits(r.output)
                    when {
                        down == null -> MmHealth.Check(MmHealth.serverKey(server), server.name, false, context.getString(R.string.mm_alert_no_answer))
                        down.isNotEmpty() -> MmHealth.Check(MmHealth.serverKey(server), server.name, false, context.getString(R.string.mm_alert_units_down, down.joinToString(", ")))
                        else -> MmHealth.Check(MmHealth.serverKey(server), server.name, true)
                    }
                }
            } catch (e: Exception) {
                MmHealth.Check(MmHealth.serverKey(server), server.name, false, context.getString(R.string.mm_alert_ssh_failed))
            }
        }
        val http = MmCloudflare.defaultClient()
        for (d in snapshot.cloudflare) {
            val h = MmCloudflare.check(http, d.url)
            checks += MmHealth.Check(MmHealth.panelKey(d), d.scriptName, h.ok, if (h.ok) "" else panelProblem(context, h.cfError, h.httpCode))
        }
        return checks
    }

    /** A panel failure in plain words; Cloudflare error pages are named, not worked around. */
    fun panelProblem(context: Context, cfError: Int, httpCode: Int): String = when (cfError) {
        1101 -> context.getString(R.string.mm_cf_err_1101)
        1102 -> context.getString(R.string.mm_cf_err_1102)
        0 -> if (httpCode == 0) context.getString(R.string.mm_cf_unreachable) else context.getString(R.string.mm_cf_http, httpCode)
        else -> context.getString(R.string.mm_cf_err_other, cfError)
    }

    internal fun notify(context: Context, outcome: MmHealth.Outcome) {
        val nm = NotificationManagerCompat.from(context)
        outcome.recovered.forEach { nm.cancel(it.key.hashCode()) }
        if (outcome.alerts.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.mm_alert_channel), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            android.app.PendingIntent.getActivity(context, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        }
        for (c in outcome.alerts) {
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(context.getString(R.string.mm_alert_title, c.label))
                .setContentText(c.reason)
                .setStyle(NotificationCompat.BigTextStyle().bigText(c.reason))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try { nm.notify(c.key.hashCode(), n) } catch (_: SecurityException) { }
        }
    }
}

class MmHealthWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!MmHealthAlerts.enabled(applicationContext)) return@withContext Result.success()
        val ctx = com.example.ui.language.LanguageStore.localized(applicationContext)
        val checks = runCatching { MmHealthAlerts.checkAll(ctx) }.getOrElse { return@withContext Result.success() }
        val outcome = MmHealth.next(MmHealthAlerts.loadFails(applicationContext), checks)
        MmHealthAlerts.saveFails(applicationContext, outcome.fails)
        MmHealthAlerts.notify(ctx, outcome)
        Result.success()
    }
}
