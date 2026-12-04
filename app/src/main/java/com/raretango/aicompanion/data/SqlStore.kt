package com.raretango.aicompanion.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.CompanionStore
import com.raretango.aicompanion.core.Memory
import com.raretango.aicompanion.core.UsageRecord

/** Everything the companion knows lives in one SQLite file on the phone. */
class SqlStore(context: Context) : SQLiteOpenHelper(context, "companion.db", null, 1), CompanionStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT NOT NULL,
               display_text TEXT NOT NULL, api_text TEXT NOT NULL, image_path TEXT, ts INTEGER NOT NULL,
               in_context INTEGER NOT NULL DEFAULT 1, expression TEXT, memory_ids TEXT NOT NULL DEFAULT '')""",
        )
        db.execSQL(
            """CREATE TABLE memories (id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL,
               category TEXT NOT NULL, importance INTEGER NOT NULL, created INTEGER NOT NULL,
               last_used INTEGER NOT NULL DEFAULT 0, use_count INTEGER NOT NULL DEFAULT 0)""",
        )
        db.execSQL(
            """CREATE TABLE usage (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, model TEXT NOT NULL,
               purpose TEXT NOT NULL, input INTEGER NOT NULL, output INTEGER NOT NULL,
               cache_read INTEGER NOT NULL, cache_write INTEGER NOT NULL)""",
        )
        db.execSQL("CREATE INDEX usage_ts ON usage(ts)")
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Future schema changes go here; never drop the user's memories.
    }

    private fun Cursor.message() = ChatMessage(
        id = getLong(0), role = getString(1), displayText = getString(2), apiText = getString(3),
        imagePath = if (isNull(4)) null else getString(4), ts = getLong(5), inContext = getInt(6) == 1,
        expression = if (isNull(7)) null else getString(7),
        memoryIds = getString(8).split(',').mapNotNull { it.toLongOrNull() },
    )

    private fun queryMessages(where: String, args: Array<String>, order: String = "id ASC", limit: String? = null): List<ChatMessage> =
        readableDatabase.query(
            "messages",
            arrayOf("id", "role", "display_text", "api_text", "image_path", "ts", "in_context", "expression", "memory_ids"),
            where, args, null, null, order, limit,
        ).use { c -> buildList { while (c.moveToNext()) add(c.message()) } }

    override fun contextMessages() = queryMessages("in_context = 1", emptyArray())

    override fun recentMessages(limit: Int) = queryMessages("1=1", emptyArray(), "id DESC", limit.toString()).reversed()

    override fun allMessages() = queryMessages("1=1", emptyArray())

    override fun messagesAfter(id: Long) = queryMessages("id > ?", arrayOf(id.toString()))

    override fun addMessage(m: ChatMessage): Long = writableDatabase.insert("messages", null, ContentValues().apply {
        put("role", m.role); put("display_text", m.displayText); put("api_text", m.apiText)
        put("image_path", m.imagePath); put("ts", m.ts); put("in_context", if (m.inContext) 1 else 0)
        put("expression", m.expression); put("memory_ids", m.memoryIds.joinToString(","))
    })

    override fun markOutOfContext(ids: List<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE messages SET in_context = 0 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun clearConversation() {
        writableDatabase.execSQL("UPDATE messages SET in_context = 0")
    }

    fun deleteChatHistory() {
        writableDatabase.delete("messages", null, null)
    }

    override fun allMemories(): List<Memory> =
        readableDatabase.query(
            "memories", arrayOf("id", "text", "category", "importance", "created", "last_used", "use_count"),
            null, null, null, null, "importance DESC, created DESC",
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(Memory(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4), c.getLong(5), c.getInt(6)))
            }
        }

    override fun addMemory(text: String, category: String, importance: Int): Long =
        writableDatabase.insert("memories", null, ContentValues().apply {
            put("text", text); put("category", category); put("importance", importance); put("created", System.currentTimeMillis())
        })

    override fun restoreMemory(m: Memory): Long =
        writableDatabase.insert("memories", null, ContentValues().apply {
            put("text", m.text); put("category", m.category); put("importance", m.importance)
            put("created", m.created); put("last_used", m.lastUsed); put("use_count", m.useCount)
        })

    override fun updateMemory(id: Long, text: String, importance: Int) {
        writableDatabase.update("memories", ContentValues().apply { put("text", text); put("importance", importance) }, "id = ?", arrayOf(id.toString()))
    }

    override fun deleteMemory(id: Long) {
        writableDatabase.delete("memories", "id = ?", arrayOf(id.toString()))
    }

    override fun deleteAllMemories() {
        writableDatabase.delete("memories", null, null)
    }

    override fun touchMemories(ids: Collection<Long>, now: Long) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE memories SET last_used = $now, use_count = use_count + 1 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun recordUsage(r: UsageRecord) {
        writableDatabase.insert("usage", null, ContentValues().apply {
            put("ts", r.ts); put("model", r.model); put("purpose", r.purpose); put("input", r.inputTokens)
            put("output", r.outputTokens); put("cache_read", r.cacheReadTokens); put("cache_write", r.cacheWriteTokens)
        })
    }

    override fun usageSince(ts: Long): List<UsageRecord> =
        readableDatabase.query(
            "usage", arrayOf("ts", "model", "purpose", "input", "output", "cache_read", "cache_write"),
            "ts >= ?", arrayOf(ts.toString()), null, null, "ts ASC",
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(UsageRecord(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getLong(6)))
            }
        }

    override fun getValue(key: String): String? =
        readableDatabase.query("kv", arrayOf("v"), "k = ?", arrayOf(key), null, null, null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun setValue(key: String, value: String) {
        writableDatabase.insertWithOnConflict("kv", null, ContentValues().apply { put("k", key); put("v", value) }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
