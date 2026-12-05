package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme
import com.example.vpn.engine.DeepLinkImport
import kotlinx.coroutines.delay

/** How many destinations the dialog lists before "and N more". */
private const val MAX_LISTED = 8

/**
 * The confirm dialog for a `maximus:` (or other client's) import link: shows what it adds and where traffic would go
 * (the subscription's full address, or each config's protocol and server); only Add adds it, and Add adds exactly the
 * request shown. Add is enabled a moment after the dialog appears, so a click meant for something else cannot confirm.
 */
@Composable
fun DeepLinkDialog(c: AppController, lang: String) {
    val request by c.pendingLink.collectAsState()
    val r = request ?: return
    val scheme = MaterialTheme.colorScheme
    var addEnabled by remember(r) { mutableStateOf(false) }
    LaunchedEffect(r) { delay(800); addEnabled = true }
    AlertDialog(onDismissRequest = { c.dismissLink() }, containerColor = AppTheme.colors.surfaceCard, shape = RoundedCornerShape(24.dp),
        title = {
            Text(when (r) { is DeepLinkImport.Request.Subscription -> S.LINK_TITLE_SUB; is DeepLinkImport.Request.Config -> S.LINK_TITLE_CONFIG }.t(lang),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = scheme.onSurface)
        },
        text = {
            Column(Modifier.widthIn(min = 360.dp, max = 520.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (r) {
                    is DeepLinkImport.Request.Subscription -> {
                        Text(S.LINK_TYPE_SUB.t(lang), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        Text(String.format(S.LINK_FROM.t(lang), ltr(r.host)), color = scheme.onSurface, style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold)
                        Text(ltr(r.url), color = scheme.onSurface, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                            maxLines = 4, overflow = TextOverflow.Ellipsis)
                        if (r.insecure) Text(S.LINK_INSECURE.t(lang), color = AppTheme.colors.statusWarning, style = MaterialTheme.typography.bodySmall)
                    }
                    is DeepLinkImport.Request.Config -> {
                        Text(S.LINK_TYPE_CONFIG.t(lang), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        Text(String.format(S.LINK_COUNT.t(lang), r.count), color = scheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                        val endpoints = r.endpoints
                        endpoints.take(MAX_LISTED).forEach { e ->
                            Text(ltr(e.protocol + " \u00B7 " + (e.server ?: S.LINK_UNKNOWN_SERVER.t(lang))), color = scheme.onSurface,
                                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (endpoints.size > MAX_LISTED) Text(String.format(S.LINK_MORE.t(lang), endpoints.size - MAX_LISTED),
                            color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
                // The name is whatever the link says; it proves nothing about where traffic goes.
                if (r.name.isNotBlank()) Text(String.format(S.LINK_NAME.t(lang), r.name), color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(S.LINK_TRUST.t(lang), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { PrimaryButton(S.LINK_ADD.t(lang), Filled.Add, enabled = addEnabled) { c.acceptLink(r) } },
        dismissButton = { TextButton(onClick = { c.dismissLink() }) { Text(AndroidStrings.UI_CANCEL.t(lang), color = AppTheme.colors.textSecondary) } })
}
