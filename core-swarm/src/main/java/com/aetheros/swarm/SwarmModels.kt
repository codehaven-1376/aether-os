package com.aetheros.swarm

/**
 * Free-tier / OpenAI-compatible chat providers. Every endpoint speaks the
 * OpenAI `POST /chat/completions` shape, so one client serves all of them.
 * The user supplies their own API key per provider (see [SwarmClient]);
 * no key is bundled with the app.
 */
enum class SwarmProvider(
    val displayName: String,
    val defaultModel: String,
    val endpoint: String,
) {
    OPENROUTER(
        "OpenRouter",
        "meta-llama/llama-3.3-70b-instruct:free",
        "https://openrouter.ai/api/v1/chat/completions",
    ),
    GROQ(
        "Groq",
        "llama-3.3-70b-versatile",
        "https://api.groq.com/openai/v1/chat/completions",
    ),
    GEMINI(
        "Gemini",
        "gemini-2.0-flash",
        "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
    ),
    DEEPSEEK(
        "DeepSeek",
        "deepseek-chat",
        "https://api.deepseek.com/chat/completions",
    ),
    QWEN(
        "Qwen",
        "qwen-plus",
        "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
    ),
}

data class SwarmRequest(
    val provider: SwarmProvider,
    val model: String = provider.defaultModel,
    val prompt: String,
    val systemPrompt: String = "You are a helpful assistant.",
)

/**
 * Result of one provider call. On failure [text] is empty and [error]
 * carries an honest, human-readable reason; on success [error] is null.
 * [latencyMs] is the measured round-trip (0-ish for instant local failures
 * such as a missing key).
 */
data class SwarmResponse(
    val provider: SwarmProvider,
    val text: String,
    val latencyMs: Long,
    val error: String? = null,
)
