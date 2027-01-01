package com.example.ui.panel

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.ui.language.LanguageStore
import com.example.ui.theme.MyApplicationTheme

/**
 * Settings -> Tools -> MAXIMUS Panel: the owner's web control panel in an in-app WebView.
 * JavaScript on (the panel is a single-page app), file/content access off, cookies kept (the panel's
 * HttpOnly session cookie survives restarts), navigation pinned to the configured https origin;
 * any other link opens in the browser. TLS errors are never bypassed (WebView default: cancel).
 */
class MaximusPanelActivity : ComponentActivity() {

    private var webView: WebView? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LanguageStore.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val lang = LanguageStore.current(this).tag.let { if (it == "fa") "fa" else "en" }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val w = webView
                if (w != null && w.canGoBack()) w.goBack() else finish()
            }
        })
        setContent {
            MyApplicationTheme(darkTheme = true) {
                var saved by remember { mutableStateOf(prefs.getString(KEY_URL, null)) }
                var editing by remember { mutableStateOf(saved == null) }
                val panel = (MaximusPanelUrl.validate(saved ?: MaximusPanelUrl.DEFAULT) as? MaximusPanelUrl.Result.Ok)
                if (editing || panel == null) {
                    UrlScreen(initial = saved ?: MaximusPanelUrl.DEFAULT, onBack = { if (saved != null) editing = false else finish() }) { ok ->
                        prefs.edit().putString(KEY_URL, ok.url).apply()
                        saved = ok.url
                        editing = false
                    }
                } else {
                    PanelScreen(panel, lang, onEdit = { editing = true })
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        webView?.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    override fun onDestroy() {
        webView?.destroy()
        webView = null
        super.onDestroy()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun UrlScreen(initial: String, onBack: () -> Unit, onSave: (MaximusPanelUrl.Result.Ok) -> Unit) {
        var text by remember { mutableStateOf(initial) }
        var error by remember { mutableStateOf<MaximusPanelUrl.Reason?>(null) }
        Scaffold(topBar = {
            TopAppBar(title = { Text(stringResource(R.string.maximus_panel_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null) } })
        }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.maximus_panel_url_hint))
                OutlinedTextField(
                    value = text, onValueChange = { text = it; error = null }, singleLine = true,
                    label = { Text(stringResource(R.string.maximus_panel_url_label)) },
                    isError = error != null,
                    supportingText = { if (error != null) Text(stringResource(R.string.maximus_panel_url_invalid)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth().testTag("maximus_panel_url")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        when (val r = MaximusPanelUrl.validate(text)) {
                            is MaximusPanelUrl.Result.Ok -> onSave(r)
                            is MaximusPanelUrl.Result.Error -> error = r.reason
                        }
                    }, modifier = Modifier.testTag("maximus_panel_open")) { Text(stringResource(R.string.maximus_panel_open)) }
                    TextButton(onClick = { text = MaximusPanelUrl.DEFAULT; error = null }) { Text(stringResource(R.string.maximus_panel_default)) }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun PanelScreen(panel: MaximusPanelUrl.Result.Ok, lang: String, onEdit: () -> Unit) {
        var loading by remember { mutableStateOf(true) }
        Scaffold(topBar = {
            TopAppBar(title = { Text(stringResource(R.string.maximus_panel_title)) },
                navigationIcon = { IconButton(onClick = { onBackPressedDispatcher.onBackPressed() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null) } },
                actions = {
                    IconButton(onClick = { webView?.reload() }) { Icon(Icons.Default.Refresh, contentDescription = null) }
                    IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.maximus_panel_url_label)) }
                })
        }) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx -> buildWebView(ctx, panel, lang) { loading = it } })
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION") // allowFileAccessFromFileURLs / allowUniversalAccessFromFileURLs: still honoured, set off explicitly
    private fun buildWebView(ctx: Context, panel: MaximusPanelUrl.Result.Ok, lang: String, onLoading: (Boolean) -> Unit): WebView {
        val w = WebView(ctx)
        w.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(w, false) }
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (MaximusPanelUrl.sameOrigin(panel, url)) return false
                openExternal(url)
                return true
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) { onLoading(true) }
            override fun onPageFinished(view: WebView, url: String?) { onLoading(false) }
        }
        w.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!MaximusPanelUrl.sameOrigin(panel, url)) { openExternal(url); return@setDownloadListener }
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(Uri.parse(url))
                    .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                    .addRequestHeader("User-Agent", userAgent)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this, getString(R.string.maximus_panel_downloading, name), Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, R.string.maximus_panel_download_failed, Toast.LENGTH_SHORT).show()
            }
        }
        webView = w
        w.loadUrl("${panel.url}/dashboard?lang=$lang")
        return w
    }

    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, url, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val PREFS = "maximus_panel"
        private const val KEY_URL = "url"
        fun intent(context: Context) = Intent(context, MaximusPanelActivity::class.java)
    }
}
