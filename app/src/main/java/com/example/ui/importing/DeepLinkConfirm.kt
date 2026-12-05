package com.example.ui.importing

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.AppTheme
import com.example.vpn.engine.DeepLinkImport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The import link MainActivity received and the user has not answered yet. A link never adds anything by itself:
 * [DeepLinkConfirmDialog] shows what it would add and only "Add" does it.
 *
 * A pending request is never replaced: while the sheet is up, further links are refused ([Offer.BUSY]), so a page or
 * app firing a second link cannot swap what "Add" adds. "Add" takes the request the sheet rendered ([take]).
 */
object DeepLinkInbox {
    enum class Offer { WAITING, BUSY, UNSUPPORTED }

    private val pending = MutableStateFlow<DeepLinkImport.Request?>(null)
    val request: StateFlow<DeepLinkImport.Request?> = pending.asStateFlow()

    /** Reads [link]: [Offer.WAITING] when it now waits for the user, [Offer.BUSY] when another link is still waiting. */
    fun offer(link: String?): Offer {
        // HTTPS only on Android: SubscriptionManager refuses plain-HTTP subscription URLs.
        val parsed = link?.let { DeepLinkImport.parse(it, allowHttp = false) } ?: return Offer.UNSUPPORTED
        return if (pending.compareAndSet(null, parsed)) Offer.WAITING else Offer.BUSY
    }

    /** The request to add: [shown] (what the sheet rendered) if it is still the pending one, else null. Clears it. */
    fun take(shown: DeepLinkImport.Request): DeepLinkImport.Request? = if (pending.compareAndSet(shown, null)) shown else null

    fun clear() { pending.value = null }
}

/** How many destinations the sheet lists before "and N more". */
private const val MAX_LISTED = 8

/** "Add" stays disabled this long after the sheet appears, so a tap meant for the page behind it cannot confirm. */
private const val ADD_DELAY_MS = 800L

@Composable
fun DeepLinkConfirmDialog(request: DeepLinkImport.Request, onAdd: (DeepLinkImport.Request) -> Unit, onCancel: () -> Unit) {
    val colors = AppTheme.colors
    var addEnabled by remember(request) { mutableStateOf(false) }
    LaunchedEffect(request) { delay(ADD_DELAY_MS); addEnabled = true }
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
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                when (request) {
                    is DeepLinkImport.Request.Subscription -> {
                        Text(stringResource(R.string.deeplink_type_subscription), color = colors.textSecondary, fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        // The destination is the primary line: the host, then the full address it will be fetched from.
                        Text(stringResource(R.string.deeplink_from_host, request.host), color = colors.textPrimary, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("deep_link_host"))
                        Spacer(Modifier.height(2.dp))
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(request.url, color = colors.textPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("deep_link_url"))
                        }
                        if (request.insecure) {
                            Spacer(Modifier.height(8.dp))
                            Text(stringResource(R.string.deeplink_insecure_http), color = colors.statusWarning, fontSize = 12.sp)
                        }
                    }
                    is DeepLinkImport.Request.Config -> {
                        Text(stringResource(R.string.deeplink_type_config), color = colors.textSecondary, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(pluralStringResource(R.plurals.deeplink_config_count, request.count, request.count),
                            color = colors.textPrimary, fontSize = 14.sp)
                        Spacer(Modifier.height(4.dp))
                        val endpoints = request.endpoints
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Column(Modifier.testTag("deep_link_destinations")) {
                                endpoints.take(MAX_LISTED).forEach { e ->
                                    Text(e.protocol + " \u00B7 " + (e.server ?: stringResource(R.string.deeplink_unknown_server)),
                                        color = colors.textPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        if (endpoints.size > MAX_LISTED) Text(stringResource(R.string.deeplink_more, endpoints.size - MAX_LISTED),
                            color = colors.textSecondary, fontSize = 12.sp)
                    }
                }
                if (request.name.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    // The name is whatever the link says; it proves nothing about where traffic goes.
                    Text(stringResource(R.string.deeplink_link_name, request.name), color = colors.textSecondary, fontSize = 12.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.deeplink_only_trusted), color = colors.textSecondary, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(request) }, enabled = addEnabled, modifier = Modifier.testTag("deep_link_add")) {
                Text(stringResource(R.string.deeplink_add), color = if (addEnabled) colors.primary else colors.textMuted, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.ui_cancel), color = colors.textSecondary) }
        },
        containerColor = colors.surfaceCard
    )
}
