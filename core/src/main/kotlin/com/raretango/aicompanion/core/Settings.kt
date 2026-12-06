package com.raretango.aicompanion.core

/** User-tunable settings. Defaults favour low token use. */
data class CompanionSettings(
    /** Which brain writes her replies: claude | local | pc (see [Brains]). */
    val brain: String = Brains.CLAUDE,
    val apiKey: String = "",
    val companionName: String = "Aiko",
    val userName: String = "",
    val chatModel: String = Models.OPUS.id,
    /** Background memory extraction and summaries: small, frequent jobs. */
    val memoryModel: String = Models.HAIKU.id,
    /** low | medium | high. Low keeps hidden thinking (billed as output) short. */
    val effort: String = "low",
    /** short | medium | long: how long her replies should be. */
    val replyLength: String = "short",
    val maxReplyTokens: Long = 2048,
    /** When the live conversation passes this many messages, older ones get summarised. */
    val historyLimit: Int = 30,
    /** How many recent messages stay word-for-word after summarising. */
    val keepRecent: Int = 12,
    /** Learn new memories after this many of your messages. */
    val learnEvery: Int = 6,
    val memoriesPerMessage: Int = 5,
    val imageMaxSide: Int = 768,
    val dailyTokenLimit: Long = 0,
    val weeklyTokenLimit: Long = 0,
    val dailyCostLimit: Double = 0.0,
    val weeklyCostLimit: Double = 0.0,
    /** Refuse to send when a limit is reached (otherwise only warn). */
    val hardStop: Boolean = false,
    val useFallback: Boolean = true,

    // ---- Offline brain ----
    /** Phone: path of the imported .gguf file. PC: the model's name on the local server (e.g. "aiko" in Ollama). */
    val localModel: String = "",
    /** PC only: an OpenAI-compatible server on this computer, e.g. Ollama. */
    val localServerUrl: String = "http://localhost:11434/v1",
    /** Phone only: how many tokens the on-phone model can see at once. */
    val localContext: Int = 4096,
    /** Higher = more varied and playful, lower = more predictable. */
    val temperature: Double = 0.8,

    // ---- PC link ----
    /** The PC client's address on your Wi-Fi, e.g. 192.168.1.20:8765. */
    val pcAddress: String = "",
    /** The pairing code shown in the PC client. */
    val pcToken: String = "",
    /** Sync with the PC automatically when the app opens and after she learns something. */
    val autoSync: Boolean = true,
)
