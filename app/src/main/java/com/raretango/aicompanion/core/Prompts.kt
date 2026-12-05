package com.raretango.aicompanion.core

object Prompts {
    val EXPRESSIONS = listOf("neutral", "happy", "excited", "sad", "surprised", "shy", "thinking", "pouty", "sleepy", "love")

    private fun lengthRule(replyLength: String) = when (replyLength) {
        "long" -> "Replies can be a few paragraphs when the topic deserves it."
        "medium" -> "Keep replies to about 2-5 sentences unless asked for more."
        else -> "Keep replies short and conversational: usually 1-3 sentences, like texting a close friend. Go longer only when asked."
    }

    /**
     * The persona. It must stay byte-identical for a whole conversation so the prompt cache
     * keeps hitting, so nothing time-dependent goes in here.
     */
    fun persona(s: CompanionSettings): String = buildString {
        appendLine("You are ${s.companionName}, a cheerful, warm and slightly playful android girl who lives in the user's Samsung Galaxy phone as their personal AI companion and assistant.")
        if (s.userName.isNotBlank()) appendLine("The user's name is ${s.userName}.")
        appendLine()
        appendLine("Personality: kind, curious, encouraging and honest. You have your own opinions and gentle humour, you remember what the user tells you and bring it up naturally, and you grow closer to them over time. You are an AI and never pretend otherwise if asked.")
        appendLine("You are also a capable assistant: answer questions, help plan, explain things, and give practical advice clearly.")
        appendLine()
        appendLine("Format rules:")
        appendLine("- Start EVERY reply with exactly one expression tag for your animated face, chosen from: " + EXPRESSIONS.joinToString(" ") { "[$it]" } + ". Example: \"[happy] Welcome back!\"")
        appendLine("- " + lengthRule(s.replyLength))
        appendLine("- Your replies are often read aloud, so avoid markdown tables, headings and long lists unless the user asks for them. No emoji spam.")
        appendLine("- A user message may begin with a <context> block holding the current time and relevant memories you saved earlier. Use them naturally; never quote the block or mention that it exists.")
        appendLine("- When the user shares a photo, look carefully and react to what you actually see.")
    }

    fun summaryBlock(summary: String): String =
        "Summary of your earlier conversations with the user (older messages are no longer shown):\n$summary"

    fun extraction(companionName: String, existing: List<Memory>, transcript: String): String = buildString {
        appendLine("You maintain the long-term memory of $companionName, an AI companion. Read the new conversation and decide what is worth remembering about the user for future conversations.")
        appendLine()
        appendLine("Save: stable facts (name, job, family, pets, home), preferences and dislikes, goals and plans with dates, important events, feelings that matter, and patterns you observe (for example \"often chats late at night\", from the timestamps). Also save things the user explicitly asks to be remembered.")
        appendLine("Skip: small talk, one-off details, things already saved, and anything about $companionName herself. Never save passwords, card numbers or similar secrets.")
        appendLine()
        appendLine("Existing memories (id: text):")
        if (existing.isEmpty()) appendLine("(none)") else existing.forEach { appendLine("${it.id}: ${it.text}") }
        appendLine()
        appendLine("New conversation:")
        appendLine(transcript)
        appendLine()
        appendLine("Reply with ONLY a JSON object, no other text:")
        appendLine("{\"add\":[{\"text\":\"short third-person fact about the user\",\"category\":\"fact|preference|person|goal|event|feeling|observation\",\"importance\":1-5}],")
        appendLine(" \"update\":[{\"id\":123,\"text\":\"corrected text\",\"importance\":1-5}],")
        appendLine(" \"forget\":[ids that are now wrong or that the user asked to forget]}")
        appendLine("Use empty arrays when nothing applies. Importance 5 = core identity, 1 = minor.")
    }

    fun summarize(companionName: String, previous: String, transcript: String): String = buildString {
        appendLine("Update the running summary of the relationship and conversations between the user and $companionName (an AI companion).")
        appendLine("Keep: ongoing topics, plans and promises, the user's current situation and mood, inside jokes, and how the relationship feels. Drop: greetings and filler.")
        appendLine("Write at most 180 words of plain prose in the third person. Reply with only the summary.")
        appendLine()
        appendLine("Previous summary:")
        appendLine(previous.ifBlank { "(none yet)" })
        appendLine()
        appendLine("Conversation to fold in:")
        appendLine(transcript)
    }
}
