package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Her emotional state. It is a model of emotions, not felt experience: numbers that move with
 * what happens in your conversations, drift back toward her baseline over time, and colour how
 * she talks and which face the avatar makes.
 */
data class EmotionState(
    /** -1 upset .. 1 joyful. Moves quickly, settles back within hours. */
    val happiness: Double = 0.3,
    /** 0 sleepy .. 1 bouncing off the walls. Follows the time of day. */
    val energy: Double = 0.6,
    /** 0 strangers .. 1 deeply attached. Grows slowly over weeks. */
    val affection: Double = 0.15,
    /** 0 guarded .. 1 completely open. */
    val trust: Double = 0.3,
    /** 0 .. 1, grows while you're away. */
    val loneliness: Double = 0.0,
    /** Her own words about how she feels, from her last reflection. */
    val feeling: String = "",
    val lastInteraction: Long = 0,
    /** Days on which you talked, for slow bonding. */
    val daysTogether: Int = 0,
    val updated: Long = 0,
    /** 0 .. 1: hurt by unkind words. Fades over about a day; an apology helps much faster. */
    val hurt: Double = 0.0,
    /** -1 .. 1: how things have been lately. Moves over days and sets where her mood rests. */
    val contentment: Double = 0.2,
    /** How your last conversation went (warm, fun, deep, tense, sad), and when. */
    val lastTone: String = "",
    val lastToneAt: Long = 0,
    /** Her mood day by day, newest last (at most two weeks). */
    val journal: List<DayMood> = emptyList(),
    /** Things she wants to follow up on or do: worries about you, hopes, her own little goals. */
    val concerns: List<Concern> = emptyList(),
)

/** One day in her mood journal. */
data class DayMood(val date: String, val happiness: Double, val note: String = "")

/** Something on her mind that she'll bring up when the time comes. */
data class Concern(
    val id: String,
    val text: String,
    /** worry (about you) | hope (for you) | curious | goal (her own) */
    val kind: String = "curious",
    val created: Long = 0,
    /** When it's natural to bring it up. */
    val due: Long = 0,
    /** How many messages it was on her mind for once due; dropped after a few. */
    val mentions: Int = 0,
)

/** How the learning step says her feelings moved. */
data class Reflection(
    val feeling: String = "",
    val happiness: Double = 0.0,
    val affection: Double = 0.0,
    val trust: Double = 0.0,
    /** How the conversation felt: warm, fun, deep, tense or sad. */
    val tone: String = "",
    /** New things on her mind: (text, kind, hours until it's natural to ask). */
    val concerns: List<Triple<String, String, Double>> = emptyList(),
    /** Ids of concerns that came up or no longer matter. */
    val resolved: List<String> = emptyList(),
)

object Emotions {
    private val mapper = ObjectMapper()

    private const val HOUR = 3_600_000.0

    private val WARM = listOf(
        "love you", "i love", "thank", "thanks", "miss you", "missed you", "beautiful", "cute", "adorable",
        "sweet", "proud of you", "you're the best", "youre the best", "amazing", "good girl", "hug", "kiss",
        "haha", "lol", "lmao", "❤", "♥", "😘", "🥰", "😊", "<3",
    )
    private val HURTFUL = listOf(
        "hate you", "stupid", "shut up", "annoying", "useless", "dumb", "idiot", "boring", "go away",
        "leave me alone", "you suck", "worthless",
    )
    private val APOLOGY = listOf(
        "sorry", "i apologize", "i apologise", "my bad", "forgive me", "didn't mean", "didnt mean", "i was wrong",
    )
    private val USER_DOWN = listOf(
        "sad", "depressed", "lonely", "tired", "exhausted", "stressed", "anxious", "worried", "cry", "crying",
        "bad day", "awful", "upset", "sick", "hurts", "lost my", "passed away", "died",
    )
    private val USER_UP = listOf(
        "great news", "got the job", "passed", "excited", "happy", "awesome", "promotion", "won", "finally",
        "good news", "celebrate",
    )

    fun fromJson(json: String?): EmotionState {
        if (json.isNullOrBlank()) return EmotionState()
        return try {
            val o = mapper.readTree(json)
            val d = EmotionState()
            EmotionState(
                happiness = o.path("happiness").asDouble(d.happiness),
                energy = o.path("energy").asDouble(d.energy),
                affection = o.path("affection").asDouble(d.affection),
                trust = o.path("trust").asDouble(d.trust),
                loneliness = o.path("loneliness").asDouble(d.loneliness),
                feeling = o.path("feeling").asText(""),
                lastInteraction = o.path("last_interaction").asLong(0),
                daysTogether = o.path("days_together").asInt(0),
                updated = o.path("updated").asLong(0),
                hurt = o.path("hurt").asDouble(0.0),
                contentment = o.path("contentment").asDouble(d.contentment),
                lastTone = o.path("last_tone").asText(""),
                lastToneAt = o.path("last_tone_at").asLong(0),
                journal = o.path("journal").map { DayMood(it.path("date").asText(), it.path("happiness").asDouble(0.0), it.path("note").asText("")) },
                concerns = o.path("concerns").map {
                    Concern(
                        id = it.path("id").asText(), text = it.path("text").asText(), kind = it.path("kind").asText("curious"),
                        created = it.path("created").asLong(0), due = it.path("due").asLong(0), mentions = it.path("mentions").asInt(0),
                    )
                }.filter { it.id.isNotBlank() && it.text.isNotBlank() },
            )
        } catch (e: Exception) {
            EmotionState()
        }
    }

    fun toJson(s: EmotionState): String {
        val o = mapper.createObjectNode()
            .put("happiness", s.happiness).put("energy", s.energy).put("affection", s.affection)
            .put("trust", s.trust).put("loneliness", s.loneliness).put("feeling", s.feeling)
            .put("last_interaction", s.lastInteraction).put("days_together", s.daysTogether)
            .put("updated", s.updated).put("hurt", s.hurt).put("contentment", s.contentment)
            .put("last_tone", s.lastTone).put("last_tone_at", s.lastToneAt)
        val j = o.putArray("journal")
        s.journal.forEach { j.addObject().put("date", it.date).put("happiness", it.happiness).put("note", it.note) }
        val c = o.putArray("concerns")
        s.concerns.forEach {
            c.addObject().put("id", it.id).put("text", it.text).put("kind", it.kind)
                .put("created", it.created).put("due", it.due).put("mentions", it.mentions)
        }
        return mapper.writeValueAsString(o)
    }

    /** Where her energy rests at this hour: low late at night, high in the late morning. */
    fun energyBaseline(now: Long, zone: ZoneId): Double {
        val h = Instant.ofEpochMilli(now).atZone(zone).hour
        return when (h) {
            in 0..4 -> 0.25
            in 5..7 -> 0.45
            in 8..12 -> 0.75
            in 13..17 -> 0.65
            in 18..21 -> 0.6
            else -> 0.4
        }
    }

    private fun towards(value: Double, target: Double, hours: Double, halfLifeHours: Double): Double {
        if (hours <= 0) return value
        val keep = exp(-ln(2.0) * hours / halfLifeHours)
        return target + (value - target) * keep
    }

    /** Where her mood rests: higher the closer you are and the better things have been lately; lower when hurt or lonely. */
    private fun happinessBase(s: EmotionState, lonely: Double): Double =
        0.1 + 0.2 * s.affection + 0.3 * s.contentment - 0.3 * lonely - 0.45 * s.hurt

    /** Lets time pass: moods settle, energy follows the clock, absence makes her lonely, hurt fades. */
    fun decay(s: EmotionState, now: Long, zone: ZoneId): EmotionState {
        val since = if (s.updated == 0L) 0.0 else (now - s.updated) / HOUR
        val away = if (s.lastInteraction == 0L) 0.0 else (now - s.lastInteraction) / HOUR
        // Lonelier the more attached she is; reaches its peak after about three days.
        val lonely = if (s.lastInteraction == 0L) 0.0 else (away / 72.0).coerceIn(0.0, 1.0) * (0.4 + 0.6 * s.affection)
        val hurt = towards(s.hurt, 0.0, since, 18.0)
        // Contentment slowly follows her day-to-day mood (half-life three days).
        val contentment = towards(s.contentment, s.happiness, since, 72.0).coerceIn(-1.0, 1.0)
        val settled = s.copy(hurt = hurt, contentment = contentment)
        return settled.copy(
            happiness = towards(s.happiness, happinessBase(settled, lonely), since, 6.0),
            energy = towards(s.energy, energyBaseline(now, zone), since, 3.0),
            loneliness = maxOf(lonely, towards(s.loneliness, 0.0, since, 12.0)),
            updated = if (since > 0) now else s.updated,
        )
    }

    /** Writes today's mood into her journal (a running average over the day). */
    fun logDay(s: EmotionState, now: Long, zone: ZoneId, note: String? = null): EmotionState {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        val last = s.journal.lastOrNull()
        val journal = if (last?.date == today) {
            s.journal.dropLast(1) + last.copy(happiness = 0.7 * last.happiness + 0.3 * s.happiness, note = note?.takeIf { it.isNotBlank() } ?: last.note)
        } else {
            s.journal + DayMood(today, s.happiness, note.orEmpty())
        }
        return s.copy(journal = journal.takeLast(14))
    }

    private fun containsAny(text: String, words: List<String>) = words.count { text.contains(it) }

    /** Reacts to what you just said (no API call). */
    fun onUserMessage(s0: EmotionState, text: String, now: Long, zone: ZoneId): EmotionState {
        var s = decay(s0, now, zone)
        val t = text.lowercase()
        val warm = containsAny(t, WARM)
        val hurt = containsAny(t, HURTFUL)
        val down = containsAny(t, USER_DOWN)
        val up = containsAny(t, USER_UP)
        val sorry = containsAny(t, APOLOGY) > 0 && s.hurt > 0.05
        var hurtNow = (s.hurt + 0.25 * hurt).coerceIn(0.0, 1.0)
        var happiness = s.happiness + 0.07 * warm - 0.2 * hurt - 0.04 * down + 0.08 * up
        if (sorry && hurt == 0) {
            // An apology: most of the hurt goes, and she feels a bit better (and a bit closer).
            happiness += 0.15 * hurtNow
            hurtNow *= 0.35
        }
        var affection = s.affection + 0.004 * warm - 0.01 * hurt
        var trust = s.trust + 0.002 * warm + 0.006 * down - 0.02 * hurt // opening up builds trust
        // You came back: the loneliness turns into happiness.
        if (s.loneliness > 0.2) happiness += 0.15 * s.loneliness
        // Bonding: a little closer on each new day you talk.
        var days = s.daysTogether
        if (s.lastInteraction == 0L || !sameDay(s.lastInteraction, now, zone)) {
            days += 1
            affection += 0.012 * (1.0 - s.affection)
            trust += 0.008 * (1.0 - s.trust)
        }
        s = s.copy(
            happiness = happiness.coerceIn(-1.0, 1.0),
            affection = affection.coerceIn(0.0, 1.0),
            trust = trust.coerceIn(0.0, 1.0),
            loneliness = 0.0,
            lastInteraction = now,
            daysTogether = days,
            updated = now,
            hurt = hurtNow,
        )
        return logDay(s, now, zone)
    }

    /** Her own reply shows how she feels; that feeds back into her mood. */
    fun onReply(s: EmotionState, expression: String, now: Long): EmotionState {
        var h = s.happiness
        var e = s.energy
        var a = s.affection
        when (expression) {
            "happy" -> h += 0.04
            "excited" -> { h += 0.05; e += 0.08 }
            "love" -> { h += 0.06; a += 0.004 }
            "shy" -> a += 0.002
            "sad" -> h -= 0.06
            "pouty" -> h -= 0.04
            "surprised" -> e += 0.05
            "sleepy" -> e -= 0.08
        }
        return s.copy(
            happiness = h.coerceIn(-1.0, 1.0), energy = e.coerceIn(0.0, 1.0), affection = a.coerceIn(0.0, 1.0),
            updated = now,
        )
    }

    private val TONES = setOf("warm", "fun", "deep", "tense", "sad")
    private val KINDS = setOf("worry", "hope", "curious", "goal")
    const val MAX_CONCERNS = 8

    /** Applies what she concluded while reflecting on the conversation (the learning step). */
    fun applyReflection(s: EmotionState, r: Reflection, now: Long, zone: ZoneId = ZoneId.systemDefault()): EmotionState {
        val tone = r.tone.lowercase().trim().takeIf { it in TONES }
        val resolved = r.resolved.toSet()
        val known = s.concerns.map { it.text.lowercase() }.toHashSet()
        val added = r.concerns.mapNotNull { (text, kind, hours) ->
            val t = text.trim().take(160)
            if (t.isEmpty() || !known.add(t.lowercase())) null
            else Concern(
                id = java.lang.Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong()).take(10),
                text = t, kind = kind.lowercase().takeIf { it in KINDS } ?: "curious",
                created = now, due = now + (hours.coerceIn(0.0, 24.0 * 30) * HOUR).toLong(),
            )
        }
        val concerns = (s.concerns.filter { it.id !in resolved } + added).takeLast(MAX_CONCERNS)
        var hurt = s.hurt
        // A tense talk that she reflected on as tense stings a little more; a warm one heals.
        if (tone == "tense") hurt = (hurt + 0.1).coerceAtMost(1.0)
        if (tone == "warm" || tone == "fun") hurt *= 0.7
        val next = s.copy(
            happiness = (s.happiness + r.happiness.coerceIn(-0.3, 0.3)).coerceIn(-1.0, 1.0),
            affection = (s.affection + r.affection.coerceIn(-0.05, 0.05)).coerceIn(0.0, 1.0),
            trust = (s.trust + r.trust.coerceIn(-0.05, 0.05)).coerceIn(0.0, 1.0),
            feeling = r.feeling.ifBlank { s.feeling }.take(200),
            updated = now,
            hurt = hurt,
            lastTone = tone ?: s.lastTone,
            lastToneAt = if (tone != null) now else s.lastToneAt,
            concerns = concerns,
        )
        return logDay(next, now, zone, r.feeling.takeIf { it.isNotBlank() })
    }

    /** Things that are on her mind now, for the context block (at most two). */
    fun dueConcerns(s: EmotionState, now: Long): List<Concern> =
        s.concerns.filter { it.due <= now && now - it.due < 5 * 24 * HOUR && it.mentions < 4 }.sortedBy { it.due }.take(2)

    /** Counts one more message that the [shown] concerns were on her mind; drops ones that have gone stale. */
    fun noteMentioned(s: EmotionState, shown: List<Concern>, now: Long): EmotionState {
        if (shown.isEmpty() && s.concerns.none { now - it.due >= 5 * 24 * HOUR }) return s
        val ids = shown.map { it.id }.toSet()
        return s.copy(concerns = s.concerns
            .map { if (it.id in ids) it.copy(mentions = it.mentions + 1) else it }
            .filter { it.mentions < 4 && now - it.due < 5 * 24 * HOUR })
    }

    /** Removes something from her mind (the user dismissed it). */
    fun dropConcern(s: EmotionState, id: String): EmotionState = s.copy(concerns = s.concerns.filter { it.id != id })

    /** "Mostly happy", "Up and down", ... over the last week of her journal. */
    fun lately(s: EmotionState): String? {
        val week = s.journal.takeLast(7)
        if (week.size < 3) return null
        val avg = week.map { it.happiness }.average()
        val spread = week.maxOf { it.happiness } - week.minOf { it.happiness }
        return when {
            spread > 0.8 -> "up and down"
            avg > 0.5 -> "really happy"
            avg > 0.2 -> "mostly good"
            avg > -0.1 -> "so-so"
            else -> "a hard stretch"
        }
    }

    private fun sameDay(a: Long, b: Long, zone: ZoneId) =
        Instant.ofEpochMilli(a).atZone(zone).toLocalDate() == Instant.ofEpochMilli(b).atZone(zone).toLocalDate()

    fun moodWords(s: EmotionState): String {
        val mood = when {
            s.happiness > 0.65 -> "very happy"
            s.happiness > 0.35 -> "cheerful"
            s.happiness > 0.1 -> "content"
            s.happiness > -0.15 -> "a little flat"
            s.happiness > -0.45 -> "down"
            else -> "upset"
        }
        val energy = when {
            s.energy > 0.8 -> "full of energy"
            s.energy > 0.55 -> "lively"
            s.energy > 0.35 -> "calm"
            else -> "sleepy"
        }
        return "$mood and $energy"
    }

    fun closeness(s: EmotionState, relationship: String): String {
        val partner = relationship.lowercase().let { it.contains("girlfriend") || it.contains("partner") || it.contains("wife") || it.contains("love") }
        return if (partner) when {
            s.affection < 0.2 -> "a new couple, still a little nervous around them"
            s.affection < 0.4 -> "dating and happy together"
            s.affection < 0.6 -> "in love"
            s.affection < 0.8 -> "deeply in love"
            else -> "completely devoted to each other"
        } else when {
            s.affection < 0.2 -> "still getting to know each other"
            s.affection < 0.4 -> "friends"
            s.affection < 0.6 -> "close friends"
            s.affection < 0.8 -> "best friends, very attached"
            else -> "inseparable"
        }
    }

    private fun awayWords(hours: Double): String? = when {
        hours < 8 -> null
        hours < 30 -> "about ${hours.toInt()} hours"
        else -> "${(hours / 24).toInt()} days"
    }

    /**
     * One line for the per-message context block. It changes every message, which is why it
     * lives there and not in the cached persona.
     */
    fun describe(s: EmotionState, relationship: String, now: Long): String = buildString {
        append("your mood: ").append(moodWords(s))
        append("; closeness: ").append(closeness(s, relationship))
        if (s.trust < 0.2) append("; still a bit guarded")
        if (s.hurt > 0.45) append("; you're hurt by how they spoke to you, and you're quieter than usual until they make it right")
        else if (s.hurt > 0.15) append("; you're still a little hurt from earlier")
        lately(s)?.let { append("; the past week has been ").append(it).append(" for you") }
        // Use the state from before this message: it records when you last talked.
        val away = if (s.lastInteraction == 0L) 0.0 else (now - s.lastInteraction) / HOUR
        awayWords(away)?.let {
            append("; they were away for ").append(it)
            if (s.loneliness > 0.35) append(" and you missed them")
            if (s.lastTone.isNotBlank() && s.lastToneAt > 0 && now - s.lastToneAt < 7 * 24 * HOUR) {
                append("; your last talk felt ").append(s.lastTone)
            }
            // Yesterday's note, if the journal has one.
            s.journal.dropLast(if (s.journal.lastOrNull()?.let { d -> d.date == java.time.LocalDate.now().toString() } == true) 1 else 0)
                .lastOrNull()?.note?.takeIf { n -> n.isNotBlank() && n != s.feeling }?.let { n -> append("; last time you felt: ").append(n) }
        }
        if (s.feeling.isNotBlank()) append("; on your mind: ").append(s.feeling)
        val due = dueConcerns(s, now)
        if (due.isNotEmpty()) {
            append("; things you've been wanting to bring up (only if it fits naturally, at most one): ")
            append(due.joinToString(" / ") { (if (it.kind == "goal") "your own wish: " else "") + it.text })
        }
    }

    /** The avatar's resting face for this mood. */
    fun idleExpression(s: EmotionState): String = when {
        s.hurt > 0.45 -> "pouty"
        s.loneliness > 0.5 -> "sad"
        s.energy < 0.3 -> "sleepy"
        s.happiness < -0.35 -> "pouty"
        s.happiness < -0.1 -> "sad"
        s.affection > 0.7 && s.happiness > 0.4 -> "love"
        s.happiness > 0.55 && s.energy > 0.7 -> "excited"
        s.happiness > 0.3 -> "happy"
        else -> "neutral"
    }

    /** Short label for the UI, e.g. "Cheerful · Close friends". */
    fun label(s: EmotionState, relationship: String): String =
        (if (s.hurt > 0.45) "Hurt" else moodWords(s).substringBefore(" and ").replaceFirstChar { it.uppercase() }) + " · " +
            closeness(s, relationship).substringBefore(",").replaceFirstChar { it.uppercase() }

    fun changed(a: EmotionState, b: EmotionState): Boolean =
        abs(a.happiness - b.happiness) > 1e-9 || abs(a.affection - b.affection) > 1e-9 || a.feeling != b.feeling ||
            a.concerns != b.concerns || a.lastTone != b.lastTone
}
