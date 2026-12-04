package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * Saves everything the companion knows to one JSON file and restores it later, so a reinstall
 * (for example after changing the app's signing key) doesn't erase her memory.
 *
 * Included: memories, the conversation summary, chat history (text only) and usage history.
 * Not included: your API key, settings, photos, and imported avatar models.
 */
object Backup {
    const val FORMAT = "ai-companion-backup"
    const val VERSION = 1

    private val mapper = ObjectMapper()

    data class Counts(val memories: Int, val messages: Int, val usage: Int, val summary: Boolean) {
        fun describe(verb: String): String = buildString {
            append("$verb $memories memories, $messages messages and $usage usage records")
            if (summary) append(", plus the conversation summary")
            append('.')
        }
    }

    fun export(store: CompanionStore, appVersion: String, now: Long = System.currentTimeMillis()): Pair<String, Counts> {
        val root = mapper.createObjectNode()
        root.put("format", FORMAT)
        root.put("version", VERSION)
        root.put("exported_at", now)
        root.put("app_version", appVersion)

        val memories = store.allMemories()
        val mem = root.putArray("memories")
        memories.forEach { m ->
            mem.addObject().put("text", m.text).put("category", m.category).put("importance", m.importance)
                .put("created", m.created).put("last_used", m.lastUsed).put("use_count", m.useCount)
        }

        val summary = store.getValue(CompanionEngine.KEY_SUMMARY).orEmpty()
        root.put("summary", summary)

        val messages = store.allMessages()
        val msgs = root.putArray("messages")
        messages.forEach { m ->
            msgs.addObject().put("role", m.role).put("display_text", m.displayText).put("api_text", m.apiText)
                .put("ts", m.ts).put("in_context", m.inContext).put("expression", m.expression)
                .put("had_photo", m.imagePath != null)
        }

        val usage = store.usageSince(0)
        val use = root.putArray("usage")
        usage.forEach { u ->
            use.addObject().put("ts", u.ts).put("model", u.model).put("purpose", u.purpose)
                .put("input", u.inputTokens).put("output", u.outputTokens)
                .put("cache_read", u.cacheReadTokens).put("cache_write", u.cacheWriteTokens)
        }
        val json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root)
        return json to Counts(memories.size, messages.size, usage.size, summary.isNotBlank())
    }

    /**
     * Merges a backup into the current data without creating duplicates:
     *  - memories with the same text are skipped;
     *  - chat history is restored only if there is none on this phone yet;
     *  - usage records already present (same time and model) are skipped;
     *  - the summary is restored only if there isn't one.
     */
    fun import(store: CompanionStore, json: String): Counts {
        val root: JsonNode = try {
            mapper.readTree(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("That file isn't a readable backup.")
        }
        require(root is ObjectNode && root.path("format").asText() == FORMAT) { "That file isn't an AI Companion backup." }
        require(root.path("version").asInt(0) <= VERSION) { "This backup is from a newer version of the app. Update the app first." }

        val existingTexts = store.allMemories().map { it.text.trim().lowercase() }.toHashSet()
        var memories = 0
        root.path("memories").forEach { n ->
            val text = n.path("text").asText("").trim()
            if (text.isNotEmpty() && existingTexts.add(text.lowercase())) {
                store.restoreMemory(
                    Memory(
                        text = text,
                        category = n.path("category").asText("fact"),
                        importance = n.path("importance").asInt(3).coerceIn(1, 5),
                        created = n.path("created").asLong(System.currentTimeMillis()),
                        lastUsed = n.path("last_used").asLong(0),
                        useCount = n.path("use_count").asInt(0),
                    ),
                )
                memories++
            }
        }

        var messages = 0
        if (store.allMessages().isEmpty()) {
            var lastId = 0L
            root.path("messages").forEach { n ->
                val role = n.path("role").asText()
                if (role != "user" && role != "assistant") return@forEach
                val display = n.path("display_text").asText("")
                val hadPhoto = n.path("had_photo").asBoolean(false)
                lastId = store.addMessage(
                    ChatMessage(
                        role = role,
                        displayText = if (hadPhoto && display.isBlank()) "(shared a photo)" else display,
                        apiText = n.path("api_text").asText(display),
                        imagePath = null, // photos aren't part of the backup
                        ts = n.path("ts").asLong(0),
                        inContext = n.path("in_context").asBoolean(false),
                        expression = n.path("expression").takeIf { !it.isNull && !it.isMissingNode }?.asText(),
                    ),
                )
                messages++
            }
            // Everything restored has already been learned from.
            if (lastId > 0) store.setValue(CompanionEngine.KEY_LAST_LEARNED, lastId.toString())
        }

        val seen = store.usageSince(0).map { "${it.ts}|${it.model}" }.toHashSet()
        var usage = 0
        root.path("usage").forEach { n ->
            val r = UsageRecord(
                ts = n.path("ts").asLong(0),
                model = n.path("model").asText(""),
                purpose = n.path("purpose").asText("chat"),
                inputTokens = n.path("input").asLong(0),
                outputTokens = n.path("output").asLong(0),
                cacheReadTokens = n.path("cache_read").asLong(0),
                cacheWriteTokens = n.path("cache_write").asLong(0),
            )
            if (r.model.isNotEmpty() && seen.add("${r.ts}|${r.model}")) { store.recordUsage(r); usage++ }
        }

        var summary = false
        val backupSummary = root.path("summary").asText("")
        if (backupSummary.isNotBlank() && store.getValue(CompanionEngine.KEY_SUMMARY).isNullOrBlank()) {
            store.setValue(CompanionEngine.KEY_SUMMARY, backupSummary)
            summary = true
        }
        return Counts(memories, messages, usage, summary)
    }
}
