package com.example.ui.vip

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.RayApplication
import com.example.data.model.VlessProfile
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import com.example.vpn.VpnController
import com.example.vpn.hub.FreeConfigList
import com.example.R
import com.example.vpn.subscription.VipAccounts
import com.example.vpn.subscription.VipSubscription
import com.example.xray.RealDelayProbe
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    private val _state = MutableStateFlow(VipUiState())
    val state: StateFlow<VipUiState> = _state.asStateFlow()

    /** Test results on this network since the screen opened, by profile id. */
    private val latency = mutableMapOf<String, Long?>()
    private val tested = mutableSetOf<String>()
    private var testJob: Job? = null
    /** Declared before init, which starts it. */
    private var accountJob: Job? = null

    init {
        viewModelScope.launch {
            serverRepository.getProfilesBySubscription(VipSubscription.URL).collect { profiles -> publish(profiles) }
        }
        viewModelScope.launch {
            VpnController.connectionState.collect { s ->
                _state.update { it.copy(connectedHere = s.isConnected && s.activeProfile?.subscriptionUrl == VipSubscription.URL) }
            }
        }
        viewModelScope.launch {
            accounts.state.collect { a -> _state.update { it.copy(account = VipAccountUi.from(a, it.account)) } }
        }
        // The anonymous account and its personal signed link, set up on the first VIP open. The list does not wait
        // for it: until it is ready (or when the server cannot be reached) the shared VIP list is used.
        setUpAccountOnce()
        viewModelScope.launch {
            publish(withContext(Dispatchers.IO) { serverRepository.getProfilesBySubscription(VipSubscription.URL).first() })
            loadSubscription()
            val s = _state.value
            // Fetch the list when it is missing or due; nothing is tested until the user asks.
            if (!s.subscribed || s.total == 0 || System.currentTimeMillis() >= s.nextUpdate) refresh()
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

    private fun publish(profiles: List<VlessProfile>) {
        val nodes = profiles.map { p ->
            val ms = latency[p.id]
            FreeNode(
                profile = p,
                country = p.countryCode ?: FreeConfigList.countryOf(p.name),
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
        val had = accounts.state.value.record != null
        val record = runCatching { accounts.ensureRegistered() }.getOrNull()
        if (!had && record != null) {
            // Move the VIP subscription onto the new personal link right away.
            _state.first { !it.syncing }
            refresh()
        }
    }

    /** An activation code (not available until codes are sold) or a recovery code (MXR-…) typed on the card. */
    fun submitCode(code: String) {
        if (code.isBlank() || _state.value.account.codeBusy) return
        _state.update { it.copy(account = it.account.copy(codeBusy = true, codeMessage = null)) }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val message = when (val r = accounts.submitCode(code)) {
                VipAccounts.CodeResult.NotAvailableYet -> app.getString(R.string.vip_account_code_not_available)
                VipAccounts.CodeResult.Recovered -> app.getString(R.string.vip_account_recovered).also { refresh() }
                is VipAccounts.CodeResult.Failed -> when (r.error) {
                    "device_limit" -> app.getString(R.string.vip_account_device_limit)
                    "unknown_recovery_code" -> app.getString(R.string.vip_account_unknown_recovery)
                    "no_account" -> app.getString(R.string.vip_account_no_account)
                    else -> app.getString(R.string.vip_account_code_failed, r.message.ifBlank { r.error })
                }
            }
            _state.update { it.copy(account = it.account.copy(codeBusy = false, codeMessage = message)) }
        }
    }

    /** Fetches the VIP list again (adding the subscription if this install never had it). */
    fun refresh() {
        if (_state.value.syncing) return
        if (accounts.state.value.record == null) setUpAccountOnce()
        _state.update { it.copy(syncing = true, message = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val sub = subscriptionRepository.getSubscriptionByUrl(VipSubscription.URL)
                    if (sub != null) subscriptionManager.syncSubscription(sub)
                    else subscriptionManager.addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
                }
            }
            loadSubscription()
            val failed = result.exceptionOrNull()?.message ?: result.getOrNull()?.takeIf { !it.isSuccess }?.errorMessage
            if (failed != null) {
                XrayLogManager.w("VIP", "VIP list refresh failed: $failed")
                _state.update { it.copy(message = "Could not update the VIP list. The last one stays in use.") }
            }
            _state.update { it.copy(syncing = false) }
        }
    }

    /** Sends a real request through every VIP server, one at a time; each row updates as it finishes. */
    fun testAll() {
        if (_state.value.testing) return
        if (VpnController.connectionState.value.let { it.isTunnelUp || it.isBusy }) {
            _state.update { it.copy(message = "Disconnect first to test servers on your own network.") }
            return
        }
        val profiles = _state.value.nodes.map { it.profile }
        if (profiles.isEmpty()) return
        _state.update { it.copy(testing = true, message = null) }
        testJob = viewModelScope.launch {
            try {
                for (p in profiles) {
                    val outcome = withContext(Dispatchers.IO) { RealDelayProbe.measure(p, TIMEOUT_SEC) }
                    if (outcome is RealDelayProbe.Outcome.NotRun) continue
                    val ms = (outcome as? RealDelayProbe.Outcome.Delay)?.latencyMs
                    latency[p.id] = ms
                    tested += p.id
                    withContext(Dispatchers.IO) { runCatching { serverRepository.updateLatency(p.id, ms) } }
                    publish(_state.value.nodes.map { it.profile })
                }
            } finally {
                _state.update { it.copy(testing = false) }
            }
        }
    }

    /** Stops a test run; servers already tested keep their result. */
    fun stopTest() {
        testJob?.cancel()
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        testJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val TIMEOUT_SEC = 6
    }
}
