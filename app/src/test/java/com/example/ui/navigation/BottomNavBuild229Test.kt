package com.example.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Build 229: the bottom bar is Tunnel, Nodes, Tunnels, AI Agent, LAB, Panels, Settings (Tunnels where Top 10 was). */
class BottomNavBuild229Test {
    private fun res(path: String): File = listOf(File("src/main/res/$path"), File("app/src/main/res/$path")).first { it.exists() }

    @Test fun bottomBarHasSevenItemsInOrder() {
        assertEquals(listOf(Screen.Home, Screen.Servers, Screen.Tunnels, Screen.AiAgent, Screen.Lab, Screen.Panels, Screen.Settings),
            bottomNavItems)
        assertEquals(listOf("home", "servers", "tunnels", "ai_agent", "lab", "panels", "settings"), bottomNavItems.map { it.route })
    }

    @Test fun tunnelsLabelIsTranslated() {
        for (dir in listOf("values", "values-fa", "values-ru")) {
            assertTrue(dir, res("$dir/strings.xml").readText().contains("<string name=\"nav_tunnels\">"))
        }
    }
}
