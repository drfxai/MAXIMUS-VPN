package com.drfxai.maximus.desktop

import com.drfxai.maximus.desktop.ui.labEvidence
import com.drfxai.maximus.desktop.ui.ltr
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Windows LAB fixes on the desktop side: one test folder per test run, and LAB's recorded evidence in Persian. */
class LabFixesDesktopTest {
    @Test fun eachTestGetsItsOwnFolder() {
        val root = Files.createTempDirectory("labtest").toFile()
        try {
            val a = NodeTester.testDir(root, "11111111-2222-3333-4444-555555555555")
            val b = NodeTester.testDir(root, "11111111-2222-3333-4444-555555555555")
            assertNotEquals(a, b)
            assertTrue(a.isDirectory && b.isDirectory)
            assertEquals(java.io.File(root, "test"), a.parentFile)
            // A node id can't climb out of the test folder.
            assertEquals(java.io.File(root, "test"), NodeTester.testDir(root, "..\\..\\x").parentFile)
        } finally { root.deleteRecursively() }
    }

    @Test fun missingEngineFailsWithoutStartingAnything() {
        val t = NodeTester(singbox = java.io.File("does-not-exist/sing-box.exe"))
        assertTrue(!t.ready())
        val r = t.test(com.drfxai.maximus.core.link.Node("n", "n", com.drfxai.maximus.core.link.NodeProtocol.TROJAN, "edge.example.com", 443, "{}"), 1)
        assertEquals("sing-box.exe is missing", r.exceptionOrNull()?.message)
        t.stopAll()
    }

    @Test fun evidenceIsShownInPersian() {
        assertEquals(ltr("generate_204 did not answer 204"), labEvidence("generate_204 did not answer 204", "en"))
        assertEquals("هیچ‌کدام کار نکرد", labEvidence("none worked", "fa"))
        assertTrue(labEvidence("median 120 ms, 2/3 rounds", "fa").startsWith("میانه"))
        assertEquals("0 از 3 دور", labEvidence("0/3 rounds", "fa"))
        assertEquals(ltr("Gemini: Works"), labEvidence("Gemini: Works", "fa"))
    }
}
