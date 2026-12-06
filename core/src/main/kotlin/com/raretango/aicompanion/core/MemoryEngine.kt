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
        /** Her own thoughts: (text, importance). */
        val self: List<Pair<String, Int>> = emptyList(),
        val mood: Reflection? = null,
        val traits: Map<String, Int> = emptyMap(),
    )

    private val mapper = ObjectMapper()

    private val EMPTY = Extraction(emptyList(), emptyList(), emptyList())

    fun parseExtraction(raw: String): Extraction {
        val cleaned = ReplyCleaner.clean(raw)
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return EMPTY
        val root: JsonNode = try {
            mapper.readTree(cleaned.substring(start, end + 1))
        } catch (e: Exception) {
            return EMPTY
        }
        fun imp(n: JsonNode) = n.path("importance").asInt(3).coerceIn(1, 5)
        val add = root.path("add").mapNotNull { n ->
            val text = n.path("text").asText("").trim()
            if (text.isEmpty()) null else Triple(text.take(300), n.path("category").asText("fact").take(20).ifBlank { "fact" }, imp(n))
        }
        val update = root.path("update").mapNotNull { n ->
            val id = n.path("id").asLong(-1)
            val text = n.path("text").asText("").trim()
            if (id < 0 || text.isEmpty()) null else Triple(id, text.take(300), imp(n))
        }
        val forget = root.path("forget").mapNotNull { n -> n.asLong(-1).takeIf { it >= 0 } }
        val self = root.path("self").mapNotNull { n ->
            val text = (if (n.isTextual) n.asText() else n.path("text").asText("")).trim()
            if (text.isEmpty()) null else text.take(300) to (if (n.isObject) imp(n) else 3)
        }
        val m = root.path("mood")
        val mood = if (m.isObject) Reflection(
            feeling = m.path("feeling").asText("").trim(),
            happiness = m.path("happiness").asDouble(0.0),
            affection = m.path("affection").asDouble(0.0),
            trust = m.path("trust").asDouble(0.0),
            tone = m.path("tone").asText(""),
            concerns = root.path("concerns").mapNotNull { n ->
                val text = n.path("text").asText("").trim()
                if (text.isEmpty()) null else Triple(text, n.path("kind").asText("curious"), n.path("ask_after_hours").asDouble(24.0))
            },
            resolved = root.path("resolved").mapNotNull { n -> n.asText("").takeIf { it.isNotBlank() } },
        ) else if (root.path("concerns").size() > 0 || root.path("resolved").size() > 0) Reflection(
            concerns = root.path("concerns").mapNotNull { n ->
                val text = n.path("text").asText("").trim()
                if (text.isEmpty()) null else Triple(text, n.path("kind").asText("curious"), n.path("ask_after_hours").asDouble(24.0))
            },
            resolved = root.path("resolved").mapNotNull { n -> n.asText("").takeIf { it.isNotBlank() } },
        ) else null
        val traits = HashMap<String, Int>()
        root.path("traits").fields().forEach { (k, v) -> if (v.isNumber) traits[k] = v.asInt() }
        return Extraction(add, update, forget, self, mood, traits)
    }

    private val CUES = listOf(
        "love" to listOf("love you", "❤", "♥", "😘", "🥰", "adore"),
        "excited" to listOf("!!", "can't wait", "cant wait", "amazing", "yay", "woohoo", "so excited"),
        "sad" to listOf("sorry to hear", "that's sad", "i'm sorry", "im sorry", "miss you", "😢", "aw no"),
        "shy" to listOf("blush", "ehehe", "you're making me", "flustered", "///"),
        "surprised" to listOf("wow", "whoa", "really?", "no way", "oh!"),
        "pouty" to listOf("hmph", "meanie", "not fair", "pout"),
        "sleepy" to listOf("sleepy", "yawn", "good night", "goodnight"),
        "thinking" to listOf("hmm", "let me think", "i think", "maybe"),
        "happy" to listOf("haha", "glad", "great", "nice", "fun", "😊", ":)"),
    )

    /** For models that forget the expression tag: a best guess from the words. */
    fun guessExpression(text: String): String {
        val t = text.lowercase()
        return CUES.firstOrNull { (_, words) -> words.any { t.contains(it) } }?.first ?: "neutral"
    }

    /** Splits "[happy] Hello!" into ("happy", "Hello!"). */
    fun splitExpression(reply: String): Pair<String, String> {
        var text = reply.trim()
        var tag: String? = null
        Regex("^\\s*[\\[(*]([a-zA-Z]+)[\\])*]\\s*").find(text)?.let { m ->
            val t = m.groupValues[1].lowercase()
            if (t in Prompts.EXPRESSIONS) { tag = t; text = text.substring(m.range.last + 1).trim() }
        }
        // Some models (small or fine-tuned ones) put the tag at the end, or add a garbled one ("[R]").
        Regex("\\s*[\\[(*]([a-zA-Z]{1,12})[\\])*]\\s*$").find(text)?.let { m ->
            val rest = text.substring(0, m.range.first).trim()
            if (rest.isNotEmpty()) {
                val t = m.groupValues[1].lowercase()
                if (tag == null && t in Prompts.EXPRESSIONS) tag = t
                text = rest
            }
        }
        text = stripStrayTags(text)
        return (tag ?: guessExpression(text)) to text
    }

    /** Removes expression tags a model put in the middle of a reply. */
    private fun stripStrayTags(text: String): String =
        text.replace(Regex("\\[(" + Prompts.EXPRESSIONS.joinToString("|") + ")]\\s*", RegexOption.IGNORE_CASE), "").trim()
}
