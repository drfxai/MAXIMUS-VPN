package com.example.vpn.subscription

/**
 * The addresses every VIP call (list, signed list, personal `<token>.signed`, store, challenge, register, recover,
 * devices, redeem, trial, orders, claim) can reach the bot's Worker through.
 *
 * `workers.dev` is filtered on many networks in Iran, so a first install without a VPN could not fetch anything. Two
 * clean-domain mirrors on Cloudflare forward only `/vip`, `/vip.signed` and `/vip/` paths to the same Worker (admin and
 * webhook paths answer 404 there). Nothing is trusted because of the host: lists are accepted only when their ECDSA
 * envelope verifies with the pinned official key ([OfficialSigning]), and device signatures cover method + path +
 * time + nonce, not the host, so signed calls work unchanged through any mirror.
 *
 * Order: [PRIMARY], [SECONDARY], then the legacy [LEGACY] address; the last address that answered is tried first.
 * The `/sub` subscription is not forwarded by the mirrors and stays on [LEGACY] ([OfficialSubscriptions]).
 */
object VipMirrors {
    const val PRIMARY = "https://get.drfxai.top"
    const val SECONDARY = "https://go.drfxai.top"
    /** The original Worker address, last: for unfiltered networks and older app versions. */
    const val LEGACY = VipSubscription.BASE

    val BASES: List<String> = listOf(PRIMARY, SECONDARY, LEGACY)

    /** How long one address gets before the next one is tried. */
    const val ATTEMPT_TIMEOUT_MS = 6_000L

    /** Waits between background retries of a failed VIP list refresh; the last one repeats. */
    val RETRY_BACKOFF_MS: List<Long> = listOf(30_000L, 120_000L, 600_000L)

    /** The wait before background retry number [failures] (1 = after the first failed refresh). */
    fun backoffMs(failures: Int): Long = RETRY_BACKOFF_MS[(failures - 1).coerceIn(0, RETRY_BACKOFF_MS.size - 1)]

    /** [bases] with [lastGood] moved to the front, when it is one of them; otherwise unchanged. */
    fun ordered(lastGood: String?, bases: List<String> = BASES): List<String> =
        if (lastGood != null && lastGood in bases) listOf(lastGood) + bases.filter { it != lastGood } else bases

    /** The shared VIP list (`/vip`; the signed copy is `/vip.signed`) at every address, in the order to try them. */
    fun listUrls(lastGood: String?, bases: List<String> = BASES): List<String> = ordered(lastGood, bases).map { "$it/vip" }

    /** The base address [url] belongs to, or null when it is not one of [bases]. */
    fun baseOf(url: String, bases: List<String> = BASES): String? =
        bases.firstOrNull { url == it || url.startsWith("$it/") }

    /** A path the mirrors forward: `/vip`, `/vip.signed` and everything under `/vip/`. */
    fun forwarded(path: String): Boolean = path == "/vip" || path == "/vip.signed" || path.startsWith("/vip/")
}

/** The VIP address that answered last, tried first next time (kept across launches). */
interface VipMirrorMemory {
    fun lastGood(): String?
    fun remember(base: String)

    class InMemory(@Volatile private var value: String? = null) : VipMirrorMemory {
        override fun lastGood(): String? = value
        override fun remember(base: String) { value = base }
    }

    class Prefs(private val prefs: android.content.SharedPreferences) : VipMirrorMemory {
        override fun lastGood(): String? = prefs.getString(KEY, null)?.takeIf { it in VipMirrors.BASES }
        override fun remember(base: String) {
            if (base in VipMirrors.BASES && prefs.getString(KEY, null) != base) prefs.edit().putString(KEY, base).apply()
        }
    }

    companion object {
        private const val KEY = "last_good"
        @Volatile private var shared: VipMirrorMemory? = null

        /** One memory for the account calls and the list refresh, so both learn from each other. */
        fun shared(): VipMirrorMemory = shared ?: synchronized(this) {
            shared ?: runCatching<VipMirrorMemory> {
                Prefs(com.example.RayApplication.instance.getSharedPreferences("vip_mirror", android.content.Context.MODE_PRIVATE))
            }.getOrElse { InMemory() }.also { shared = it }
        }
    }
}

/**
 * Runs one VIP request against each address in turn until one answers: a network error or timeout (the HTTP client's
 * per-attempt limit is [VipMirrors.ATTEMPT_TIMEOUT_MS]) or a 5xx moves on to the next address at once; any other answer
 * (2xx, 4xx with the Worker's error body) is final and its address is remembered. When every address fails, the last
 * 5xx answer is returned, or the last network error is thrown.
 *
 * [attempt] builds and sends the request for one base address; a signed request is signed again per attempt.
 */
class VipMirrorClient(
    private val memory: VipMirrorMemory,
    private val bases: List<String> = VipMirrors.BASES,
    private val log: (String) -> Unit = {}
) {
    fun call(attempt: (base: String) -> Pair<Int, String>): Pair<Int, String> {
        var lastError: java.io.IOException? = null
        var lastServerError: Pair<Int, String>? = null
        for (base in VipMirrors.ordered(memory.lastGood(), bases)) {
            val answer = try {
                attempt(base)
            } catch (e: java.io.IOException) {
                log("VIP address ${hostOf(base)} failed (${e.javaClass.simpleName}); trying the next one.")
                lastError = e
                continue
            }
            if (answer.first >= 500) {
                log("VIP address ${hostOf(base)} answered HTTP ${answer.first}; trying the next one.")
                lastServerError = answer
                continue
            }
            memory.remember(base)
            return answer
        }
        lastServerError?.let { return it }
        throw lastError ?: java.io.IOException("no VIP address answered")
    }

    private fun hostOf(base: String): String = base.removePrefix("https://").substringBefore('/')
}
