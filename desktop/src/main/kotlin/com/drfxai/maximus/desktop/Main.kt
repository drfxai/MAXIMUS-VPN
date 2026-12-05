package com.drfxai.maximus.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.drfxai.maximus.desktop.helper.HelperArgs
import com.drfxai.maximus.desktop.helper.HelperLog
import com.drfxai.maximus.desktop.helper.HelperMain
import com.drfxai.maximus.desktop.ui.MaximusApp
import com.drfxai.maximus.desktop.ui.Res
import com.drfxai.maximus.desktop.ui.S
import java.awt.Dimension
import kotlinx.coroutines.flow.MutableStateFlow

fun main(args: Array<String>) {
    // A start from a link (the maximus: protocol runs `"<exe>" --open-url "%1"`) is only ever the app with that link:
    // a URL that broke out of its quotes must never start the helper or the self-test with arguments it chose.
    val byLink = SingleInstance.launchedByLink(args)
    if (!byLink && HelperArgs.HELPER in args) {
        HelperMain.main(args)
        return
    }
    if (!byLink && SelfTest.ARG in args) {
        SelfTest.main(args)
        return
    }
    try {
        ui(args)
    } catch (t: Throwable) {
        // Never the launcher's bare "Failed to launch JVM": log it and say where the log is.
        val log = java.io.File(AppPaths.userDir, "logs/app.log")
        HelperLog.append("${java.time.Instant.now()} app stopped: " + HelperLog.stackTrace(t), log)
        runCatching {
            javax.swing.JOptionPane.showMessageDialog(null, "MAXIMUS VPN could not start.\n${t.javaClass.simpleName}: ${t.message.orEmpty().take(300)}\n\nLog: ${log.absolutePath}",
                "MAXIMUS VPN", javax.swing.JOptionPane.ERROR_MESSAGE)
        }
        kotlin.system.exitProcess(1)
    }
}

private fun ui(args: Array<String>) {
    // One app per user: a second start (a maximus: link from the browser, or the shortcut) hands its link over and exits.
    val link = SingleInstance.linkFromArgs(args)
    val handedOff = MutableStateFlow<Pair<Int, String?>?>(null)
    var handOffs = 0
    if (!SingleInstance.claim(link) { got -> handedOff.value = (++handOffs) to got }) return
    // Smooth animation on Windows: Direct3D rendering with vsync (the Compose default, stated so it is not lost).
    System.setProperty("skiko.vsync.enabled", "true")
    val controller = AppController()
    // The installed app registers the maximus: URL protocol for this user (HKCU), off the UI thread.
    Thread({ com.drfxai.maximus.desktop.win.UrlProtocol.register() }, "maximus-url-protocol").apply { isDaemon = true }.start()
    link?.let(controller::offerLink)
    // The Android launcher artwork (scripts/windows/make-brand.py): title bar, taskbar and tray.
    val windowIcon = Res.appIcon?.let(::BitmapPainter)
    val trayIcon = Res.trayIcon?.let(::BitmapPainter) ?: windowIcon
    application {
        var visible by remember { mutableStateOf("--minimized" !in args || SingleInstance.launchedByLink(args)) }
        val handOff by handedOff.collectAsState()
        LaunchedEffect(handOff) {
            val (_, got) = handOff ?: return@LaunchedEffect
            got?.let(controller::offerLink)
            visible = true
        }
        // The app's name in the chosen language: «ماکسیموس VPN» in Persian, MAXIMUS VPN in English.
        val lang by controller.lang.collectAsState()
        val appName = S.APP_NAME.t(lang)
        if (trayIcon != null) Tray(icon = trayIcon, tooltip = appName, onAction = { visible = true }, menu = {
            Item(appName, onClick = { visible = true })
            Item(if (lang == "fa") "خروج" else "Exit", onClick = { controller.shutdown(); exitApplication() })
        })
        // Closing the window keeps the app in the tray; the tunnel stays up in the helper until Disconnect.
        Window(onCloseRequest = { visible = false }, visible = visible, title = appName, icon = windowIcon,
            state = rememberWindowState(size = DpSize(1120.dp, 760.dp), position = WindowPosition.Aligned(androidx.compose.ui.Alignment.Center))) {
            remember { window.minimumSize = Dimension(880, 600) }
            // A link opened while the app ran: bring the window to the front over the browser.
            LaunchedEffect(handOff) { if (handOff != null) { window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv(); window.toFront(); window.requestFocus() } }
            MaximusApp(controller)
        }
    }
}
