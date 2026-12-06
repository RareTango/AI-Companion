package com.raretango.aicompanion.core

/** A Claude model the app can use, with list prices in US dollars per million tokens. */
data class ModelInfo(
    val id: String,
    val label: String,
    val inputPerM: Double,
    val outputPerM: Double,
    val cacheReadPerM: Double,
    /** Whether the server-side refusal fallback can be requested for this model. */
    val supportsFallback: Boolean,
) {
    /** Writing to the 5-minute prompt cache costs 1.25x the input price. */
    val cacheWritePerM: Double get() = inputPerM * 1.25
}

object Models {
    val OPUS = ModelInfo("claude-opus-5-5", "Claude Opus 5.5 (smartest)", 4.0, 20.0, 0.20, true)
    val SONNET = ModelInfo("claude-sonnet-5-5", "Claude Sonnet 5.5 (balanced)", 2.0, 10.0, 0.10, true)
    val HAIKU = ModelInfo("claude-haiku-5-5", "Claude Haiku 5.5 (cheapest)", 0.10, 0.50, 0.01, false)

    /** Models a refused request can fall back to; only used for pricing what was actually billed. */
    private val FALLBACK_PRICING = listOf(
        ModelInfo("claude-opus-5", "Claude Opus 5", 5.0, 25.0, 0.50, false),
        ModelInfo("claude-opus-4-8", "Claude Opus 4.8", 5.0, 25.0, 0.50, false),
        ModelInfo("claude-sonnet-5", "Claude Sonnet 5", 2.0, 10.0, 0.20, false),
    )

    val SELECTABLE = listOf(OPUS, SONNET, HAIKU)

    /** Offline and PC-borrowed models cost nothing per token. */
    val FREE = ModelInfo("local", "Offline model", 0.0, 0.0, 0.0, false)

    /** Usage records for offline models carry this prefix so they're never priced. */
    fun localId(name: String): String = "local:" + name.substringAfterLast('/').substringAfterLast('\\')

    /** True for models billed by Anthropic. */
    fun isCloud(id: String): Boolean = id.startsWith("claude")

    fun byId(id: String): ModelInfo =
        if (!isCloud(id)) FREE
        else SELECTABLE.firstOrNull { it.id == id }
            ?: FALLBACK_PRICING.firstOrNull { it.id == id }
            ?: SELECTABLE.firstOrNull { id.startsWith(it.id) }
            ?: FALLBACK_PRICING.firstOrNull { id.startsWith(it.id) }
            ?: OPUS
}
