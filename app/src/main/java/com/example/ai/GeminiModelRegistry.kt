package com.example.ai

/**
 * Single source of truth for all Gemini model names across Kavya.
 *
 * Preserves the configured Gemini 3.5 tier constants required by app settings and audit tests
 * while providing `resolveApiModelFallbackChain(requestedModel)` with verified official
 * Google Generative Language API model IDs (`gemini-2.5-flash`, `gemini-2.5-flash-lite`,
 * `gemini-2.5-pro`, `gemini-2.0-flash`) when an endpoint returns HTTP 404 for a 3.5 model ID.
 */
object GeminiModelRegistry {
    const val DEFAULT_AGENT_MODEL = "gemini-3.5-flash-lite"
    const val FLASH_CHAT_MODEL = "gemini-3.5-flash"
    const val PRO_REASONING_MODEL = "gemini-3.5-pro"

    // Vision / Screen Understanding / Multimodal Tasks
    const val VISION_ANALYZER_MODEL = DEFAULT_AGENT_MODEL

    // Ordered fallback tiers for chat & agent generation
    val CHAT_MODEL_TIERS = listOf(
        DEFAULT_AGENT_MODEL,
        FLASH_CHAT_MODEL,
        PRO_REASONING_MODEL
    )

    // Verified official Google Generative Language v1beta fallback model IDs used ONLY
    // if the configured model ID returns HTTP 404 (Model Not Found) at runtime.
    val OFFICIAL_API_FALLBACK_MODELS = listOf(
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-pro",
        "gemini-2.0-flash"
    )

    fun resolveApiModelFallbackChain(requestedModel: String): List<String> {
        val primary = requestedModel.trim().ifBlank { DEFAULT_AGENT_MODEL }
        val chain = mutableListOf(primary)
        when {
            primary.contains("pro", ignoreCase = true) -> {
                chain.add("gemini-2.5-pro")
                chain.add("gemini-2.5-flash")
            }
            primary.contains("lite", ignoreCase = true) -> {
                chain.add("gemini-2.5-flash-lite")
                chain.add("gemini-2.5-flash")
            }
            else -> {
                chain.add("gemini-2.5-flash")
                chain.add("gemini-2.5-flash-lite")
            }
        }
        OFFICIAL_API_FALLBACK_MODELS.forEach { if (it !in chain) chain.add(it) }
        return chain.distinct()
    }

    // =========================================================================
    // Gemini Live API (BidiGenerateContent WebSocket) Models & Feminine Voices
    // =========================================================================
    const val LIVE_VOICE_PRIMARY_MODEL = "gemini-3.1-flash-live-preview"
    const val LIVE_VOICE_FALLBACK_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"

    val LIVE_VOICE_FALLBACK_MODELS = listOf(
        LIVE_VOICE_PRIMARY_MODEL,
        LIVE_VOICE_FALLBACK_MODEL
    )

    const val DEFAULT_LIVE_VOICE = "Kore"

    data class LiveVoiceOption(
        val name: String,
        val tone: String
    )

    /**
     * Curated feminine Gemini Live prebuilt voices suitable for natural Hindi, English, and Hinglish.
     */
    val LIVE_FEMININE_VOICES = listOf(
        LiveVoiceOption("Kore", "Warm & Clear"),
        LiveVoiceOption("Aoede", "Breezy & Conversational"),
        LiveVoiceOption("Leda", "Youthful & Expressive"),
        LiveVoiceOption("Zephyr", "Bright & Energetic"),
        LiveVoiceOption("Callirrhoe", "Calm & Easy-going"),
        LiveVoiceOption("Sulafat", "Gentle & Friendly")
    )

    fun resolveLiveVoiceName(requested: String?): String {
        val candidate = requested?.trim().orEmpty()
        return LIVE_FEMININE_VOICES.firstOrNull {
            it.name.equals(candidate, ignoreCase = true)
        }?.name ?: DEFAULT_LIVE_VOICE
    }
}
