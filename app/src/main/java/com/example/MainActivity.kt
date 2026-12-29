package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.language.AppLanguage
import com.example.ui.language.LanguagePickerScreen
import com.example.ui.language.LanguageStore
import com.example.ui.navigation.MainApp
import com.example.ui.theme.AppTheme
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.viewmodel.DiagnosticsViewModel
import com.example.ui.viewmodel.ServerViewModel
import com.example.ui.viewmodel.SettingsViewModel
import com.example.ui.viewmodel.VpnViewModel
import com.example.vpn.VpnController
import com.example.ui.importing.DeepLinkConfirmDialog
import com.example.ui.importing.DeepLinkInbox
import com.example.vpn.engine.DeepLinkImport
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vpnViewModel: VpnViewModel by viewModels()
    private val serverViewModel: ServerViewModel by viewModels()
    private val diagnosticsViewModel: DiagnosticsViewModel by viewModels()
    private val settingsViewModel: SettingsViewModel by viewModels()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The VPN foreground service remains usable if notifications are declined. */ }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            vpnViewModel.onPermissionGranted(this)
        } else {
            vpnViewModel.onPermissionDenied()
            Toast.makeText(this, this.getString(R.string.ui_vpn_permission_is_required_to), Toast.LENGTH_LONG).show()
        }
    }

    /** First launch: the language picker comes before any other onboarding or permission prompt. */
    private var needsLanguageChoice by mutableStateOf(false)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LanguageStore.wrap(newBase))
    }

    private fun requestNotificationPermissionIfNeeded() {
        // Android 13+ requires a runtime grant for the persistent VPN status
        // notification. Request it while the activity is visible, rather than
        // letting foreground-service startup fail or silently hide its status.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun onLanguageChosen(language: AppLanguage) {
        val showing = resources.configuration.locales[0]?.language
        needsLanguageChoice = false
        LanguageStore.apply(this, language)
        // A changed language recreates the activity, and onCreate asks for notifications then.
        if (showing == language.tag) requestNotificationPermissionIfNeeded()
    }

    fun launchVpnPermission(intent: Intent) {
        vpnPermissionLauncher.launch(intent)
    }

    /** An import link (maximus://, hiddify://, v2rayng://, clash://, sing-box://) waits for the confirm sheet. */
    private fun handleImportIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        // Reopened from Recents: the link was already answered when it first arrived.
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val link = intent.dataString ?: return
        // Referral invite: maximus://invite/MXI-... or https://get.drfxai.top/app?invite=MXI-...
        Regex("MXI-[0-9A-Z-]{10,}").find(link.uppercase())?.value?.let { invite ->
            getSharedPreferences("vip_referral", MODE_PRIVATE).edit().putString("pending_invite", invite).apply()
            Toast.makeText(this, "Invite saved: you and your friend get 30 days VIP", Toast.LENGTH_LONG).show()
            return
        }
        when (DeepLinkInbox.offer(link)) {
            DeepLinkInbox.Offer.WAITING -> Unit
            DeepLinkInbox.Offer.BUSY -> Toast.makeText(this, getString(R.string.deeplink_busy), Toast.LENGTH_LONG).show()
            DeepLinkInbox.Offer.UNSUPPORTED -> Toast.makeText(this, getString(R.string.deeplink_not_supported), Toast.LENGTH_LONG).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleImportIntent(intent)
    }

    private fun addFromLink(request: DeepLinkImport.Request) {
        when (request) {
            is DeepLinkImport.Request.Config -> {
                val message = when (val r = serverViewModel.importConfigurationUniversal(request.text)) {
                    is com.example.core.AppResult.Success -> getString(R.string.deeplink_added_configs)
                    is com.example.core.AppResult.Error -> getString(R.string.deeplink_failed, r.userFriendlyMessage)
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
            is DeepLinkImport.Request.Subscription -> lifecycleScope.launch {
                val app = application as RayApplication
                // A link must not make the app fetch from this device or the local network, even through a public name
                // that resolves there. A name that does not resolve here is left to the fetch (it may go through the tunnel).
                val local = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { java.net.InetAddress.getAllByName(request.host).any { DeepLinkImport.isLocalAddress(it.address) } }
                        .getOrDefault(false)
                }
                if (local) {
                    Toast.makeText(this@MainActivity, getString(R.string.deeplink_local_host), Toast.LENGTH_LONG).show()
                    return@launch
                }
                val result = runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        app.subscriptionManager.addAndSyncSubscription(request.name.ifBlank { request.host }, request.url)
                    }
                }
                val message = result.fold({ r ->
                    if (r.isSuccess) getString(R.string.deeplink_added_subscription, r.totalFound)
                    else getString(R.string.deeplink_failed, r.errorMessage.orEmpty())
                }, { e -> getString(R.string.deeplink_failed, e.javaClass.simpleName) })
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A recreated activity (rotation, language change) must not show the same link again.
        if (savedInstanceState == null) handleImportIntent(intent)

        needsLanguageChoice = LanguageStore.needsFirstLaunchChoice(this)
        if (!needsLanguageChoice) requestNotificationPermissionIfNeeded()

        // Maximus Tunnel server-down alerts: checked in the background, and every few minutes while the app
        // is open, when an alert shows as a dialog here instead of a notification.
        com.example.ui.panels.servers.TunnelAlerts.schedule(this)
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                com.example.ui.panels.servers.TunnelAlerts.foreground = true
                try {
                    while (true) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching { com.example.ui.panels.servers.TunnelAlerts.runOnce(this@MainActivity) }
                        }
                        kotlinx.coroutines.delay(com.example.ui.panels.servers.TunnelAlerts.FOREGROUND_MS)
                    }
                } finally {
                    com.example.ui.panels.servers.TunnelAlerts.foreground = false
                }
            }
        }

        setContent {
            val settings by settingsViewModel.settings.collectAsStateWithLifecycle()

            MyApplicationTheme(darkTheme = settings.darkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = AppTheme.colors.background
                ) {
                    val importRequest by DeepLinkInbox.request.collectAsStateWithLifecycle()
                    if (!needsLanguageChoice) importRequest?.let { request ->
                        // Add takes exactly the request the sheet rendered; a swapped or answered one adds nothing.
                        DeepLinkConfirmDialog(request,
                            onAdd = { shown -> DeepLinkInbox.take(shown)?.let(::addFromLink) },
                            onCancel = { DeepLinkInbox.clear() })
                    }
                    val tunnelAlerts by com.example.ui.panels.servers.TunnelAlerts.events.collectAsStateWithLifecycle()
                    if (!needsLanguageChoice) tunnelAlerts.firstOrNull()?.let { e ->
                        com.example.ui.panels.servers.TunnelAlertDialog(e) { com.example.ui.panels.servers.TunnelAlerts.dismiss(e) }
                    }
                    if (needsLanguageChoice) {
                        LanguagePickerScreen(
                            initial = AppLanguage.defaultFor(LanguageStore.deviceLanguageTag()),
                            onContinue = { onLanguageChosen(it) }
                        )
                    } else MainApp(
                        vpnViewModel = vpnViewModel,
                        serverViewModel = serverViewModel,
                        diagnosticsViewModel = diagnosticsViewModel,
                        settingsViewModel = settingsViewModel,
                        onRequestVpnPermission = {
                            val prepareIntent = VpnController.prepareVpn(this)
                            if (prepareIntent != null) {
                                vpnPermissionLauncher.launch(prepareIntent)
                            }
                        }
                    )
                }
            }
        }
    }
}
