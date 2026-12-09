package com.example.vpn.antisanction

import org.json.JSONArray

/**
 * The AI services "رفع تحریم سریع" (AntiSanctionChain) carries through its clean exit, and the countries those services
 * refuse. Phase 1 ships these lists in the APK. A remotely updated list is Phase 2 and must be signature-checked the
 * way update.json is before it replaces anything here.
 *
 * Every entry is an Xray `domain:` rule (the name and all its subdomains). The session routes these names to the exit
 * and nothing else, so the user's 50 GB FreeSocks quota is spent on AI only.
 */
object AiServices {
    /** Name suffixes of the AI services and the sign-in / anti-bot hosts their pages need from the same exit. */
    val DOMAIN_SUFFIXES: List<String> = listOf(
        // OpenAI / ChatGPT / Sora
        "chatgpt.com", "openai.com", "oaistatic.com", "oaiusercontent.com", "chat.com", "sora.com",
        "openaiapi-site.azureedge.net", "openaicom.imgix.net",
        // Anthropic / Claude
        "claude.ai", "claude.com", "anthropic.com", "claudeusercontent.com",
        // Google Gemini / AI Studio / NotebookLM (not all of google.com: only the AI front ends and their APIs)
        "gemini.google.com", "aistudio.google.com", "notebooklm.google.com", "makersuite.google.com", "bard.google.com",
        "generativelanguage.googleapis.com", "alkalimakersuite-pa.clients6.google.com", "robinfrontend-pa.googleapis.com",
        "proactivebackend-pa.googleapis.com", "geminiweb-pa.googleapis.com", "aisandbox-pa.googleapis.com",
        // Microsoft Copilot
        "copilot.microsoft.com", "sydney.bing.com", "edgeservices.bing.com", "githubcopilot.com",
        "copilot-proxy.githubusercontent.com", "api.githubcopilot.com",
        // Perplexity, xAI, Mistral, Meta AI and other assistants commonly refused to Iranian addresses
        "perplexity.ai", "pplx.ai", "grok.com", "x.ai", "mistral.ai", "meta.ai", "poe.com", "character.ai",
        "huggingface.co", "hf.co", "cursor.com", "cursor.sh", "cursorapi.com", "openrouter.ai", "groq.com",
        "elevenlabs.io", "suno.com", "midjourney.com", "runwayml.com", "deepl.com",
        // Anti-bot and telemetry hosts the sign-in pages check from the same address (a mismatch breaks the login)
        "challenges.cloudflare.com", "hcaptcha.com", "arkoselabs.com", "statsigapi.net", "featuregates.org",
        "featureassets.org", "prodregistryv2.org", "intercom.io", "intercomcdn.com"
    )

    /** The same list as Xray rule entries. */
    fun xrayDomains(): JSONArray = JSONArray().also { a -> DOMAIN_SUFFIXES.forEach { a.put("domain:$it") } }

    /** Android packages of the AI apps (shown in the wizard; Phase 2 may route them per app). */
    val APP_PACKAGES: List<String> = listOf(
        "com.openai.chatgpt", "com.anthropic.claude", "com.google.android.apps.bard", "com.microsoft.copilot",
        "ai.perplexity.app.android", "ai.x.grok", "ai.mistral.chat", "com.poe.android", "ai.character.app"
    )

    /** Whether [host] is one of the AI services (or a subdomain of one). Pure. */
    fun matches(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        return DOMAIN_SUFFIXES.any { h == it || h.endsWith(".$it") }
    }

    /**
     * Countries whose addresses ChatGPT / Claude / Gemini refuse (sanctions or "unsupported region"), by ISO code. An
     * exit in one of them is not a clean exit. Iran is here too; [AiTrace] also names it on its own.
     */
    val UNSUPPORTED_COUNTRIES: Set<String> = setOf("IR", "CN", "HK", "MO", "RU", "BY", "KP", "SY", "CU")
}
