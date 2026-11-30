package com.drfxai.maximus.desktop

import com.drfxai.maximus.desktop.helper.HelperArgs
import com.drfxai.maximus.desktop.helper.HelperLog
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelperLaunchTest {
    // A user folder with Persian letters (outside every Windows ANSI code page for U+06CC) and spaces.
    private val persian = "C:\\Users\\\u06A9\u0627\u0631\u0628\u0631 \u062A\u0633\u062A\u06CC\\AppData\\Local\\MAXIMUS VPN\\control"

    @Test fun controlDirTravelsAsAsciiAndComesBackExactly() {
        val args = HelperArgs.build(File(persian), exitWhenIdle = true)
        assertEquals(listOf("--helper", "--control-dir-b64"), args.take(2))
        assertEquals("--exit-when-idle", args.last())
        assertTrue(args.all { a -> a.all { it.code in 0x21..0x7E } }, "every argument is printable ASCII without spaces: $args")
        assertEquals(File(persian).absoluteFile, HelperArgs.controlDir(args.toTypedArray()))
    }

    @Test fun olderRawControlDirArgumentIsStillRead() {
        assertEquals(File("C:\\x y\\control"), HelperArgs.controlDir(arrayOf("--helper", "--control-dir", "C:\\x y\\control")))
        assertNull(HelperArgs.controlDir(arrayOf("--helper")))
    }

    @Test fun elevatedCommandCarriesNoNonAsciiPath() {
        val cmd = com.drfxai.maximus.desktop.win.Elevation.elevatedCommand("C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe",
            com.drfxai.maximus.desktop.win.Elevation.helperArgs(File(persian), exitWhenIdle = true))
        assertFalse(cmd.last().any { it.code > 0x7E })
    }

    @Test fun errorNoteAndUiMessageNameTheLog() {
        val note = HelperLog.errorNote(IllegalArgumentException("no control token in X"), "C:\\ProgramData\\MAXIMUS VPN\\logs\\helper.log")
        assertTrue(note.startsWith("IllegalArgumentException: no control token in X"))
        val en = HelperStartException.text(HelperStartException.Reason.CRASHED, note, "C:\\ProgramData\\MAXIMUS VPN\\logs\\helper.log", "en")
        assertEquals(listOf("The administrator helper stopped while starting.", "IllegalArgumentException: no control token in X",
            "Log: C:\\ProgramData\\MAXIMUS VPN\\logs\\helper.log"), en.lines())
        val fa = HelperStartException.text(HelperStartException.Reason.REFUSED, null, "L", "fa")
        assertEquals(2, fa.lines().size)
        assertTrue(fa.lines().last() == "گزارش: L")
    }

    @Test fun errorFileIsReadAndCleared() {
        val dir = Files.createTempDirectory("ctl").toFile()
        assertNull(HelperLog.readError(dir))
        File(dir, HelperLog.ERROR_FILE).writeText("boom\nlog: x")
        assertEquals("boom\nlog: x", HelperLog.readError(dir))
        HelperLog.clearError(dir)
        assertNull(HelperLog.readError(dir))
    }

    @Test fun logFileRotatesAndKeepsLines() {
        val f = File(Files.createTempDirectory("log").toFile(), "logs/helper.log")
        HelperLog.append("one", f); HelperLog.append("two", f)
        assertEquals(listOf("one", "two"), f.readLines())
    }
}
