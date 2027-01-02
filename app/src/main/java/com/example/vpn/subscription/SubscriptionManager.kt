package com.example.vpn.subscription

import com.example.data.model.SubscriptionInfo
import com.example.data.repository.ServerRepository
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.engine.UniversalImportEngine
import com.example.vpn.hub.FreeConfigList
import com.example.vpn.routing.RoutingEngine
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

class SubscriptionManager(
    private val subscriptionRepository: SubscriptionRepository,
    private val serverRepository: ServerRepository,
    /** Last good copy of each subscription; null keeps none. */
    private val snapshots: SubscriptionSnapshots? = null,
    /** Replaces the HTTP download (tests and the censorship simulator). */
    private val download: ((String) -> String)? = null,
    private val staggerMs: Long = SubscriptionFetcher.STAGGER_MS,
    /** The user's "Free configs" setting: while it is off the free list is never downloaded. */
    private val freeListEnabled: () -> Boolean = {
        runCatching { com.example.RayApplication.instance.settingsRepository.getSettings().freeConfigsEnabled }.getOrDefault(true)
    },
    /** The free configs that carried traffic here (never deleted by a refresh); null keeps none. */
    private val lastKnownGood: () -> com.example.vpn.hub.LastKnownGoodPool? = {
        runCatching { com.example.RayApplication.instance.lastKnownGood }.getOrNull()
    },
    /** The profiles a refresh must not take away: the one the VPN uses and the selected one. */
    private val inUseIds: () -> Set<String> = {
        setOfNotNull(
            com.example.vpn.VpnController.connectionState.value.activeProfile?.id,
            runCatching { com.example.RayApplication.instance.settingsRepository.getSettings().selectedProfileId }.getOrNull()
        )
    },
    /** The key the free list's signature is checked against (tests pass their own). */
    private val freeListKey: String = com.example.vpn.hub.HubManifest.PUBLIC_KEY_DER_BASE64,
    /** Free configs kept only because they were in use when the list dropped them, by id. */
    private val retainedStore: com.example.vpn.hub.RetainedFreeConfigs? = runCatching {
        com.example.RayApplication.instance.retainedFreeConfigs
    }.getOrNull(),
    /** Receives the Iran intelligence rules published with the free list, after their signature check. */
    private val intelSink: ((String) -> Unit)? = runCatching {
        com.example.RayApplication.instance.iranIntel.let { store -> { json: String -> store.replace(json) } }
    }.getOrNull(),
    /** The official subscriptions' signing key (empty: they are accepted unsigned, as before). */
    private val officialKey: String = OfficialSigning.PUBLIC_KEY,
    /** The highest signed sequence accepted per official subscription (anti-rollback). */
    private val officialSequences: OfficialSequences = runCatching {
        OfficialSequences.Prefs(com.example.RayApplication.instance.getSharedPreferences("official_sequences", android.content.Context.MODE_PRIVATE))
    }.getOrElse { OfficialSequences.InMemory() },
    /** Independent copies of the official subscriptions (base addresses). */
    private val officialMirrorBases: String = com.example.BuildConfig.OFFICIAL_MIRRORS,
    /** Usage, expiry, failures in a row and the next automatic retry of each subscription ([SubscriptionHealth]). */
    val health: SubscriptionHealthStore = runCatching {
        SubscriptionHealthStore.Prefs(com.example.RayApplication.instance.getSharedPreferences("subscription_health", android.content.Context.MODE_PRIVATE))
    }.getOrElse { SubscriptionHealthStore.InMemory() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** The User-Agent each subscription is fetched with (panels pick the list format by it). */
    val userAgents: SubscriptionUserAgentStore = runCatching {
        SubscriptionUserAgentStore.Prefs(com.example.RayApplication.instance.getSharedPreferences("subscription_user_agent", android.content.Context.MODE_PRIVATE))
    }.getOrElse { SubscriptionUserAgentStore.InMemory() },
    /**
     * The device headers a provider's panel gets with its subscription ([SubscriptionLink.deviceHeaders]): `x-hwid`,
     * a per-host id made from a random per-install id, plus the OS, its version and the phone model. The app's own
     * signed lists get none.
     */
    private val deviceHeaders: (String) -> Map<String, String> = { url ->
        runCatching { SubscriptionDeviceId.headers(com.example.RayApplication.instance, url) }.getOrDefault(emptyMap())
    },
    /**
     * This install's personal, device-signed VIP list ([VipAccounts]). Tried first for the VIP subscription;
     * when it is missing or fails, the shared `/vip.signed` and its mirrors are used as before.
     */
    private val vipPersonal: () -> VipPersonalSource? = {
        runCatching { VipAccounts.get(com.example.RayApplication.instance) }.getOrNull()
    },
    /** The VIP address that answered last ([VipMirrors]): the shared VIP list is tried there first. */
    private val vipMirrorMemory: VipMirrorMemory = VipMirrorMemory.shared(),
    /** The base addresses of the VIP list, in order ([VipMirrors.BASES]; tests pass their own). */
    private val vipBases: List<String> = VipMirrors.BASES,
    /** How long one VIP address gets before the next one starts ([VipMirrors.ATTEMPT_TIMEOUT_MS]). */
    private val vipStaggerMs: Long = VipMirrors.ATTEMPT_TIMEOUT_MS,
    /** Active VIP plan: free configs are cut (hidden, not fetched) until the plan expires. */
    private val vipActive: () -> Boolean = {
        runCatching {
            VipAccounts.get(com.example.RayApplication.instance).state.value.record?.isVipActive(clock()) == true
        }.getOrDefault(false)
    },
    /**
     * Build 229: the signed config channel ([ConfigChannel]: DNS TXT / Google Drive, Ed25519-signed), read when every due
     * HTTPS subscription failed in one refresh. Null (tests, or no app) keeps none.
     */
    private val channelFallback: (suspend () -> Unit)? = {
        val channel = runCatching { com.example.RayApplication.instance.configChannel }.getOrNull()
        channel?.refreshAsFallback()
    }
) {
    /** The panel headers (title, usage, update interval, support) of the last answer from each address (the default HTTP download only). */
    private val answerHeaders = java.util.concurrent.ConcurrentHashMap<String, SubscriptionLink.Meta>()

    private val _healthVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Changes whenever a subscription's [SubscriptionHealth.State] changes, so screens re-read [health]. */
    val healthVersion: kotlinx.coroutines.flow.StateFlow<Int> = _healthVersion

    private fun recordSuccess(subscription: SubscriptionInfo, url: String, found: Int, added: Int): SubscriptionLink.Meta {
        val meta = answerHeaders.remove(url) ?: SubscriptionLink.Meta()
        health.put(subscription.id, SubscriptionHealth.afterSuccess(health.get(subscription.id),
            meta.usage?.let { SubscriptionHealth.Usage(it.upload, it.download, it.total, it.expire) }, meta.updateIntervalHours,
            found, added, clock(), title = meta.title, supportUrl = meta.supportUrl))
        _healthVersion.value++
        return meta
    }

    /**
     * Names a subscription after the panel's `profile-title` while it still carries a name nobody chose (empty, the
     * generic default or its host), so a pasted link shows the provider's name. A name the user typed is kept.
     */
    private suspend fun adoptTitle(subscription: SubscriptionInfo, title: String?) {
        if (title == null || !autoNamed(subscription.name, subscription.url)) return
        val current = subscriptionRepository.getSubscriptionById(subscription.id) ?: return
        if (!autoNamed(current.name, current.url) || current.name == title) return
        subscriptionRepository.insertOrUpdate(current.copy(name = title))
        XrayLogManager.i("SUBSCRIPTION", "Named the subscription from ${runCatching { URI(current.url).host }.getOrNull() ?: "its address"} after the panel's title.")
    }

    private fun recordFailure(subscription: SubscriptionInfo, code: Int?, error: String) {
        val next = SubscriptionHealth.afterFailure(health.get(subscription.id), code, error, clock())
        health.put(subscription.id, next)
        _healthVersion.value++
        val wait = (next.nextRetryAt - next.lastAttemptAt) / 60_000L
        XrayLogManager.w("SUBSCRIPTION", "'${subscription.name}': ${next.failures} failed update(s) in a row" +
            (if (next.broken) " (broken link: HTTP ${next.lastCode})" else "") +
            if (wait <= 0) "; tried again after the next connect." else "; next automatic try in $wait min.")
    }

    companion object {
        private const val MAX_SAFE_REDIRECTS = 5

        /** The User-Agent of the app's own lists (free configs, official subscriptions). */
        const val APP_USER_AGENT = "Maximus-VPN/1.0 (Android; Linux)"

        /** The VIP sync note when the phone has no personal account at the moment; the VIP servers stay. */
        const val VIP_ACCOUNT_NOT_READY = "VIP account is not ready on this phone yet; the VIP servers already here stay in use"

        /** The VIP sync note when the verified personal list is the free one because the plan has ended. */
        const val VIP_PLAN_ENDED = "Your VIP plan has ended, so the server sent the free configs. Renew VIP to get the VIP servers back."

        /** The name of a subscription nobody named (before its panel's title is known). */
        const val DEFAULT_NAME = "Subscription"

        /** A name the app gave, not the user: replaced by the panel's `profile-title`. */
        internal fun autoNamed(name: String, url: String): Boolean {
            val n = name.trim()
            return n.isEmpty() || n == DEFAULT_NAME || n == "Imported Subscription" ||
                n.equals(runCatching { URI(url).host }.getOrNull() ?: "", ignoreCase = true)
        }

        /** The sync result while the user has the free list turned off. */
        const val FREE_OFF = "Free configs are off in Settings"

        /** The sync result while an active VIP plan cuts the free list. */
        const val FREE_HIDDEN_VIP = "Free configs are hidden while VIP is active"

        internal fun validateRedirectTarget(base: HttpUrl, location: String): HttpUrl {
            val target = base.resolve(location)
                ?: throw SecurityException("SSRF blocked: Invalid subscription redirect target")
            if (!isValidSubscriptionUrl(target.toString())) {
                throw SecurityException("SSRF blocked: Subscription redirect target is restricted")
            }
            return target
        }

        fun isValidSubscriptionUrl(url: String): Boolean {
            val trimmed = url.trim()
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase() ?: return false
                // Strict HTTPS only
                if (scheme != "https") return false
                val host = uri.host ?: return false
                if (isBlockedHost(host)) return false
                // Literal addresses are checked here; names are checked on every lookup by the client's
                // DNS (see resilientDns), not resolved here: a censor's poisoned answer must not make
                // a valid subscription look invalid.
                val literal = RoutingEngine.parseIpv4(host) != null || host.contains(':')
                if (literal && isRestrictedIp(java.net.InetAddress.getByName(host.trim('[', ']')))) return false
                true
            } catch (_: Exception) {
                false
            }
        }

        fun isRestrictedIp(inetAddress: java.net.InetAddress): Boolean {
            if (inetAddress.isLoopbackAddress) return true
            if (inetAddress.isAnyLocalAddress) return true
            if (inetAddress.isLinkLocalAddress) return true
            if (inetAddress.isSiteLocalAddress) return true
            if (inetAddress.isMulticastAddress) return true

            val raw = inetAddress.address
            if (raw.size == 4) {
                val b0 = raw[0].toInt() and 0xFF
                val b1 = raw[1].toInt() and 0xFF
                // 100.64.0.0/10 Carrier Grade NAT
                if (b0 == 100 && (b1 in 64..127)) return true
                // 169.254.0.0/16 Link-local / Cloud metadata (169.254.169.254)
                if (b0 == 169 && b1 == 254) return true
                // 198.18.0.0/15
                if (b0 == 198 && (b1 in 18..19)) return true
                // 0.0.0.0/8
                if (b0 == 0) return true
                // 192.0.0.0/24 IETF protocol assignments
                if (b0 == 192 && b1 == 0 && (raw[2].toInt() and 0xFF) == 0) return true
                // 240.0.0.0/4 reserved, including 255.255.255.255
                if (b0 >= 240) return true
            } else if (raw.size == 16) {
                val b0 = raw[0].toInt() and 0xFF
                // Unique Local Address fc00::/7 (fc00... or fd00...)
                if ((b0 and 0xFE) == 0xFC) return true
                // Link-local fe80::/10
                if (b0 == 0xFE && ((raw[1].toInt() and 0xC0) == 0x80)) return true
                // IPv4-mapped IPv6 ::ffff:a.b.c.d
                if (raw.sliceArray(0..9).all { it == 0.toByte() } && raw[10] == 0xFF.toByte() && raw[11] == 0xFF.toByte()) {
                    val v4 = raw.sliceArray(12..15)
                    val v4Addr = java.net.InetAddress.getByAddress(v4)
                    return isRestrictedIp(v4Addr)
                }
                // NAT64 64:ff9b::/96 carries an IPv4 address in its last four bytes
                val nat64 = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
                if (raw.sliceArray(0..11).contentEquals(nat64)) {
                    return isRestrictedIp(java.net.InetAddress.getByAddress(raw.sliceArray(12..15)))
                }
                // 6to4 2002::/16 carries an IPv4 address in bytes 2-5
                if (b0 == 0x20 && raw[1] == 0x02.toByte()) {
                    return isRestrictedIp(java.net.InetAddress.getByAddress(raw.sliceArray(2..5)))
                }
            }
            return false
        }

        /**
         * A placeholder from the tunnel's FakeDNS pool (XrayConfigBuilder.applyFakeDns: 198.18.0.0/15,
         * fc00::/18). While the VPN runs the phone's DNS answers with these; they are not the server's
         * address, so the lookup falls through to DNS-over-HTTPS instead of failing as "restricted".
         */
        internal fun isFakeDnsAddress(address: java.net.InetAddress): Boolean {
            val raw = address.address
            return when (raw.size) {
                4 -> (raw[0].toInt() and 0xFF) == 198 && (raw[1].toInt() and 0xFF) in 18..19
                16 -> (raw[0].toInt() and 0xFF) == 0xFC && (raw[1].toInt() and 0xC0) == 0
                else -> false
            }
        }

        fun isBlockedHost(host: String): Boolean {
            val lower = host.trim().lowercase()
            if (lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "0.0.0.0" || lower == "::") return true
            if (lower == "169.254.169.254" || lower.startsWith("169.254.")) return true // AWS/Cloud metadata & link-local
            if (lower == "100.100.100.200") return true // Alibaba cloud metadata
            if (lower == "metadata.google.internal") return true // GCP metadata

            val parsedIp = RoutingEngine.parseIpv4(lower)
            if (parsedIp != null && (RoutingEngine.isLanAddress(parsedIp) || RoutingEngine.isLoopbackOrBroadcast(parsedIp))) {
                return true
            }
            return false
        }
    }

    /**
     * The network's DNS first; when it fails, is silent or answers with a block-page address, the
     * DoH resolvers (EndpointResolver). Every answer is checked against restricted ranges.
     */
    private val resilientDns = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            if (isBlockedHost(hostname)) {
                throw SecurityException("SSRF blocked: Hostname '$hostname' is in restricted host list.")
            }
            // Inside the tunnel the phone's DNS answers with FakeDNS placeholders; dropping them is not a
            // sign that the network's DNS is blocked, so the log says which of the two happened.
            val onlyPlaceholders = java.util.concurrent.atomic.AtomicBoolean(false)
            // MAXIMUS Autopilot (P0 item 1): the VIP subscription goes down the same DNS ladder as the servers. First rung, the
            // cache: an answer this network gave for the name in the last minutes (no DNS wait at all).
            val network = runCatching { com.example.vpn.netaware.NetworkAware.key(com.example.RayApplication.instance) }.getOrNull()
            network?.let { com.example.vpn.autopilot.HostPrefetch.shared.fresh(it, hostname) }?.let { hit ->
                val cached = runCatching { java.net.InetAddress.getByName(hit.address) }.getOrNull()
                if (cached != null && !isRestrictedIp(cached) && !isFakeDnsAddress(cached)) return listOf(cached)
            }
            val result = try {
                com.example.vpn.EndpointResolver.resolve(
                    hostname,
                    system = { name ->
                        val all = okhttp3.Dns.SYSTEM.lookup(name)
                        all.filterNot(::isFakeDnsAddress).also { real -> onlyPlaceholders.set(all.isNotEmpty() && real.isEmpty()) }
                    },
                    open = { it.openConnection() as java.net.HttpURLConnection }
                )
            } catch (e: Exception) {
                if (e is SecurityException) throw e
                // System DNS and DoH failed: the address this name had when a fetch on this network last verified.
                // (Mirror domains and a DNS-tunnel fetch are the next rungs; see the Autopilot notes: not in this build.)
                val verified = network?.let { com.example.vpn.netaware.NetworkAware.addresses()?.lookup(it, hostname) }
                    ?.let { runCatching { java.net.InetAddress.getByName(it) }.getOrNull() }
                    ?.takeIf { !isRestrictedIp(it) && !isFakeDnsAddress(it) } ?: throw e
                XrayLogManager.i("SUBSCRIPTION", "System DNS and DoH failed for the subscription host; the address verified on this " +
                    "network is used (TLS still checks the name).")
                return listOf(verified)
            }
            val address = java.net.InetAddress.getByName(result.address)
            if (isRestrictedIp(address)) {
                throw SecurityException("DNS for '$hostname' answered a restricted address ($address); blocked or rebinding")
            }
            if (result.viaDoh) XrayLogManager.i("SUBSCRIPTION",
                if (onlyPlaceholders.get()) "Resolved $hostname through DoH (the tunnel's DNS gives placeholders only)."
                else "Resolved $hostname through DoH (network DNS blocked).")
            if (network != null) {
                com.example.vpn.autopilot.HostPrefetch.shared.put(network, hostname, result.address,
                    if (result.viaDoh) com.example.vpn.netaware.ResolveLadder.Step.DOH else com.example.vpn.netaware.ResolveLadder.Step.SYSTEM)
                // A subscription answer that resolved is kept as this network's verified address for the name (its TLS
                // fetch is what checks it); the next fetch can use it when both DNS rungs fail.
                runCatching { com.example.vpn.netaware.NetworkAware.addresses()?.recordVerified(network, hostname, result.address) }
            }
            return listOf(address)
        }
    }

    /** Reuse the existing DNS validation/fallback for user-requested managed panel HTTPS calls. */
    internal fun managedPanelDns(): okhttp3.Dns = resilientDns

    private val safeRedirectInterceptor = Interceptor { chain ->
        var request = chain.request()
        var response = chain.proceed(request)
        var redirects = 0
        while (response.isRedirect) {
            if (redirects++ >= MAX_SAFE_REDIRECTS) {
                response.close()
                throw java.io.IOException("Subscription redirected too many times")
            }
            val location = response.header("Location") ?: return@Interceptor response
            val target = try {
                validateRedirectTarget(response.request.url, location)
            } catch (e: Exception) {
                response.close()
                throw e
            }
            request = response.request.newBuilder().url(target).build()
            response.close()
            response = chain.proceed(request)
        }
        response
    }

    // Refreshes often run through a freshly connected, slow tunnel (a CDN-fronted saved server on a filtered mobile
    // link): a list of a few hundred KB needs more than 25 s there. A dead address still fails within 15 s.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .dns(resilientDns)
        // A system HTTP proxy would resolve the host itself and skip the address checks above.
        .proxy(java.net.Proxy.NO_PROXY)
        // Validate redirect destinations before opening their sockets.
        .addInterceptor(safeRedirectInterceptor)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    data class SyncResult(
        val subscriptionId: String,
        val totalFound: Int,
        val addedCount: Int,
        val duplicateCount: Int,
        val isSuccess: Boolean,
        val errorMessage: String? = null,
        /** The address that answered, when it was a mirror rather than the subscription's own. */
        val viaMirror: String? = null,
        /** True when every source failed and the servers came from the offline copy. */
        val fromOfflineCopy: Boolean = false,
        /** Free list only: configs before the refresh, removed, retained (protected or in use) and kept. */
        val poolBefore: Int = 0,
        val removedCount: Int = 0,
        val retainedCount: Int = 0,
        val keptCount: Int = 0,
        val finishedAt: Long = System.currentTimeMillis()
    )

    /**
     * Downloads one address through the SSRF-safe client, resolving through DoH when DNS is blocked. [userAgent] is the
     * subscription's own or the v2rayN-compatible default, so panels answer with a share-link list.
     */
    private fun httpDownload(url: String, userAgent: String, extraHeaders: Map<String, String> = emptyMap()): String {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
        for ((name, value) in extraHeaders) builder.header(name, value)
        val request = builder.build()
        val response = try { client.newCall(request).execute() } catch (e: javax.net.ssl.SSLException) {
            throw java.io.IOException(SubscriptionInput.failure(e))
        }
        response.use { res ->
            if (res.isSuccessful) answerHeaders[url] = SubscriptionLink.meta { res.header(it) }
            if (!res.isSuccessful) throw java.io.IOException(
                if (res.code == 503) "HTTP 503: subscription service unavailable (the VPN connection is not affected)"
                else "HTTP ${res.code}")
            val body = res.body ?: throw java.io.IOException("empty response")
            // Protect mobile users with strict 5MB response limit
            val maxBytes = 5 * 1024 * 1024
            val inputStream = body.byteStream()
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = inputStream.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) throw java.io.IOException("Subscription payload exceeded safety limit (5MB).")
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun parse(payload: String, subscription: SubscriptionInfo) = UniversalImportEngine.importText(
        rawText = payload,
        sourceFileName = subscription.name,
        sourceSubscriptionUrl = subscription.url
    ).let { result ->
        // Public configs are hostile input: from the free list only what is safe and runnable here is kept.
        if (FreeConfigList.isList(subscription.url)) result.copy(validProfiles = FreeConfigList.prepare(result.validProfiles))
        else result
    }.let { result ->
        val preset = runCatching { SubscriptionPresetStore(com.example.RayApplication.instance).get(subscription.id) }
            .getOrDefault(SubscriptionPreset())
        result.copy(validProfiles = result.validProfiles.map { preset.apply(it) })
    }

    fun preset(subscription: SubscriptionInfo): SubscriptionPreset =
        SubscriptionPresetStore(com.example.RayApplication.instance).get(subscription.id)

    suspend fun savePreset(subscription: SubscriptionInfo, preset: SubscriptionPreset): Int = withContext(Dispatchers.IO) {
        val all = serverRepository.getAllProfilesOnce()
        val selected = all.filter { it.subscriptionUrl == subscription.url || it.sourceSubscription == subscription.url }
        val others = (all.map { it.id }.toSet() - selected.map { it.id }.toSet())
        val occupied = all.filter { it.id in others }.map { it.effectiveFingerprint }.toMutableSet()
        val replacements = selected.map { original ->
            val changed = preset.apply(original)
            // Preserve an unrelated node rather than replacing it on a unique fingerprint collision.
            val collides = selected.any { it.id != original.id && it.effectiveFingerprint == changed.effectiveFingerprint }
            if (!collides && occupied.add(changed.effectiveFingerprint)) changed else original
        }
        serverRepository.replaceAtomically(selected.map { it.id }, replacements)
        SubscriptionPresetStore(com.example.RayApplication.instance).save(subscription.id, preset)
        replacements.size
    }

    /**
     * Synchronizes a subscription from its address, its mirrors or the CDN copies of a GitHub file,
     * whichever answers first with configurations. When all of them fail, the servers of the last good
     * copy are kept (and restored if they were deleted).
     */
    suspend fun syncSubscription(subscription: SubscriptionInfo, forceVipReplace: Boolean = false): SyncResult = withContext(Dispatchers.IO) {
        val sanitizedUrl = com.example.panels.servers.ServerLogSanitizer.redact(subscription.url)
        XrayLogManager.i("SUBSCRIPTION", "Syncing subscription '${subscription.name}' from $sanitizedUrl...")

        if (!isValidSubscriptionUrl(subscription.url)) {
            val errMsg = "Invalid or restricted subscription URL scheme/host."
            XrayLogManager.e("SUBSCRIPTION", "Sync failed for '${subscription.name}': $errMsg")
            subscriptionRepository.updateSyncStatus(subscription.id, subscription.nodeCount, errMsg)
            return@withContext SyncResult(subscription.id, 0, 0, 0, false, errMsg)
        }

        if (FreeConfigList.isList(subscription.url) && vipActive()) {
            // Active VIP: only the VIP configs show; slow free configs would confuse beginners.
            deleteAllFree()
            XrayLogManager.i("SUBSCRIPTION", "VIP is active; free configs are cut and '${subscription.name}' was not downloaded.")
            return@withContext SyncResult(subscription.id, 0, 0, 0, false, FREE_HIDDEN_VIP)
        }
        if (FreeConfigList.isList(subscription.url) && !freeListEnabled()) {
            XrayLogManager.i("SUBSCRIPTION", "Free configs are off in Settings; '${subscription.name}' was not downloaded.")
            return@withContext SyncResult(subscription.id, 0, 0, 0, false, FREE_OFF)
        }

        val isFree = FreeConfigList.isList(subscription.url)
        if (isFree) _freeProgress.value = FreeRefreshProgress(FreeRefreshProgress.Stage.DOWNLOADING)
        // A signed official subscription can come from any independent copy: the envelope verifies on its own.
        val signedOfficial = OfficialSigning.isOfficial(subscription.url) && OfficialSigning.enforced(officialKey)
        val officialId = OfficialSigning.idFor(subscription.url)
        val extraMirrors = if (signedOfficial) OfficialSubscriptions.mirrorsFor(subscription.url, officialMirrorBases) else emptyList()
        if (signedOfficial && subscription.url == VipSubscription.URL) {
            personalVip(subscription, forceVipReplace)?.let { return@withContext it }
            // This build has personal VIP accounts, but no account is on the phone right now (being set up, or
            // dropped after its link was revoked). The shared list may fill an EMPTY VIP list, but it never
            // replaces VIP servers already here.
            if (vipPersonal() != null && serverRepository.getProfilesBySubscription(subscription.url).first().isNotEmpty()) {
                val message = VIP_ACCOUNT_NOT_READY
                XrayLogManager.w("VIP", "No VIP account on this phone right now; the VIP servers already here are kept.")
                subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), message)
                return@withContext SyncResult(subscription.id, 0, 0, 0, false, message)
            }
        }
        // The VIP list: get.drfxai.top, go.drfxai.top, then workers.dev (the subscription's own address), the address
        // that answered last first. A copy that does not verify is refused and the next address is tried.
        val isVip = subscription.url == VipSubscription.URL
        val vipUrls = if (isVip) VipMirrors.listUrls(vipMirrorMemory.lastGood(), vipBases).ifEmpty { listOf(subscription.url) } else emptyList()
        val candidates = (if (isVip) SubscriptionSources.candidates(vipUrls.first(), (vipUrls.drop(1) + subscription.mirrors + extraMirrors).distinct())
            else SubscriptionSources.candidates(subscription.url, (subscription.mirrors + extraMirrors).distinct()))
            .filter { isValidSubscriptionUrl(it) }
        val verifiedSequence = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val fetcher = SubscriptionFetcher(
            // The app's own signed lists keep the app's User-Agent; a provider's panel gets the subscription's (v2rayN by default).
            download = (download ?: { url: String ->
                if (isFree || signedOfficial) httpDownload(url, APP_USER_AGENT)
                else httpDownload(url, SubscriptionLink.userAgent(userAgents.get(subscription.id)), deviceHeaders(url))
            }).let { get ->
                when {
                    // The free list is taken from any address only with a valid signature beside it.
                    FreeConfigList.isList(subscription.url) -> { url: String -> FreeConfigList.download(url, get, freeListKey) }
                    signedOfficial -> { url: String ->
                        OfficialSigning.download(url, get, officialId, officialSequences.last(officialId), officialKey)
                            .also { verifiedSequence[url] = it.sequence }.payload
                    }
                    else -> get
                }
            },
            count = { parse(it, subscription).validProfiles.size },
            staggerMs = if (isVip) vipStaggerMs else staggerMs,
            // A signed list costs three requests per source (manifest, signature, list), each with its own
            // lookup; over a slow tunnel 30 s is not enough for even one source to finish.
            deadlineMs = if (isFree || signedOfficial) SubscriptionFetcher.SIGNED_DEADLINE_MS else SubscriptionFetcher.DEADLINE_MS
        )
        try {
            when (val outcome = fetcher.fetch(candidates)) {
                is SubscriptionFetcher.Outcome.Fetched -> {
                    if (isVip) VipMirrors.baseOf(outcome.url, vipBases)?.let { vipMirrorMemory.remember(it) }
                    val importResult = parse(outcome.payload, subscription)
                    val meta = recordSuccess(subscription, outcome.url, importResult.configurationsFound, 0)
                    if (isFree) {
                        // Downloaded and its signature checked (the download refuses unsigned lists).
                        _freeProgress.value = FreeRefreshProgress(FreeRefreshProgress.Stage.SWAPPING,
                            candidates = importResult.configurationsFound, valid = importResult.validProfiles.size)
                        return@withContext swapFreeList(subscription, importResult, outcome)
                    }
                    if (signedOfficial) {
                        return@withContext replaceOfficial(subscription, importResult, outcome, officialId, verifiedSequence[outcome.url])
                    }
                    val (inserted, duplicates) = serverRepository.insertAllWithDeduplication(importResult.validProfiles)
                    snapshots?.runCatching { save(subscription.id, outcome.url, outcome.payload) }
                    val viaMirror = outcome.url.takeIf { it != subscription.url }
                    outcome.failures.forEach { (url, why) ->
                        XrayLogManager.w("SUBSCRIPTION", "Source ${com.example.panels.servers.ServerLogSanitizer.redact(url)} failed: ${com.example.panels.servers.ServerLogSanitizer.redact(why)}")
                    }
                    subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), error = null)
                    XrayLogManager.i(
                        "SUBSCRIPTION",
                        "Subscription '${subscription.name}' sync complete${viaMirror?.let { " via ${com.example.panels.servers.ServerLogSanitizer.redact(it)}" }.orEmpty()}: " +
                            "${importResult.configurationsFound} found, ${inserted.size} added, ${duplicates.size} duplicates."
                    )
                    health.put(subscription.id, health.get(subscription.id).copy(lastAdded = inserted.size))
                    adoptTitle(subscription, meta.title)
                    SyncResult(subscription.id, importResult.configurationsFound, inserted.size, duplicates.size, true, viaMirror = viaMirror)
                }
                is SubscriptionFetcher.Outcome.AllFailed -> {
                    val reason = SubscriptionFetcher.mainReason(outcome.failures) ?: "no source to try"
                    val tried = outcome.failures.count { it.first.startsWith("http") }
                    recordFailure(subscription, SubscriptionHealth.codeOf(outcome.failures), reason)
                    val snapshot = snapshots?.load(subscription.id)
                    if (isFree) return@withContext keepFreeListAfterFailure(subscription, snapshot, outcome, reason, tried)
                    if (snapshot == null) {
                        val errMsg = if (tried > 1) "All $tried sources failed. Main cause: $reason" else reason
                        XrayLogManager.e("SUBSCRIPTION", "Sync failed for '${subscription.name}': ${com.example.panels.servers.ServerLogSanitizer.redact(errMsg)}")
                        subscriptionRepository.updateSyncStatus(subscription.id, subscription.nodeCount, errMsg)
                        return@withContext SyncResult(subscription.id, 0, 0, 0, false, errMsg)
                    }
                    val importResult = parse(snapshot.payload, subscription)
                    val (inserted, duplicates) = serverRepository.insertAllWithDeduplication(importResult.validProfiles)
                    val day = java.text.SimpleDateFormat("d MMM", java.util.Locale.US).format(java.util.Date(snapshot.savedAt))
                    val errMsg = "Offline copy from $day in use. Every source failed ($reason)."
                    XrayLogManager.w("SUBSCRIPTION", "'${subscription.name}': ${com.example.panels.servers.ServerLogSanitizer.redact(errMsg)} ${inserted.size} servers restored.")
                    subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), errMsg)
                    SyncResult(subscription.id, importResult.configurationsFound, inserted.size, duplicates.size, false, errMsg, fromOfflineCopy = true)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val errMsg = SubscriptionInput.failure(e)
            XrayLogManager.e("SUBSCRIPTION", "Error syncing '${subscription.name}': $errMsg")
            recordFailure(subscription, SubscriptionHealth.httpCode(errMsg), errMsg)
            subscriptionRepository.updateSyncStatus(subscription.id, subscription.nodeCount, errMsg)
            SyncResult(subscription.id, 0, 0, 0, false, errMsg)
        } finally {
            if (isFree) _freeProgress.value = null
        }
    }

    /**
     * The VIP list from this account's personal signed link: the manifest must verify with the official key and
     * name this account ([OfficialSigning.personalId]). Null (use the shared list) when the install has no account
     * yet or a network/server error happens; a failed result (no fallback) when the server refuses the account
     * itself ([VipEntitlementRefused]: plan over, blocked).
     */
    private suspend fun personalVip(subscription: SubscriptionInfo, forceReplace: Boolean = false): SyncResult? {
        val source = vipPersonal() ?: return null
        val fetched = try {
            source.fetch() ?: return null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: VipEntitlementRefused) {
            // The account's plan is over (or it is blocked): no fallback to the shared list, which would hand
            // an expired account the VIP servers anyway.
            XrayLogManager.w("VIP", "Personal VIP list refused (${e.error}); the shared list is not used for this account.")
            val message = e.serverMessage.ifBlank { "VIP plan expired" }
            subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), message)
            return SyncResult(subscription.id, 0, 0, 0, false, message)
        } catch (e: Exception) {
            XrayLogManager.w("VIP", "Personal VIP link failed (${com.example.panels.servers.ServerLogSanitizer.redact(e.message.orEmpty())}); shared list is not used for VIP.")
            val message = "VIP refresh failed: ${e.message.orEmpty().ifBlank { e.javaClass.simpleName }}; free and no-config modes remain available"
            subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), message)
            return SyncResult(subscription.id, 0, 0, 0, false, message)
        }
        val id = OfficialSigning.personalId(fetched.first)
        val verified = try {
            OfficialSigning.verify(fetched.second, id, officialSequences.last(id), officialKey, clock())
        } catch (e: OfficialSigning.Refused) {
            XrayLogManager.w("VIP", "Personal VIP list refused: ${e.message}; shared list is not used for VIP.")
            val message = "VIP list could not be verified: ${e.message.orEmpty()}; free and no-config modes remain available"
            subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), message)
            return SyncResult(subscription.id, 0, 0, 0, false, message)
        }
        verified.account?.let { runCatching { source.verified(it) } }
        val importResult = parse(verified.payload, subscription)
        // Signature and manifest checks above are strict. Past them, one config this app cannot read never
        // throws away the rest: the readable ones are applied and the skipped ones are counted in a note.
        val skippedReasons = importResult.invalidReasons
        if (importResult.validProfiles.isEmpty()) {
            val message = if (skippedReasons.isNotEmpty()) VipListNote.noneReadable(skippedReasons.size, skippedReasons)
                else "VIP list was empty; free and no-config modes remain available"
            XrayLogManager.w("VIP", message)
            subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), message)
            return SyncResult(subscription.id, importResult.configurationsFound, 0, 0, false, message)
        }
        val skippedNote = if (skippedReasons.isNotEmpty()) VipListNote.skipped(skippedReasons.size, skippedReasons) else null
        skippedNote?.let { XrayLogManager.w("VIP", it) }
        recordSuccess(subscription, subscription.url, importResult.configurationsFound, 0)
        // The personal address holds the token, so the subscription's own address stands for it in logs and snapshots.
        val outcome = SubscriptionFetcher.Outcome.Fetched(subscription.url, verified.payload, importResult.validProfiles.size, emptyList())
        val downgrade = verified.account?.let { it.expired || it.tier == "free" } == true
        val result = replaceOfficial(subscription, importResult, outcome, id, verified.sequence, forceReplace = downgrade || forceReplace)
        if (result.isSuccess && downgrade) {
            // Verified, but this account's VIP time is over: the server sent the free configs. Say so instead
            // of silently showing free servers under VIP.
            subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), VIP_PLAN_ENDED)
        }
        if (result.isSuccess) {
            val account = verified.account
            if (account != null && account.tier == "vip" && !account.expired) {
                // Active VIP: cut every free config (favourites too); they return automatically on expiry.
                val cut = deleteAllFree()
                if (cut > 0) XrayLogManager.i("VIP", "VIP active: $cut free configs cut from the list.")
            } else if (downgrade && freeListEnabled()) {
                // Expired VIP: free configs come back automatically.
                subscriptionRepository.getSubscriptionByUrl(FreeConfigList.URL)?.let { syncSubscription(it) }
            }
        }
        if (!result.isSuccess) return result
        val note = listOfNotNull(if (downgrade) VIP_PLAN_ENDED else null, skippedNote).joinToString(" ").ifBlank { null }
        return if (note != null) result.copy(errorMessage = note) else result
    }

    /**
     * A verified official list replaces that subscription's servers in one transaction: servers the admin
     * removed go, new ones are added, the rest keep their test results. The server in use, the selected
     * one and favourites are never removed. The sequence is recorded only after the swap succeeded.
     */
    private suspend fun replaceOfficial(
        subscription: SubscriptionInfo,
        importResult: com.example.data.model.UniversalImportResult,
        outcome: SubscriptionFetcher.Outcome.Fetched,
        officialId: String,
        sequence: Long?,
        forceReplace: Boolean = false
    ): SyncResult {
        val saved = serverRepository.getProfilesBySubscription(subscription.url).first()
        val plan = OfficialSwap.plan(saved, importResult.validProfiles, inUseIds(), forceReplace)
        // Updates ride the same transaction (insert replaces by id): kept servers get the fresh
        // name/fields, so a server-side rename is visible after refresh.
        serverRepository.replaceAtomically(plan.delete.map { it.id }, plan.insert + plan.update)
        sequence?.let { officialSequences.record(officialId, it) }
        snapshots?.runCatching { save(subscription.id, outcome.url, outcome.payload) }
        val viaMirror = outcome.url.takeIf { it != subscription.url }
        outcome.failures.forEach { (url, why) ->
            XrayLogManager.w("SUBSCRIPTION", "Source ${com.example.panels.servers.ServerLogSanitizer.redact(url)} failed: ${com.example.panels.servers.ServerLogSanitizer.redact(why)}")
        }
        subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), error = null)
        XrayLogManager.i("SUBSCRIPTION", "Signed subscription '${subscription.name}' verified${viaMirror?.let { " via ${com.example.panels.servers.ServerLogSanitizer.redact(it)}" }.orEmpty()}: " +
            "${plan.insert.size} added, ${plan.delete.size} removed, ${plan.kept} kept, ${plan.retained} kept because in use or favourite.")
        return SyncResult(subscription.id, importResult.configurationsFound, plan.insert.size, 0, true, viaMirror = viaMirror)
    }

    private val _freeProgress = kotlinx.coroutines.flow.MutableStateFlow<FreeRefreshProgress?>(null)
    /** Where a running free list refresh is; null when none runs. */
    val freeProgress: kotlinx.coroutines.flow.StateFlow<FreeRefreshProgress?> = _freeProgress

    /**
     * Every source of the free list failed. Configs already on the phone stay exactly as they are (nothing
     * is re-added from the offline copy, so deleted ones do not come back and the list never passes 30).
     * Only when the phone has no free configs at all is the offline copy restored, through the same capped,
     * atomic swap as a normal refresh.
     */
    private suspend fun keepFreeListAfterFailure(
        subscription: SubscriptionInfo,
        snapshot: SubscriptionSnapshots.Snapshot?,
        outcome: SubscriptionFetcher.Outcome.AllFailed,
        reason: String,
        tried: Int
    ): SyncResult {
        val why = if (tried > 1) "All $tried sources failed. Main cause: $reason" else reason
        val saved = serverRepository.getAllProfilesOnce().count {
            it.sourceSubscription == subscription.url || it.subscriptionUrl == subscription.url
        }
        if (saved > 0 || snapshot == null) {
            // The screen shows "Refresh failed — existing verified configurations retained." with this reason.
            XrayLogManager.w("SUBSCRIPTION", "'${subscription.name}' refresh failed; existing verified configurations retained " +
                "($saved unchanged): ${com.example.panels.servers.ServerLogSanitizer.redact(why)}")
            subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), why)
            return SyncResult(subscription.id, 0, 0, 0, false, why, poolBefore = saved, keptCount = saved)
        }
        val restored = swapFreeList(subscription, parse(snapshot.payload, subscription),
            SubscriptionFetcher.Outcome.Fetched(snapshot.sourceUrl, snapshot.payload, 0, outcome.failures))
        val day = java.text.SimpleDateFormat("d MMM", java.util.Locale.US).format(java.util.Date(snapshot.savedAt))
        val errMsg = "Offline copy from $day in use. Every source failed ($reason)."
        subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), errMsg)
        return restored.copy(isSuccess = false, errorMessage = errMsg, fromOfflineCopy = true, viaMirror = null)
    }

    /**
     * Replaces the free list with the verified new one in one database transaction (see
     * [com.example.vpn.hub.FreeListSwap]): configs the new list dropped are removed, except the
     * last-known-good pool's, favourites and the one in use, which stay as "retained". The list is
     * never cleared first, so the screen never shows zero servers and the VPN never loses its config.
     */
    private suspend fun swapFreeList(
        subscription: SubscriptionInfo,
        importResult: com.example.data.model.UniversalImportResult,
        outcome: SubscriptionFetcher.Outcome.Fetched
    ): SyncResult = freeListLock.withLock {
        val saved = serverRepository.getAllProfilesOnce().filter {
            it.sourceSubscription == subscription.url || it.subscriptionUrl == subscription.url
        }
        // The pool's configs and the ones in use (the VPN's and the selected one) are all protected.
        val plan = com.example.vpn.hub.FreeListSwap.plan(
            saved = saved,
            fresh = importResult.validProfiles,
            protectedIds = lastKnownGood()?.protectedIds().orEmpty() + inUseIds(),
            activeId = null,
            limit = FreeConfigList.MAX_CONFIGS
        )
        serverRepository.replaceAtomically(plan.delete.map { it.id }, plan.insert)
        retainedStore?.update(retained = plan.retained.map { it.id }, gone = plan.delete.map { it.id })
        runCatching {
            com.example.RayApplication.instance.freeConfigEvidence.forget(
                plan.delete.map { it.effectiveFingerprint }.filter { fp -> plan.kept.none { it.effectiveFingerprint == fp } })
        }
        snapshots?.runCatching { save(subscription.id, outcome.url, outcome.payload) }
        // Rules beside the list, accepted only when the same signed manifest names them.
        val sink = intelSink
        if (sink != null && outcome.configs > 0) {
            val get: (String) -> String = download ?: { url -> httpDownload(url, APP_USER_AGENT) }
            try {
                FreeConfigList.downloadIntel(outcome.url, get, freeListKey)?.let { sink(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                XrayLogManager.w("SUBSCRIPTION", "Intelligence rules not taken: ${com.example.panels.servers.ServerLogSanitizer.redact(e.message.orEmpty())}")
            }
            // Probe targets for multi-target verification, from the same signed manifest; a failure keeps the
            // last valid manifest or the built-in targets (ProbeManifestStore).
            try {
                FreeConfigList.downloadSigned(outcome.url, FreeConfigList.PROBES_FILE, get, freeListKey)
                    ?.let { com.example.vpn.connectivity.ProbeManifestStore.accept(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                XrayLogManager.w("SUBSCRIPTION", "Probe manifest not taken: ${com.example.panels.servers.ServerLogSanitizer.redact(e.message.orEmpty())}")
            }
        }
        val viaMirror = outcome.url.takeIf { it != subscription.url }
        outcome.failures.forEach { (url, why) ->
            XrayLogManager.w("SUBSCRIPTION", "Source ${com.example.panels.servers.ServerLogSanitizer.redact(url)} failed: ${com.example.panels.servers.ServerLogSanitizer.redact(why)}")
        }
        subscriptionRepository.updateSyncStatus(subscription.id, nodeCountOf(subscription), error = null)
        XrayLogManager.i(
            "SUBSCRIPTION",
            "Free list '${subscription.name}' replaced${viaMirror?.let { " via ${com.example.panels.servers.ServerLogSanitizer.redact(it)}" }.orEmpty()}: " +
                "${importResult.configurationsFound} candidates, ${plan.insert.size} added, ${plan.delete.size} removed, " +
                "${plan.kept.size} kept, ${plan.retained.size} retained (last-known-good or in use); ${saved.size} before."
        )
        SyncResult(
            subscription.id, importResult.configurationsFound, plan.insert.size,
            importResult.validProfiles.size - plan.insert.size, true, viaMirror = viaMirror,
            poolBefore = saved.size, removedCount = plan.delete.size, retainedCount = plan.retained.size, keptCount = plan.kept.size
        )
    }

    /**
     * Deletes every free config and nothing else (VIP, imported, panel and private configs stay). The
     * one the VPN is using leaves the list too, but the running session keeps its own copy in memory and
     * is not interrupted. Test metadata for the deleted configs goes; diagnostic history stays.
     */
    suspend fun deleteAllFree(): Int = withContext(Dispatchers.IO) { freeListLock.withLock {
        val saved = serverRepository.getProfilesBySubscription(FreeConfigList.URL).first()
        val ids = saved.map { it.id }
        serverRepository.replaceAtomically(ids, emptyList())
        val active = com.example.vpn.VpnController.connectionState.value.activeProfile
        lastKnownGood()?.clear(keepFingerprint = null)
        retainedStore?.update(retained = emptyList(), gone = ids)
        runCatching { com.example.RayApplication.instance.freeConfigEvidence.forget(saved.map { it.effectiveFingerprint }) }
        val activeFree = active != null && saved.any { it.id == active.id }
        XrayLogManager.i("SUBSCRIPTION", "Deleted ${ids.size} free configs" +
            if (activeFree) "; the connected one keeps running until disconnect." else ".")
        ids.size
    } }

    /** Deletes one free config (the running session, if it uses it, is not interrupted). */
    suspend fun deleteFree(profile: com.example.data.model.VlessProfile) = withContext(Dispatchers.IO) { freeListLock.withLock {
        serverRepository.replaceAtomically(listOf(profile.id), emptyList())
        // The user removed it on purpose: it leaves the last-known-good pool too.
        lastKnownGood()?.dropDead({ it == profile.effectiveFingerprint }, activeFingerprint = null)
        runCatching { com.example.RayApplication.instance.freeConfigEvidence.forget(listOf(profile.effectiveFingerprint)) }
        retainedStore?.update(retained = emptyList(), gone = listOf(profile.id))
    } }

    /**
     * After the VPN disconnects: free configs kept only because they were in use when a refresh dropped
     * them are removed now, unless the last-known-good pool or a favourite still holds them.
     */
    suspend fun releaseRetained(): Int = withContext(Dispatchers.IO) { freeListLock.withLock {
        val store = retainedStore ?: return@withLock 0
        val keep = lastKnownGood()?.protectedIds().orEmpty() + inUseIds()
        val ids = store.ids().filter { it !in keep }
        val favourites = ids.mapNotNull { serverRepository.getProfileById(it) }.filter { it.isFavorite }.map { it.id }.toSet()
        val gone = ids.filter { it !in favourites }
        if (gone.isNotEmpty()) serverRepository.replaceAtomically(gone, emptyList())
        store.update(retained = emptyList(), gone = ids)
        if (gone.isNotEmpty()) XrayLogManager.i("SUBSCRIPTION", "Removed ${gone.size} retained free configs after disconnect.")
        gone.size
    } }

    /** One change to the free list at a time: a refresh can never re-add what a delete just removed mid-way. */
    private val freeListLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun nodeCountOf(subscription: SubscriptionInfo) = serverRepository.getAllProfilesOnce().count {
        it.sourceSubscription == subscription.url || it.subscriptionUrl == subscription.url
    }

    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Refreshes every auto-refresh subscription that is due (older than its interval, or failed last
     * time). Called once a connection is up, so a user with one working server gets fresh servers
     * through it even when the subscription's own address is blocked on their network.
     */
    suspend fun refreshDue(now: Long = System.currentTimeMillis()): List<SyncResult> {
        if (!refreshing.compareAndSet(false, true)) return emptyList()
        try {
            val candidates = subscriptionRepository.getAllOnce().filter {
                it.autoRefresh && it.url.isNotBlank() && !(FreeConfigList.isList(it.url) && (!freeListEnabled() || vipActive()))
            }
            // A failed subscription is retried on its backoff, not after every connect (Build 190 diagnostic: HTTP 404).
            val due = candidates.filter { SubscriptionHealth.isDue(it, health.get(it.id), now) }
            val waiting = candidates.filter { it.lastError != null && it !in due }
            if (waiting.isNotEmpty()) XrayLogManager.i("SUBSCRIPTION", "${waiting.size} failing subscription(s) wait for their next retry: " +
                waiting.joinToString { "'${it.name}'" + if (health.get(it.id).broken) " (broken link)" else "" })
            val results = due.map { syncSubscription(it) }
            // Build 229: every HTTPS source failed (blocked, or the whole international link is cut): the signed channel.
            if (results.isNotEmpty() && results.none { it.isSuccess }) {
                try {
                    channelFallback?.invoke()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    XrayLogManager.w("CHANNEL", "Signed config channel fallback failed: ${e.javaClass.simpleName}")
                }
            }
            return results
        } finally {
            refreshing.set(false)
        }
    }

    /**
     * Adds a new subscription and immediately triggers initial sync. [url] may hold several addresses
     * (by line, space or comma): the first is the subscription, the rest are its mirrors.
     */
    suspend fun addAndSyncSubscription(name: String, url: String, userAgent: String? = null): SyncResult {
        val (primary, mirrors) = SubscriptionSources.parseInput(url)
        if (!isValidSubscriptionUrl(primary)) {
            return SyncResult("", 0, 0, 0, false, "Invalid subscription URL")
        }
        val existing = subscriptionRepository.getSubscriptionByUrl(primary)
        val sub = existing?.copy(mirrors = (existing.mirrors + mirrors.filter { isValidSubscriptionUrl(it) }).distinct()) ?: SubscriptionInfo(
            // Without a name the panel's profile-title names it after the first sync (see adoptTitle).
            name = name.trim().ifBlank { runCatching { URI(primary).host }.getOrNull() ?: DEFAULT_NAME },
            url = primary,
            autoRefresh = true,
            lastUpdated = 0L,
            nodeCount = 0,
            mirrors = mirrors.filter { isValidSubscriptionUrl(it) }
        )
        subscriptionRepository.insertOrUpdate(sub)
        if (!userAgent.isNullOrBlank()) userAgents.put(sub.id, SubscriptionLink.userAgent(userAgent))
        return syncSubscription(sub)
    }

    /**
     * Configuration text pasted where a subscription address was expected (share links, base64, JSON, YAML): imported
     * as nodes with the universal importer. Returns (added, found).
     */
    suspend fun importConfigs(text: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val result = UniversalImportEngine.importText(text)
        val (inserted, _) = serverRepository.insertAllWithDeduplication(result.validProfiles)
        XrayLogManager.i("SUBSCRIPTION", "Config links pasted as a subscription were imported as nodes: ${inserted.size} added of ${result.validProfiles.size}.")
        inserted.size to result.validProfiles.size
    }

    fun userAgent(subscription: SubscriptionInfo): String? = userAgents.get(subscription.id)

    /**
     * Turns the free list on or off. Off removes its saved servers (except [keepId], the server in use, so
     * the connection is never pulled away) and stops every download; on downloads it again.
     */
    suspend fun setFreeList(enabled: Boolean, keepId: String?): SyncResult? = withContext(Dispatchers.IO) {
        if (!enabled) {
            val saved = serverRepository.getProfilesBySubscription(FreeConfigList.URL).first()
            saved.filter { it.id != keepId }.forEach { serverRepository.delete(it.id) }
            XrayLogManager.i("SUBSCRIPTION", "Free configs turned off: ${saved.count { it.id != keepId }} free servers removed.")
            return@withContext null
        }
        if (vipActive()) {
            deleteAllFree()
            return@withContext null
        }
        val sub = subscriptionRepository.getSubscriptionByUrl(FreeConfigList.URL)
        if (sub != null) syncSubscription(sub) else addAndSyncSubscription(FreeConfigList.NAME, FreeConfigList.URL)
    }

    /**
     * The user's edit of a subscription: name, address (mirrors after the first, as when adding), automatic updates and
     * their interval. A changed address starts over (failures and usage forgotten) and syncs at once. Returns the sync, or
     * null when none ran.
     */
    suspend fun editSubscription(
        subscription: SubscriptionInfo, name: String, url: String, autoRefresh: Boolean, intervalMinutes: Int,
        userAgent: String? = null
    ): SyncResult? = withContext(Dispatchers.IO) {
        // null leaves the User-Agent as it is; blank goes back to the default.
        if (userAgent != null) userAgents.put(subscription.id, userAgent.takeIf { it.isNotBlank() }?.let(SubscriptionLink::userAgent))
        val (primary, mirrors) = SubscriptionSources.parseInput(url.ifBlank { subscription.url })
        require(isValidSubscriptionUrl(primary)) { "Invalid subscription URL" }
        val changed = primary != subscription.url
        val updated = subscription.copy(
            name = name.trim().ifBlank { subscription.name }, url = primary,
            mirrors = if (changed || mirrors.isNotEmpty()) mirrors else subscription.mirrors,
            autoRefresh = autoRefresh, refreshIntervalMinutes = intervalMinutes.coerceIn(15, 7 * 1440),
            lastError = if (changed) null else subscription.lastError
        )
        subscriptionRepository.insertOrUpdate(updated)
        if (!changed) return@withContext null
        health.remove(subscription.id)
        _healthVersion.value++
        // The old address's servers stay: a server both lists share is kept once (deduplicated), so removing them
        // here could remove servers the new address also serves. The user removes leftovers from the server list.
        syncSubscription(updated)
    }

    suspend fun deleteSubscriptionAndNodes(subscription: SubscriptionInfo) {
        serverRepository.deleteBySubscription(subscription.url)
        subscriptionRepository.delete(subscription.id)
        snapshots?.delete(subscription.id)
        health.remove(subscription.id)
        userAgents.put(subscription.id, null)
        _healthVersion.value++
        XrayLogManager.i("SUBSCRIPTION", "Deleted subscription '${subscription.name}' and its associated nodes.")
    }
}

