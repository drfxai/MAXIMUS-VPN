package com.example.ui.vip

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.RayApplication
import com.example.data.model.VlessProfile
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import com.example.vpn.StopOrigin
import com.example.vpn.VpnController
import com.example.vpn.hub.FreeConfigList
import com.example.R
import com.example.vpn.subscription.VipAccounts
import com.example.vpn.subscription.VipBootstrap
import com.example.vpn.subscription.VipMirrors
import com.example.vpn.subscription.VipSubscription
import com.example.xray.RealDelayProbe
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The VIP servers (the "MAXIMUS VIP" subscription the admin fills from Telegram), tested with a real
 * request on this network, and the fastest one to connect to.
 */
class VipViewModel(app: Application) : AndroidViewModel(app) {

    private val serverRepository = RayApplication.instance.serverRepository
    private val subscriptionRepository = RayApplication.instance.subscriptionRepository
    private val subscriptionManager = RayApplication.instance.subscriptionManager
    private val accounts = VipAccounts.get(app)
    private val exitMemory = com.example.vpn.subscription.VipExitMemory(app)
    /** Measured exit countries by server (address:port), loaded once and kept in step with [exitMemory]. */
    private var exits: Map<String, String> = emptyMap()
    /** The last VIP profiles from the database, so a newly measured exit country can re-place the pins. */
    private var profiles: List<VlessProfile> = emptyList()

    private val _state = MutableStateFlow(VipUiState())
    val state: StateFlow<VipUiState> = _state.asStateFlow()

    /** Test results on this network since the screen opened, by profile id. */
    private val latency = mutableMapOf<String, Long?>()
    private val tested = mutableSetOf<String>()
    private var testJob: Job? = null
    /** Declared before init, which starts it. */
    private var accountJob: Job? = null
    /** The next background retry of a failed VIP list refresh (30 s, 2 min, then every 10 min while the screen is open). */
    private var retryJob: Job? = null
    private var failedRefreshes = 0

    init {
        _state.update {
            it.copy(
                userCountry = phoneCountry(app),
                bootstrapConfigured = VipBootstrap.configured(),
                bootstrapAvailable = VipBootstrap.runner.available,
                telegramUrl = VipBootstrap.telegramUrl()
            )
        }
        viewModelScope.launch {
            exits = withContext(Dispatchers.IO) { runCatching { exitMemory.all() }.getOrDefault(emptyMap()) }
            serverRepository.getProfilesBySubscription(VipSubscription.URL).collect { profiles -> publish(profiles) }
        }
        viewModelScope.launch {
            VpnController.connectionState.collect { s ->
                val vip = s.activeProfile?.subscriptionUrl == VipSubscription.URL
                val here = s.isConnected && vip
                // The measured exit country is where this server really is: remember it for its pin and card.
                val active = s.activeProfile
                if (here && active != null) s.exitCountryCode?.let { learnExit(active, it) }
                _state.update {
                    it.copy(
                        connectedHere = here,
                        connectedId = if (here) s.activeProfile?.id else null,
                        connectedSeconds = if (here) s.connectedDurationSeconds else 0L,
                        connectedPingMs = if (here) s.pingMs else null,
                        connectingHere = vip && s.isBusy
                    )
                }
            }
        }
        viewModelScope.launch {
            accounts.state.collect { a -> _state.update { it.copy(account = VipAccountUi.from(a, it.account)) } }
        }
        // The anonymous account and its personal signed link, set up on the first VIP open. The list does not wait
        // for it: until it is ready (or when the server cannot be reached) free and no-config modes remain available; shared VIP is never used.
        setUpAccountOnce()
        viewModelScope.launch {
            publish(withContext(Dispatchers.IO) { serverRepository.getProfilesBySubscription(VipSubscription.URL).first() })
            loadSubscription()
            val s = _state.value
            // Refresh on open when missing, due, or last sync is older than 15 minutes, so an
            // expired plan switches to free configs promptly instead of waiting 6 hours.
            val now = System.currentTimeMillis()
            if (!s.subscribed || s.total == 0 || now >= s.nextUpdate || now - s.lastUpdated > 15 * 60_000L) refresh()
        }
    }

    private suspend fun loadSubscription() {
        val sub = withContext(Dispatchers.IO) { subscriptionRepository.getSubscriptionByUrl(VipSubscription.URL) }
        _state.update {
            it.copy(
                loading = false,
                subscribed = sub != null,
                syncError = sub?.lastError,
                lastUpdated = sub?.lastUpdated ?: 0L,
                refreshIntervalMinutes = sub?.refreshIntervalMinutes ?: 360
            )
        }
    }

    private fun learnExit(profile: VlessProfile, country: String) {
        val code = VipCountry.clean(country) ?: return
        val key = com.example.vpn.subscription.VipExitMemory.key(profile.address, profile.port)
        if (exits[key] == code) return
        exits = exits + (key to code)
        viewModelScope.launch(Dispatchers.IO) { runCatching { exitMemory.remember(key, code) } }
        if (profiles.isNotEmpty()) publish(profiles)
    }

    /** The map's region chips: World (every server), Europe or the Americas. */
    fun setMapRegion(region: VipMapRegion) = _state.update { it.copy(mapRegion = region) }

    private fun publish(profiles: List<VlessProfile>) {
        this.profiles = profiles
        val nodes = profiles.map { p ->
            val ms = latency[p.id]
            FreeNode(
                profile = p,
                country = VipCountry.resolve(
                    p.name, p.countryCode ?: FreeConfigList.countryOf(p.name),
                    exits[com.example.vpn.subscription.VipExitMemory.key(p.address, p.port)]
                ) ?: p.countryCode,
                latencyMs = ms,
                health = when {
                    p.id !in tested -> NodeHealth.QUEUED
                    ms == null -> NodeHealth.OFFLINE
                    else -> FreeNode.healthOf(ms)
                }
            )
        }
        _state.update { it.copy(nodes = nodes) }
    }

    private fun setUpAccountOnce() {
        if (accountJob?.isActive == true) return
        accountJob = viewModelScope.launch { setUpAccount() }
    }

    private suspend fun setUpAccount() {
        val record = runCatching { accounts.ensureRegistered() }.getOrNull()
        refreshAccount()
        if (record == null) return
        // 1. The VIP list first, with the account's current key: nothing waits for attestation.
        _state.first { !it.syncing }
        refresh()
        _state.first { !it.syncing }
        // 2. Then, for an account made before attestation, rotate to an attested key. A failure is only a
        //    note in the account sheet; the account and its list stay exactly as they are.
        val attest = runCatching { accounts.reAttestIfNeeded() }.getOrDefault(VipAccounts.ReAttest.FAILED)
        if (attest == VipAccounts.ReAttest.ROTATED) {
            refreshAccount()
            refreshList(quiet = true)
        }
    }

    /** An activation code (not available until codes are sold) or a recovery code (MXR-…) typed on the card. */
    fun submitCode(code: String) {
        if (code.isBlank() || _state.value.account.codeBusy) return
        _state.update { it.copy(account = it.account.copy(codeBusy = true, codeMessage = null, codeOk = null)) }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val r = accounts.submitCode(code)
            val ok = when (r) {
                VipAccounts.CodeResult.NotAvailableYet -> null
                VipAccounts.CodeResult.Recovered -> true
                VipAccounts.CodeResult.AlreadyOnThisDevice -> true
                VipAccounts.CodeResult.Activated -> true
                is VipAccounts.CodeResult.Failed -> if (notAvailableYet(r)) null else false
            }
            val message = when (r) {
                VipAccounts.CodeResult.NotAvailableYet -> app.getString(R.string.vip_account_code_not_available)
                VipAccounts.CodeResult.Recovered -> app.getString(R.string.vip_account_recovered).also { refresh(); refreshAccount() }
                VipAccounts.CodeResult.AlreadyOnThisDevice -> app.getString(R.string.vip_account_already_this_device)
                VipAccounts.CodeResult.Activated -> app.getString(R.string.vip_account_activated).also { refresh(); refreshAccount() }
                is VipAccounts.CodeResult.Failed -> when {
                    notAvailableYet(r) -> app.getString(R.string.vip_account_not_available_yet)
                    r.error == "device_limit" -> app.getString(R.string.vip_account_device_limit)
                    r.error == "unknown_recovery_code" -> app.getString(R.string.vip_account_unknown_recovery)
                    else -> app.getString(R.string.vip_account_code_failed, r.message.ifBlank { r.error })
                }
            }
            _state.update { it.copy(account = it.account.copy(codeBusy = false, codeMessage = message, codeOk = ok)) }
        }
    }

    /** Reloads the device list and the live store behind the buy button. */
    fun refreshAccount() {
        viewModelScope.launch {
            _state.update { it.copy(account = it.account.copy(devicesBusy = true)) }
            val devices = accounts.loadDevices()
            val store = accounts.loadStore()
            _state.update {
                it.copy(account = it.account.copy(
                    devicesBusy = false,
                    deviceItems = devices ?: it.account.deviceItems,
                    store = store ?: it.account.store
                ))
            }
        }
    }

    /** Removes one of the account's other devices, then reloads the list. */
    fun removeDevice(deviceId: String) {
        if (_state.value.account.devicesBusy) return
        _state.update { it.copy(account = it.account.copy(devicesBusy = true)) }
        viewModelScope.launch {
            val r = accounts.removeDevice(deviceId)
            val app = getApplication<Application>()
            _state.update {
                it.copy(account = it.account.copy(
                    devicesBusy = false,
                    codeMessage = if (r.ok) app.getString(R.string.vip_device_removed)
                        else app.getString(R.string.vip_device_remove_failed, r.message.ifBlank { r.error }),
                    codeOk = r.ok
                ))
            }
            if (r.ok) refreshAccount()
        }
    }

    /** Creates the in-app purchase order for the chosen plan and payment method. */
    fun buy(plan: String, method: String) = buyInternal(plan, method, gift = false)
    fun buyGift(plan: String, method: String, recipientAccountId: String = "") =
        buyInternal(plan, method, gift = true, recipientAccountId = recipientAccountId)
    private fun buyInternal(plan: String, method: String, gift: Boolean, recipientAccountId: String = "") {
        if (_state.value.account.buyBusy) return
        _state.update { it.copy(account = it.account.copy(buyBusy = true, buyMessage = null, buyOk = null, giftCode = null)) }
        viewModelScope.launch {
            val r = accounts.createOrder(plan, method, gift = gift, recipientAccountId = recipientAccountId)
            val app = getApplication<Application>()
            _state.update {
                it.copy(account = it.account.copy(
                    buyBusy = false,
                    order = r.order ?: it.account.order,
                    buyMessage = when {
                        r.ok -> app.getString(R.string.vip_buy_order_ready)
                        r.error == "card_coming_soon" -> app.getString(R.string.vip_buy_card_soon)
                        else -> app.getString(R.string.vip_buy_failed, r.message.ifBlank { r.error })
                    },
                    buyOk = if (r.ok) null else false
                ))
            }
        }
    }

    /**
     * The one-time 72-hour test: the Worker adds its days to this account once per account, device key and phone.
     * The phone is told apart by [VipAccountProtocol.trialFingerprint] (a hash of the app-scoped ANDROID_ID).
     */
    fun claimTrial() {
        val account = _state.value.account
        if (account.trialBusy || account.trial72hClaimed) return
        _state.update { it.copy(account = it.account.copy(trialBusy = true, trialMessage = null, trialOk = null)) }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val androidId = runCatching {
                android.provider.Settings.Secure.getString(app.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: accounts.state.value.record?.deviceId.orEmpty()
            val r = accounts.claimTrial(com.example.vpn.subscription.VipAccountProtocol.trialFingerprint(androidId))
            val hours = (_state.value.account.store?.trial3Hours ?: 72).coerceAtLeast(1)
            _state.update {
                it.copy(account = it.account.copy(
                    trialBusy = false,
                    trialOk = r.ok,
                    trialMessage = when {
                        r.ok -> app.getString(R.string.vip_trial_granted, VipFormat.num(hours, persian(app)))
                        r.error == "trial_used" -> app.getString(R.string.vip_trial_used)
                        r.error == "not_found" || r.error == "trial_unavailable" -> app.getString(R.string.vip_trial_unavailable)
                        r.error == "network" -> app.getString(R.string.vip_trial_network)
                        else -> app.getString(R.string.vip_trial_failed, r.message.ifBlank { r.error })
                    }
                ))
            }
            if (r.ok) refresh()
        }
    }

    /** Verifies the payment hash; the plan is applied to this account by the server. */
    fun claimOrder(txHash: String) {
        val order = _state.value.account.order ?: return
        if (txHash.isBlank() || _state.value.account.buyBusy) return
        _state.update { it.copy(account = it.account.copy(buyBusy = true, buyMessage = null, buyOk = null)) }
        viewModelScope.launch {
            val r = accounts.claimOrder(order.id, txHash)
            val app = getApplication<Application>()
            _state.update {
                it.copy(account = it.account.copy(
                    buyBusy = false,
                    order = if (r.ok) null else it.account.order,
                    buyMessage = when {
                        r.ok && r.giftCode.isNotBlank() -> "Gift code (save it now, shown once, valid 30 days): " + r.giftCode
                        r.ok -> app.getString(R.string.vip_buy_paid)
                        r.error == "payment_not_found" -> app.getString(R.string.vip_buy_not_found)
                        r.error == "tx_used" -> app.getString(R.string.vip_buy_tx_used)
                        else -> app.getString(R.string.vip_buy_failed, r.message.ifBlank { r.error })
                    },
                    buyOk = r.ok,
                    giftCode = r.giftCode.ifBlank { null }
                ))
            }
            if (r.ok) { refresh(); refreshAccount() }
        }
    }

    /**
     * Personal VIP accounts are not switched on on the server yet (503 vip_accounts_unavailable, or no account
     * and the server does not answer the account routes): a calm note, not an error; the shared list still works.
     */
    private fun notAvailableYet(r: VipAccounts.CodeResult.Failed): Boolean =
        r.error in setOf("no_account", "vip_accounts_unavailable", "signing_unavailable") ||
            (r.error == "network" && accounts.state.value.record == null)

    /** Fetches the VIP list again (adding the subscription if this install never had it). */
    fun refresh() = refreshList(quiet = false)

    /**
     * Fetches the VIP list through get.drfxai.top, go.drfxai.top and workers.dev ([VipMirrors]). A failure never
     * removes the servers already on the phone; it schedules a background retry with backoff. [quiet]: a background
     * retry, which does not repeat the failure note.
     */
    private fun refreshList(quiet: Boolean) {
        if (_state.value.syncing) return
        retryJob?.cancel()
        if (accounts.state.value.record == null) setUpAccountOnce()
        _state.update { it.copy(syncing = true, message = if (quiet) it.message else null) }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val sub = subscriptionRepository.getSubscriptionByUrl(VipSubscription.URL)
                        // A manual refresh replaces the whole VIP list with the verified one: stale
                        // servers (even favourites) never survive it, so Locations always shows
                        // exactly the configs the server sent.
                        if (sub != null) subscriptionManager.syncSubscription(sub, forceVipReplace = !quiet)
                        else subscriptionManager.addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
                    }
                }
                loadSubscription()
                val failed = result.exceptionOrNull()?.message ?: result.getOrNull()?.takeIf { !it.isSuccess }?.errorMessage
                if (failed != null) {
                    XrayLogManager.w("VIP", "VIP list refresh failed: $failed")
                    if (!quiet) _state.update { it.copy(message = getApplication<Application>().getString(R.string.vip_list_update_failed)) }
                    scheduleRetry()
                } else {
                    failedRefreshes = 0
                    // Verified and applied, with a note worth seeing (the plan has ended, so the free configs came).
                    result.getOrNull()?.errorMessage?.let { note -> if (!quiet) _state.update { it.copy(message = note) } }
                }
                _state.update { it.copy(listFailed = failed != null) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A refresh must never die silently or leave the button busy forever.
                XrayLogManager.w("VIP", "VIP list refresh failed: ${e.message}")
                if (!quiet) _state.update { it.copy(message = getApplication<Application>().getString(R.string.vip_list_update_failed)) }
                scheduleRetry()
            } finally {
                _state.update { it.copy(syncing = false) }
            }
        }
    }

    private fun scheduleRetry() {
        failedRefreshes++
        val wait = VipMirrors.backoffMs(failedRefreshes)
        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            delay(wait)
            refreshList(quiet = true)
        }
    }

    /**
     * "اتصال اولیه": only offered when the list is empty, every VIP address failed and this build has a bootstrap
     * tunnel ([VipBootstrap.decide]). The list arrives through the normal signed path; the bootstrap is not kept.
     */
    fun startBootstrap() {
        val s = _state.value
        if (s.bootstrapBusy || s.emptyStep != VipBootstrap.Step.OFFER_BOOTSTRAP) return
        val config = VipBootstrap.config() ?: return
        _state.update { it.copy(bootstrapBusy = true) }
        viewModelScope.launch {
            val ok = runCatching { VipBootstrap.runner.fetchListThroughBootstrap(config) }.getOrDefault(false)
            XrayLogManager.i("VIP", if (ok) "VIP list fetched through the bootstrap connection." else "Bootstrap connection did not bring the VIP list.")
            loadSubscription()
            _state.update { it.copy(bootstrapBusy = false, bootstrapTried = !ok || it.bootstrapTried, listFailed = !ok && it.listFailed) }
        }
    }

    /** Sends a real request through every VIP server, one at a time; each row updates as it finishes. */
    fun testAll() {
        if (_state.value.testing) return
        if (VpnController.connectionState.value.let { it.isTunnelUp || it.isBusy }) {
            _state.update { it.copy(message = getApplication<Application>().getString(R.string.vip_disconnect_to_test)) }
            return
        }
        val profiles = _state.value.nodes.map { it.profile }
        if (profiles.isEmpty()) return
        _state.update { it.copy(testing = true, message = null, testDone = 0, testTotal = profiles.size, testingId = null) }
        testJob = viewModelScope.launch {
            try {
                for (p in profiles) {
                    _state.update { it.copy(testingId = p.id) }
                    val outcome = withContext(Dispatchers.IO) { RealDelayProbe.measure(p, TIMEOUT_SEC) }
                    if (outcome is RealDelayProbe.Outcome.NotRun) {
                        _state.update { it.copy(testDone = it.testDone + 1) }
                        continue
                    }
                    val ms = (outcome as? RealDelayProbe.Outcome.Delay)?.latencyMs
                    latency[p.id] = ms
                    tested += p.id
                    withContext(Dispatchers.IO) { runCatching { serverRepository.updateLatency(p.id, ms) } }
                    publish(_state.value.nodes.map { it.profile })
                    _state.update { it.copy(testDone = it.testDone + 1) }
                }
            } finally {
                _state.update { it.copy(testing = false, testingId = null) }
            }
        }
    }

    /** Stops a test run; servers already tested keep their result. */
    fun stopTest() {
        testJob?.cancel()
    }

    /** The labelled "Disconnect" next to "Protection on": stops the VPN the way the power button does. */
    fun disconnect() {
        VpnController.stopVpn(getApplication(), StopOrigin.POWER_BUTTON)
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        testJob?.cancel()
        retryJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val TIMEOUT_SEC = 6

        private fun persian(app: Application): Boolean =
            app.resources.configuration.locales.let { if (it.isEmpty) false else it[0].language == "fa" }

        /** The country of the mobile network (or SIM) this phone uses, without any permission; null on Wi-Fi-only devices. */
        private fun phoneCountry(app: Application): String? = runCatching {
            val tm = app.getSystemService(android.content.Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            listOfNotNull(tm?.networkCountryIso, tm?.simCountryIso).map { it.trim().uppercase(java.util.Locale.ROOT) }
                .firstOrNull { it.length == 2 }
        }.getOrNull()
    }
}
