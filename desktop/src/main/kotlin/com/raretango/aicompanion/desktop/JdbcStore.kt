package com.raretango.aicompanion.desktop

import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.CompanionStore
import com.raretango.aicompanion.core.Memory
import com.raretango.aicompanion.core.Uids
import com.raretango.aicompanion.core.UsageRecord
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/** The PC's copy of everything she knows, in one SQLite file (same layout as on the phone). */
class JdbcStore(file: File) : CompanionStore, AutoCloseable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath)

    init {
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute(
                """CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT NOT NULL,
                   display_text TEXT NOT NULL, api_text TEXT NOT NULL, image_path TEXT, ts INTEGER NOT NULL,
                   in_context INTEGER NOT NULL DEFAULT 1, expression TEXT, memory_ids TEXT NOT NULL DEFAULT '',
                   uid TEXT NOT NULL DEFAULT '', learned INTEGER NOT NULL DEFAULT 0)""",
            )
            st.execute(
                """CREATE TABLE IF NOT EXISTS memories (id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL,
                   category TEXT NOT NULL, importance INTEGER NOT NULL, created INTEGER NOT NULL,
                   last_used INTEGER NOT NULL DEFAULT 0, use_count INTEGER NOT NULL DEFAULT 0,
                   uid TEXT NOT NULL DEFAULT '', updated INTEGER NOT NULL DEFAULT 0)""",
            )
            st.execute(
                """CREATE TABLE IF NOT EXISTS usage (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, model TEXT NOT NULL,
                   purpose TEXT NOT NULL, input INTEGER NOT NULL, output INTEGER NOT NULL,
                   cache_read INTEGER NOT NULL, cache_write INTEGER NOT NULL)""",
            )
            st.execute("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            st.execute("CREATE TABLE IF NOT EXISTS tombstones (uid TEXT PRIMARY KEY, ts INTEGER NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS usage_ts ON usage(ts)")
            st.execute("CREATE INDEX IF NOT EXISTS messages_uid ON messages(uid)")
            st.execute("CREATE INDEX IF NOT EXISTS messages_ts ON messages(ts)")
            st.execute("CREATE INDEX IF NOT EXISTS memories_uid ON memories(uid)")
        }
    }

    override fun close() = conn.close()

    private fun <T> query(sql: String, vararg args: Any?, row: (ResultSet) -> T): List<T> = synchronized(conn) {
        conn.prepareStatement(sql).use { ps ->
            bind(ps, args)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
        }
    }

    private fun update(sql: String, vararg args: Any?): Long = synchronized(conn) {
        conn.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS).use { ps ->
            bind(ps, args)
            ps.executeUpdate()
            ps.generatedKeys.use { k -> if (k.next()) k.getLong(1) else 0L }
        }
    }

    private fun bind(ps: PreparedStatement, args: Array<out Any?>) {
        args.forEachIndexed { i, a ->
            when (a) {
                null -> ps.setObject(i + 1, null)
                is Boolean -> ps.setInt(i + 1, if (a) 1 else 0)
                else -> ps.setObject(i + 1, a)
            }
        }
    }

    private val msgCols = "id, role, display_text, api_text, image_path, ts, in_context, expression, memory_ids, uid, learned"

    private fun message(rs: ResultSet) = ChatMessage(
        id = rs.getLong(1), role = rs.getString(2), displayText = rs.getString(3), apiText = rs.getString(4),
        imagePath = rs.getString(5), ts = rs.getLong(6), inContext = rs.getInt(7) == 1, expression = rs.getString(8),
        memoryIds = rs.getString(9).split(',').mapNotNull { it.toLongOrNull() }, uid = rs.getString(10), learned = rs.getInt(11) == 1,
    )

    override fun contextMessages() = query("SELECT $msgCols FROM messages WHERE in_context = 1 ORDER BY ts, id", row = ::message)
    override fun recentMessages(limit: Int) = query("SELECT $msgCols FROM messages ORDER BY ts DESC, id DESC LIMIT ?", limit, row = ::message).reversed()
    override fun allMessages() = query("SELECT $msgCols FROM messages ORDER BY ts, id", row = ::message)
    override fun unlearnedMessages() = query("SELECT $msgCols FROM messages WHERE learned = 0 ORDER BY ts, id", row = ::message)

    override fun markLearned(ids: Collection<Long>) {
        if (ids.isNotEmpty()) update("UPDATE messages SET learned = 1 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun addMessage(m: ChatMessage): Long = update(
        "INSERT INTO messages (role, display_text, api_text, image_path, ts, in_context, expression, memory_ids, uid, learned) VALUES (?,?,?,?,?,?,?,?,?,?)",
        m.role, m.displayText, m.apiText, m.imagePath, m.ts, m.inContext, m.expression, m.memoryIds.joinToString(","),
        m.uid.ifBlank { Uids.forMessage(m.role, m.ts, m.displayText) }, m.learned,
    )

    override fun messageUids(): Set<String> = query("SELECT uid FROM messages") { it.getString(1) }.toSet()

    override fun markOutOfContext(ids: List<Long>) {
        if (ids.isNotEmpty()) update("UPDATE messages SET in_context = 0 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun markOutOfContextBefore(ts: Long) { update("UPDATE messages SET in_context = 0 WHERE ts < ?", ts) }
    override fun clearConversation() { update("UPDATE messages SET in_context = 0") }
    override fun deleteMessagesBefore(ts: Long) { update("DELETE FROM messages WHERE ts < ?", ts) }

    private val memCols = "id, text, category, importance, created, last_used, use_count, uid, updated"

    private fun memory(rs: ResultSet) = Memory(
        rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getLong(5), rs.getLong(6), rs.getInt(7), rs.getString(8), rs.getLong(9),
    )

    override fun allMemories() = query("SELECT $memCols FROM memories ORDER BY importance DESC, created DESC", row = ::memory)

    override fun addMemory(text: String, category: String, importance: Int): Long {
        val now = System.currentTimeMillis()
        return update("INSERT INTO memories (text, category, importance, created, uid, updated) VALUES (?,?,?,?,?,?)", text, category, importance, now, Uids.random("k"), now)
    }

    override fun restoreMemory(m: Memory): Long = update(
        "INSERT INTO memories (text, category, importance, created, last_used, use_count, uid, updated) VALUES (?,?,?,?,?,?,?,?)",
        m.text, m.category, m.importance, m.created, m.lastUsed, m.useCount, m.uid.ifBlank { Uids.forMemory(m.text) },
        if (m.updated == 0L) m.created else m.updated,
    )

    override fun updateMemory(id: Long, text: String, importance: Int) {
        update("UPDATE memories SET text = ?, importance = ?, updated = ? WHERE id = ?", text, importance, System.currentTimeMillis(), id)
    }

    override fun replaceMemory(m: Memory) {
        update(
            "UPDATE memories SET text = ?, category = ?, importance = ?, last_used = ?, use_count = ?, updated = ? WHERE uid = ?",
            m.text, m.category, m.importance, m.lastUsed, m.useCount, m.updated, m.uid,
        )
    }

    override fun deleteMemory(id: Long) {
        update("INSERT OR REPLACE INTO tombstones (uid, ts) SELECT uid, ? FROM memories WHERE id = ? AND uid != ''", System.currentTimeMillis(), id)
        update("DELETE FROM memories WHERE id = ?", id)
    }

    override fun deleteAllMemories() {
        update("INSERT OR REPLACE INTO tombstones (uid, ts) SELECT uid, ? FROM memories WHERE uid != ''", System.currentTimeMillis())
        update("DELETE FROM memories")
    }

    override fun touchMemories(ids: Collection<Long>, now: Long) {
        if (ids.isNotEmpty()) update("UPDATE memories SET last_used = ?, use_count = use_count + 1 WHERE id IN (${ids.joinToString(",")})", now)
    }

    override fun tombstones(): Map<String, Long> = query("SELECT uid, ts FROM tombstones") { it.getString(1) to it.getLong(2) }.toMap()

    override fun addTombstones(t: Map<String, Long>) {
        t.forEach { (uid, ts) ->
            update("INSERT OR REPLACE INTO tombstones (uid, ts) VALUES (?, MAX(?, COALESCE((SELECT ts FROM tombstones WHERE uid = ?), 0)))", uid, ts, uid)
        }
    }

    override fun recordUsage(r: UsageRecord) {
        update(
            "INSERT INTO usage (ts, model, purpose, input, output, cache_read, cache_write) VALUES (?,?,?,?,?,?,?)",
            r.ts, r.model, r.purpose, r.inputTokens, r.outputTokens, r.cacheReadTokens, r.cacheWriteTokens,
        )
    }

    override fun usageSince(ts: Long) = query("SELECT ts, model, purpose, input, output, cache_read, cache_write FROM usage WHERE ts >= ? ORDER BY ts", ts) {
        UsageRecord(it.getLong(1), it.getString(2), it.getString(3), it.getLong(4), it.getLong(5), it.getLong(6), it.getLong(7))
    }

    override fun getValue(key: String): String? = query("SELECT v FROM kv WHERE k = ?", key) { it.getString(1) }.firstOrNull()

    override fun setValue(key: String, value: String) { update("INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)", key, value) }
}
