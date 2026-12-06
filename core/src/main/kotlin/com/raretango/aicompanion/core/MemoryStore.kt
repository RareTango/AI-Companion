package com.raretango.aicompanion.core

/** A [CompanionStore] kept in memory. Used by tests; handy for trying things out. */
class MemoryStore(private val clock: () -> Long = System::currentTimeMillis) : CompanionStore {
    private val messages = ArrayList<ChatMessage>()
    private val memories = ArrayList<Memory>()
    private val tombs = HashMap<String, Long>()
    private val usage = ArrayList<UsageRecord>()
    private val kv = HashMap<String, String>()
    private var nextId = 1L

    private fun ordered() = messages.sortedWith(compareBy({ it.ts }, { it.id }))

    @Synchronized override fun contextMessages() = ordered().filter { it.inContext }
    @Synchronized override fun recentMessages(limit: Int) = ordered().takeLast(limit)
    @Synchronized override fun allMessages() = ordered()
    @Synchronized override fun unlearnedMessages() = ordered().filter { !it.learned }
    @Synchronized override fun markLearned(ids: Collection<Long>) {
        val set = ids.toSet()
        messages.replaceAll { if (it.id in set) it.copy(learned = true) else it }
    }
    @Synchronized override fun addMessage(m: ChatMessage): Long {
        val id = nextId++
        messages += m.copy(id = id, uid = m.uid.ifBlank { Uids.forMessage(m.role, m.ts, m.displayText) })
        return id
    }
    @Synchronized override fun messageUids() = messages.map { it.uid }.toSet()
    @Synchronized override fun markOutOfContext(ids: List<Long>) {
        val set = ids.toSet()
        messages.replaceAll { if (it.id in set) it.copy(inContext = false) else it }
    }
    @Synchronized override fun markOutOfContextBefore(ts: Long) {
        messages.replaceAll { if (it.ts < ts) it.copy(inContext = false) else it }
    }
    @Synchronized override fun clearConversation() { messages.replaceAll { it.copy(inContext = false) } }
    @Synchronized override fun deleteMessagesBefore(ts: Long) { messages.removeAll { it.ts < ts } }

    @Synchronized override fun allMemories() = memories.sortedWith(compareByDescending<Memory> { it.importance }.thenByDescending { it.created })
    @Synchronized override fun addMemory(text: String, category: String, importance: Int): Long {
        val now = clock()
        return restoreMemory(Memory(text = text, category = category, importance = importance, created = now, updated = now, uid = Uids.random("k")))
    }
    @Synchronized override fun restoreMemory(m: Memory): Long {
        val id = nextId++
        memories += m.copy(id = id, uid = m.uid.ifBlank { Uids.forMemory(m.text) }, updated = if (m.updated == 0L) m.created else m.updated)
        return id
    }
    @Synchronized override fun updateMemory(id: Long, text: String, importance: Int) {
        memories.replaceAll { if (it.id == id) it.copy(text = text, importance = importance, updated = clock()) else it }
    }
    @Synchronized override fun replaceMemory(m: Memory) {
        memories.replaceAll { if (it.uid == m.uid) m.copy(id = it.id) else it }
    }
    @Synchronized override fun deleteMemory(id: Long) {
        memories.firstOrNull { it.id == id }?.let { tombs[it.uid] = clock() }
        memories.removeAll { it.id == id }
    }
    @Synchronized override fun deleteAllMemories() { memories.toList().forEach { deleteMemory(it.id) } }
    @Synchronized override fun touchMemories(ids: Collection<Long>, now: Long) {
        val set = ids.toSet()
        memories.replaceAll { if (it.id in set) it.copy(lastUsed = now, useCount = it.useCount + 1) else it }
    }
    @Synchronized override fun tombstones(): Map<String, Long> = HashMap(tombs)
    @Synchronized override fun addTombstones(t: Map<String, Long>) { t.forEach { (k, v) -> tombs[k] = maxOf(v, tombs[k] ?: 0) } }

    @Synchronized override fun recordUsage(r: UsageRecord) { usage += r }
    @Synchronized override fun usageSince(ts: Long) = usage.filter { it.ts >= ts }.sortedBy { it.ts }

    @Synchronized override fun getValue(key: String) = kv[key]
    @Synchronized override fun setValue(key: String, value: String) { kv[key] = value }
}
