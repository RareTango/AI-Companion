package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * Everything that makes her *her*, in one JSON document. Used for:
 *  - backups to a file (so a reinstall doesn't erase her memory), and
 *  - syncing between the phone and the PC: each side sends its snapshot and merges the other's.
 *
 * Included: memories (and deletions), her own thoughts, feelings, personality, names, the
 * conversation summary, chat history (text only) and usage history.
 * Not included: API keys, device settings, photos, avatar models and model files.
 *
 * Merging never duplicates and never loses anything: records carry ids that are the same on
 * every device, and for things that change (a memory's text, her feelings, the summary) the
 * newest version wins.
 */
object Backup {
    const val FORMAT = "ai-companion-backup"
    const val VERSION = 2

    private val mapper = ObjectMapper()

    data class Counts(
        val memories: Int,
        val messages: Int,
        val usage: Int,
        val summary: Boolean,
        val updatedMemories: Int = 0,
        val deletedMemories: Int = 0,
        val feelings: Boolean = false,
        val personality: Boolean = false,
    ) {
        fun describe(verb: String): String = buildString {
            append("$verb $memories memories, $messages messages and $usage usage records")
            val extra = ArrayList<String>()
            if (updatedMemories > 0) extra += "$updatedMemories updated memories"
            if (deletedMemories > 0) extra += "$deletedMemories forgotten"
            if (summary) extra += "the conversation summary"
            if (feelings) extra += "her feelings"
            if (personality) extra += "her personality"
            if (extra.isNotEmpty()) append(", plus ").append(extra.joinToString(", "))
            append('.')
        }

        val nothing: Boolean
            get() = memories == 0 && messages == 0 && usage == 0 && !summary && updatedMemories == 0 &&
                deletedMemories == 0 && !feelings && !personality
    }

    /** Result of merging; [profile] is set when the other device had newer names to adopt. */
    data class MergeResult(val counts: Counts, val profile: Profile?)

    fun export(
        store: CompanionStore,
        appVersion: String,
        profile: Profile? = null,
        now: Long = System.currentTimeMillis(),
    ): Pair<String, Counts> {
        val root = mapper.createObjectNode()
        root.put("format", FORMAT)
        root.put("version", VERSION)
        root.put("exported_at", now)
        root.put("app_version", appVersion)

        val memories = store.allMemories()
        val mem = root.putArray("memories")
        memories.forEach { m ->
            mem.addObject().put("uid", m.uid).put("text", m.text).put("category", m.category).put("importance", m.importance)
                .put("created", m.created).put("updated", m.updated).put("last_used", m.lastUsed).put("use_count", m.useCount)
        }
        val tomb = root.putObject("deleted_memories")
        store.tombstones().forEach { (uid, ts) -> tomb.put(uid, ts) }

        val summary = store.getValue(Keys.SUMMARY).orEmpty()
        root.put("summary", summary)
        root.put("summary_updated", store.getValue(Keys.SUMMARY_UPDATED)?.toLongOrNull() ?: 0L)
        root.put("context_cutoff", store.getValue(Keys.CONTEXT_CUTOFF)?.toLongOrNull() ?: 0L)
        root.put("history_cleared_at", store.getValue(Keys.HISTORY_CLEARED)?.toLongOrNull() ?: 0L)
        store.getValue(Keys.EMOTION)?.let { root.set<JsonNode>("emotion", mapper.readTree(it)) }
        store.getValue(Keys.PERSONALITY)?.let { root.set<JsonNode>("personality", mapper.readTree(it)) }
        (profile ?: Profile.fromJson(store.getValue(Keys.PROFILE)))?.let { root.set<JsonNode>("profile", mapper.readTree(it.toJson())) }

        val messages = store.allMessages()
        val msgs = root.putArray("messages")
        messages.forEach { m ->
            msgs.addObject().put("uid", m.uid).put("role", m.role).put("display_text", m.displayText).put("api_text", m.apiText)
                .put("ts", m.ts).put("in_context", m.inContext).put("expression", m.expression)
                .put("had_photo", m.imagePath != null).put("learned", m.learned)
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

    /** Restores a backup file into this device, merging with what's here. */
    fun import(store: CompanionStore, json: String): Counts = merge(store, json, localProfile = null).counts

    /**
     * Merges another device's snapshot (or a backup file) into [store].
     * [localProfile] is this device's names; a newer profile in the snapshot is returned to adopt.
     */
    fun merge(store: CompanionStore, json: String, localProfile: Profile?): MergeResult {
        val root: JsonNode = try {
            mapper.readTree(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("That file isn't a readable backup.")
        }
        require(root is ObjectNode && root.path("format").asText() == FORMAT) { "That file isn't an AI Companion backup." }
        require(root.path("version").asInt(0) <= VERSION) { "This backup is from a newer version of the app. Update the app first." }

        // ---- deletions first, so a memory deleted on one side isn't revived by the other
        val incomingTombs = HashMap<String, Long>()
        root.path("deleted_memories").fields().forEach { (uid, ts) -> incomingTombs[uid] = ts.asLong(0) }
        val localTombs = store.tombstones()
        var deleted = 0
        val current = store.allMemories()
        for (m in current) {
            val t = incomingTombs[m.uid] ?: continue
            if (t >= m.updated) { store.deleteMemory(m.id); deleted++ }
        }
        val newTombs = incomingTombs.filter { (uid, ts) -> (localTombs[uid] ?: -1) < ts }
        if (newTombs.isNotEmpty()) store.addTombstones(newTombs)
        val allTombs = localTombs + newTombs

        // ---- memories
        val mine = store.allMemories()
        val byUid = mine.filter { it.uid.isNotEmpty() }.associateBy { it.uid }
        val texts = mine.map { it.text.trim().lowercase() }.toHashSet()
        var memories = 0
        var updated = 0
        root.path("memories").forEach { n ->
            val text = n.path("text").asText("").trim()
            if (text.isEmpty()) return@forEach
            val uid = n.path("uid").asText("").ifBlank { Uids.forMemory(text) }
            val created = n.path("created").asLong(System.currentTimeMillis())
            val m = Memory(
                text = text,
                category = n.path("category").asText("fact"),
                importance = n.path("importance").asInt(3).coerceIn(1, 5),
                created = created,
                lastUsed = n.path("last_used").asLong(0),
                useCount = n.path("use_count").asInt(0),
                uid = uid,
                updated = n.path("updated").asLong(created),
            )
            val tomb = allTombs[uid]
            if (tomb != null && tomb >= m.updated) return@forEach
            val local = byUid[uid]
            if (local != null) {
                if (m.updated > local.updated && (m.text != local.text || m.importance != local.importance || m.category != local.category)) {
                    store.replaceMemory(m.copy(id = local.id, lastUsed = maxOf(m.lastUsed, local.lastUsed), useCount = maxOf(m.useCount, local.useCount)))
                    texts.add(text.lowercase())
                    updated++
                }
            } else if (texts.add(text.lowercase())) {
                store.restoreMemory(m)
                memories++
            }
        }

        // ---- conversation boundaries (the later one wins)
        val clearedAt = maxOf(root.path("history_cleared_at").asLong(0), store.getValue(Keys.HISTORY_CLEARED)?.toLongOrNull() ?: 0L)
        if (clearedAt > 0) {
            store.setValue(Keys.HISTORY_CLEARED, clearedAt.toString())
            store.deleteMessagesBefore(clearedAt)
        }
        val v1 = root.path("version").asInt(1) < 2
        var cutoff = maxOf(root.path("context_cutoff").asLong(0), store.getValue(Keys.CONTEXT_CUTOFF)?.toLongOrNull() ?: 0L)

        // ---- messages: union by uid
        val uids = store.messageUids().toHashSet()
        var messages = 0
        val sorted = root.path("messages").toList().sortedBy { it.path("ts").asLong(0) }
        if (v1 && cutoff == 0L) {
            // Old backups mark the live conversation per message instead of with a cutoff.
            sorted.firstOrNull { it.path("in_context").asBoolean(false) }?.let { cutoff = it.path("ts").asLong(0) }
                ?: sorted.lastOrNull()?.let { cutoff = it.path("ts").asLong(0) + 1 }
        }
        sorted.forEach { n ->
            val role = n.path("role").asText()
            if (role != "user" && role != "assistant") return@forEach
            val ts = n.path("ts").asLong(0)
            if (ts < clearedAt) return@forEach
            val display = n.path("display_text").asText("")
            val hadPhoto = n.path("had_photo").asBoolean(false)
            val uid = n.path("uid").asText("").ifBlank { Uids.forMessage(role, ts, display) }
            if (!uids.add(uid)) return@forEach
            store.addMessage(
                ChatMessage(
                    role = role,
                    displayText = if (hadPhoto && display.isBlank()) "(shared a photo)" else display,
                    apiText = n.path("api_text").asText(display),
                    imagePath = null, // photos aren't part of the backup
                    ts = ts,
                    inContext = ts >= cutoff,
                    expression = n.path("expression").takeIf { !it.isNull && !it.isMissingNode }?.asText(),
                    uid = uid,
                    // The device that wrote it learns from it; the memories arrive by sync.
                    learned = true,
                ),
            )
            messages++
        }
        if (cutoff > 0) {
            store.setValue(Keys.CONTEXT_CUTOFF, cutoff.toString())
            store.markOutOfContextBefore(cutoff)
        }

        // ---- usage: union
        val seen = store.usageSince(0).map { "${it.ts}|${it.model}|${it.purpose}" }.toHashSet()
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
            if (r.model.isNotEmpty() && seen.add("${r.ts}|${r.model}|${r.purpose}")) { store.recordUsage(r); usage++ }
        }

        // ---- summary: newest wins (old backups only fill an empty one)
        var summary = false
        val theirSummary = root.path("summary").asText("")
        val theirSummaryTs = root.path("summary_updated").asLong(0)
        val mySummaryTs = store.getValue(Keys.SUMMARY_UPDATED)?.toLongOrNull() ?: 0L
        val mySummary = store.getValue(Keys.SUMMARY).orEmpty()
        if ((v1 && theirSummary.isNotBlank() && mySummary.isBlank()) || (!v1 && theirSummaryTs > mySummaryTs && theirSummary != mySummary)) {
            store.setValue(Keys.SUMMARY, theirSummary)
            store.setValue(Keys.SUMMARY_UPDATED, theirSummaryTs.toString())
            summary = true
        }

        // ---- feelings and personality: newest wins
        var feelings = false
        root.path("emotion").takeIf { it.isObject }?.let { node ->
            val theirs = Emotions.fromJson(node.toString())
            val ours = Emotions.fromJson(store.getValue(Keys.EMOTION))
            if (theirs.updated > ours.updated) {
                // Days together and the last chat time combine, whoever is newer.
                store.setValue(Keys.EMOTION, Emotions.toJson(theirs.copy(
                    lastInteraction = maxOf(theirs.lastInteraction, ours.lastInteraction),
                    daysTogether = maxOf(theirs.daysTogether, ours.daysTogether),
                )))
                feelings = true
            }
        }
        var personality = false
        root.path("personality").takeIf { it.isObject }?.let { node ->
            val theirs = Personalities.fromJson(node.toString())
            val mineP = store.getValue(Keys.PERSONALITY)
            if (mineP == null || theirs.updated > Personalities.fromJson(mineP).updated) {
                store.setValue(Keys.PERSONALITY, Personalities.toJson(theirs))
                personality = true
            }
        }

        // ---- names
        var adopt: Profile? = null
        Profile.fromJson(root.path("profile").takeIf { it.isObject }?.toString())?.let { theirs ->
            val ours = localProfile ?: Profile.fromJson(store.getValue(Keys.PROFILE))
            if (ours == null || theirs.updated > ours.updated) {
                store.setValue(Keys.PROFILE, theirs.toJson())
                adopt = theirs
            }
        }

        return MergeResult(Counts(memories, messages, usage, summary, updated, deleted, feelings, personality), adopt)
    }
}
