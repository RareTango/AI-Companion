package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.ObjectMapper

/** One personality dial, 0..100. */
data class Trait(val key: String, val label: String, val low: String, val high: String, val default: Int)

/**
 * Who she is. You set it up; if [evolve] is on, the learning step nudges her traits a little
 * at a time based on how your conversations go, so she grows over weeks.
 */
data class Personality(
    /** friend, girlfriend, partner, or anything you write. */
    val relationship: String = "friend",
    val traits: Map<String, Int> = Personalities.TRAITS.associate { it.key to it.default },
    /** Her background, in your words. */
    val backstory: String = "",
    /** How she talks, e.g. "uses cute nicknames, says 'ehehe'". */
    val speakingStyle: String = "",
    val likes: String = "",
    val dislikes: String = "",
    /** Let her traits drift slowly from experience. */
    val evolve: Boolean = true,
    val updated: Long = 0,
) {
    fun trait(key: String): Int = traits[key] ?: Personalities.TRAITS.firstOrNull { it.key == key }?.default ?: 50
}

object Personalities {
    val TRAITS = listOf(
        Trait("warmth", "Warmth", "reserved and a little cool", "very warm, caring and supportive", 80),
        Trait("playfulness", "Playfulness", "serious and down-to-earth", "very playful, loves to joke and tease", 65),
        Trait("shyness", "Shyness", "bold and self-assured", "shy and easily flustered", 35),
        Trait("curiosity", "Curiosity", "content to listen", "endlessly curious and full of questions", 75),
        Trait("sass", "Sass", "agreeable and gentle", "sassy, teases back and speaks her mind", 30),
        Trait("flirtiness", "Flirtiness", "never flirty", "openly flirty and affectionate", 20),
        Trait("maturity", "Maturity", "silly and childlike", "mature, thoughtful and wise", 50),
        Trait("clinginess", "Clinginess", "independent, gives them space", "clingy, misses them quickly", 40),
    )

    /** At most this many points per trait per learning batch, so she changes gradually. */
    const val MAX_DRIFT = 3

    private val mapper = ObjectMapper()

    fun fromJson(json: String?): Personality {
        if (json.isNullOrBlank()) return Personality()
        return try {
            val o = mapper.readTree(json)
            val d = Personality()
            val traits = d.traits.toMutableMap()
            o.path("traits").fields().forEach { (k, v) -> if (k in traits) traits[k] = v.asInt(traits[k]!!).coerceIn(0, 100) }
            Personality(
                relationship = o.path("relationship").asText(d.relationship).ifBlank { d.relationship },
                traits = traits,
                backstory = o.path("backstory").asText(""),
                speakingStyle = o.path("speaking_style").asText(""),
                likes = o.path("likes").asText(""),
                dislikes = o.path("dislikes").asText(""),
                evolve = o.path("evolve").asBoolean(true),
                updated = o.path("updated").asLong(0),
            )
        } catch (e: Exception) {
            Personality()
        }
    }

    fun toJson(p: Personality): String {
        val o = mapper.createObjectNode()
        o.put("relationship", p.relationship).put("backstory", p.backstory).put("speaking_style", p.speakingStyle)
            .put("likes", p.likes).put("dislikes", p.dislikes).put("evolve", p.evolve).put("updated", p.updated)
        val t = o.putObject("traits")
        p.traits.toSortedMap().forEach { (k, v) -> t.put(k, v) }
        return mapper.writeValueAsString(o)
    }

    /**
     * Words for the persona. Traits are bucketed, so small drifts don't change the text (and
     * don't break the prompt cache) until they add up.
     */
    fun describeTraits(p: Personality): List<String> = TRAITS.mapNotNull { t ->
        when (p.trait(t.key)) {
            in 0..15 -> "very ${t.low.substringBefore(',').removePrefix("very ")}"
            in 16..35 -> t.low
            in 36..64 -> null
            in 65..84 -> t.high.removePrefix("very ").removePrefix("openly ").removePrefix("endlessly ")
            else -> t.high
        }
    }

    /** Applies the learning step's suggested nudges, each capped at [MAX_DRIFT] points. */
    fun drift(p: Personality, nudges: Map<String, Int>, now: Long): Personality {
        if (!p.evolve || nudges.isEmpty()) return p
        val traits = p.traits.toMutableMap()
        var changed = false
        for ((k, v) in nudges) {
            if (TRAITS.none { it.key == k }) continue
            val step = v.coerceIn(-MAX_DRIFT, MAX_DRIFT)
            if (step == 0) continue
            traits[k] = (p.trait(k) + step).coerceIn(0, 100)
            changed = true
        }
        return if (changed) p.copy(traits = traits, updated = now) else p
    }

    fun isPartner(p: Personality): Boolean {
        val r = p.relationship.lowercase()
        return r.contains("girlfriend") || r.contains("partner") || r.contains("wife") || r.contains("lover")
    }
}

/** The bits of identity every device shares. */
data class Profile(
    val companionName: String,
    val userName: String,
    val replyLength: String,
    val updated: Long,
) {
    companion object {
        private val mapper = ObjectMapper()

        fun of(s: CompanionSettings, updated: Long) = Profile(s.companionName, s.userName, s.replyLength, updated)

        fun fromJson(json: String?): Profile? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = mapper.readTree(json)
                Profile(o.path("companion_name").asText("Aiko"), o.path("user_name").asText(""), o.path("reply_length").asText("short"), o.path("updated").asLong(0))
            } catch (e: Exception) {
                null
            }
        }
    }

    fun toJson(): String = mapper.writeValueAsString(
        mapper.createObjectNode().put("companion_name", companionName).put("user_name", userName)
            .put("reply_length", replyLength).put("updated", updated),
    )

    fun applyTo(s: CompanionSettings) = s.copy(companionName = companionName, userName = userName, replyLength = replyLength)
}
