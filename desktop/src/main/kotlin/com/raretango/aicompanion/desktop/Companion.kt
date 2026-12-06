package com.raretango.aicompanion.desktop

import com.raretango.aicompanion.core.Backup
import com.raretango.aicompanion.core.Brain
import com.raretango.aicompanion.core.Brains
import com.raretango.aicompanion.core.ClaudeService
import com.raretango.aicompanion.core.CompanionEngine
import com.raretango.aicompanion.core.CompanionSettings
import com.raretango.aicompanion.core.Keys
import com.raretango.aicompanion.core.LlmRequest
import com.raretango.aicompanion.core.OpenAiCompatBackend
import com.raretango.aicompanion.core.Profile
import com.raretango.aicompanion.core.Reply
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Everything the PC client runs: her store, settings, brain, training and avatars. */
class Companion(home: File, val version: String) {
    val home: File = home.absoluteFile
    val config = Config(File(home, "settings.json"))
    val store = JdbcStore(File(home, "companion.db"))
    val avatars = Avatars(home)
    val trainer = Trainer(home, config, store)
    val voice = VoiceStudio(home, config)
    val photos: File = File(home, "photos").apply { mkdirs() }
    private val claude = ClaudeService()

    val engine = CompanionEngine(store, ::brainFor, { config.settings })

    /** Learning, compaction and merging a phone's sync never overlap. */
    val lock = ReentrantLock()
    private val background = Executors.newSingleThreadExecutor { r -> Thread(r, "maintenance").apply { isDaemon = true } }
    @Volatile var lastNotice: String? = null

    init {
        Config.restrict(File(home, "companion.db"))
        if (store.getValue(Keys.PROFILE) == null) saveProfile(config.settings)
        // Start loading her custom voice right away: it takes a while.
        if (voice.enabled()) background.submit { voice.ensureServer() }
    }

    fun brainFor(s: CompanionSettings): Brain = when (s.brain) {
        Brains.CLAUDE -> Brains.claude(s, claude)
        else -> {
            if (s.localModel.isBlank()) {
                val none = Brains.unavailable("Pick a model in Settings > Brain.")
                Brain(Brains.LOCAL, none, "", none, "", notReady = "Pick an offline model in Settings > Brain (install Ollama and pull one, e.g. \"ollama pull qwen3:8b\").")
            } else {
                val backend = OpenAiCompatBackend(s.localServerUrl, s.localModel)
                Brain(Brains.LOCAL, backend, s.localModel, backend, s.localModel)
            }
        }
    }

    fun saveProfile(s: CompanionSettings) = store.setValue(Keys.PROFILE, Profile.of(s, System.currentTimeMillis()).toJson())

    fun updateSettings(s: CompanionSettings) {
        val old = config.settings
        config.update(s = s)
        if (old.companionName != s.companionName || old.userName != s.userName || old.replyLength != s.replyLength) saveProfile(s)
    }

    /** Learns and tidies up in the background after each exchange. */
    fun maintainLater() {
        background.submit {
            lock.withLock {
                try { engine.maintain() } catch (e: Exception) { /* retried after the next message */ }
            }
        }
    }

    /** A phone's sync: merge its snapshot, answer with ours. */
    fun sync(phoneSnapshot: String): String = lock.withLock {
        val result = Backup.merge(store, phoneSnapshot, Profile.fromJson(store.getValue(Keys.PROFILE)))
        result.profile?.let { config.update(s = it.applyTo(config.settings)) }
        store.setValue(Keys.LAST_SYNC, System.currentTimeMillis().toString())
        if (!result.counts.nothing) lastNotice = result.counts.describe("Your phone synced:")
        Backup.export(store, version, Profile.fromJson(store.getValue(Keys.PROFILE))).first
    }

    /** The phone borrowing this PC's brain. */
    fun phoneLlm(req: LlmRequest): Reply {
        val b = brainFor(config.settings)
        b.notReady?.let { throw IllegalStateException("The PC's brain isn't set up: $it") }
        val background = req.purpose != "chat"
        val r = (if (background) b.background else b.chat).send(
            LlmRequest(
                model = if (background) b.backgroundModel else b.chatModel,
                system = req.system, turns = req.turns, maxTokens = req.maxTokens, effort = req.effort,
                purpose = req.purpose, useFallback = config.settings.useFallback, temperature = config.settings.temperature,
            ),
        )
        if (r.usage.totalTokens > 0) store.recordUsage(r.usage.copy(purpose = "phone " + r.usage.purpose))
        return r
    }

    /** The trained model the phone can download, if any. */
    fun tunedModel(): File? = config.prefs.tunedModelPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() }
}
