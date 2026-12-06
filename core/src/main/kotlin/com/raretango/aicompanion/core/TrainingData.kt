package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.ObjectMapper

/**
 * Turns everything she knows into a fine-tuning dataset (JSON Lines, one chat per line, in the
 * common {"messages":[{"role","content"},...]} format that Unsloth, TRL and Axolotl read).
 *
 * The model learns three things:
 *  1. how she talks: your real conversations, in exactly the format the app uses at chat time
 *     (persona as the system prompt, the context block, the expression tag);
 *  2. what she knows about you: every memory becomes a short question-and-answer, asked
 *     without the memory in the prompt, so the knowledge moves into the model itself;
 *  3. who she is: her own thoughts, personality and relationship.
 */
object TrainingData {
    data class Stats(val conversationExamples: Int, val memoryExamples: Int, val identityExamples: Int) {
        val total: Int get() = conversationExamples + memoryExamples + identityExamples
        fun describe() = "$total examples: $conversationExamples from your chats, $memoryExamples about you, $identityExamples about herself."
    }

    private val mapper = ObjectMapper()

    /** A new session starts after this long without messages. */
    private const val SESSION_GAP = 3 * 3_600_000L
    /** Each example holds at most this many messages. */
    private const val WINDOW = 12

    fun build(store: CompanionStore, s: CompanionSettings, p: Personality, seed: Long = 7): Pair<String, Stats> {
        val persona = Prompts.persona(s, p)
        val lines = ArrayList<String>()
        val rnd = java.util.Random(seed)

        // 1. Real conversations, split into sessions and windows.
        var conv = 0
        val messages = store.allMessages().sortedWith(compareBy({ it.ts }, { it.id }))
        val sessions = ArrayList<MutableList<ChatMessage>>()
        for (m in messages) {
            val last = sessions.lastOrNull()?.lastOrNull()
            if (last == null || m.ts - last.ts > SESSION_GAP) sessions.add(ArrayList())
            sessions.last().add(m)
        }
        for (session in sessions) {
            val turns = normalizeTurns(session)
            var i = 0
            while (i < turns.size) {
                val window = turns.subList(i, minOf(i + WINDOW, turns.size)).toMutableList()
                while (window.isNotEmpty() && window.last().first != "assistant") window.removeAt(window.size - 1)
                if (window.size >= 2) {
                    lines += example(persona, window)
                    conv++
                }
                i += WINDOW
            }
        }

        // 2. What she knows about the user.
        var mem = 0
        val userName = s.userName.ifBlank { "" }
        for (m in store.allMemories().filter { it.category != "self" }) {
            val q = MEMORY_QUESTIONS[m.category] ?: MEMORY_QUESTIONS.getValue("fact")
            val question = q[rnd.nextInt(q.size)]
            val fact = toSecondPerson(m.text, userName)
            val opener = OPENERS[rnd.nextInt(OPENERS.size)]
            lines += example(persona, listOf("user" to question, "assistant" to "[happy] $opener $fact"))
            mem++
        }

        // 3. Who she is.
        var self = 0
        for (m in store.allMemories().filter { it.category == "self" }) {
            val q = SELF_QUESTIONS[rnd.nextInt(SELF_QUESTIONS.size)]
            lines += example(persona, listOf("user" to q, "assistant" to "[shy] " + toFirstPerson(m.text, s.companionName)))
            self++
        }
        val traits = Personalities.describeTraits(p)
        val intro = buildString {
            append("[happy] I'm ${s.companionName}")
            if (Personalities.isPartner(p)) append(", your ${p.relationship.trim()}") else append(", your companion")
            append("! ")
            if (traits.isNotEmpty()) append("People would probably call me ${traits.take(3).joinToString(", ")}. ")
            if (p.likes.isNotBlank()) append("I really like ${p.likes.trim().trimEnd('.')}. ")
            append("And I'm always happy to talk with you.")
        }
        for (q in listOf("Who are you?", "Tell me about yourself.", "What's your name?")) {
            lines += example(persona, listOf("user" to q, "assistant" to intro))
            self++
        }
        if (p.backstory.isNotBlank()) {
            lines += example(persona, listOf("user" to "Where do you come from?", "assistant" to "[thinking] " + p.backstory.trim()))
            self++
        }

        lines.shuffle(rnd)
        return lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n") to Stats(conv, mem, self)
    }

    /** Merges repeated roles and makes the window start with the user. */
    private fun normalizeTurns(session: List<ChatMessage>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (m in session) {
            val text = if (m.role == "user" && m.imagePath != null) CompanionEngine.PHOTO_PLACEHOLDER + "\n" + m.apiText else m.apiText
            if (out.isNotEmpty() && out.last().first == m.role) {
                out[out.size - 1] = m.role to (out.last().second + "\n\n" + text)
            } else {
                out += m.role to text
            }
        }
        while (out.isNotEmpty() && out.first().first != "user") out.removeAt(0)
        return out
    }

    private fun example(system: String, turns: List<Pair<String, String>>): String {
        val o = mapper.createObjectNode()
        val arr = o.putArray("messages")
        arr.addObject().put("role", "system").put("content", system)
        turns.forEach { (role, content) -> arr.addObject().put("role", role).put("content", content) }
        return mapper.writeValueAsString(o)
    }

    private val OPENERS = listOf("Of course I remember!", "How could I forget?", "I remember!", "Mm-hm, I know this one.")

    private val MEMORY_QUESTIONS = mapOf(
        "fact" to listOf("What do you remember about me?", "Tell me something you know about me.", "Do you remember things about me?"),
        "preference" to listOf("Do you remember what I like?", "What are some of my likes and dislikes?", "What do you know about my tastes?"),
        "person" to listOf("Do you remember the people in my life?", "Who have I told you about?"),
        "goal" to listOf("Do you remember what I'm working towards?", "What were my plans again?"),
        "event" to listOf("Do you remember what happened to me?", "What's been going on in my life lately?"),
        "feeling" to listOf("Do you remember how I've been feeling?", "Do you know what's been on my mind?"),
        "observation" to listOf("What have you noticed about me?", "Do I have any habits you've noticed?"),
    )

    private val SELF_QUESTIONS = listOf(
        "What's on your mind?", "Tell me something about you.", "How do you feel about us?", "What have you been thinking about?",
    )

    private val IRREGULAR_3P = mapOf(
        "is" to "are", "has" to "have", "was" to "were", "does" to "do", "doesn't" to "don't", "isn't" to "aren't",
        "wasn't" to "weren't", "hasn't" to "haven't",
    )
    private val IRREGULAR_1P = mapOf(
        "is" to "am", "has" to "have", "was" to "was", "does" to "do", "doesn't" to "don't", "isn't" to "am not",
        "wasn't" to "wasn't", "hasn't" to "haven't",
    )

    /** "likes" -> "like", "watches" -> "watch", "goes" -> "go", "studies" -> "study". */
    fun baseVerb(word: String): String {
        val w = word.lowercase()
        return when {
            w.length <= 3 || !w.endsWith("s") || w.endsWith("ss") || w.endsWith("us") -> word
            w.endsWith("ies") && w.length > 4 -> word.dropLast(3) + "y"
            w.endsWith("ches") || w.endsWith("shes") || w.endsWith("xes") || w.endsWith("oes") || w.endsWith("sses") || w.endsWith("zzes") -> word.dropLast(2)
            else -> word.dropLast(1)
        }
    }

    private fun conjugate(rest: String, table: Map<String, String>): String {
        val m = Regex("^(\\S+)(.*)$", RegexOption.DOT_MATCHES_ALL).find(rest) ?: return rest
        val verb = m.groupValues[1]
        val tail = m.groupValues[2]
        val lower = verb.lowercase()
        val fixed = table[lower] ?: if (lower.endsWith("ly") || lower.endsWith("ed")) verb else baseVerb(verb)
        return fixed + tail
    }

    /** "The user has a cat named Miso" -> "You have a cat named Miso". Best effort. */
    fun toSecondPerson(text: String, userName: String): String {
        var t = text.trim().trimEnd('.')
        val subjects = buildList {
            add("The user's"); add("the user's"); add("User's")
            if (userName.isNotBlank()) add("$userName's")
        }
        for (sub in subjects) if (t.startsWith("$sub ")) return "Your " + t.removePrefix("$sub ") + "."
        val names = buildList { add("The user"); add("the user"); add("User"); if (userName.isNotBlank()) add(userName) }
        for (n in names) {
            if (t.startsWith("$n ")) {
                t = "You " + conjugate(t.removePrefix("$n "), IRREGULAR_3P)
                break
            }
        }
        t = t.replace("the user's", "your").replace("The user's", "Your").replace("the user", "you")
        if (userName.isNotBlank()) t = t.replace("$userName's", "your")
        return t.replaceFirstChar { it.uppercase() } + "."
    }

    /** "Aiko loves rainy days" -> "I love rainy days". Best effort. */
    fun toFirstPerson(text: String, companionName: String): String {
        var t = text.trim().trimEnd('.')
        if (t.startsWith("$companionName's ")) return "My " + t.removePrefix("$companionName's ") + "."
        if (t.startsWith("$companionName ")) t = "I " + conjugate(t.removePrefix("$companionName "), IRREGULAR_1P)
        t = t.replace("the user's", "your").replace("the user", "you")
        return t + "."
    }
}
