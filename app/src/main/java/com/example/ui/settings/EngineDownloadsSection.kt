package com.example.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.AppTheme
import com.example.vpn.sidecar.EngineDownloads
import com.example.vpn.sidecar.Sidecars
import java.util.Locale

/**
 * Engines this APK left out to stay small: download (with progress), cancel, or delete each one. Hidden in a full
 * build and in builds without the pinned manifest.
 */
@Composable
internal fun DownloadableEnginesSection() {
    val context = LocalContext.current
    val changes by EngineDownloads.changes.collectAsState()
    val progress by EngineDownloads.progress.collectAsState()
    val engines = remember(changes) { runCatching { EngineDownloads.available() }.getOrDefault(emptyList()) }
    if (engines.isEmpty()) return
    SettingsSectionLabel(stringResource(R.string.engine_dl_section))
    SettingsGroup {
        engines.forEachIndexed { index, binary ->
            if (index > 0) SettingsDivider()
            val downloadSize = remember(changes, binary) { EngineDownloads.entry(binary)?.downloadSize ?: 0L }
            // A copy inside the APK (full build) wins over a download; it is shown as included.
            val inApk = remember(changes, binary) {
                Sidecars.nativeLibraryDir?.let { java.io.File(it, "lib$binary.so").isFile } == true
            }
            val installed = remember(changes, binary) { !inApk && EngineDownloads.installed(binary) != null }
            DownloadableEngineRow(
                name = EngineDownloads.displayName(binary),
                sizeMb = megabytes(downloadSize),
                inApk = inApk,
                installed = installed,
                state = progress[binary],
                onDownload = { EngineDownloads.download(context, binary) },
                onCancel = { EngineDownloads.cancel(binary) },
                onDelete = { EngineDownloads.delete(binary) },
                modifier = Modifier.testTag("engine_download_$binary")
            )
        }
    }
    SettingsFootnote(stringResource(R.string.engine_dl_footnote))
}

private fun megabytes(bytes: Long): String = String.format(Locale.ROOT, "%.1f", bytes / 1_000_000.0)

@Composable
private fun DownloadableEngineRow(
    name: String,
    sizeMb: String,
    inApk: Boolean,
    installed: Boolean,
    state: EngineDownloads.Progress?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsIconTile(if (installed || inApk) Icons.Default.Memory else Icons.Default.CloudDownload)
        Column(Modifier.weight(1f)) {
            Text(name, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.textPrimary)
            val status = when {
                inApk -> stringResource(R.string.ui_included_in_the_app)
                state is EngineDownloads.Progress.Downloading -> stringResource(R.string.engine_dl_downloading, state.percent)
                state is EngineDownloads.Progress.Failed -> stringResource(R.string.engine_dl_failed, state.reason)
                installed -> stringResource(R.string.engine_dl_installed)
                else -> stringResource(R.string.engine_dl_not_installed)
            }
            Text(status, fontSize = 12.sp,
                color = if (state is EngineDownloads.Progress.Failed) AppTheme.colors.statusError else AppTheme.colors.textSecondary)
        }
        when {
            inApk -> Unit
            state is EngineDownloads.Progress.Downloading -> {
                CircularProgressIndicator(
                    progress = { state.percent / 100f },
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = AppTheme.colors.primary
                )
                TextButton(onClick = onCancel) { Text(stringResource(R.string.engine_dl_cancel)) }
            }
            installed -> TextButton(onClick = onDelete) { Text(stringResource(R.string.engine_dl_delete)) }
            else -> TextButton(onClick = onDownload) { Text(stringResource(R.string.engine_dl_download, sizeMb)) }
        }
    }
}
