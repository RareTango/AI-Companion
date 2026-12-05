package com.raretango.aicompanion.core

/**
 * A chat line. [apiText] is exactly what was sent to (or received from) Claude, so the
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
)

data class Memory(
    val id: Long = 0,
    val text: String,
    val category: String,
    val importance: Int,
    val created: Long,
    val lastUsed: Long = 0,
    val useCount: Int = 0,
)

/** Persistence the engine needs; the Android app implements it on SQLite. */
interface CompanionStore {
    fun contextMessages(): List<ChatMessage>
    fun recentMessages(limit: Int): List<ChatMessage>
    fun allMessages(): List<ChatMessage>
    fun messagesAfter(id: Long): List<ChatMessage>
    fun addMessage(m: ChatMessage): Long
    fun markOutOfContext(ids: List<Long>)
    fun clearConversation()

    fun allMemories(): List<Memory>
    fun addMemory(text: String, category: String, importance: Int): Long
    /** Restores a memory with its original dates and recall count (used by backups). */
    fun restoreMemory(m: Memory): Long
    fun updateMemory(id: Long, text: String, importance: Int)
    fun deleteMemory(id: Long)
    fun deleteAllMemories()
    fun touchMemories(ids: Collection<Long>, now: Long)

    fun recordUsage(r: UsageRecord)
    fun usageSince(ts: Long): List<UsageRecord>

    fun getValue(key: String): String?
    fun setValue(key: String, value: String)
}
