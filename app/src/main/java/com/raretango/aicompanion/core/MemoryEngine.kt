package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlin.math.ln

/** Picks relevant memories locally (no API calls) and parses extraction results. */
object MemoryEngine {
    private val STOP = setOf(
        "the", "a", "an", "and", "or", "but", "is", "are", "was", "were", "be", "been", "to", "of", "in", "on", "at",
        "for", "with", "about", "it", "its", "this", "that", "these", "those", "i", "im", "me", "my", "you", "your",
        "we", "our", "they", "them", "he", "she", "him", "her", "his", "do", "does", "did", "have", "has", "had",
        "what", "when", "where", "who", "how", "why", "can", "could", "would", "should", "will", "just", "so", "not",
        "no", "yes", "user", "users", "like", "really", "very", "today", "now", "then", "there", "here", "from", "as",
        "if", "up", "out", "get", "got", "want", "know", "think", "some", "any", "all", "more", "lol", "ok", "okay",
    )

    fun tokens(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length > 2 && it !in STOP }
            .map { stem(it) }
            .toSet()

    private fun stem(w: String): String = when {
        w.length > 5 && w.endsWith("ing") -> w.dropLast(3)
        w.length > 4 && w.endsWith("ies") -> w.dropLast(3) + "y"
        w.length > 4 && w.endsWith("es") -> w.dropLast(2)
        w.length > 3 && w.endsWith("s") -> w.dropLast(1)
        w.length > 4 && w.endsWith("ed") -> w.dropLast(2)
        else -> w
    }

    /**
     * Memories worth showing Claude for [query], skipping [alreadyShown] ones that are still
     * visible earlier in the conversation. Core memories are included at the start of a
     * conversation even without a keyword match.
     */
    fun select(
        memories: List<Memory>,
        query: String,
        alreadyShown: Set<Long>,
        limit: Int,
        conversationStart: Boolean,
        now: Long,
    ): List<Memory> {
        if (memories.isEmpty() || limit <= 0) return emptyList()
        val q = tokens(query)
        val docFreq = HashMap<String, Int>()
        val memTokens = memories.associate { m -> m.id to tokens(m.text).also { t -> t.forEach { docFreq.merge(it, 1, Int::plus) } } }
        val n = memories.size.toDouble()
        val scored = memories.filter { it.id !in alreadyShown }.map { m ->
            val overlap = memTokens.getValue(m.id).intersect(q)
            val match = overlap.sumOf { ln(1 + n / docFreq.getValue(it)) }
            val ageDays = (now - maxOf(m.lastUsed, m.created)) / 86_400_000.0
            val recency = 1.0 / (1.0 + ageDays / 30.0)
            m to (match * (1 + m.importance * 0.25) + if (match > 0) recency * 0.3 else 0.0)
        }
        val relevant = scored.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
        val picked = LinkedHashSet<Memory>(relevant.take(limit))
        if (conversationStart && picked.size < limit) {
            memories.filter { it.importance >= 4 && it.id !in alreadyShown }
                .sortedWith(compareByDescending<Memory> { it.importance }.thenByDescending { it.useCount })
                .forEach { if (picked.size < limit) picked.add(it) }
        }
        return picked.toList()
    }

    data class Extraction(
        val add: List<Triple<String, String, Int>>,
        val update: List<Triple<Long, String, Int>>,
        val forget: List<Long>,
    )

    private val mapper = ObjectMapper()

    fun parseExtraction(raw: String): Extraction {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return Extraction(emptyList(), emptyList(), emptyList())
        val root: JsonNode = try {
            mapper.readTree(raw.substring(start, end + 1))
        } catch (e: Exception) {
            return Extraction(emptyList(), emptyList(), emptyList())
        }
        fun imp(n: JsonNode) = n.path("importance").asInt(3).coerceIn(1, 5)
        val add = root.path("add").mapNotNull { n ->
            val text = n.path("text").asText("").trim()
            if (text.isEmpty()) null else Triple(text.take(300), n.path("category").asText("fact").take(20), imp(n))
        }
        val update = root.path("update").mapNotNull { n ->
            val id = n.path("id").asLong(-1)
            val text = n.path("text").asText("").trim()
            if (id < 0 || text.isEmpty()) null else Triple(id, text.take(300), imp(n))
        }
        val forget = root.path("forget").mapNotNull { n -> n.asLong(-1).takeIf { it >= 0 } }
        return Extraction(add, update, forget)
    }

    /** Splits "[happy] Hello!" into ("happy", "Hello!"). */
    fun splitExpression(reply: String): Pair<String, String> {
        val m = Regex("^\\s*\\[([a-zA-Z]+)]\\s*").find(reply)
        if (m != null) {
            val tag = m.groupValues[1].lowercase()
            if (tag in Prompts.EXPRESSIONS) return tag to reply.substring(m.range.last + 1).trim()
        }
        return "neutral" to reply.trim()
    }
}
