package com.raretango.aicompanion.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class BudgetExceededException(message: String) : Exception(message)

class ChatResult(
    val userMessage: ChatMessage,
    val reply: ChatMessage,
    val notice: String?,
)

/**
 * Builds each request, calls Claude, and keeps long-term memory up to date.
 *
 * Token-saving design:
 *  - The persona and every earlier turn are replayed byte-for-byte (append-only), so the
 *    automatic prompt cache serves them at ~10% of the input price.
 *  - Only a few relevant memories are injected, chosen locally, and never twice while they
 *    are still visible in the conversation.
 *  - Photos are sent once; later turns replay a short placeholder instead of the image.
 *  - Old turns are folded into a short summary by a small model instead of growing forever.
 *  - Learning runs in batches every few messages on the small model.
 *  - Low effort and short replies by default.
 */
class CompanionEngine(
    private val store: CompanionStore,
    private val service: ClaudeService,
    private val settings: () -> CompanionSettings,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    companion object {
        const val KEY_SUMMARY = "summary"
        const val KEY_LAST_LEARNED = "last_learned_message_id"
        const val PHOTO_PLACEHOLDER = "[The user shared a photo here; you already saw it and replied.]"
    }

    fun budget(): BudgetStatus {
        val s = settings()
        val weekStart = UsagePeriods.startOfWeek(zone(), Instant.ofEpochMilli(now()))
        val dayStart = UsagePeriods.startOfToday(zone(), Instant.ofEpochMilli(now()))
        val week = store.usageSince(minOf(weekStart, dayStart))
        return BudgetStatus(
            today = UsageTotals.of(week.filter { it.ts >= dayStart }),
            week = UsageTotals.of(week.filter { it.ts >= weekStart }),
            dailyTokenLimit = s.dailyTokenLimit,
            weeklyTokenLimit = s.weeklyTokenLimit,
            dailyCostLimit = s.dailyCostLimit,
            weeklyCostLimit = s.weeklyCostLimit,
        )
    }

    private fun timeLabel(ts: Long): String =
        DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", Locale.US).format(Instant.ofEpochMilli(ts).atZone(zone()))

    fun systemBlocks(s: CompanionSettings): List<String> {
        val summary = store.getValue(KEY_SUMMARY).orEmpty()
        return listOfNotNull(Prompts.persona(s), summary.takeIf { it.isNotBlank() }?.let { Prompts.summaryBlock(it) })
    }

    /** Sends one message and stores both sides. Throws on network/API errors. */
    fun chat(userText: String, image: ImageInput?, imagePath: String?): ChatResult {
        val s = settings()
        val budget = budget()
        var notice: String? = null
        if (budget.dailyOver || budget.weeklyOver) {
            val which = if (budget.dailyOver) "daily" else "weekly"
            if (s.hardStop) throw BudgetExceededException("Your $which usage limit is reached. Raise it in Settings > Usage limits, or wait for it to reset.")
            notice = "Heads up: you're over your $which usage limit."
        }

        val ts = now()
        val history = store.contextMessages()
        val shown = history.flatMap { it.memoryIds }.toSet()
        val memories = MemoryEngine.select(
            memories = store.allMemories(),
            query = userText,
            alreadyShown = shown,
            limit = s.memoriesPerMessage,
            conversationStart = history.isEmpty(),
            now = ts,
        )
        val text = userText.ifBlank { if (image != null) "(sent you a photo)" else "" }
        val apiText = buildString {
            append("<context>\ntime: ").append(timeLabel(ts))
            if (memories.isNotEmpty()) {
                append("\nmemories:")
                memories.forEach { append("\n- ").append(it.text) }
            }
            append("\n</context>\n")
            append(text)
        }

        val turns = ArrayList<Turn>()
        for (m in history) {
            val t = if (m.role == "user" && m.imagePath != null) PHOTO_PLACEHOLDER + "\n" + m.apiText else m.apiText
            // Roles must alternate; merge accidental repeats instead of failing.
            if (turns.isNotEmpty() && turns.last().role == m.role) {
                val prev = turns.removeAt(turns.size - 1)
                turns.add(Turn(m.role, prev.text + "\n\n" + t))
            } else {
                turns.add(Turn(m.role, t))
            }
        }
        if (turns.isNotEmpty() && turns.last().role == "user") turns.add(Turn("assistant", "[neutral] ..."))
        turns.add(Turn("user", apiText, image))

        val reply = service.send(
            apiKey = s.apiKey,
            model = s.chatModel,
            system = systemBlocks(s),
            turns = turns,
            maxTokens = s.maxReplyTokens,
            effort = s.effort,
            purpose = "chat",
            useFallback = s.useFallback,
            now = now,
        )
        store.recordUsage(reply.usage)

        val raw = when {
            reply.refused -> "[sad] Sorry, I can't help with that one."
            reply.text.isBlank() -> "[thinking] Hmm, I lost my words there. Could you say that again?"
            else -> reply.text
        }
        val (expression, display) = MemoryEngine.splitExpression(raw)
        val apiReply = "[$expression] $display" + if (reply.truncated) " …" else ""

        val userMsg = ChatMessage(
            role = "user", displayText = userText, apiText = apiText, imagePath = imagePath, ts = ts,
            memoryIds = memories.map { it.id },
        )
        val userId = store.addMessage(userMsg)
        val botMsg = ChatMessage(
            role = "assistant", displayText = display + if (reply.truncated) " …" else "",
            apiText = apiReply, ts = now(), expression = expression,
        )
        val botId = store.addMessage(botMsg)
        if (memories.isNotEmpty()) store.touchMemories(memories.map { it.id }, ts)
        if (reply.model != s.chatModel && notice == null) {
            notice = "That reply came from ${reply.model} (automatic fallback)."
        }
        return ChatResult(userMsg.copy(id = userId), botMsg.copy(id = botId), notice)
    }

    private fun transcript(messages: List<ChatMessage>, s: CompanionSettings): String =
        messages.joinToString("\n") { m ->
            val who = if (m.role == "user") (s.userName.ifBlank { "User" }) else s.companionName
            val photo = if (m.imagePath != null) " [shared a photo]" else ""
            "[${timeLabel(m.ts)}] $who:$photo ${m.displayText}"
        }

    /** Learns from new messages. Returns how many memories changed. */
    fun learn(force: Boolean = false): Int {
        val s = settings()
        if (s.apiKey.isBlank()) return 0
        val lastId = store.getValue(KEY_LAST_LEARNED)?.toLongOrNull() ?: 0L
        val fresh = store.messagesAfter(lastId)
        val userCount = fresh.count { it.role == "user" }
        if (userCount == 0 || (!force && userCount < s.learnEvery)) return 0

        val existing = store.allMemories()
            .sortedWith(compareByDescending<Memory> { it.importance }.thenByDescending { maxOf(it.lastUsed, it.created) })
            .take(60)
        val reply = service.send(
            apiKey = s.apiKey,
            model = s.memoryModel,
            system = emptyList(),
            turns = listOf(Turn("user", Prompts.extraction(s.companionName, existing, transcript(fresh, s)))),
            maxTokens = 2048,
            effort = "low",
            purpose = "memory",
            useFallback = false,
            now = now,
        )
        store.recordUsage(reply.usage)
        val ex = MemoryEngine.parseExtraction(reply.text)
        val known = existing.associateBy { it.id }
        val existingTexts = store.allMemories().map { it.text.lowercase() }.toHashSet()
        var changed = 0
        ex.add.forEach { (text, cat, imp) ->
            if (existingTexts.add(text.lowercase())) { store.addMemory(text, cat, imp); changed++ }
        }
        ex.update.forEach { (id, text, imp) -> if (id in known) { store.updateMemory(id, text, imp); changed++ } }
        ex.forget.forEach { id -> if (id in known) { store.deleteMemory(id); changed++ } }
        store.setValue(KEY_LAST_LEARNED, fresh.last().id.toString())
        return changed
    }

    /** Folds older turns into the running summary once the conversation gets long. */
    fun compactIfNeeded(): Boolean {
        val s = settings()
        if (s.apiKey.isBlank()) return false
        val context = store.contextMessages()
        if (context.size <= s.historyLimit) return false
        var cut = (context.size - s.keepRecent).coerceAtLeast(2)
        // The kept part must start with a user message.
        while (cut < context.size && context[cut].role != "user") cut++
        if (cut >= context.size) return false
        val old = context.subList(0, cut)

        // Make sure nothing is forgotten before it leaves the window.
        val lastLearned = store.getValue(KEY_LAST_LEARNED)?.toLongOrNull() ?: 0L
        if (lastLearned < old.last().id) learn(force = true)

        val previous = store.getValue(KEY_SUMMARY).orEmpty()
        val reply = service.send(
            apiKey = s.apiKey,
            model = s.memoryModel,
            system = emptyList(),
            turns = listOf(Turn("user", Prompts.summarize(s.companionName, previous, transcript(old, s)))),
            maxTokens = 1024,
            effort = "low",
            purpose = "summary",
            useFallback = false,
            now = now,
        )
        store.recordUsage(reply.usage)
        if (reply.text.isBlank()) return false
        store.setValue(KEY_SUMMARY, reply.text.trim())
        store.markOutOfContext(old.map { it.id })
        return true
    }

    /** Background upkeep after each exchange. */
    fun maintain() {
        learn()
        compactIfNeeded()
    }
}
