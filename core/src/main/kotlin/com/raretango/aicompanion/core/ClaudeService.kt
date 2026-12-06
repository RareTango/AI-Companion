package com.raretango.aicompanion.core

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.BadRequestException
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams

/** Thin wrapper over the Anthropic Java SDK (beta endpoint, for the refusal fallback). */
class ClaudeService {
    private var client: AnthropicClient? = null
    private var clientKey: String? = null
    /** Flipped off for the session if the API ever rejects the fallback parameter. */
    private var fallbackAccepted = true

    @Synchronized
    private fun client(apiKey: String): AnthropicClient {
        val existing = client
        if (existing != null && clientKey == apiKey) return existing
        existing?.close()
        return AnthropicOkHttpClient.builder().apiKey(apiKey).maxRetries(2).build().also {
            client = it
            clientKey = apiKey
        }
    }

    fun send(
        apiKey: String,
        model: String,
        system: List<String>,
        turns: List<Turn>,
        maxTokens: Long,
        effort: String,
        purpose: String,
        useFallback: Boolean,
        now: () -> Long = System::currentTimeMillis,
    ): Reply {
        require(apiKey.isNotBlank()) { "Add your Anthropic API key in Settings first." }
        val wantFallback = useFallback && fallbackAccepted && Models.byId(model).supportsFallback
        val params = buildParams(model, system, turns, maxTokens, effort, wantFallback)
        val message = try {
            client(apiKey).beta().messages().create(params)
        } catch (e: BadRequestException) {
            if (wantFallback && (e.message ?: "").contains("fallback", ignoreCase = true)) {
                fallbackAccepted = false
                client(apiKey).beta().messages().create(buildParams(model, system, turns, maxTokens, effort, false))
            } else {
                throw e
            }
        }
        val text = message.content().mapNotNull { block -> block.text().map { it.text() }.orElse(null) }
            .joinToString("")
        val usedModel = message.model().asString()
        val u = message.usage()
        return Reply(
            text = text,
            model = usedModel,
            stopReason = message.stopReason().map { it.asString() }.orElse("end_turn"),
            usage = UsageRecord(
                ts = now(),
                model = usedModel,
                purpose = purpose,
                inputTokens = u.inputTokens(),
                outputTokens = u.outputTokens(),
                cacheReadTokens = u.cacheReadInputTokens().orElse(0L),
                cacheWriteTokens = u.cacheCreationInputTokens().orElse(0L),
            ),
        )
    }

    private fun buildParams(
        model: String,
        system: List<String>,
        turns: List<Turn>,
        maxTokens: Long,
        effort: String,
        fallback: Boolean,
    ): MessageCreateParams {
        val b = MessageCreateParams.builder()
            .model(model)
            .maxTokens(maxTokens)
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(effort)).build())
            // Automatic prompt caching: the stable prefix (persona + earlier turns) is billed at ~10%.
            .cacheControl(BetaCacheControlEphemeral.builder().build())
        if (system.isNotEmpty()) {
            b.systemOfBetaTextBlockParams(system.map { BetaTextBlockParam.builder().text(it).build() })
        }
        for (t in turns) {
            if (t.role == "assistant") {
                b.addAssistantMessage(t.text)
            } else if (t.image == null) {
                b.addUserMessage(t.text)
            } else {
                val image = BetaImageBlockParam.builder()
                    .source(
                        BetaBase64ImageSource.builder()
                            .data(t.image.base64)
                            .mediaType(BetaBase64ImageSource.MediaType.of(t.image.mediaType))
                            .build(),
                    )
                    .build()
                b.addUserMessageOfContentBlockParams(
                    listOf(BetaContentBlockParam.ofImage(image), BetaContentBlockParam.ofText(t.text)),
                )
            }
        }
        if (fallback) {
            // If a safety classifier declines, the server retries on a suitable fallback model.
            b.addBeta("server-side-fallback-2026-07-01")
            b.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
        }
        return b.build()
    }
}

/** Claude as a [LlmBackend]. */
class ClaudeBackend(private val service: ClaudeService, private val apiKey: () -> String) : LlmBackend {
    override val label = "Claude"
    override val supportsImages = true
    override fun send(req: LlmRequest): Reply = service.send(
        apiKey = apiKey(),
        model = req.model,
        system = req.system,
        turns = req.turns,
        maxTokens = req.maxTokens,
        effort = req.effort,
        purpose = req.purpose,
        useFallback = req.useFallback,
    )
}
