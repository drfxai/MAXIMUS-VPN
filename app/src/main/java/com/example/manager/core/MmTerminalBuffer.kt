package com.example.manager.core

/**
 * A small line-based terminal for the in-app shell: it understands newlines, carriage returns,
 * backspace and tabs, clears the screen on `ESC[2J`, and drops other escape sequences (colors,
 * cursor moves, window titles). Full-screen programs (vim, htop) are not supported; everything a
 * normal shell session prints is.
 */
class MmTerminalBuffer(private val maxLines: Int = 1000) {
    private val done = ArrayDeque<String>()
    private val line = StringBuilder()
    private var cursor = 0
    private var escape = StringBuilder()
    private var state = State.TEXT

    private enum class State { TEXT, ESC, CSI, OSC, OSC_ESC }

    @Synchronized
    fun clear() { done.clear(); line.setLength(0); cursor = 0; state = State.TEXT; escape.setLength(0) }

    @Synchronized
    fun feed(text: String) {
        for (c in text) {
            when (state) {
                State.TEXT -> when (c) {
                    '\u001b' -> { state = State.ESC; escape.setLength(0) }
                    '\n' -> newline()
                    '\r' -> cursor = 0
                    '\b' -> if (cursor > 0) cursor--
                    '\t' -> repeat(8 - cursor % 8) { put(' ') }
                    '\u0007' -> {}
                    else -> if (c >= ' ') put(c)
                }
                State.ESC -> state = when (c) {
                    '[' -> State.CSI
                    ']' -> State.OSC
                    else -> State.TEXT
                }
                State.CSI -> {
                    if (c in '@'..'~') {
                        csi(escape.toString(), c)
                        state = State.TEXT
                    } else if (escape.length < 32) escape.append(c) else state = State.TEXT
                }
                State.OSC -> when (c) {
                    '\u0007' -> state = State.TEXT
                    '\u001b' -> state = State.OSC_ESC
                    else -> {}
                }
                State.OSC_ESC -> state = State.TEXT
            }
        }
    }

    private fun csi(params: String, final: Char) {
        val n = params.trimStart('?').split(';').firstOrNull()?.toIntOrNull()
        when (final) {
            'J' -> if (n == 2 || n == 3) { done.clear(); line.setLength(0); cursor = 0 }
            'K' -> when (n ?: 0) {
                0 -> if (cursor < line.length) line.setLength(cursor)
                1 -> for (i in 0 until minOf(cursor, line.length)) line.setCharAt(i, ' ')
                2 -> { line.setLength(0); cursor = 0 }
            }
            'C' -> cursor = minOf(cursor + (n ?: 1), 500)
            'D' -> cursor = maxOf(0, cursor - (n ?: 1))
            'G' -> cursor = maxOf(0, (n ?: 1) - 1)
            'P' -> { val k = n ?: 1; if (cursor < line.length) line.delete(cursor, minOf(line.length, cursor + k)) }
            else -> {}
        }
    }

    private fun put(c: Char) {
        while (line.length < cursor) line.append(' ')
        if (cursor < line.length) line.setCharAt(cursor, c) else line.append(c)
        cursor++
    }

    private fun newline() {
        done.addLast(line.toString())
        while (done.size > maxLines) done.removeFirst()
        line.setLength(0)
        cursor = 0
    }

    /** All lines, the line being typed last, each passed through [redact]. */
    @Synchronized
    fun lines(redact: (String) -> String = { it }): List<String> = (done + line.toString()).map(redact)
}
