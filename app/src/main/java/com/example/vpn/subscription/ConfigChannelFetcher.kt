package com.example.vpn.subscription

/**
 * Reads the signed config channel ([SignedConfigChannel]) from its configured sources: DNS TXT first (cheap, works
 * through domestic resolvers), then the Google Drive file. The first copy that verifies wins and its sequence becomes the
 * floor for the next read (anti-rollback). Every source that failed is reported with its reason. Pure apart from the
 * injected [txt] lookup, [http] download and [store].
 */
class ConfigChannelFetcher(
    private val store: Store,
    private val txt: (String) -> List<String>,
    private val http: (String) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val key: String = SignedConfigChannel.PUBLIC_KEY
) {
    data class Settings(val dnsName: String = "", val driveId: String = "") {
        val configured: Boolean get() = dnsName.isNotBlank() || driveId.isNotBlank()
    }

    /** What the last read did, for the Tunnels tab. */
    data class Status(val lastAt: Long = 0L, val lastSequence: Long = -1L, val source: String = "", val error: String = "",
                      val imported: Int = 0)

    interface Store {
        fun settings(): Settings
        fun saveSettings(s: Settings)
        fun status(): Status
        fun saveStatus(s: Status)
    }

    class InMemory(private var s: Settings = Settings(), private var st: Status = Status()) : Store {
        override fun settings() = s
        override fun saveSettings(s: Settings) { this.s = s }
        override fun status() = st
        override fun saveStatus(s: Status) { st = s }
    }

    sealed class Result {
        data class Ok(val verified: SignedConfigChannel.Verified, val source: String, val failures: List<Pair<String, String>>) : Result()
        data class Failed(val failures: List<Pair<String, String>>) : Result() {
            val reason: String get() = failures.joinToString("; ") { "${it.first}: ${it.second}" }.ifBlank { "no source configured" }
        }
    }

    fun fetch(): Result {
        val s = store.settings()
        val failures = mutableListOf<Pair<String, String>>()
        val floor = store.status().lastSequence.coerceAtLeast(0L)
        fun attempt(label: String, get: () -> String?): Result.Ok? {
            val env = runCatching { get() }.getOrElse { failures += label to (it.message ?: it.javaClass.simpleName).take(160); return null }
            if (env.isNullOrBlank()) { failures += label to "no signed config found"; return null }
            return try {
                Result.Ok(SignedConfigChannel.verify(env, floor, clock(), key), label, failures.toList())
            } catch (e: SignedConfigChannel.Refused) {
                failures += label to (e.message ?: "refused"); null
            }
        }
        if (s.dnsName.isNotBlank()) {
            if (!SignedConfigChannel.validDnsName(s.dnsName)) failures += "dns" to "invalid name"
            else attempt("dns:${s.dnsName.trim().trimEnd('.')}") { SignedConfigChannel.fromTxt(txt(s.dnsName.trim().trimEnd('.'))) }?.let { return done(it) }
        }
        if (s.driveId.isNotBlank()) {
            if (!SignedConfigChannel.validDriveId(s.driveId)) failures += "drive" to "invalid file id"
            else for (url in SignedConfigChannel.driveUrls(s.driveId)) {
                attempt("drive") { http(url).trim() }?.let { return done(it) }
            }
        }
        val failed = Result.Failed(failures.toList())
        store.saveStatus(store.status().copy(lastAt = clock(), error = failed.reason.take(300)))
        return failed
    }

    /** Records an accepted copy ([imported] nodes added from it). */
    fun accepted(ok: Result.Ok, imported: Int) {
        store.saveStatus(Status(clock(), ok.verified.sequence, ok.source, "", imported))
    }

    private fun done(ok: Result.Ok): Result.Ok = ok
}
