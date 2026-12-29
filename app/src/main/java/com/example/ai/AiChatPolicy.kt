package com.example.ai

import java.util.Locale

/**
 * Pure rules of the AI Agent chat, shared with the tests: what goes to the model, how big an attached photo is sent,
 * which attachments are refused, how long the on-screen history grows and which voice reads a reply.
 */
object AiChatPolicy {
    /** Earlier turns sent with a question (user and assistant messages together). */
    const val HISTORY_TURNS = 8
    /** Messages kept on screen; older ones are dropped (the welcome stays). */
    const val MAX_MESSAGES = 120
    /** Messages that keep their photo in memory; older photos are released. */
    const val KEEP_IMAGES = 6
    /** Longest side of a photo sent to a model, in pixels. */
    const val MAX_IMAGE_SIDE = 1280
    /** Characters of an attached text file sent to a model. */
    const val MAX_FILE_CHARS = 15_000

    /**
     * The earlier turns a question carries: no welcome or other local-only notes, no error replies (a model must not
     * learn from "❌ Connection error"), no blank messages; the last [HISTORY_TURNS] of what is left.
     */
    fun history(messages: List<ChatMessage>, turns: Int = HISTORY_TURNS): List<ChatMessage> =
        messages.filter { it.sender != MessageSender.SYSTEM && !it.localOnly && !it.isError && it.text.isNotBlank() }.takeLast(turns)

    /** Keeps the screen's history bounded: the first message (the welcome) plus the newest, older photos released. */
    fun trim(messages: List<ChatMessage>, max: Int = MAX_MESSAGES, keepImages: Int = KEEP_IMAGES): List<ChatMessage> {
        val kept = if (messages.size <= max) messages else listOf(messages.first()) + messages.takeLast(max - 1)
        val firstWithImage = kept.size - keepImages
        return kept.mapIndexed { i, m -> if (i < firstWithImage && m.imageBitmap != null) m.copy(imageBitmap = null) else m }
    }

    /** BitmapFactory's inSampleSize for a [width] x [height] photo: the largest power of two that keeps the long side at least [maxSide]. */
    fun sampleSize(width: Int, height: Int, maxSide: Int = MAX_IMAGE_SIDE): Int {
        var sample = 1
        val long = maxOf(width, height)
        while (long / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    /** The size a decoded photo is scaled to before it is sent: the long side at most [maxSide], aspect kept. */
    fun scaledSize(width: Int, height: Int, maxSide: Int = MAX_IMAGE_SIDE): Pair<Int, Int> {
        val long = maxOf(width, height)
        if (long <= maxSide || long <= 0) return width to height
        val f = maxSide.toDouble() / long
        return maxOf(1, Math.round(width * f).toInt()) to maxOf(1, Math.round(height * f).toInt())
    }

    /** Text that is really a binary file (an image, an APK, a PDF): NUL bytes or many control characters. */
    fun looksBinary(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.indexOf('\u0000') >= 0) return true
        val sample = text.take(4000)
        val control = sample.count { it.code < 32 && it != '\n' && it != '\r' && it != '\t' } + sample.count { it == '\uFFFD' }
        return control > sample.length / 10
    }

    /** The voice for a reply: Persian for Arabic-script text, Russian for Cyrillic, otherwise US English. */
    fun speechLocale(text: String): Locale {
        var arabic = 0
        var cyrillic = 0
        var latin = 0
        for (ch in text) {
            when (Character.UnicodeBlock.of(ch)) {
                Character.UnicodeBlock.ARABIC, Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A,
                Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B -> arabic++
                Character.UnicodeBlock.CYRILLIC -> cyrillic++
                Character.UnicodeBlock.BASIC_LATIN -> if (ch.isLetter()) latin++
                else -> Unit
            }
        }
        return when {
            arabic > latin && arabic >= cyrillic -> Locale("fa", "IR")
            cyrillic > latin -> Locale("ru", "RU")
            else -> Locale.US
        }
    }
}
