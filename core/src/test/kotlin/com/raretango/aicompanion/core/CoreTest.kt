package com.raretango.aicompanion.core

import com.fasterxml.jackson.databind.ObjectMapper
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A brain that answers from a script, so the engine can be tested without a model. */
class FakeBackend(private val answer: (LlmRequest) -> String) : LlmBackend {
    override val label = "fake"
    override val supportsImages = false
    val requests = ArrayList<LlmRequest>()
    override fun send(req: LlmRequest): Reply {
        requests += req
        return Reply(answer(req), "local:fake", "end_turn", UsageRecord(System.currentTimeMillis(), "local:fake", req.purpose, 10, 5, 0, 0))
    }
}

class CoreTest {
    private val zone = ZoneId.of("UTC")
    private var clock = 1_760_000_000_000L
    private fun tick(ms: Long = 1000) = clock.also { clock += ms }

    private fun engine(store: CompanionStore, backend: LlmBackend, s: CompanionSettings = CompanionSettings(brain = Brains.LOCAL, learnEvery = 2)) =
        CompanionEngine(store, { Brain(Brains.LOCAL, backend, "fake", backend, "fake") }, { s }, { tick() }, { zone })

    @Test
    fun chatStoresBothSidesAndUpdatesFeelings() {
        val store = MemoryStore { clock }
        val backend = FakeBackend { "[love] I missed you too!" }
        val e = engine(store, backend)
        val r = e.chat("I missed you, thank you for being here", null, null)
        assertEquals("love", r.reply.expression)
        assertEquals("I missed you too!", r.reply.displayText)
        assertEquals(2, store.allMessages().size)
        val req = backend.requests.single()
        assertTrue(req.turns.last().text.contains("your mood:"), "mood goes in the context block")
        assertTrue(req.system.first().contains("Personality:"))
        val feelings = e.emotion()
        assertTrue(feelings.happiness > EmotionState().happiness)
        assertEquals(1, feelings.daysTogether)
        // Offline usage is recorded but costs nothing and doesn't count against limits.
        assertEquals(0.0, store.usageSince(0).single().costUsd)
        assertEquals(0L, e.budget().today.totalTokens)
    }

    @Test
    fun missingExpressionTagIsGuessedAndThinkingIsStripped() {
        val store = MemoryStore { clock }
        val e = engine(store, FakeBackend { "<think>the user is sad</think>Aw no, I'm sorry to hear that." })
        val r = e.chat("bad day", null, null)
        assertEquals("sad", r.reply.expression)
        assertEquals("Aw no, I'm sorry to hear that.", r.reply.displayText)
    }

    @Test
    fun trailingOrGarbledTagsAreHandled() {
        assertEquals("shy" to "My birthday is March 3rd!", MemoryEngine.splitExpression("My birthday is March 3rd! [shy]"))
        assertEquals("Mia, of course!", MemoryEngine.splitExpression("Mia, of course! [R]").second)
        assertEquals("happy" to "Hi!", MemoryEngine.splitExpression("[happy] Hi!"))
        assertEquals("[sic] is fine", MemoryEngine.splitExpression("[sic] is fine").second)
        assertEquals("neutral" to "Ramen!", MemoryEngine.splitExpression("[neutral] Ramen! [R]"))
    }

    @Test
    fun photosAreDescribedToModelsThatCantSee() {
        val store = MemoryStore { clock }
        val backend = FakeBackend { "[thinking] I can't see it, what is it?" }
        val e = engine(store, backend)
        e.chat("look", ImageInput("AAAA"), "/tmp/x.jpg")
        val last = backend.requests.single().turns.last()
        assertEquals(null, last.image)
        assertTrue(last.text.contains("can't see images"))
    }

    @Test
    fun learningAddsMemoriesThoughtsFeelingsAndTraits() {
        val store = MemoryStore { clock }
        val backend = FakeBackend { req ->
            if (req.purpose == "memory") """
                Sure! {"add":[{"text":"Doug has a cat named Miso","category":"person","importance":4}],
                 "self":[{"text":"Aiko loves hearing about Miso","importance":3}],
                 "update":[],"forget":[],
                 "mood":{"feeling":"I feel close to Doug today","happiness":0.2,"affection":0.03,"trust":0.02},
                 "traits":{"playfulness":5,"nonsense":2}}
            """.trimIndent() else "[happy] Tell me more!"
        }
        val e = engine(store, backend)
        e.chat("My cat Miso is so silly", null, null)
        e.chat("She knocked my cup over", null, null)
        val learned = e.maintain()
        assertEquals(1, learned.memories)
        assertEquals(1, learned.thoughts)
        assertTrue(learned.feelingChanged)
        assertTrue(learned.traitsChanged)
        val mems = store.allMemories()
        assertEquals(setOf("person", "self"), mems.map { it.category }.toSet())
        assertEquals("I feel close to Doug today", e.emotion().feeling)
        // Drift is capped at 3 points per batch; unknown traits are ignored.
        assertEquals(65 + 3, e.personality().trait("playfulness"))
        assertTrue(store.unlearnedMessages().isEmpty())
        // Nothing new: no second call.
        val calls = backend.requests.size
        e.learn(force = true)
        assertEquals(calls, backend.requests.size)
    }

    @Test
    fun compactionMovesTheCutoff() {
        val store = MemoryStore { clock }
        val backend = FakeBackend { req -> if (req.purpose == "summary") "They talked about cats." else if (req.purpose == "memory") "{}" else "[happy] ok" }
        val s = CompanionSettings(brain = Brains.LOCAL, historyLimit = 8, keepRecent = 4, learnEvery = 100)
        val e = engine(store, backend, s)
        repeat(6) { e.chat("message $it", null, null) }
        assertTrue(e.compactIfNeeded())
        assertEquals("They talked about cats.", store.getValue(Keys.SUMMARY))
        val ctx = store.contextMessages()
        assertEquals("user", ctx.first().role)
        assertTrue(ctx.size <= 5)
        assertNotNull(store.getValue(Keys.CONTEXT_CUTOFF))
        assertTrue(store.allMessages().all { it.learned }, "compaction learns first")
    }

    @Test
    fun syncMergesTwoDevicesWithoutDuplicates() {
        val phone = MemoryStore { clock }
        val pc = MemoryStore { clock }
        val pe = engine(phone, FakeBackend { "[happy] hi from phone" })
        val ce = engine(pc, FakeBackend { "[happy] hi from pc" })
        pe.chat("hello phone", null, null)
        ce.chat("hello pc", null, null)
        phone.addMemory("Doug likes ramen", "preference", 3)
        pc.addMemory("Doug likes ramen", "preference", 3) // same text, different uid: no duplicate
        val gone = pc.addMemory("Doug lives in Oslo", "fact", 3)
        pc.addMemory("Doug has a sister", "person", 4)

        // PC -> phone, then phone -> PC (what one sync does).
        fun sync() {
            val (phoneJson, _) = Backup.export(phone, "test")
            Backup.merge(pc, phoneJson, null)
            val (pcJson, _) = Backup.export(pc, "test")
            Backup.merge(phone, pcJson, null)
        }
        sync()
        assertEquals(4, phone.allMessages().size)
        assertEquals(4, pc.allMessages().size)
        assertEquals(phone.allMemories().map { it.text }.toSet(), pc.allMemories().map { it.text }.toSet())
        assertEquals(3, phone.allMemories().size)

        // A deletion on the PC reaches the phone and isn't revived.
        pc.deleteMemory(gone)
        tick(10_000)
        // An edit on the phone reaches the PC.
        val sister = phone.allMemories().first { it.text.contains("sister") }
        phone.updateMemory(sister.id, "Doug has an older sister, Kari", 5)
        sync()
        sync()
        assertFalse(phone.allMemories().any { it.text.contains("Oslo") })
        assertTrue(pc.allMemories().any { it.text == "Doug has an older sister, Kari" })
        assertEquals(2, pc.allMemories().size)
        assertEquals(4, phone.allMessages().size)
        assertEquals(pc.usageSince(0).size, phone.usageSince(0).size)
    }

    @Test
    fun newestFeelingsPersonalityAndNamesWin() {
        val a = MemoryStore { clock }
        val b = MemoryStore { clock }
        a.setValue(Keys.PERSONALITY, Personalities.toJson(Personality(relationship = "girlfriend", updated = 100)))
        b.setValue(Keys.PERSONALITY, Personalities.toJson(Personality(relationship = "friend", updated = 50)))
        a.setValue(Keys.EMOTION, Emotions.toJson(EmotionState(feeling = "happy", updated = 10, daysTogether = 3)))
        b.setValue(Keys.EMOTION, Emotions.toJson(EmotionState(feeling = "sleepy", updated = 20, daysTogether = 5)))
        val (json, _) = Backup.export(a, "t", Profile("Mika", "Doug", "short", 99))
        val result = Backup.merge(b, json, Profile("Aiko", "", "short", 1))
        assertEquals("girlfriend", Personalities.fromJson(b.getValue(Keys.PERSONALITY)).relationship)
        assertEquals("sleepy", Emotions.fromJson(b.getValue(Keys.EMOTION)).feeling) // b's was newer
        assertEquals("Mika", result.profile?.companionName)
    }

    @Test
    fun oldBackupsStillImport() {
        val v1 = """{"format":"ai-companion-backup","version":1,"summary":"old summary",
            "memories":[{"text":"Doug likes tea","category":"preference","importance":3,"created":5}],
            "messages":[{"role":"user","display_text":"hi","api_text":"hi","ts":1,"in_context":false},
                        {"role":"assistant","display_text":"hey","api_text":"[happy] hey","ts":2,"in_context":true}],
            "usage":[]}"""
        val store = MemoryStore { clock }
        val c = Backup.import(store, v1)
        assertEquals(1, c.memories)
        assertEquals(2, c.messages)
        assertTrue(c.summary)
        assertEquals(1, store.contextMessages().size)
        // Importing again changes nothing.
        assertTrue(Backup.import(store, v1).nothing)
    }

    @Test
    fun emotionsDecayAndMissYou() {
        val start = EmotionState(happiness = 0.9, affection = 0.6, lastInteraction = 0, updated = 0)
        val talked = Emotions.onUserMessage(start, "hey", clock, zone)
        val later = Emotions.decay(talked, clock + 4 * 86_400_000L, zone)
        assertTrue(later.happiness < talked.happiness)
        assertTrue(later.loneliness > 0.5)
        assertEquals("sad", Emotions.idleExpression(later))
        assertTrue(Emotions.describe(later, "girlfriend", clock + 4 * 86_400_000L).contains("away for 4 days"))
        val back = Emotions.onUserMessage(later, "I missed you!", clock + 4 * 86_400_000L, zone)
        assertEquals(0.0, back.loneliness)
        assertTrue(back.happiness > later.happiness)
    }

    @Test
    fun personaReflectsPersonality() {
        val p = Personality(relationship = "girlfriend", traits = mapOf("sass" to 90, "shyness" to 5), backstory = "Built in Osaka.")
        val text = Prompts.persona(CompanionSettings(companionName = "Mika"), p)
        assertTrue(text.contains("user's girlfriend"))
        assertTrue(text.contains("sassy"))
        assertTrue(text.contains("very bold and self-assured"))
        assertTrue(text.contains("Built in Osaka."))
        // Small drifts don't change the wording.
        assertEquals(text, Prompts.persona(CompanionSettings(companionName = "Mika"), p.copy(traits = p.traits + ("warmth" to 79))))
    }

    @Test
    fun trainingDataIsValidJsonl() {
        val store = MemoryStore { clock }
        val e = engine(store, FakeBackend { "[happy] yay" })
        e.chat("hi", null, null)
        e.chat("how are you", null, null)
        store.addMemory("Doug has a cat named Miso", "person", 4)
        store.addMemory("Doug watches anime on Fridays", "observation", 3)
        store.addMemory("Mika loves rainy days", "self", 3)
        val s = CompanionSettings(companionName = "Mika", userName = "Doug")
        val (jsonl, stats) = TrainingData.build(store, s, Personality(likes = "rainy days"))
        val lines = jsonl.trim().lines()
        assertEquals(stats.total, lines.size)
        assertEquals(1, stats.conversationExamples)
        assertEquals(2, stats.memoryExamples)
        val mapper = ObjectMapper()
        for (l in lines) {
            val msgs = mapper.readTree(l).path("messages")
            assertEquals("system", msgs[0].path("role").asText())
            assertEquals("assistant", msgs[msgs.size() - 1].path("role").asText())
        }
        assertTrue(jsonl.contains("You have a cat named Miso."))
        assertTrue(jsonl.contains("You watch anime on Fridays."))
        assertTrue(jsonl.contains("I love rainy days."))
    }

    @Test
    fun grammarHelpers() {
        assertEquals("You are a nurse.", TrainingData.toSecondPerson("The user is a nurse", ""))
        assertEquals("Your sister is Kari.", TrainingData.toSecondPerson("Doug's sister is Kari", "Doug"))
        assertEquals("You studied physics.", TrainingData.toSecondPerson("Doug studied physics", "Doug"))
        assertEquals("You go running daily.", TrainingData.toSecondPerson("Doug goes running daily", "Doug"))
        assertEquals("I am shy around you.", TrainingData.toFirstPerson("Aiko is shy around the user", "Aiko"))
    }

    @Test
    fun parsesMessyExtraction() {
        val ex = MemoryEngine.parseExtraction("<think>hmm</think>```json\n{\"add\":[],\"self\":[\"Aiko likes jazz\"],\"mood\":{\"feeling\":\"calm\"}}\n```")
        assertEquals("Aiko likes jazz", ex.self.single().first)
        assertEquals("calm", ex.mood?.feeling)
    }

    @Test
    fun linkAddressAndRequestRoundTrip() {
        assertEquals("http://192.168.1.5:8765", LinkProtocol.normalizeAddress("192.168.1.5"))
        assertEquals("http://pc.local:9000", LinkProtocol.normalizeAddress("http://pc.local:9000/"))
        val req = LlmRequest("m", listOf("sys"), listOf(Turn("user", "hi", ImageInput("QUJD"))), 100, purpose = "chat")
        val back = LinkProtocol.requestFromJson(LinkProtocol.requestToJson(req))
        assertEquals("sys", back.system.single())
        assertEquals("QUJD", back.turns.single().image?.base64)
        assertEquals(0.0, Models.byId("local:qwen").outputPerM)
        assertTrue(Models.byId("claude-haiku-5-5").outputPerM > 0)
    }

    @Test
    fun hurtFadesAndApologyHelps() {
        val h = 3_600_000L
        val start = EmotionState(updated = clock, lastInteraction = clock)
        val hurt = Emotions.onUserMessage(start, "shut up, you're so annoying", clock, zone)
        assertTrue(hurt.hurt > 0.4, "insults hurt: ${hurt.hurt}")
        assertEquals("pouty", Emotions.idleExpression(hurt))
        assertTrue(Emotions.describe(hurt, "friend", clock + h).contains("hurt"))
        val sorry = Emotions.onUserMessage(hurt, "I'm sorry, I didn't mean it", clock + h, zone)
        assertTrue(sorry.hurt < hurt.hurt * 0.5, "an apology helps: ${sorry.hurt}")
        assertTrue(sorry.happiness > Emotions.decay(hurt, clock + h, zone).happiness)
        // Without an apology it still fades within a couple of days.
        assertTrue(Emotions.decay(hurt, clock + 48 * h, zone).hurt < 0.1)
    }

    @Test
    fun concernsComeUpWhenDueAndGetResolved() {
        val h = 3_600_000L
        val r = MemoryEngine.parseExtraction(
            """{"add":[],"mood":{"feeling":"I hope it goes well","happiness":0.1,"tone":"deep"},
               "concerns":[{"text":"how their job interview went","kind":"hope","ask_after_hours":20},
                           {"text":"wants to hear their favourite song","kind":"goal","ask_after_hours":0}],"resolved":[]}""",
        ).mood
        assertNotNull(r)
        var e = Emotions.applyReflection(EmotionState(updated = clock), r, clock, zone)
        assertEquals("deep", e.lastTone)
        assertEquals(2, e.concerns.size)
        // Only the goal is due right away; the interview comes up the next day.
        assertEquals(listOf("wants to hear their favourite song"), Emotions.dueConcerns(e, clock + h).map { it.text })
        val nextDay = clock + 21 * h
        assertTrue(Emotions.describe(e, "friend", nextDay).contains("how their job interview went"))
        // Survives a JSON round trip (and so syncs between phone and PC).
        e = Emotions.fromJson(Emotions.toJson(e))
        assertEquals(2, e.concerns.size)
        assertEquals("hope", e.concerns.first().kind)
        // The learning step resolves it once it came up.
        val id = e.concerns.first { it.kind == "hope" }.id
        e = Emotions.applyReflection(e, Reflection(resolved = listOf(id)), nextDay, zone)
        assertEquals(listOf("goal"), e.concerns.map { it.kind })
        // A due concern that never fits is dropped after a few messages.
        repeat(4) { e = Emotions.noteMentioned(e, Emotions.dueConcerns(e, nextDay), nextDay) }
        assertTrue(e.concerns.isEmpty())
    }

    @Test
    fun journalAndLongTermMood() {
        val day = 86_400_000L
        var e = EmotionState(updated = clock, lastInteraction = clock, happiness = 0.7, contentment = 0.0)
        for (d in 0 until 5) e = Emotions.onUserMessage(e, "haha thanks, you're the best", clock + d * day, zone)
        assertEquals(5, e.journal.size)
        assertNotNull(Emotions.lately(e))
        assertTrue(e.contentment > 0.2, "good days lift her long-term mood: ${e.contentment}")
        e = Emotions.applyReflection(e, Reflection(feeling = "Today was lovely"), clock + 4 * day, zone)
        assertEquals("Today was lovely", e.journal.last().note)
        assertEquals(e.journal, Emotions.fromJson(Emotions.toJson(e)).journal)
    }

    @Test
    fun personaGuidesFeelingsAndPartnerAffection() {
        val partner = Prompts.persona(CompanionSettings(), Personality(relationship = "girlfriend"))
        assertTrue(partner.contains("forgive them when they apologise"))
        assertTrue(partner.contains("never sexually explicit"))
        assertFalse(Prompts.persona(CompanionSettings(), Personality(relationship = "friend")).contains("pet names"))
    }
}
