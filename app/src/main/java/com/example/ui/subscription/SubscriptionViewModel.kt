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

    fun showAddDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(showAddDialog = show, errorMessage = null)
    }

    fun addSubscription(name: String, url: String) {
        if (_uiState.value.isSyncing) return
        if (url.isBlank()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Subscription URL cannot be empty.")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncing = true, showAddDialog = false)
            try {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    subscriptionManager.addAndSyncSubscription(name, url)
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
    fun editSubscription(subscription: SubscriptionInfo, name: String, url: String, autoRefresh: Boolean, intervalMinutes: Int) {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncing = true, syncingSubscriptionId = subscription.id, statusMessage = null, errorMessage = null)
            try {
                val result = subscriptionManager.editSubscription(subscription, name, url, autoRefresh, intervalMinutes)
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
}
