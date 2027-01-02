package com.example.ui.panel

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Build 228: MAXIMUS Panel is reachable from the Panels tab (first card) and still from Settings → App & tools. */
class MaximusPanelEntryTest {
    private val src = listOf(File("src/main/java/com/example"), File("app/src/main/java/com/example")).first { it.isDirectory }
    private fun read(path: String) = File(src, path).readText()

    @Test fun panelsTabShowsMaximusPanelFirst() {
        val screen = read("ui/panels/PanelManagerScreen.kt")
        val tab0 = screen.indexOf("if (selectedTab == 0) {")
        val panel = screen.indexOf("MaximusPanelEntryCard()", tab0)
        val manager = screen.indexOf("MaximusManagerEntryCard(", tab0)
        assertTrue(tab0 >= 0 && panel > tab0 && panel < manager)
        val card = read("ui/panel/MaximusPanelEntryCard.kt")
        assertTrue(card.contains("MaximusPanelActivity.intent(context)"))
        assertTrue(card.contains("R.string.maximus_panel_title") && card.contains("R.string.maximus_panel_subtitle"))
        assertTrue(card.contains("Icons.Default.Dashboard"))
    }

    @Test fun settingsEntryStays() {
        val hub = read("ui/settings/SettingsHub.kt")
        assertTrue(hub.contains("settings_maximus_panel") && hub.contains("MaximusPanelActivity.intent(panelContext)"))
    }

    @Test fun stringsExistInEveryLocale() {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        for (dir in listOf("values", "values-fa", "values-ru")) {
            val xml = File(res, "$dir/strings.xml").readText()
            assertTrue(dir, xml.contains("name=\"maximus_panel_title\"") && xml.contains("name=\"maximus_panel_subtitle\""))
        }
    }
}
