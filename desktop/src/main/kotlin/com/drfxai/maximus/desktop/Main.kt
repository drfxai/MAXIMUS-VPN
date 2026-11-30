package com.drfxai.maximus.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.drfxai.maximus.desktop.helper.HelperMain
import com.drfxai.maximus.desktop.ui.MaximusApp

/** A plain round mark for the tray (no icon assets in the alpha). */
private object TrayMark : Painter() {
    override val intrinsicSize = Size(32f, 32f)
    override fun DrawScope.onDraw() {
        drawCircle(Color(0xFF4FD1C5), radius = size.minDimension / 2, center = Offset(size.width / 2, size.height / 2))
    }
}

fun main(args: Array<String>) {
    if ("--helper" in args) {
        HelperMain.run(args)
        return
    }
    val controller = AppController()
    application {
        var visible by remember { mutableStateOf("--minimized" !in args) }
        Tray(icon = TrayMark, tooltip = "MAXIMUS VPN", onAction = { visible = true }, menu = {
            Item("MAXIMUS VPN", onClick = { visible = true })
            Item("Exit", onClick = ::exitApplication)
        })
        // Closing the window keeps the app in the tray; the tunnel stays up in the helper until Disconnect.
        Window(onCloseRequest = { visible = false }, visible = visible, title = "MAXIMUS VPN",
            state = rememberWindowState(size = DpSize(980.dp, 680.dp))) {
            MaximusApp(controller)
        }
    }
}
