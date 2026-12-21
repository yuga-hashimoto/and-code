package com.yugahashimoto.andcode.feature.settings

/** An OpenAI-compatible service that can be picked with one tap. */
internal data class MemoryProviderPreset(
    val name: String,
    val baseUrl: String,
)

internal val MEMORY_PROVIDER_PRESETS =
    listOf(
        MemoryProviderPreset("Groq", "https://api.groq.com/openai/v1"),
        MemoryProviderPreset("OpenRouter", "https://openrouter.ai/api/v1"),
        MemoryProviderPreset("Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai"),
        MemoryProviderPreset("Cerebras", "https://api.cerebras.ai/v1"),
        MemoryProviderPreset("Mistral", "https://api.mistral.ai/v1"),
    )
