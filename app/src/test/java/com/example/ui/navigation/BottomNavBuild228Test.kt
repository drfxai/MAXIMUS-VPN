package com.example.ui.navigation

import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** Build 228: the Top 10 tab is gone (build 229 puts Tunnels in its place: BottomNavBuild229Test). */
class BottomNavBuild228Test {
    private val src = listOf(File("src/main/java/com/example"), File("app/src/main/java/com/example")).first { it.isDirectory }

    @Test fun topTenScreenAndRouteAreRemoved() {
        assertFalse(File(src, "ui/top10").exists())
        val host = File(src, "ui/navigation/RayNavHost.kt").readText()
        assertFalse(host.contains("Top10"))
        assertFalse(host.contains("\"top10\""))
    }
}
