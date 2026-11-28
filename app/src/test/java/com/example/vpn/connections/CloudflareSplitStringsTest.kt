package com.example.vpn.connections

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.R
import com.example.ui.home.ConfigFreeMethodText
import com.example.ui.language.AppLanguage
import com.example.ui.language.LanguageStore
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Build 183: the "Cloudflare relay + Lantern" pick and the relay screen's advice exist in English, Persian and Russian. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudflareSplitStringsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val en = LanguageStore.contextFor(context, AppLanguage.ENGLISH)
    private val fa = LanguageStore.contextFor(context, AppLanguage.PERSIAN)
    private val ru = LanguageStore.contextFor(context, AppLanguage.RUSSIAN)

    private val ids = listOf(R.string.picker_title_cloudflare_relay_lantern, R.string.picker_desc_cloudflare_relay_lantern,
        R.string.ui_cfr_cf_sites_split)

    @Test fun everyNewStringIsTranslated() {
        for (id in ids) {
            val e = en.getString(id); val f = fa.getString(id); val r = ru.getString(id)
            assertTrue(e.isNotBlank() && f.isNotBlank() && r.isNotBlank())
            assertNotEquals(e, f)
            assertNotEquals(e, r)
            assertTrue(f, f.contains("Lantern"))
            assertTrue(r, r.contains("Lantern"))
        }
    }

    @Test fun thePickUsesItsOwnLabelAndDescription() {
        val m = ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN
        assertEquals(m.title, en.getString(ConfigFreeMethodText.title(m)!!))
        assertEquals(m.description, en.getString(ConfigFreeMethodText.description(m)))
        assertEquals(null, ConfigFreeMethodText.title(ConfigFreeMethod.CLOUDFLARE_RELAY))
        assertTrue(en.getString(R.string.ui_cfr_cf_sites_split).contains("can't"))
        assertTrue(en.getString(R.string.ui_cfr_cf_sites_split).contains("Smart Connect"))
    }
}
