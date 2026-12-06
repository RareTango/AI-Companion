package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Talks to any OpenAI-compatible chat server running on your own computer: Ollama
 * (http://localhost:11434/v1), llama.cpp's llama-server (http://localhost:8080/v1),
 * LM Studio (http://localhost:1234/v1) and others. Nothing leaves your machine.
 */
class OpenAiCompatBackend(
    private val baseUrl: String,
    private val model: String,
    private val apiKey: String = "",
    private val now: () -> Long = System::currentTimeMillis,
) : LlmBackend {
    override val label = "Local server"
    // Vision depends on the model (e.g. gemma3, llava, qwen2.5vl); the server rejects images otherwise.
    override val supportsImages = true

    private val mapper = ObjectMapper()

    override fun send(req: LlmRequest): Reply {
        val body = mapper.createObjectNode()
        body.put("model", model)
        body.put("max_tokens", req.maxTokens)
        body.put("temperature", req.temperature)
        body.put("stream", false)
        // She answers straight away: "thinking" models (Qwen3, DeepSeek-R1, gpt-oss...) would otherwise
        // spend the whole reply budget reasoning, slowly, and often say nothing. llama-server and vLLM
        // read chat_template_kwargs; Ollama and LM Studio read reasoning_effort.
        val noThinking = baseUrl !in rejectsThinkingOptions
        if (noThinking) {
            body.putObject("chat_template_kwargs").put("enable_thinking", false)
            body.put("reasoning_effort", "none")
        }
        val messages = body.putArray("messages")
        val system = req.system.joinToString("\n\n")
        if (system.isNotBlank()) messages.addObject().put("role", "system").put("content", system)
        for (t in req.turns) {
            val m = messages.addObject().put("role", t.role)
            if (t.image == null) {
                m.put("content", t.text)
            } else {
                val parts = m.putArray("content")
                parts.addObject().put("type", "image_url").putObject("image_url")
                    .put("url", "data:${t.image.mediaType};base64,${t.image.base64}")
                parts.addObject().put("type", "text").put("text", t.text)
            }
        }
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .post(mapper.writeValueAsString(body).toRequestBody(JSON))
            .build()
        val root = try {
            execute(request)
        } catch (e: ServerError) {
            // A server that refuses the options above: remember that and ask again without them.
            if (!noThinking || e.code != 400) throw e
            rejectsThinkingOptions += baseUrl
            return send(req)
        }
        val choice = root.path("choices").path(0)
        val text = ReplyCleaner.clean(choice.path("message").path("content").asText(""))
        val finish = choice.path("finish_reason").asText("stop")
        if (text.isBlank() && choice.path("message").path("reasoning_content").asText("").isNotBlank()) {
            throw IOException(
                "The model spent its whole reply thinking and said nothing. Pick a model without " +
                    "\"thinking\" (e.g. qwen3:4b-instruct, gemma3, llama3.2) or update your model server.",
            )
        }
        val usage = root.path("usage")
        return Reply(
            text = text,
            model = Models.localId(model),
            stopReason = if (finish == "length") "max_tokens" else "end_turn",
            usage = UsageRecord(
                ts = now(), model = Models.localId(model), purpose = req.purpose,
                inputTokens = usage.path("prompt_tokens").asLong(0),
                outputTokens = usage.path("completion_tokens").asLong(0),
                cacheReadTokens = 0, cacheWriteTokens = 0,
            ),
        )
    }

    /** Model names the server offers (Ollama lists everything you've pulled). */
    fun listModels(): List<String> {
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/models")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .get().build()
        return execute(request).path("data").mapNotNull { it.path("id").asText(null) }.sorted()
    }

    private fun execute(request: Request): JsonNode {
        try {
            http.newCall(request).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    val msg = runCatching { mapper.readTree(text).path("error").let { if (it.isTextual) it.asText() else it.path("message").asText() } }
                        .getOrNull().orEmpty().ifBlank { text.take(200) }
                    throw ServerError(res.code, "The local model server answered ${res.code}: $msg")
                }
                return mapper.readTree(text)
            }
        } catch (e: java.net.ConnectException) {
            throw IOException("Can't reach the local model server at $baseUrl. Is Ollama (or your server) running?", e)
        }
    }

    private class ServerError(val code: Int, message: String) : IOException(message)

    companion object {
        /** Servers that answered 400 to the no-thinking options. */
        private val rejectsThinkingOptions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private val JSON = "application/json".toMediaType()
        private val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            // Big models on a CPU can take minutes for one reply.
            .readTimeout(15, TimeUnit.MINUTES)
            .build()
    }
}
