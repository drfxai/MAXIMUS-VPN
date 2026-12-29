package com.example.ui.subscription

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.SubscriptionInfo
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.subscription.SubscriptionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

data class SubscriptionsUiState(
    val subscriptions: List<SubscriptionInfo> = emptyList(),
    val isSyncing: Boolean = false,
    val syncingSubscriptionId: String? = null,
    val showAddDialog: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

class SubscriptionViewModel(
    private val subscriptionRepository: SubscriptionRepository,
    private val subscriptionManager: SubscriptionManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(SubscriptionsUiState())
    val uiState: StateFlow<SubscriptionsUiState> = _uiState.asStateFlow()

    val subscriptionsList: StateFlow<List<SubscriptionInfo>> = subscriptionRepository.allSubscriptions
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** When the error banner now shown appeared (0 when none). */
    private var errorShownAt = 0L

    init {
        // 2026-12-07 (V1.0.7): "Failed to sync subscription: Free configs are off" stayed on screen after the same
        // subscriptions synced fine (from Settings or the automatic refresh, not from this screen). The banner now goes
        // once a subscription synced cleanly after it appeared.
        viewModelScope.launch {
            _uiState.collect { s ->
                if (s.errorMessage == null) errorShownAt = 0L else if (errorShownAt == 0L) errorShownAt = System.currentTimeMillis()
            }
        }
        viewModelScope.launch {
            subscriptionRepository.allSubscriptions.collect { list ->
                val s = _uiState.value
                if (s.errorMessage != null && !s.isSyncing && errorResolved(errorShownAt, list)) {
                    _uiState.value = s.copy(errorMessage = null)
                }
            }
        }
    }

    fun showAddDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(showAddDialog = show, errorMessage = null)
    }

    /**
     * Adds what was entered: a subscription address (with mirrors after it) is added and synced; config links pasted here
     * are imported as nodes instead of failing as an "invalid URL"; a local address is refused. [userAgent] blank: default.
     */
    fun addSubscription(name: String, url: String, userAgent: String? = null) {
        if (_uiState.value.isSyncing) return
        if (url.isBlank()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Subscription URL cannot be empty.")
            return
        }
        when (val detected = com.example.vpn.subscription.SubscriptionLink.detect(url)) {
            is com.example.vpn.subscription.SubscriptionLink.Detected.Refused -> {
                _uiState.value = _uiState.value.copy(errorMessage = "Cannot add this subscription: ${detected.reason}.")
                return
            }
            is com.example.vpn.subscription.SubscriptionLink.Detected.Configs -> {
                // A bare domain/path, an app import link or an address inside a message is still a subscription
                // (SubscriptionInput.target); anything else is configs.
                if (com.example.vpn.subscription.SubscriptionInput.target(detected.text) == null) {
                    importConfigs(detected.text)
                    return
                }
            }
            else -> Unit
        }
        val found = com.example.vpn.subscription.SubscriptionInput.target(url)
        val target = found?.let(com.example.vpn.subscription.SubscriptionInput::sourcesText) ?: url
        val givenName = name.ifBlank { found?.name.orEmpty() }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncing = true, showAddDialog = false)
            try {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    subscriptionManager.addAndSyncSubscription(givenName, target, userAgent?.takeIf { it.isNotBlank() })
                }
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    statusMessage = if (result.isSuccess) "Subscription added! Found ${result.totalFound} nodes (${result.addedCount} new, ${result.duplicateCount} duplicates)." else null,
                    errorMessage = if (!result.isSuccess) "Failed to sync subscription: ${result.errorMessage}" else null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    errorMessage = "Failed to add subscription: ${e.localizedMessage ?: "Unexpected error"}"
                )
            }
        }
    }

    /** Config links entered in the subscription box: imported as nodes. */
    private fun importConfigs(text: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncing = true, showAddDialog = false, statusMessage = null, errorMessage = null)
            try {
                val (added, found) = subscriptionManager.importConfigs(text)
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    statusMessage = if (found > 0) "These were config links, not a subscription: imported $added new nodes ($found found)." else null,
                    errorMessage = if (found == 0) "No subscription address or valid config link was found." else null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isSyncing = false,
                    errorMessage = "Could not import the config links: ${e.localizedMessage ?: "Unexpected error"}")
            }
        }
    }

    /** The User-Agent [subscription] is fetched with, or null for the default. */
    fun userAgent(subscription: SubscriptionInfo): String? = subscriptionManager.userAgent(subscription)

    fun syncSubscription(subscription: SubscriptionInfo) {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isSyncing = true,
                syncingSubscriptionId = subscription.id,
                statusMessage = null,
                errorMessage = null
            )
            try {
                val result = subscriptionManager.syncSubscription(subscription)
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    syncingSubscriptionId = null,
                    statusMessage = if (result.isSuccess) "Updated ${subscription.name}: ${result.addedCount} new nodes added." else null,
                    errorMessage = if (!result.isSuccess) "Failed to update ${subscription.name}: ${result.errorMessage}" else null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    syncingSubscriptionId = null,
                    errorMessage = "Failed to update ${subscription.name}: ${e.localizedMessage ?: "Unexpected error"}"
                )
            }
        }
    }

    /** Updates every subscription one after another; failures are counted, not fatal. */
    fun syncAll() {
        if (_uiState.value.isSyncing) return
        val all = subscriptionsList.value
        if (all.isEmpty()) return
        viewModelScope.launch {
            var failed = 0
            var added = 0
            for (sub in all) {
                _uiState.value = _uiState.value.copy(
                    isSyncing = true,
                    syncingSubscriptionId = sub.id,
                    statusMessage = null,
                    errorMessage = null
                )
                try {
                    val result = subscriptionManager.syncSubscription(sub)
                    if (result.isSuccess) added += result.addedCount else failed++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                }
            }
            _uiState.value = _uiState.value.copy(
                isSyncing = false,
                syncingSubscriptionId = null,
                statusMessage = if (failed == 0) "Updated ${all.size} subscriptions: $added new nodes." else null,
                errorMessage = if (failed > 0) "$failed of ${all.size} subscriptions could not be updated." else null
            )
        }
    }

    fun deleteSubscription(subscription: SubscriptionInfo) {
        viewModelScope.launch {
            try {
                subscriptionManager.deleteSubscriptionAndNodes(subscription)
                _uiState.value = _uiState.value.copy(
                    statusMessage = "Deleted subscription '${subscription.name}' and nodes.",
                    errorMessage = null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = "Failed to delete ${subscription.name}: ${e.localizedMessage ?: "Unexpected error"}"
                )
            }
        }
    }

    /** Bumps when a subscription's usage, expiry or failure record changes; read [health] again then. */
    val healthVersion: StateFlow<Int> get() = subscriptionManager.healthVersion

    fun health(subscription: SubscriptionInfo): com.example.vpn.subscription.SubscriptionHealth.State =
        subscriptionManager.health.get(subscription.id)

    /** The user's edit of a subscription (name, address, automatic updates and interval). */
    fun editSubscription(subscription: SubscriptionInfo, name: String, url: String, autoRefresh: Boolean, intervalMinutes: Int, userAgent: String? = null) {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncing = true, syncingSubscriptionId = subscription.id, statusMessage = null, errorMessage = null)
            try {
                val result = subscriptionManager.editSubscription(subscription, name, url, autoRefresh, intervalMinutes, userAgent)
                _uiState.value = _uiState.value.copy(
                    isSyncing = false, syncingSubscriptionId = null,
                    statusMessage = when {
                        result == null -> "Saved ${name.ifBlank { subscription.name }}."
                        result.isSuccess -> "New link works: ${result.totalFound} nodes (${result.addedCount} new)."
                        else -> null
                    },
                    errorMessage = if (result != null && !result.isSuccess) "The new link failed: ${result.errorMessage}" else null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isSyncing = false, syncingSubscriptionId = null,
                    errorMessage = "Could not save ${subscription.name}: ${e.localizedMessage ?: "Unexpected error"}")
            }
        }
    }

    fun clearMessages() {
        _uiState.value = _uiState.value.copy(statusMessage = null, errorMessage = null)
    }

    fun preset(subscription: SubscriptionInfo) = subscriptionManager.preset(subscription)

    fun savePreset(subscription: SubscriptionInfo, preset: com.example.vpn.subscription.SubscriptionPreset) {
        if (_uiState.value.isSyncing) return
        _uiState.value = _uiState.value.copy(isSyncing = true, errorMessage = null, statusMessage = null)
        viewModelScope.launch {
            try {
                val count = subscriptionManager.savePreset(subscription, preset)
                _uiState.value = _uiState.value.copy(statusMessage = "Preset applied to $count nodes and future updates; custom per-node settings preserved.")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _uiState.value = _uiState.value.copy(errorMessage = "Could not apply subscription preset.") }
            finally { _uiState.value = _uiState.value.copy(isSyncing = false) }
        }
    }

    companion object {
        /** A sync error shown since [errorShownAt] is out of date once any subscription synced without error after it. Pure. */
        fun errorResolved(errorShownAt: Long, subscriptions: List<SubscriptionInfo>): Boolean =
            errorShownAt > 0L && subscriptions.any { it.lastError.isNullOrBlank() && it.lastUpdated > errorShownAt }
    }
}
