package com.drfxai.maximus.desktop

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
import com.drfxai.maximus.desktop.helper.HelperMain
import com.drfxai.maximus.desktop.ui.MaximusApp
import com.drfxai.maximus.desktop.ui.Res
import java.awt.Dimension

fun main(args: Array<String>) {
    if ("--helper" in args) {
        HelperMain.run(args)
        return
    }
    // Smooth animation on Windows: Direct3D rendering with vsync (the Compose default, stated so it is not lost).
    System.setProperty("skiko.vsync.enabled", "true")
    val controller = AppController()
    // The Android launcher artwork (scripts/windows/make-brand.py): title bar, taskbar and tray.
    val windowIcon = Res.appIcon?.let(::BitmapPainter)
    val trayIcon = Res.trayIcon?.let(::BitmapPainter) ?: windowIcon
    application {
        var visible by remember { mutableStateOf("--minimized" !in args) }
        if (trayIcon != null) Tray(icon = trayIcon, tooltip = "MAXIMUS VPN", onAction = { visible = true }, menu = {
            Item("MAXIMUS VPN", onClick = { visible = true })
            Item("Exit", onClick = ::exitApplication)
        })
        // Closing the window keeps the app in the tray; the tunnel stays up in the helper until Disconnect.
        Window(onCloseRequest = { visible = false }, visible = visible, title = "MAXIMUS VPN", icon = windowIcon,
            state = rememberWindowState(size = DpSize(1120.dp, 760.dp), position = WindowPosition.Aligned(androidx.compose.ui.Alignment.Center))) {
            remember { window.minimumSize = Dimension(880, 600) }
            MaximusApp(controller)
        }
    }
}
