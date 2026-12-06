package com.raretango.aicompanion.core

import java.security.MessageDigest
import java.util.UUID

/**
 * A chat line. [apiText] is exactly what was sent to (or received from) the model, so the
 * conversation can be replayed byte-for-byte and the prompt cache keeps hitting.
 */
data class ChatMessage(
    val id: Long = 0,
    val role: String, // "user" | "assistant"
    val displayText: String,
    val apiText: String,
    val imagePath: String? = null,
    val ts: Long,
    val inContext: Boolean = true,
    val expression: String? = null,
    /** Ids of memories that were injected with this message. */
    val memoryIds: List<Long> = emptyList(),
    /** Same on every device, so the phone and the PC can merge their chats. */
    val uid: String = "",
    /** Already read by the learning step (or learned on another device). */
    val learned: Boolean = false,
)

data class Memory(
    val id: Long = 0,
    val text: String,
    /** fact | preference | person | goal | event | feeling | observation | self (her own thoughts) */
    val category: String,
    val importance: Int,
    val created: Long,
    val lastUsed: Long = 0,
    val useCount: Int = 0,
    /** Same on every device. */
    val uid: String = "",
    /** Last time the text or importance changed; the newest edit wins when syncing. */
    val updated: Long = 0,
)

object Uids {
    fun random(prefix: String): String = prefix + UUID.randomUUID().toString().replace("-", "")

    private fun hash(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        return d.take(12).joinToString("") { "%02x".format(it) }
    }

    /**
     * A message's id derived from its content, so the same message restored from an old backup
     * on two devices gets the same id and isn't duplicated when they sync.
     */
    fun forMessage(role: String, ts: Long, text: String): String = "m" + hash("$role|$ts|$text")

    /** Same idea for memories that existed before ids were added. */
    fun forMemory(text: String): String = "k" + hash(text.trim().lowercase())
}

/** Persistence the engine needs; the Android app implements it on SQLite, the PC client too. */
interface CompanionStore {
    /** Messages still in the live conversation, oldest first. */
    fun contextMessages(): List<ChatMessage>
    fun recentMessages(limit: Int): List<ChatMessage>
    fun allMessages(): List<ChatMessage>
    fun unlearnedMessages(): List<ChatMessage>
    fun markLearned(ids: Collection<Long>)
    /** Adds a message; a blank uid gets one derived from its content. */
    fun addMessage(m: ChatMessage): Long
    fun messageUids(): Set<String>
    fun markOutOfContext(ids: List<Long>)
    /** Takes every message older than [ts] out of the live conversation. */
    fun markOutOfContextBefore(ts: Long)
    fun clearConversation()
    /** Deletes messages older than [ts] (used when chat history was deleted on another device). */
    fun deleteMessagesBefore(ts: Long)

    fun allMemories(): List<Memory>
    fun addMemory(text: String, category: String, importance: Int): Long
    /** Inserts a memory as-is, keeping its dates, recall count and uid (backups and sync). */
    fun restoreMemory(m: Memory): Long
    fun updateMemory(id: Long, text: String, importance: Int)
    /** Overwrites the memory with the same uid (sync: a newer edit from the other device). */
    fun replaceMemory(m: Memory)
    /** Deletes a memory and remembers that it was deleted, so syncing doesn't bring it back. */
    fun deleteMemory(id: Long)
    fun deleteAllMemories()
    fun touchMemories(ids: Collection<Long>, now: Long)
    /** uid -> time of deletion. */
    fun tombstones(): Map<String, Long>
    fun addTombstones(t: Map<String, Long>)

    fun recordUsage(r: UsageRecord)
    fun usageSince(ts: Long): List<UsageRecord>

    fun getValue(key: String): String?
    fun setValue(key: String, value: String)
}

/** Keys in the store's key-value table. */
object Keys {
    const val SUMMARY = "summary"
    const val SUMMARY_UPDATED = "summary_updated"
    /** Messages before this time are out of the live conversation. */
    const val CONTEXT_CUTOFF = "context_cutoff"
    /** Chat history before this time was deleted. */
    const val HISTORY_CLEARED = "history_cleared_at"
    const val EMOTION = "emotion"
    const val PERSONALITY = "personality"
    /** Her name, your name and reply length, shared by every device. */
    const val PROFILE = "profile"
    const val LAST_SYNC = "last_sync_at"
    const val LAST_BACKUP = "last_backup_at"
}
