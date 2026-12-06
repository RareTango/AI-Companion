package com.raretango.aicompanion.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.CompanionStore
import com.raretango.aicompanion.core.Keys
import com.raretango.aicompanion.core.Memory
import com.raretango.aicompanion.core.Uids
import com.raretango.aicompanion.core.UsageRecord

/** Everything the companion knows lives in one SQLite file on the phone. */
class SqlStore(context: Context) : SQLiteOpenHelper(context, "companion.db", null, 2), CompanionStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT NOT NULL,
               display_text TEXT NOT NULL, api_text TEXT NOT NULL, image_path TEXT, ts INTEGER NOT NULL,
               in_context INTEGER NOT NULL DEFAULT 1, expression TEXT, memory_ids TEXT NOT NULL DEFAULT '',
               uid TEXT NOT NULL DEFAULT '', learned INTEGER NOT NULL DEFAULT 0)""",
        )
        db.execSQL(
            """CREATE TABLE memories (id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL,
               category TEXT NOT NULL, importance INTEGER NOT NULL, created INTEGER NOT NULL,
               last_used INTEGER NOT NULL DEFAULT 0, use_count INTEGER NOT NULL DEFAULT 0,
               uid TEXT NOT NULL DEFAULT '', updated INTEGER NOT NULL DEFAULT 0)""",
        )
        db.execSQL(
            """CREATE TABLE usage (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, model TEXT NOT NULL,
               purpose TEXT NOT NULL, input INTEGER NOT NULL, output INTEGER NOT NULL,
               cache_read INTEGER NOT NULL, cache_write INTEGER NOT NULL)""",
        )
        db.execSQL("CREATE INDEX usage_ts ON usage(ts)")
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        createV2(db)
    }

    private fun createV2(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS tombstones (uid TEXT PRIMARY KEY, ts INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS messages_uid ON messages(uid)")
        db.execSQL("CREATE INDEX IF NOT EXISTS messages_ts ON messages(ts)")
        db.execSQL("CREATE INDEX IF NOT EXISTS memories_uid ON memories(uid)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Never drop the user's memories.
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN uid TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN learned INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE memories ADD COLUMN uid TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE memories ADD COLUMN updated INTEGER NOT NULL DEFAULT 0")
            // Give existing rows ids derived from their content, so the same data restored on
            // another device matches up instead of duplicating.
            db.query("messages", arrayOf("id", "role", "ts", "display_text"), null, null, null, null, null).use { c ->
                while (c.moveToNext()) {
                    db.execSQL("UPDATE messages SET uid = ? WHERE id = ?", arrayOf(Uids.forMessage(c.getString(1), c.getLong(2), c.getString(3)), c.getLong(0)))
                }
            }
            db.query("memories", arrayOf("id", "text", "created"), null, null, null, null, null).use { c ->
                while (c.moveToNext()) {
                    db.execSQL("UPDATE memories SET uid = ?, updated = ? WHERE id = ?", arrayOf(Uids.forMemory(c.getString(1)), c.getLong(2), c.getLong(0)))
                }
            }
            // The old learning cursor becomes per-message flags.
            val last = db.query("kv", arrayOf("v"), "k = ?", arrayOf("last_learned_message_id"), null, null, null).use { c ->
                if (c.moveToFirst()) c.getString(0).toLongOrNull() ?: 0L else 0L
            }
            db.execSQL("UPDATE messages SET learned = 1 WHERE id <= ?", arrayOf(last))
            // The live conversation becomes a cutoff time.
            val firstLive = db.rawQuery("SELECT MIN(ts) FROM messages WHERE in_context = 1", null).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
            val cutoff = firstLive ?: (db.rawQuery("SELECT MAX(ts) FROM messages", null).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) + 1 else 0L })
            if (cutoff > 0) db.execSQL("INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)", arrayOf(Keys.CONTEXT_CUTOFF, cutoff.toString()))
            createV2(db)
        }
    }

    private val messageColumns = arrayOf("id", "role", "display_text", "api_text", "image_path", "ts", "in_context", "expression", "memory_ids", "uid", "learned")

    private fun Cursor.message() = ChatMessage(
        id = getLong(0), role = getString(1), displayText = getString(2), apiText = getString(3),
        imagePath = if (isNull(4)) null else getString(4), ts = getLong(5), inContext = getInt(6) == 1,
        expression = if (isNull(7)) null else getString(7),
        memoryIds = getString(8).split(',').mapNotNull { it.toLongOrNull() },
        uid = getString(9), learned = getInt(10) == 1,
    )

    private fun queryMessages(where: String, args: Array<String>, order: String = "ts ASC, id ASC", limit: String? = null): List<ChatMessage> =
        readableDatabase.query("messages", messageColumns, where, args, null, null, order, limit)
            .use { c -> buildList { while (c.moveToNext()) add(c.message()) } }

    override fun contextMessages() = queryMessages("in_context = 1", emptyArray())

    override fun recentMessages(limit: Int) = queryMessages("1=1", emptyArray(), "ts DESC, id DESC", limit.toString()).reversed()

    override fun allMessages() = queryMessages("1=1", emptyArray())

    override fun unlearnedMessages() = queryMessages("learned = 0", emptyArray())

    override fun markLearned(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE messages SET learned = 1 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun addMessage(m: ChatMessage): Long = writableDatabase.insert("messages", null, ContentValues().apply {
        put("role", m.role); put("display_text", m.displayText); put("api_text", m.apiText)
        put("image_path", m.imagePath); put("ts", m.ts); put("in_context", if (m.inContext) 1 else 0)
        put("expression", m.expression); put("memory_ids", m.memoryIds.joinToString(","))
        put("uid", m.uid.ifBlank { Uids.forMessage(m.role, m.ts, m.displayText) }); put("learned", if (m.learned) 1 else 0)
    })

    override fun messageUids(): Set<String> =
        readableDatabase.query("messages", arrayOf("uid"), null, null, null, null, null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    override fun markOutOfContext(ids: List<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE messages SET in_context = 0 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun markOutOfContextBefore(ts: Long) {
        writableDatabase.execSQL("UPDATE messages SET in_context = 0 WHERE ts < ?", arrayOf(ts))
    }

    override fun clearConversation() {
        writableDatabase.execSQL("UPDATE messages SET in_context = 0")
    }

    override fun deleteMessagesBefore(ts: Long) {
        writableDatabase.delete("messages", "ts < ?", arrayOf(ts.toString()))
    }

    private val memoryColumns = arrayOf("id", "text", "category", "importance", "created", "last_used", "use_count", "uid", "updated")

    private fun Cursor.memory() = Memory(getLong(0), getString(1), getString(2), getInt(3), getLong(4), getLong(5), getInt(6), getString(7), getLong(8))

    override fun allMemories(): List<Memory> =
        readableDatabase.query("memories", memoryColumns, null, null, null, null, "importance DESC, created DESC")
            .use { c -> buildList { while (c.moveToNext()) add(c.memory()) } }

    override fun addMemory(text: String, category: String, importance: Int): Long {
        val now = System.currentTimeMillis()
        return writableDatabase.insert("memories", null, ContentValues().apply {
            put("text", text); put("category", category); put("importance", importance); put("created", now)
            put("uid", Uids.random("k")); put("updated", now)
        })
    }

    override fun restoreMemory(m: Memory): Long =
        writableDatabase.insert("memories", null, ContentValues().apply {
            put("text", m.text); put("category", m.category); put("importance", m.importance)
            put("created", m.created); put("last_used", m.lastUsed); put("use_count", m.useCount)
            put("uid", m.uid.ifBlank { Uids.forMemory(m.text) }); put("updated", if (m.updated == 0L) m.created else m.updated)
        })

    override fun updateMemory(id: Long, text: String, importance: Int) {
        writableDatabase.update(
            "memories",
            ContentValues().apply { put("text", text); put("importance", importance); put("updated", System.currentTimeMillis()) },
            "id = ?", arrayOf(id.toString()),
        )
    }

    override fun replaceMemory(m: Memory) {
        writableDatabase.update("memories", ContentValues().apply {
            put("text", m.text); put("category", m.category); put("importance", m.importance)
            put("last_used", m.lastUsed); put("use_count", m.useCount); put("updated", m.updated)
        }, "uid = ?", arrayOf(m.uid))
    }

    override fun deleteMemory(id: Long) {
        val db = writableDatabase
        db.query("memories", arrayOf("uid"), "id = ?", arrayOf(id.toString()), null, null, null).use { c ->
            if (c.moveToFirst() && c.getString(0).isNotEmpty()) {
                db.insertWithOnConflict("tombstones", null, ContentValues().apply { put("uid", c.getString(0)); put("ts", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
        db.delete("memories", "id = ?", arrayOf(id.toString()))
    }

    override fun deleteAllMemories() {
        val now = System.currentTimeMillis()
        writableDatabase.execSQL("INSERT OR REPLACE INTO tombstones (uid, ts) SELECT uid, ? FROM memories WHERE uid != ''", arrayOf(now))
        writableDatabase.delete("memories", null, null)
    }

    override fun touchMemories(ids: Collection<Long>, now: Long) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE memories SET last_used = $now, use_count = use_count + 1 WHERE id IN (${ids.joinToString(",")})")
    }

    override fun tombstones(): Map<String, Long> =
        readableDatabase.query("tombstones", arrayOf("uid", "ts"), null, null, null, null, null).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), c.getLong(1)) }
        }

    override fun addTombstones(t: Map<String, Long>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            t.forEach { (uid, ts) -> db.execSQL("INSERT OR REPLACE INTO tombstones (uid, ts) VALUES (?, MAX(?, COALESCE((SELECT ts FROM tombstones WHERE uid = ?), 0)))", arrayOf(uid, ts, uid)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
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
