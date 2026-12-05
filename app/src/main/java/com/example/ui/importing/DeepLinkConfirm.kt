package com.example.ui.importing

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.AppTheme
import com.example.vpn.engine.DeepLinkImport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The import link MainActivity received and the user has not answered yet. A link never adds anything by itself:
 * [DeepLinkConfirmDialog] shows what it would add and only "Add" does it.
 */
object DeepLinkInbox {
    private val pending = MutableStateFlow<DeepLinkImport.Request?>(null)
    val request: StateFlow<DeepLinkImport.Request?> = pending.asStateFlow()

    /** Reads [link]; true when it was an import link (now waiting for the user), false when it was ignored. */
    fun offer(link: String?): Boolean {
        // HTTPS only on Android: SubscriptionManager refuses plain-HTTP subscription URLs.
        val parsed = link?.let { DeepLinkImport.parse(it, allowHttp = false) } ?: return false
        pending.value = parsed
        return true
    }

    fun clear() { pending.value = null }
}

@Composable
fun DeepLinkConfirmDialog(request: DeepLinkImport.Request, onAdd: () -> Unit, onCancel: () -> Unit) {
    val colors = AppTheme.colors
    AlertDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.testTag("deep_link_confirm"),
        title = {
            Text(stringResource(when (request) {
                is DeepLinkImport.Request.Subscription -> R.string.deeplink_title_subscription
                is DeepLinkImport.Request.Config -> R.string.deeplink_title_config
            }), color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        },
        text = {
            Column {
                when (request) {
                    is DeepLinkImport.Request.Subscription -> {
                        Text(stringResource(R.string.deeplink_from_host, request.host), color = colors.textPrimary, fontSize = 14.sp)
                        if (request.name.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(request.name, color = colors.textSecondary, fontSize = 13.sp)
                        }
                        if (request.insecure) {
                            Spacer(Modifier.height(8.dp))
                            Text(stringResource(R.string.deeplink_insecure_http), color = colors.statusWarning, fontSize = 12.sp)
                        }
                    }
                    is DeepLinkImport.Request.Config -> {
                        Text(pluralStringResource(R.plurals.deeplink_config_count, request.count, request.count),
                            color = colors.textPrimary, fontSize = 14.sp)
                        if (request.name.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(request.name, color = colors.textSecondary, fontSize = 13.sp)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.deeplink_only_trusted), color = colors.textSecondary, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = onAdd, modifier = Modifier.testTag("deep_link_add")) {
                Text(stringResource(R.string.deeplink_add), color = colors.primary, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.ui_cancel), color = colors.textSecondary) }
        },
        containerColor = colors.surfaceCard
    )
}
