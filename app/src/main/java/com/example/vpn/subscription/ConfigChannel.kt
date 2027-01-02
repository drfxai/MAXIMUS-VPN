package com.example.vpn.subscription

import android.content.Context
import com.example.data.repository.ServerRepository
import com.example.vpn.engine.UniversalImportEngine
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app side of the signed config channel ([SignedConfigChannel], [ConfigChannelFetcher]): settings and status in
 * private preferences, DNS TXT over [DnsTxtClient], the Drive file over HTTPS, and the import of a verified copy as
 * ordinary nodes filed under [SignedConfigChannel.SOURCE] (never the VIP list, never a default list).
 *
 * [refreshAsFallback] runs after a subscription refresh in which every due HTTPS subscription failed
 * ([SubscriptionManager.refreshDue]), at most once per [FALLBACK_GAP_MS]; the Tunnels tab can run [refresh] by hand.
 */
class ConfigChannel(context: Context, private val servers: ServerRepository) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)

    val store: ConfigChannelFetcher.Store = object : ConfigChannelFetcher.Store {
        override fun settings() = ConfigChannelFetcher.Settings(prefs.getString(K_DNS, "").orEmpty(), prefs.getString(K_DRIVE, "").orEmpty())
        override fun saveSettings(s: ConfigChannelFetcher.Settings) {
            prefs.edit().putString(K_DNS, s.dnsName.trim()).putString(K_DRIVE, s.driveId.trim()).apply()
        }
        override fun status() = ConfigChannelFetcher.Status(prefs.getLong(K_AT, 0L), prefs.getLong(K_SEQ, -1L),
            prefs.getString(K_SRC, "").orEmpty(), prefs.getString(K_ERR, "").orEmpty(), prefs.getInt(K_N, 0))
        override fun saveStatus(s: ConfigChannelFetcher.Status) {
            prefs.edit().putLong(K_AT, s.lastAt).putLong(K_SEQ, s.lastSequence).putString(K_SRC, s.source)
                .putString(K_ERR, s.error).putInt(K_N, s.imported).apply()
        }
    }

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS).followRedirects(true).followSslRedirects(false).build()
    }

    private fun download(url: String): String {
        http.newCall(Request.Builder().url(url).header("User-Agent", "MAXIMUS").build()).execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}" }
            val body = r.body.byteStream().use { it.readNBytesCompat(SignedConfigChannel.MAX_ENVELOPE + 1) }
            check(body.size <= SignedConfigChannel.MAX_ENVELOPE) { "too large" }
            return String(body, Charsets.UTF_8)
        }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) {
            val n = read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun fetcher() = ConfigChannelFetcher(store, txt = { DnsTxtClient().lookup(it) }, http = ::download)

    /** Reads the channel now and imports a verified copy. Returns the import outcome in words. */
    suspend fun refresh(): Outcome = withContext(Dispatchers.IO) {
        if (!store.settings().configured) return@withContext Outcome(false, 0, "No channel set")
        if (!running.compareAndSet(false, true)) return@withContext Outcome(false, 0, "Already reading the channel")
        try {
            val f = fetcher()
            when (val r = f.fetch()) {
                is ConfigChannelFetcher.Result.Ok -> {
                    val parsed = UniversalImportEngine.importText(r.verified.configs)
                    val profiles = parsed.validProfiles.map { it.copy(sourceSubscription = SignedConfigChannel.SOURCE) }
                    val (inserted, _) = servers.insertAllWithDeduplication(profiles)
                    f.accepted(r, inserted.size)
                    XrayLogManager.i("CHANNEL", "Signed config channel (${r.source}, sequence ${r.verified.sequence}): " +
                        "${profiles.size} valid, ${inserted.size} added.")
                    Outcome(true, inserted.size, "${profiles.size} configs verified from ${r.source}")
                }
                is ConfigChannelFetcher.Result.Failed -> {
                    XrayLogManager.w("CHANNEL", "Signed config channel failed: ${com.example.panels.servers.ServerLogSanitizer.redact(r.reason)}")
                    Outcome(false, 0, r.reason)
                }
            }
        } finally {
            running.set(false)
        }
    }

    /** After every due HTTPS subscription failed: read the channel, at most once per [FALLBACK_GAP_MS]. */
    suspend fun refreshAsFallback(now: Long = System.currentTimeMillis()): Outcome? {
        if (!store.settings().configured) return null
        if (now - prefs.getLong(K_FALLBACK_AT, 0L) < FALLBACK_GAP_MS) return null
        prefs.edit().putLong(K_FALLBACK_AT, now).apply()
        XrayLogManager.i("CHANNEL", "Every HTTPS subscription failed; trying the signed config channel (DNS TXT / Drive).")
        return refresh()
    }

    data class Outcome(val ok: Boolean, val added: Int, val message: String)

    companion object {
        const val FALLBACK_GAP_MS = 30 * 60_000L
        private const val PREFS = "signed_config_channel"
        private const val K_DNS = "dns"
        private const val K_DRIVE = "drive"
        private const val K_AT = "at"
        private const val K_SEQ = "seq"
        private const val K_SRC = "src"
        private const val K_ERR = "err"
        private const val K_N = "n"
        private const val K_FALLBACK_AT = "fallback_at"
    }
}
