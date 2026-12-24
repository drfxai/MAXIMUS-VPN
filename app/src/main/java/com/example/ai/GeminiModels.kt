package com.example.ai

/**
 * Gemini models offered in the AI Agent dialog as quick picks. Only display data: the gateway discovers the
 * provider's real models, and any picked id that the provider no longer has is skipped by the router.
 */
object GeminiModelCatalog {
    const val GEMINI_2_5_FLASH = "gemini-2.5-flash"
    const val GEMINI_3_8_FLASH = "gemini-3.8-flash"
    const val GEMINI_3_7_FLASH = "gemini-3.7-flash"
    const val GEMINI_3_5_FLASH = "gemini-3.5-flash"
    const val GEMINI_3_1_PRO = "gemini-3.1-pro-preview"
    const val GEMINI_2_5_FLASH_IMAGE = "gemini-2.5-flash-image"

    val AVAILABLE_MODELS = listOf(
        ModelInfo(
            id = GEMINI_3_8_FLASH,
            displayName = "Gemini 3.8 Flash",
            badge = "Newest",
            description = "Latest Flash model: the sharpest live diagnostics and fastest answers for co-pilot actions.",
            speed = 5,
            reasoning = 4
        ),
        ModelInfo(
            id = GEMINI_3_7_FLASH,
            displayName = "Gemini 3.7 Flash",
            badge = "Fast",
            description = "Quick, low-cost replies with strong reasoning for everyday tuning and troubleshooting.",
            speed = 5,
            reasoning = 3
        ),
        ModelInfo(
            id = GEMINI_3_5_FLASH,
            displayName = "Gemini 3.5 Flash",
            badge = "Default",
            description = "State-of-the-art reasoning for complex network and multi-turn autonomous co-pilot operations.",
            speed = 4,
            reasoning = 4
        ),
        ModelInfo(
            id = GEMINI_2_5_FLASH,
            displayName = "Gemini 2.5 Flash",
            badge = "Stable",
            description = "High speed, low latency, ideal for live diagnostics, settings modification, and real-time chat.",
            speed = 4,
            reasoning = 2
        ),
        ModelInfo(
            id = GEMINI_3_1_PRO,
            displayName = "Gemini 3.1 Pro",
            badge = "Deep Reasoning",
            description = "Advanced network reasoning, complex censorship diagnosis, and DPI analysis.",
            speed = 2,
            reasoning = 5,
            isPro = true
        )
    )
}

data class ModelInfo(
    val id: String,
    val displayName: String,
    val badge: String,
    val description: String,
    /** Relative 1-5 scores shown in the model picker. */
    val speed: Int = 3,
    val reasoning: Int = 3,
    val isPro: Boolean = false
)

/**
 * Usage guides on the AI Agent's Modes tab. The AI is read-only: picking one asks it which settings suit the use
 * and how to change them by hand; nothing is applied. [displayName]/[description] stay English for logs.
 */
enum class UsageMode(
    val id: String,
    val displayName: String,
    val emoji: String,
    val description: String,
    @androidx.annotation.StringRes val nameRes: Int,
    @androidx.annotation.StringRes val descriptionRes: Int
) {
    GAMING("gaming", "Gaming", "🎮", "Low ping and stable UDP", com.example.R.string.ai_mode_gaming, com.example.R.string.ai_mode_gaming_desc),
    STREAMING("streaming", "Streaming", "🎬", "Steady high bitrate video", com.example.R.string.ai_mode_streaming, com.example.R.string.ai_mode_streaming_desc),
    AI_TASKS("ai_tasks", "AI services", "🤖", "Reaching AI services reliably", com.example.R.string.ai_mode_ai, com.example.R.string.ai_mode_ai_desc),
    YOUTUBE("youtube", "YouTube", "📺", "Smooth YouTube playback", com.example.R.string.ai_mode_youtube, com.example.R.string.ai_mode_youtube_desc),
    DOWNLOADING("downloading", "Downloading", "⚡", "Large downloads without stalls", com.example.R.string.ai_mode_download, com.example.R.string.ai_mode_download_desc)
}
