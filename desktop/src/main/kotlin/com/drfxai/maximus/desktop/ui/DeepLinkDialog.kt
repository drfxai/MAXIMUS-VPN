package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme
import com.example.vpn.engine.DeepLinkImport

/** The confirm dialog for a `maximus:` (or other client's) import link: shows what it adds; only Add adds it. */
@Composable
fun DeepLinkDialog(c: AppController, lang: String) {
    val request by c.pendingLink.collectAsState()
    val r = request ?: return
    val scheme = MaterialTheme.colorScheme
    AlertDialog(onDismissRequest = { c.dismissLink() }, containerColor = AppTheme.colors.surfaceCard, shape = RoundedCornerShape(24.dp),
        title = {
            Text(when (r) { is DeepLinkImport.Request.Subscription -> S.LINK_TITLE_SUB; is DeepLinkImport.Request.Config -> S.LINK_TITLE_CONFIG }.t(lang),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = scheme.onSurface)
        },
        text = {
            Column(Modifier.widthIn(min = 360.dp, max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (r) {
                    is DeepLinkImport.Request.Subscription -> {
                        Text(String.format(S.LINK_FROM.t(lang), ltr(r.host)), color = scheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                        if (r.insecure) Text(S.LINK_INSECURE.t(lang), color = AppTheme.colors.statusWarning, style = MaterialTheme.typography.bodySmall)
                    }
                    is DeepLinkImport.Request.Config ->
                        Text(String.format(S.LINK_COUNT.t(lang), r.count), color = scheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                }
                if (r.name.isNotBlank()) Text(r.name, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(S.LINK_TRUST.t(lang), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { PrimaryButton(S.LINK_ADD.t(lang), Filled.Add) { c.acceptLink() } },
        dismissButton = { TextButton(onClick = { c.dismissLink() }) { Text(AndroidStrings.UI_CANCEL.t(lang), color = AppTheme.colors.textSecondary) } })
}
