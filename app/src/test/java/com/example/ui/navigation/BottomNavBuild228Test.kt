package com.example.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** Build 228: the Top 10 tab is gone; the bottom bar is Tunnel, Nodes, AI Agent, LAB, Panels, Settings. */
class BottomNavBuild228Test {
    private val src = listOf(File("src/main/java/com/example"), File("app/src/main/java/com/example")).first { it.isDirectory }

    @Test fun bottomBarHasSixItemsInOrder() {
        assertEquals(listOf(Screen.Home, Screen.Servers, Screen.AiAgent, Screen.Lab, Screen.Panels, Screen.Settings), bottomNavItems)
        assertEquals(listOf("home", "servers", "ai_agent", "lab", "panels", "settings"), bottomNavItems.map { it.route })
    }

    @Test fun topTenScreenAndRouteAreRemoved() {
        assertFalse(File(src, "ui/top10").exists())
        val host = File(src, "ui/navigation/RayNavHost.kt").readText()
        assertFalse(host.contains("Top10"))
        assertFalse(host.contains("\"top10\""))
    }
}
