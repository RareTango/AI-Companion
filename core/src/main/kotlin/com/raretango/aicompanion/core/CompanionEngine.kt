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
 * Builds each request, asks the brain (Claude, an offline model, or the PC), and keeps
 * long-term memory, feelings and personality up to date.
 *
 * Token-saving design (matters for Claude; also speeds up offline models, which reuse the
 * unchanged start of the prompt):
 *  - The persona and every earlier turn are replayed byte-for-byte (append-only), so the
 *    prompt cache serves them at ~10% of the input price.
 *  - Mood, time and a few relevant memories go in a small per-message context block, chosen
 *    locally and never repeated while still visible in the conversation.
 *  - Photos are sent once; later turns replay a short placeholder instead of the image.
 *  - Old turns are folded into a short summary instead of growing forever.
 *  - Learning runs in batches every few messages on the background model.
 */
class CompanionEngine(
    private val store: CompanionStore,
    private val brain: (CompanionSettings) -> Brain,
    private val settings: () -> CompanionSettings,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    companion object {
        const val PHOTO_PLACEHOLDER = "[The user shared a photo here; you already saw it and replied.]"
    }

    // ------------------------------------------------------------------ state

    fun personality(): Personality = Personalities.fromJson(store.getValue(Keys.PERSONALITY))

    fun savePersonality(p: Personality) = store.setValue(Keys.PERSONALITY, Personalities.toJson(p.copy(updated = now())))

    /** Her feelings as of right now (time passing is applied, nothing is saved). */
    fun emotion(): EmotionState = Emotions.decay(Emotions.fromJson(store.getValue(Keys.EMOTION)), now(), zone())

    private fun saveEmotion(e: EmotionState) = store.setValue(Keys.EMOTION, Emotions.toJson(e))

    /** Takes something off her mind (from the Feelings screen). */
    fun dismissConcern(id: String) = saveEmotion(Emotions.dropConcern(emotion(), id))

    fun budget(): BudgetStatus {
        val s = settings()
        val weekStart = UsagePeriods.startOfWeek(zone(), Instant.ofEpochMilli(now()))
        val dayStart = UsagePeriods.startOfToday(zone(), Instant.ofEpochMilli(now()))
        // Limits are about money: only Claude counts, offline models are free.
        val week = store.usageSince(minOf(weekStart, dayStart)).filter { Models.isCloud(it.model) }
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

    fun systemBlocks(s: CompanionSettings, p: Personality = personality()): List<String> {
        val summary = store.getValue(Keys.SUMMARY).orEmpty()
        return listOfNotNull(Prompts.persona(s, p), summary.takeIf { it.isNotBlank() }?.let { Prompts.summaryBlock(it) })
    }

    private fun record(r: Reply) {
        if (r.usage.totalTokens > 0) store.recordUsage(r.usage)
    }

    // ------------------------------------------------------------------ chat

    /**
     * Sends one message and stores both sides. Throws on network/model errors.
     * [onPartial] receives the reply as it's written, when the brain streams.
     */
    fun chat(userText: String, image: ImageInput?, imagePath: String?, onPartial: ((String) -> Unit)? = null): ChatResult {
        val s = settings()
        val b = brain(s)
        b.notReady?.let { throw IllegalStateException(it) }
        var notice: String? = null
        if (b.cloud) {
            val budget = budget()
            if (budget.dailyOver || budget.weeklyOver) {
                val which = if (budget.dailyOver) "daily" else "weekly"
                if (s.hardStop) throw BudgetExceededException("Your $which usage limit is reached. Raise it in Settings > Usage limits, switch to an offline brain, or wait for it to reset.")
                notice = "Heads up: you're over your $which usage limit."
            }
        }

        val ts = now()
        val p = personality()
        val before = emotion()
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
        val canSee = image != null && b.chat.supportsImages
        val apiText = buildString {
            append("<context>\ntime: ").append(timeLabel(ts))
            append("\n").append(Emotions.describe(before, p.relationship, ts))
            if (memories.isNotEmpty()) {
                append("\nmemories:")
                memories.forEach { append("\n- ").append(it.text) }
            }
            append("\n</context>\n")
            if (image != null && !canSee) append(Prompts.NO_VISION_NOTE).append("\n")
            append(text)
        }

        val turns = ArrayList<Turn>()
        for (m in history) {
            val t = if (m.role == "user" && m.imagePath != null && !m.apiText.contains(Prompts.NO_VISION_NOTE)) PHOTO_PLACEHOLDER + "\n" + m.apiText else m.apiText
            // Roles must alternate; merge accidental repeats instead of failing.
            if (turns.isNotEmpty() && turns.last().role == m.role) {
                val prev = turns.removeAt(turns.size - 1)
                turns.add(Turn(m.role, prev.text + "\n\n" + t))
            } else {
                turns.add(Turn(m.role, t))
            }
        }
        if (turns.isNotEmpty() && turns.first().role == "assistant") turns.add(0, Turn("user", "(earlier conversation)"))
        if (turns.isNotEmpty() && turns.last().role == "user") turns.add(Turn("assistant", "[neutral] ..."))
        turns.add(Turn("user", apiText, if (canSee) image else null))

        val reply = b.chat.send(
            LlmRequest(
                model = b.chatModel,
                system = systemBlocks(s, p),
                turns = turns,
                maxTokens = s.maxReplyTokens,
                effort = s.effort,
                purpose = "chat",
                useFallback = s.useFallback,
                temperature = s.temperature,
                onPartial = onPartial?.let { cb -> { partial: String -> cb(MemoryEngine.splitExpression(ReplyCleaner.clean(partial, s.companionName)).second) } },
            ),
        )
        record(reply)

        val cleaned = ReplyCleaner.clean(reply.text, s.companionName)
        val raw = when {
            reply.refused -> "[sad] Sorry, I can't help with that one."
            cleaned.isBlank() -> "[thinking] Hmm, I lost my words there. Could you say that again?"
            else -> cleaned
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
            apiText = apiReply, ts = maxOf(now(), ts + 1), expression = expression,
        )
        val botId = store.addMessage(botMsg)
        if (memories.isNotEmpty()) store.touchMemories(memories.map { it.id }, ts)

        var feelings = Emotions.onUserMessage(before, userText, ts, zone())
        feelings = Emotions.onReply(feelings, expression, now())
        feelings = Emotions.noteMentioned(feelings, Emotions.dueConcerns(before, ts), ts)
        saveEmotion(feelings)

        if (b.cloud && Models.isCloud(reply.model) && reply.model != b.chatModel && notice == null) {
            notice = "That reply came from ${reply.model} (automatic fallback)."
        }
        val stored = store.recentMessages(2)
        return ChatResult(
            stored.firstOrNull { it.id == userId } ?: userMsg.copy(id = userId),
            stored.firstOrNull { it.id == botId } ?: botMsg.copy(id = botId),
            notice,
        )
    }

    private fun transcript(messages: List<ChatMessage>, s: CompanionSettings): String =
        messages.joinToString("\n") { m ->
            val who = if (m.role == "user") (s.userName.ifBlank { "User" }) else s.companionName
            val photo = if (m.imagePath != null) " [shared a photo]" else ""
            "[${timeLabel(m.ts)}] $who:$photo ${m.displayText}"
        }

    // ------------------------------------------------------------------ learning

    /** What one learning pass changed. */
    data class Learned(val memories: Int, val thoughts: Int, val feelingChanged: Boolean, val traitsChanged: Boolean) {
        val total: Int get() = memories + thoughts
        fun describe(name: String): String {
            if (total == 0 && !feelingChanged && !traitsChanged) return "Nothing new to learn yet."
            val parts = ArrayList<String>()
            if (memories > 0) parts += "$memories memory change(s)"
            if (thoughts > 0) parts += "$thoughts new thought(s) of her own"
            if (feelingChanged) parts += "updated feelings"
            if (traitsChanged) parts += "her personality grew a little"
            return "$name learned: " + parts.joinToString(", ") + "."
        }
    }

    /** Learns from new messages: memories, her own thoughts, feelings and personality. */
    fun learn(force: Boolean = false): Learned {
        val none = Learned(0, 0, false, false)
        val s = settings()
        val b = brain(s)
        if (!b.ready) return none
        val fresh = store.unlearnedMessages()
        val userCount = fresh.count { it.role == "user" }
        if (userCount == 0 || (!force && userCount < s.learnEvery)) return none

        val all = store.allMemories()
        val existing = all
            .sortedWith(compareByDescending<Memory> { it.importance }.thenByDescending { maxOf(it.lastUsed, it.created) })
            .take(60)
        val p = personality()
        val e = emotion()
        val reply = b.background.send(
            LlmRequest(
                model = b.backgroundModel,
                system = emptyList(),
                turns = listOf(Turn("user", Prompts.extraction(s.companionName, existing, transcript(fresh, s), e, p))),
                maxTokens = 2048,
                effort = "low",
                purpose = "memory",
                temperature = 0.3,
            ),
        )
        record(reply)
        val ex = MemoryEngine.parseExtraction(reply.text)
        val known = existing.associateBy { it.id }
        val existingTexts = all.map { it.text.trim().lowercase() }.toHashSet()
        var changed = 0
        var thoughts = 0
        ex.add.forEach { (text, cat, imp) ->
            if (existingTexts.add(text.lowercase())) { store.addMemory(text, if (cat == "self") "fact" else cat, imp); changed++ }
        }
        ex.self.forEach { (text, imp) ->
            if (existingTexts.add(text.lowercase())) { store.addMemory(text, "self", imp); thoughts++ }
        }
        ex.update.forEach { (id, text, imp) -> if (id in known) { store.updateMemory(id, text, imp); changed++ } }
        ex.forget.forEach { id -> if (id in known) { store.deleteMemory(id); changed++ } }

        var feelingChanged = false
        ex.mood?.let { r ->
            val after = Emotions.applyReflection(e, r, now(), zone())
            feelingChanged = Emotions.changed(e, after)
            saveEmotion(after)
        }
        var traitsChanged = false
        if (ex.traits.isNotEmpty()) {
            val grown = Personalities.drift(p, ex.traits, now())
            if (grown != p) { store.setValue(Keys.PERSONALITY, Personalities.toJson(grown)); traitsChanged = true }
        }
        store.markLearned(fresh.map { it.id })
        return Learned(changed, thoughts, feelingChanged, traitsChanged)
    }

    // ------------------------------------------------------------------ upkeep

    /** Folds older turns into the running summary once the conversation gets long. */
    fun compactIfNeeded(): Boolean {
        val s = settings()
        val b = brain(s)
        if (!b.ready) return false
        val context = store.contextMessages()
        if (context.size <= s.historyLimit) return false
        var cut = (context.size - s.keepRecent).coerceAtLeast(2)
        // The kept part must start with a user message.
        while (cut < context.size && context[cut].role != "user") cut++
        if (cut >= context.size) return false
        val old = context.subList(0, cut)

        // Make sure nothing is forgotten before it leaves the window.
        if (old.any { !it.learned }) learn(force = true)

        val previous = store.getValue(Keys.SUMMARY).orEmpty()
        val reply = b.background.send(
            LlmRequest(
                model = b.backgroundModel,
                system = emptyList(),
                turns = listOf(Turn("user", Prompts.summarize(s.companionName, previous, transcript(old, s)))),
                maxTokens = 1024,
                effort = "low",
                purpose = "summary",
                temperature = 0.3,
            ),
        )
        record(reply)
        val summary = ReplyCleaner.clean(reply.text)
        if (summary.isBlank()) return false
        setSummary(summary)
        // Everything before the first kept message leaves the live conversation, on every device.
        val cutoff = context[cut].ts
        store.setValue(Keys.CONTEXT_CUTOFF, cutoff.toString())
        store.markOutOfContextBefore(cutoff)
        return true
    }

    fun setSummary(text: String) {
        store.setValue(Keys.SUMMARY, text)
        store.setValue(Keys.SUMMARY_UPDATED, now().toString())
    }

    /** Starts a new conversation; memories, feelings and personality stay. */
    fun startFresh() {
        val cutoff = now() + 1
        store.setValue(Keys.CONTEXT_CUTOFF, cutoff.toString())
        store.clearConversation()
        setSummary("")
    }

    /** Deletes the chat history here and, after the next sync, on your other devices. */
    fun deleteHistory() {
        val t = now() + 1
        store.setValue(Keys.HISTORY_CLEARED, t.toString())
        store.setValue(Keys.CONTEXT_CUTOFF, t.toString())
        store.deleteMessagesBefore(t)
        setSummary("")
    }

    /** Background upkeep after each exchange. */
    fun maintain(): Learned {
        val learned = learn()
        compactIfNeeded()
        return learned
    }
}
