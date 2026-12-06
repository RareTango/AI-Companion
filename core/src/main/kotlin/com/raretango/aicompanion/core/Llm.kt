package com.raretango.aicompanion.core

/** A JPEG (or PNG/WebP) already downscaled for upload. */
class ImageInput(val base64: String, val mediaType: String = "image/jpeg")

class Turn(val role: String, val text: String, val image: ImageInput? = null)

class Reply(
    val text: String,
    val model: String,
    val stopReason: String,
    val usage: UsageRecord,
) {
    val refused: Boolean get() = stopReason == "refusal"
    val truncated: Boolean get() = stopReason == "max_tokens"
}

/** One request to whichever brain is in use. */
class LlmRequest(
    val model: String,
    val system: List<String>,
    val turns: List<Turn>,
    val maxTokens: Long,
    val effort: String = "low",
    val purpose: String = "chat",
    val useFallback: Boolean = false,
    val temperature: Double = 0.8,
    /** Called with the reply so far while it is being written (local models stream). */
    val onPartial: ((String) -> Unit)? = null,
)

/** Something that writes replies: Claude, a model on this device, or the PC. */
interface LlmBackend {
    val label: String
    val supportsImages: Boolean
    fun send(req: LlmRequest): Reply
}

/**
 * The brain in use: the backend and model for chatting, and the one for background jobs
 * (learning memories, reflecting on feelings, summarising).
 */
class Brain(
    val kind: String,
    val chat: LlmBackend,
    val chatModel: String,
    val background: LlmBackend,
    val backgroundModel: String,
    /** Why this brain can't be used yet, e.g. "Add your API key", or null when ready. */
    val notReady: String? = null,
) {
    val ready: Boolean get() = notReady == null
    val cloud: Boolean get() = kind == Brains.CLAUDE
}

object Brains {
    const val CLAUDE = "claude"
    /** A model running on this device (llama.cpp on the phone, a local server on the PC). */
    const val LOCAL = "local"
    /** The phone borrows the PC's brain over Wi-Fi. */
    const val PC = "pc"

    /** A backend that always fails with [message]; used when a brain isn't set up. */
    fun unavailable(message: String): LlmBackend = object : LlmBackend {
        override val label = "Not set up"
        override val supportsImages = false
        override fun send(req: LlmRequest): Reply = throw IllegalStateException(message)
    }

    fun claude(s: CompanionSettings, service: ClaudeService): Brain {
        val backend = ClaudeBackend(service) { s.apiKey }
        return Brain(
            CLAUDE, backend, s.chatModel, backend, s.memoryModel,
            notReady = if (s.apiKey.isBlank()) "Add your Anthropic API key in Settings, or switch to an offline brain." else null,
        )
    }
}

/** Removes hidden reasoning that some local models print, e.g. <think>...</think>. */
object ReplyCleaner {
    private val THINK = Regex("(?s)<think>.*?</think>")
    private val OPEN_THINK = Regex("(?s)^\\s*<think>.*")

    fun clean(text: String, companionName: String = ""): String {
        var t = THINK.replace(text, "")
        // A model that ran out of tokens while still "thinking" leaves an unclosed tag.
        if (OPEN_THINK.matches(t)) t = ""
        t = t.trim()
        // Small models sometimes start with their own name, like a script.
        if (companionName.isNotBlank()) {
            t = t.removePrefix("$companionName:").removePrefix("**$companionName:**").trim()
        }
        return t
    }
}
