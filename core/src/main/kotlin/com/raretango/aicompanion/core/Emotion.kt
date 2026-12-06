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
)

/** How the learning step says her feelings moved. */
data class Reflection(
    val feeling: String = "",
    val happiness: Double = 0.0,
    val affection: Double = 0.0,
    val trust: Double = 0.0,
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
            )
        } catch (e: Exception) {
            EmotionState()
        }
    }

    fun toJson(s: EmotionState): String = mapper.writeValueAsString(
        mapper.createObjectNode()
            .put("happiness", s.happiness).put("energy", s.energy).put("affection", s.affection)
            .put("trust", s.trust).put("loneliness", s.loneliness).put("feeling", s.feeling)
            .put("last_interaction", s.lastInteraction).put("days_together", s.daysTogether)
            .put("updated", s.updated),
    )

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

    /** Lets time pass: moods settle, energy follows the clock, absence makes her lonely. */
    fun decay(s: EmotionState, now: Long, zone: ZoneId): EmotionState {
        val since = if (s.updated == 0L) 0.0 else (now - s.updated) / HOUR
        val away = if (s.lastInteraction == 0L) 0.0 else (now - s.lastInteraction) / HOUR
        val happyBase = 0.2 + 0.25 * s.affection
        // Lonelier the more attached she is; reaches its peak after about three days.
        val lonely = if (s.lastInteraction == 0L) 0.0 else (away / 72.0).coerceIn(0.0, 1.0) * (0.4 + 0.6 * s.affection)
        return s.copy(
            happiness = towards(s.happiness, happyBase - 0.3 * lonely, since, 6.0),
            energy = towards(s.energy, energyBaseline(now, zone), since, 3.0),
            loneliness = maxOf(lonely, towards(s.loneliness, 0.0, since, 12.0)),
            updated = if (since > 0) now else s.updated,
        )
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
        var happiness = s.happiness + 0.07 * warm - 0.2 * hurt - 0.04 * down + 0.08 * up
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
        )
        return s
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

    /** Applies what she concluded while reflecting on the conversation (the learning step). */
    fun applyReflection(s: EmotionState, r: Reflection, now: Long): EmotionState = s.copy(
        happiness = (s.happiness + r.happiness.coerceIn(-0.3, 0.3)).coerceIn(-1.0, 1.0),
        affection = (s.affection + r.affection.coerceIn(-0.05, 0.05)).coerceIn(0.0, 1.0),
        trust = (s.trust + r.trust.coerceIn(-0.05, 0.05)).coerceIn(0.0, 1.0),
        feeling = r.feeling.ifBlank { s.feeling }.take(200),
        updated = now,
    )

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
        // Use the state from before this message: it records when you last talked.
        val away = if (s.lastInteraction == 0L) 0.0 else (now - s.lastInteraction) / HOUR
        awayWords(away)?.let { append("; they were away for ").append(it) }
        if (s.loneliness > 0.35) append(" and you missed them")
        if (s.feeling.isNotBlank()) append("; on your mind: ").append(s.feeling)
    }

    /** The avatar's resting face for this mood. */
    fun idleExpression(s: EmotionState): String = when {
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
        moodWords(s).substringBefore(" and ").replaceFirstChar { it.uppercase() } + " · " +
            closeness(s, relationship).substringBefore(",").replaceFirstChar { it.uppercase() }

    fun changed(a: EmotionState, b: EmotionState): Boolean =
        abs(a.happiness - b.happiness) > 1e-9 || abs(a.affection - b.affection) > 1e-9 || a.feeling != b.feeling
}
