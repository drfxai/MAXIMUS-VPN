package com.example.ui.panels.servers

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
import com.example.panels.servers.ServerStore
import com.example.panels.servers.SshShell
import com.example.panels.servers.tunnel.TunnelAlertLogic
import com.example.panels.servers.tunnel.TunnelAlertLogic.Kind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Server-down alerts for Maximus Tunnel pairs (pattern of MmHealthAlerts): the Iran server, the server
 * abroad and their panels are checked every [INTERVAL_MIN] minutes in the background and every
 * [FOREGROUND_MS] while the app is open. After [TunnelAlertLogic.THRESHOLD] failed checks in a row one
 * alert names the server: a dialog in the app when it is open, a notification when it is not; a "back
 * online" notice follows once it answers again. On by default for every tunnel; nothing leaves the phone
 * but the checks themselves.
 */
object TunnelAlerts {
    private const val WORK = "maximus-tunnel-alerts"
    private const val PREFS = "maximus_tunnel_alerts"
    private const val CHANNEL = "maximus_tunnel_alerts"
    const val INTERVAL_MIN = 15L
    const val FOREGROUND_MS = 3 * 60_000L

    /** One alert for the in-app dialog. */
    data class Event(val key: String, val label: String, val kind: Kind, val down: Boolean)

    private val _events = MutableStateFlow<List<Event>>(emptyList())
    val events: StateFlow<List<Event>> = _events.asStateFlow()

    /** Set by the activity: alerts then show as a dialog instead of a notification. */
    @Volatile var foreground: Boolean = false

    private val lock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("enabled", on).apply()
        if (on) schedule(context) else {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK)
            prefs(context).edit().remove("state").apply()
            _events.value = emptyList()
        }
    }

    /** Keeps the background check scheduled while alerts are on (called when the app starts). */
    fun schedule(context: Context) {
        if (!enabled(context)) return
        val req = PeriodicWorkRequestBuilder<TunnelAlertWorker>(INTERVAL_MIN, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        runCatching { WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req) }
    }

    fun dismiss(event: Event) = _events.update { list -> list.filterNot { it.key == event.key && it.down == event.down } }

    /** One pass: checks every tunnel pair, counts, and alerts. Blocking; call it off the main thread. */
    fun runOnce(context: Context) {
        if (!enabled(context)) return
        val app = context.applicationContext
        val servers = runCatching { ServerStore(app).load() }.getOrElse { return }
        val targets = TunnelAlertLogic.targets(servers)
        if (targets.isEmpty()) { synchronized(lock) { prefs(app).edit().remove("state").apply() }; return }
        val checks = mutableListOf<TunnelAlertLogic.Check>()
        for ((iran, list) in targets) {
            val iranTarget = list.first()
            val behind = list.drop(1)
            val reached = runCatching {
                SshShell.open(iran, connectTimeoutMs = 20_000).use { shell ->
                    TunnelAlertLogic.parseProbes(shell.run(TunnelAlertLogic.probeScript(behind).text, 60_000L).output)
                }
            }
            checks += TunnelAlertLogic.Check(iranTarget, reached.isSuccess)
            val probes = reached.getOrNull()
            behind.forEachIndexed { i, t -> checks += TunnelAlertLogic.Check(t, probes?.get(i)) }
        }
        val outcome = synchronized(lock) {
            val prev = TunnelAlertLogic.decode(prefs(app).getString("state", null))
            TunnelAlertLogic.next(prev, checks).also { prefs(app).edit().putString("state", TunnelAlertLogic.encode(it.state)).apply() }
        }
        if (outcome.down.isEmpty() && outcome.up.isEmpty()) return
        val events = outcome.down.map { Event(it.key, it.label, it.kind, true) } + outcome.up.map { Event(it.key, it.label, it.kind, false) }
        if (foreground) _events.update { old -> (old.filterNot { o -> events.any { it.key == o.key } } + events).takeLast(8) }
        else notify(com.example.ui.language.LanguageStore.localized(app), events)
    }

    fun title(context: Context, e: Event): String = when {
        !e.down -> context.getString(R.string.ta_back_title, e.label)
        e.kind == Kind.IRAN -> context.getString(R.string.ta_iran_down_title, e.label)
        e.kind == Kind.ABROAD -> context.getString(R.string.ta_abroad_down_title, e.label)
        else -> context.getString(R.string.ta_panel_down_title, e.label)
    }

    fun text(context: Context, e: Event): String = when {
        !e.down -> context.getString(R.string.ta_back_text)
        e.kind == Kind.IRAN -> context.getString(R.string.ta_iran_down_text, TunnelAlertLogic.THRESHOLD)
        e.kind == Kind.ABROAD -> context.getString(R.string.ta_abroad_down_text, TunnelAlertLogic.THRESHOLD)
        else -> context.getString(R.string.ta_panel_down_text, TunnelAlertLogic.THRESHOLD)
    }

    private fun notify(context: Context, events: List<Event>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = NotificationManagerCompat.from(context)
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.ta_channel), NotificationManager.IMPORTANCE_HIGH))
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            android.app.PendingIntent.getActivity(context, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        }
        for (e in events) {
            val body = text(context, e)
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(if (e.down) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title(context, e))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            // The same id per target: "back online" replaces its own "down" notification.
            try { nm.notify(("tunnel-alert:" + e.key).hashCode(), n) } catch (_: SecurityException) { }
        }
    }
}

class TunnelAlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runCatching { TunnelAlerts.runOnce(applicationContext) }
        Result.success()
    }
}

/** The in-app alert: which server stopped answering (or answers again). */
@androidx.compose.runtime.Composable
fun TunnelAlertDialog(e: TunnelAlerts.Event, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { androidx.compose.material3.Text(TunnelAlerts.title(context, e)) },
        text = { androidx.compose.material3.Text(TunnelAlerts.text(context, e)) },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(R.string.ta_ok))
            }
        }
    )
}
