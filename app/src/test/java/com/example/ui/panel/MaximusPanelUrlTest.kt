package com.example.ui.panel

import com.example.ui.panel.MaximusPanelUrl.Reason
import com.example.ui.panel.MaximusPanelUrl.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaximusPanelUrlTest {
    private fun ok(s: String) = MaximusPanelUrl.validate(s) as Result.Ok
    private fun err(s: String?) = (MaximusPanelUrl.validate(s) as Result.Error).reason

    @Test fun defaultIsValid() {
        val r = ok(MaximusPanelUrl.DEFAULT)
        assertEquals("https://edge.drfxai.top:2053", r.url)
        assertEquals("edge.drfxai.top", r.host)
        assertEquals(2053, r.port)
    }

    @Test fun normalizes() {
        assertEquals("https://edge.drfxai.top:2053", ok("  edge.drfxai.top:2053/ ").url)
        assertEquals("https://panel.example.com", ok("HTTPS://Panel.Example.com:443/").url)
        assertEquals("https://1.2.3.4:8443/admin", ok("https://1.2.3.4:8443/admin/").url)
        assertEquals(443, ok("https://panel.example.com").port)
    }

    @Test fun rejectsUnsafe() {
        assertEquals(Reason.EMPTY, err(""))
        assertEquals(Reason.EMPTY, err(null))
        assertEquals(Reason.NOT_HTTPS, err("http://edge.drfxai.top:2053"))
        assertEquals(Reason.NOT_HTTPS, err("file:///etc/passwd"))
        assertEquals(Reason.NOT_HTTPS, err("javascript:alert(1)"))
        assertEquals(Reason.HAS_CREDENTIALS, err("https://user:pw@edge.drfxai.top:2053"))
        assertEquals(Reason.HAS_QUERY, err("https://edge.drfxai.top:2053/?x=1"))
        assertEquals(Reason.HAS_QUERY, err("https://edge.drfxai.top:2053/#a"))
        assertEquals(Reason.BAD_PORT, err("https://edge.drfxai.top:99999"))
        assertEquals(Reason.BAD_HOST, err("https://-bad-.com"))
        assertEquals(Reason.MALFORMED, err("https://exa mple.com"))
    }

    @Test fun sameOriginOnly() {
        val p = ok(MaximusPanelUrl.DEFAULT)
        assertTrue(MaximusPanelUrl.sameOrigin(p, "https://edge.drfxai.top:2053/logs"))
        assertTrue(MaximusPanelUrl.sameOrigin(p, "https://EDGE.drfxai.top:2053/api/backup/download?host=iran"))
        assertFalse(MaximusPanelUrl.sameOrigin(p, "https://edge.drfxai.top/"))
        assertFalse(MaximusPanelUrl.sameOrigin(p, "http://edge.drfxai.top:2053/"))
        assertFalse(MaximusPanelUrl.sameOrigin(p, "https://edge.drfxai.top.evil.com:2053/"))
        assertFalse(MaximusPanelUrl.sameOrigin(p, "https://github.com/"))
        assertFalse(MaximusPanelUrl.sameOrigin(p, null))
    }
}
