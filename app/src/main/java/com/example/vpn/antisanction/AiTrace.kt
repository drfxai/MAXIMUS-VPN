package com.example.vpn.antisanction

/**
 * The AI check of "رفع تحریم سریع": a small GET of `https://chatgpt.com/cdn-cgi/trace` and `https://claude.ai/cdn-cgi/trace`
 * through the AI exit, judged by what Cloudflare reports about the address the services see.
 *
 * Lessons from the Iran rig (builds 196/197): MASQUE HTTP/2 straight to WARP connected in 34 s but the trace said
 * `ip=104.28.214.161 loc=IR` (WARP geolocates its egress to the client's own country), so a plain WARP exit is still
 * "Iran" to ChatGPT. An exit passes only when its country is known, is not Iran, is not a country the services refuse,
 * and the trace does not say the request came through WARP. Pure, so the rule is unit-tested.
 */
object AiTrace {
    data class Trace(val loc: String?, val ip: String?, val warp: String?)

    enum class Verdict {
        /** A clean exit: known country, not refused, not WARP. */
        OK,
        /** The service sees an Iranian address. */
        IRAN,
        /** The request left through Cloudflare WARP (warp=on/plus, or WARP's 104.28.x egress geolocated to Iran). */
        WARP,
        /** A country the AI services refuse. */
        UNSUPPORTED,
        /** No usable answer (blocked, timed out, no loc= line). */
        NO_ANSWER
    }

    val TARGETS: List<Pair<String, String>> = listOf("chatgpt.com" to "ChatGPT", "claude.ai" to "Claude")
    const val PATH = "/cdn-cgi/trace"

    /** The `loc=`, `ip=` and `warp=` lines of a trace page. Anything malformed is dropped. */
    fun parse(body: String): Trace {
        fun field(key: String) = body.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')?.trim()
        val loc = field("loc")?.uppercase()?.takeIf { it.matches(Regex("[A-Z][A-Z0-9]")) }
        val ip = field("ip")?.takeIf { it.length <= 45 && (IPV4.matches(it) || (':' in it && IPV6.matches(it))) }
        val warp = field("warp")?.lowercase()?.takeIf { it.matches(Regex("[a-z]{2,4}")) }
        return Trace(loc, ip, warp)
    }

    private val IPV4 = Regex("\\d{1,3}(\\.\\d{1,3}){3}")
    private val IPV6 = Regex("[0-9a-fA-F:]{2,45}")

    /**
     * Cloudflare WARP's consumer egress: 104.28.0.0/16 and 2a09:bac0::/29 (2a09:bac0:: - 2a09:bac7:ffff::). Build 196
     * saw 104.28.214.161 (loc=IR) and 104.28.197.9 (loc=DE) as WARP exits.
     */
    fun isWarpEgress(ip: String?): Boolean {
        val a = ip?.trim()?.lowercase() ?: return false
        if (a.startsWith("104.28.")) return true
        if (!a.startsWith("2a09:bac")) return false
        val nibble = a.getOrNull(8)?.digitToIntOrNull(16) ?: return false
        return nibble in 0..7 && a.getOrNull(7) == 'c'
    }

    fun verdict(trace: Trace?): Verdict {
        if (trace?.loc == null) return Verdict.NO_ANSWER
        if (trace.warp == "on" || trace.warp == "plus") return Verdict.WARP
        if (trace.loc == "IR") return if (isWarpEgress(trace.ip)) Verdict.WARP else Verdict.IRAN
        if (trace.loc in AiServices.UNSUPPORTED_COUNTRIES) return Verdict.UNSUPPORTED
        // A Tor exit (T1) or an unknown/anycast code is not a country the services accept.
        if (trace.loc == "T1" || trace.loc == "XX") return Verdict.UNSUPPORTED
        return Verdict.OK
    }

    /** The two checks together: what the card shows and whether the path is accepted. */
    data class Check(val chatgpt: Verdict, val claude: Verdict, val country: String?, val ip: String?) {
        /**
         * Accepted when at least one service answered OK and no service saw Iran, WARP or a refused country. One
         * service not answering (its own outage, a slow trace) does not reject an exit the other one proved clean.
         */
        val passed: Boolean get() = listOf(chatgpt, claude).let { v ->
            v.any { it == Verdict.OK } && v.none { it == Verdict.IRAN || it == Verdict.WARP || it == Verdict.UNSUPPORTED }
        }

        /** The worst reason, for the log and the card, when [passed] is false. */
        val reason: Verdict get() = listOf(Verdict.IRAN, Verdict.WARP, Verdict.UNSUPPORTED, Verdict.NO_ANSWER)
            .firstOrNull { it == chatgpt || it == claude } ?: Verdict.OK
    }

    /**
     * Both traces at the same time, each asked once more (with twice the time) when its first try got no answer.
     * Iran rig, PR #385: the two traces ran one after the other and a single slow ChatGPT trace showed "ChatGPT ✗" on
     * a connect whose exit was clean; the check also added up to 12 s to every connect. [fetch] gets the host and the
     * step timeout for a retry (null: the default).
     */
    fun checkConcurrently(fetch: (host: String, retryTimeoutMs: Int?) -> Trace?): Check {
        fun withRetry(host: String): Trace? = fetch(host, null)?.takeIf { it.loc != null } ?: fetch(host, RETRY_TIMEOUT_MS)
        val futures = TARGETS.map { (host, _) -> java.util.concurrent.CompletableFuture.supplyAsync({ withRetry(host) }, POOL) }
        val (chatgpt, claude) = futures.map { f ->
            try {
                f.get(CHECK_LIMIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                futures.forEach { it.cancel(true) }
                throw e
            } catch (ignored: Exception) {
                null
            }
        }
        return check(chatgpt, claude)
    }

    const val RETRY_TIMEOUT_MS = 12_000
    private const val CHECK_LIMIT_MS = 30_000L
    private val POOL = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "asc-ai-check").apply { isDaemon = true } }

    /** Combines the two traces; the country and address come from the first that has them. */
    fun check(chatgpt: Trace?, claude: Trace?): Check {
        val first = listOfNotNull(chatgpt, claude).firstOrNull { it.loc != null }
        return Check(verdict(chatgpt), verdict(claude), first?.loc, first?.ip)
    }
}
