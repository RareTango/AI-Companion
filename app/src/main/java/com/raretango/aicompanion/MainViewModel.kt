package com.raretango.aicompanion

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.OverloadedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.raretango.aicompanion.avatar.AvatarController
import com.raretango.aicompanion.avatar.AvatarLibrary
import com.raretango.aicompanion.avatar.InstalledAvatar
import com.raretango.aicompanion.core.Backup
import com.raretango.aicompanion.core.Brain
import com.raretango.aicompanion.core.Brains
import com.raretango.aicompanion.core.BudgetExceededException
import com.raretango.aicompanion.core.BudgetStatus
import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.ClaudeService
import com.raretango.aicompanion.core.CompanionEngine
import com.raretango.aicompanion.core.CompanionSettings
import com.raretango.aicompanion.core.EmotionState
import com.raretango.aicompanion.core.Emotions
import com.raretango.aicompanion.core.ImageInput
import com.raretango.aicompanion.core.Keys
import com.raretango.aicompanion.core.Memory
import com.raretango.aicompanion.core.PcInfo
import com.raretango.aicompanion.core.PcLinkBackend
import com.raretango.aicompanion.core.PcLinkClient
import com.raretango.aicompanion.core.Personality
import com.raretango.aicompanion.core.Profile
import com.raretango.aicompanion.core.UsagePeriods
import com.raretango.aicompanion.core.UsageRecord
import com.raretango.aicompanion.data.AppPrefs
import com.raretango.aicompanion.data.Images
import com.raretango.aicompanion.data.SettingsRepo
import com.raretango.aicompanion.data.SqlStore
import com.raretango.aicompanion.llm.LlamaCppBackend
import com.raretango.aicompanion.llm.LocalModelFile
import com.raretango.aicompanion.llm.LocalModels
import com.raretango.aicompanion.update.ReleaseInfo
import com.raretango.aicompanion.update.Updater
import com.raretango.aicompanion.voice.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

enum class Screen { CHAT, SETTINGS, USAGE, MEMORIES, PERSONALITY }

data class UpdateState(
    val checking: Boolean = false,
    val release: ReleaseInfo? = null,
    val error: String? = null,
    val progress: Float? = null,
    val status: String? = null,
)

/** A long job on a model file (import, download) with its progress. */
data class ModelTask(val label: String, val progress: Float = 0f)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SqlStore(app)
    private val repo = SettingsRepo(app)
    private val claude = ClaudeService()
    val localModels = LocalModels(app)
    val avatars = AvatarLibrary(app)
    private val updater = Updater(app)
    val avatar = AvatarController()

    var settings by mutableStateOf(repo.load()); private set
    var appPrefs by mutableStateOf(repo.loadApp()); private set

    private val engine = CompanionEngine(store, ::brainFor, { settings })
    private val maintenanceLock = Mutex()

    var screen by mutableStateOf(Screen.CHAT)
    val messages = mutableStateListOf<ChatMessage>()
    var pending by mutableStateOf<ChatMessage?>(null); private set
    /** The reply so far, while an offline model is writing it. */
    var partialReply by mutableStateOf<String?>(null); private set
    var sending by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var expression by mutableStateOf("neutral"); private set
    var speaking by mutableStateOf(false); private set
    var budget by mutableStateOf<BudgetStatus?>(null); private set
    val memories = mutableStateListOf<Memory>()
    var summary by mutableStateOf(""); private set
    var emotion by mutableStateOf(EmotionState()); private set
    var personality by mutableStateOf(Personality()); private set
    var installedAvatars by mutableStateOf<List<InstalledAvatar>>(emptyList()); private set
    var installedModels by mutableStateOf<List<LocalModelFile>>(emptyList()); private set
    var modelTask by mutableStateOf<ModelTask?>(null); private set
    var update by mutableStateOf(UpdateState())
    var learning by mutableStateOf(false); private set
    var backupBusy by mutableStateOf(false); private set
    var lastBackup by mutableStateOf<Long?>(null); private set
    var syncing by mutableStateOf(false); private set
    var lastSync by mutableStateOf<Long?>(null); private set
    var pcInfo by mutableStateOf<PcInfo?>(null); private set
    var pcStatus by mutableStateOf<String?>(null); private set

    private val voice = Voice(app) { on ->
        speaking = on
        avatar.setSpeaking(on)
        if (!on) showExpression(Emotions.idleExpression(emotion), idle = true)
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            if (store.getValue(Keys.PROFILE) == null) saveProfile(settings)
            val recent = store.recentMessages(200)
            withContext(Dispatchers.Main) { messages.addAll(recent) }
            refreshAll()
            withContext(Dispatchers.Main) { showExpression(Emotions.idleExpression(emotion), idle = true) }
            if (settings.autoSync && pcConfigured()) sync(quiet = true)
        }
    }

    // ---------------------------------------------------------------- brain

    private fun pcConfigured(s: CompanionSettings = settings) = s.pcAddress.isNotBlank() && s.pcToken.isNotBlank()

    private fun brainFor(s: CompanionSettings): Brain = when (s.brain) {
        Brains.LOCAL -> {
            val path = s.localModel
            if (path.isBlank() || !File(path).exists()) {
                val none = Brains.unavailable("Pick an offline model in Settings > Brain.")
                Brain(Brains.LOCAL, none, "", none, "", notReady = "Pick an offline model in Settings > Brain first.")
            } else {
                val backend = LlamaCppBackend(localModels, path, s.localContext)
                Brain(Brains.LOCAL, backend, path, backend, path)
            }
        }
        Brains.PC -> {
            if (!pcConfigured(s)) {
                val none = Brains.unavailable("Link the PC in Settings > PC link.")
                Brain(Brains.PC, none, "", none, "", notReady = "Enter your PC's address and pairing code in Settings > PC link first.")
            } else {
                val backend = PcLinkBackend(PcLinkClient(s.pcAddress, s.pcToken))
                Brain(Brains.PC, backend, "pc", backend, "pc")
            }
        }
        else -> Brains.claude(s, claude)
    }

    /** Why the current brain can't talk yet, or null. */
    fun brainProblem(): String? = brainFor(settings).notReady

    // ---------------------------------------------------------------- state

    /** Takes something off her mind (the ✕ next to it on the Feelings screen). */
    fun dismissConcern(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            engine.dismissConcern(id)
            refreshAll()
        }
    }

    private suspend fun refreshAll() {
        val b = engine.budget()
        val mem = store.allMemories()
        val sum = store.getValue(Keys.SUMMARY).orEmpty()
        val installed = avatars.installed()
        val models = localModels.installed()
        val backupTime = store.getValue(Keys.LAST_BACKUP)?.toLongOrNull()
        val syncTime = store.getValue(Keys.LAST_SYNC)?.toLongOrNull()
        val e = engine.emotion()
        val p = engine.personality()
        withContext(Dispatchers.Main) {
            budget = b
            memories.clear(); memories.addAll(mem)
            summary = sum
            installedAvatars = installed
            installedModels = models
            lastBackup = backupTime
            lastSync = syncTime
            emotion = e
            personality = p
        }
    }

    fun refresh() = viewModelScope.launch(Dispatchers.IO) { refreshAll() }

    private fun showExpression(name: String, idle: Boolean = false) {
        if (idle && (sending || speaking)) return
        expression = name
        avatar.setExpression(name)
    }

    private suspend fun reloadMessages() {
        val recent = store.recentMessages(200)
        withContext(Dispatchers.Main) { messages.clear(); messages.addAll(recent) }
    }

    // ---------------------------------------------------------------- chat

    fun send(text: String, imageUri: Uri? = null) {
        if (sending) return
        if (text.isBlank() && imageUri == null) return
        error = null
        notice = null
        sending = true
        stopSpeaking()
        showExpression("thinking")
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    var image: ImageInput? = null
                    var file: File? = null
                    if (imageUri != null) {
                        val prepared = Images.prepare(getApplication(), imageUri, settings.imageMaxSide)
                        image = prepared.first
                        file = prepared.second
                    }
                    withContext(Dispatchers.Main) {
                        pending = ChatMessage(role = "user", displayText = text, apiText = "", imagePath = file?.path, ts = System.currentTimeMillis())
                    }
                    engine.chat(text, image, file?.path) { partial ->
                        viewModelScope.launch(Dispatchers.Main) { if (sending) partialReply = partial }
                    }
                }
                messages.add(result.userMessage)
                messages.add(result.reply)
                notice = result.notice
                showExpression(result.reply.expression ?: "neutral")
                speakReply(result.reply.displayText, result.reply.expression)
                viewModelScope.launch(Dispatchers.IO) { maintain() }
            } catch (e: Exception) {
                error = friendly(e)
                showExpression("sad")
            } finally {
                pending = null
                partialReply = null
                sending = false
                refresh()
            }
        }
    }

    /** Stops an offline model mid-reply (what it wrote so far is kept). */
    fun stopReply() = localModels.stop()

    private suspend fun maintain() {
        var learnedSomething = false
        maintenanceLock.withLock {
            try {
                learnedSomething = engine.maintain().total > 0
            } catch (e: Exception) {
                // Learning is best-effort; it retries after the next message.
            }
            refreshAll()
        }
        if (learnedSomething && settings.autoSync && pcConfigured()) sync(quiet = true)
    }

    fun learnNow() {
        if (learning) return
        learning = true
        viewModelScope.launch(Dispatchers.IO) {
            val msg = maintenanceLock.withLock {
                try {
                    engine.learn(force = true).describe(settings.companionName)
                } catch (e: Exception) {
                    friendly(e)
                }
            }
            refreshAll()
            withContext(Dispatchers.Main) { notice = msg; learning = false }
        }
    }

    private fun friendly(e: Exception): String = when (e) {
        is BudgetExceededException -> e.message ?: "Usage limit reached."
        is UnauthorizedException -> "Your API key was rejected. Check it in Settings."
        is RateLimitException -> "Too many requests right now. Wait a moment and try again."
        is OverloadedException -> "Claude is busy right now. Try again in a moment."
        is AnthropicServiceException -> "Claude returned an error (${e.statusCode()}): ${e.message}"
        is IllegalArgumentException, is IllegalStateException -> e.message ?: "Something went wrong."
        is IOException, is AnthropicIoException -> e.message?.takeIf { settings.brain != Brains.CLAUDE } ?: "No connection. Check your internet and try again."
        is UnsatisfiedLinkError -> "The offline brain isn't available in this build."
        else -> e.message ?: e.javaClass.simpleName
    }

    fun stopSpeaking() {
        speakJob?.cancel()
        speakJob = null
        voice.stop()
    }

    private var speakJob: Job? = null
    /** After the PC couldn't speak (away from home, PC off), use the phone's voice for a while. */
    @Volatile private var pcVoiceRetryAt = 0L

    /** Says her reply: in her custom voice from the PC when it's reachable, else with the phone's voice. */
    private fun speakReply(text: String, expression: String?) {
        val a = appPrefs
        if (!a.voiceEnabled) return
        val s = settings
        if (!a.pcVoice || s.pcAddress.isBlank() || s.pcToken.isBlank() || System.currentTimeMillis() < pcVoiceRetryAt) {
            voice.speak(text, a.speechRate, a.speechPitch)
            return
        }
        speakJob?.cancel()
        speakJob = viewModelScope.launch {
            val wav = withContext(Dispatchers.IO) {
                try {
                    PcLinkClient(s.pcAddress, s.pcToken).speak(Voice.clean(text), expression)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    pcVoiceRetryAt = System.currentTimeMillis() + 2 * 60_000L
                    null
                }
            }
            if (wav == null || !voice.playWav(wav)) voice.speak(text, a.speechRate, a.speechPitch)
        }
    }

    fun startFreshConversation() {
        viewModelScope.launch(Dispatchers.IO) {
            maintenanceLock.withLock {
                try { engine.learn(force = true) } catch (e: Exception) { /* keep going */ }
                engine.startFresh()
            }
            refreshAll()
            withContext(Dispatchers.Main) { notice = "Started a fresh conversation. She still remembers you." }
        }
    }

    fun deleteChatHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            engine.deleteHistory()
            File(getApplication<Application>().filesDir, "photos").deleteRecursively()
            withContext(Dispatchers.Main) { messages.clear() }
            refreshAll()
        }
    }

    // ---------------------------------------------------------------- memories, feelings, personality

    fun addMemory(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            store.addMemory(text.trim(), "fact", 4)
            refreshAll()
        }
    }

    fun deleteMemory(id: Long) = viewModelScope.launch(Dispatchers.IO) { store.deleteMemory(id); refreshAll() }

    fun forgetEverything() = viewModelScope.launch(Dispatchers.IO) {
        store.deleteAllMemories()
        engine.setSummary("")
        refreshAll()
    }

    fun updatePersonality(p: Personality) {
        personality = p
        viewModelScope.launch(Dispatchers.IO) { engine.savePersonality(p) }
    }

    // ---------------------------------------------------------------- backup

    /** Suggested file name for a new backup. */
    fun backupFileName(): String = "ai-companion-backup-${java.time.LocalDate.now()}.json"

    private fun profile(): Profile? = Profile.fromJson(store.getValue(Keys.PROFILE))

    private fun saveProfile(s: CompanionSettings) = store.setValue(Keys.PROFILE, Profile.of(s, System.currentTimeMillis()).toJson())

    fun exportBackup(uri: Uri) {
        backupBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                val (json, counts) = maintenanceLock.withLock { Backup.export(store, BuildConfig.VERSION_NAME, profile()) }
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use { it.write(json.toByteArray()) }
                store.setValue(Keys.LAST_BACKUP, System.currentTimeMillis().toString())
                counts.describe("Backed up")
            } catch (e: Exception) {
                "Backup failed: ${e.message}"
            }
            withContext(Dispatchers.Main) { notice = msg; backupBusy = false; lastBackup = store.getValue(Keys.LAST_BACKUP)?.toLongOrNull() }
        }
    }

    fun importBackup(uri: Uri) {
        backupBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                val json = getApplication<Application>().contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) }
                val result = maintenanceLock.withLock { Backup.merge(store, json, profile()) }
                result.profile?.let { adoptProfile(it) }
                reloadMessages()
                result.counts.describe("Restored")
            } catch (e: Exception) {
                "Restore failed: ${e.message}"
            }
            refreshAll()
            withContext(Dispatchers.Main) { notice = msg; backupBusy = false }
        }
    }

    private suspend fun adoptProfile(p: Profile) {
        val s = p.applyTo(settings)
        withContext(Dispatchers.Main) { settings = s }
        repo.save(s)
    }

    // ---------------------------------------------------------------- PC link

    fun testPc() {
        pcStatus = "Connecting…"
        viewModelScope.launch(Dispatchers.IO) {
            val (info, status) = try {
                val i = PcLinkClient(settings.pcAddress, settings.pcToken).hello()
                i to "Connected to ${i.name}" + (i.tunedModelName?.let { " · trained model ready: $it" } ?: "")
            } catch (e: Exception) {
                null to (e.message ?: "Couldn't connect.")
            }
            withContext(Dispatchers.Main) { pcInfo = info; pcStatus = status }
        }
    }

    /** Two-way sync with the PC: both end up with the same memories, feelings, personality and chats. */
    fun syncNow() = viewModelScope.launch(Dispatchers.IO) { sync(quiet = false) }

    private suspend fun sync(quiet: Boolean) {
        if (!pcConfigured()) {
            if (!quiet) withContext(Dispatchers.Main) { notice = "Enter your PC's address and pairing code first." }
            return
        }
        withContext(Dispatchers.Main) { syncing = true }
        val msg = try {
            val client = PcLinkClient(settings.pcAddress, settings.pcToken)
            val counts = maintenanceLock.withLock {
                val (mine, _) = Backup.export(store, BuildConfig.VERSION_NAME, profile())
                val merged = client.sync(mine)
                val result = Backup.merge(store, merged, profile())
                result.profile?.let { adoptProfile(it) }
                store.setValue(Keys.LAST_SYNC, System.currentTimeMillis().toString())
                result.counts
            }
            reloadMessages()
            if (counts.nothing) "Synced with your PC. Everything was already up to date." else counts.describe("Synced: got")
        } catch (e: Exception) {
            "Sync failed: ${e.message}"
        }
        refreshAll()
        withContext(Dispatchers.Main) {
            syncing = false
            if (!quiet || msg.startsWith("Synced: got")) notice = msg
        }
    }

    /** Copies the model the PC fine-tuned onto the phone and switches to it. */
    fun downloadTunedModel() {
        val info = pcInfo
        val name = (info?.tunedModelName ?: "companion-tuned").replace(Regex("[^A-Za-z0-9._-]"), "_")
        runModelTask("Getting her trained brain from the PC") { progress ->
            val target = File(localModels.dir, if (name.endsWith(".gguf")) name else "$name.gguf")
            PcLinkClient(settings.pcAddress, settings.pcToken).downloadModel(target, progress)
            LocalModelFile(target.name.removeSuffix(".gguf"), target.path, target.length())
        }
    }

    /** Copies the PC's avatar models to the phone. */
    fun importAvatarsFromPc() {
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                val client = PcLinkClient(settings.pcAddress, settings.pcToken)
                val list = client.avatars()
                val have = avatars.installed().map { it.name }.toSet()
                var n = 0
                for ((type, name, path) in list) {
                    if (name in have) continue
                    val ext = if (type == "vrm") ".vrm" else ".zip"
                    val tmp = File(getApplication<Application>().cacheDir, name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ext)
                    client.downloadAvatar(path, tmp) { }
                    try { avatars.import(Uri.fromFile(tmp)) } finally { tmp.delete() }
                    n++
                }
                if (n == 0) "No new avatars on the PC." else "Copied $n avatar(s) from the PC."
            } catch (e: Exception) {
                "Couldn't get avatars: ${e.message}"
            }
            refreshAll()
            withContext(Dispatchers.Main) { notice = msg }
        }
    }

    // ---------------------------------------------------------------- offline models

    private fun runModelTask(label: String, work: (onProgress: (Float) -> Unit) -> LocalModelFile) {
        if (modelTask != null) return
        modelTask = ModelTask(label)
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                val f = work { p -> viewModelScope.launch(Dispatchers.Main) { modelTask = modelTask?.copy(progress = p) } }
                withContext(Dispatchers.Main) { useLocalModel(f.path) }
                "${f.name} is ready. Her brain is now offline."
            } catch (e: Exception) {
                e.message ?: "That didn't work."
            }
            refreshAll()
            withContext(Dispatchers.Main) { modelTask = null; notice = msg }
        }
    }

    fun importModel(uri: Uri) = runModelTask("Copying the model") { localModels.import(uri, it) }

    fun downloadModel(url: String) = runModelTask("Downloading the model (once)") { localModels.download(url, it) }

    fun useLocalModel(path: String) = updateSettings(settings.copy(brain = Brains.LOCAL, localModel = path))

    fun deleteModel(m: LocalModelFile) {
        viewModelScope.launch(Dispatchers.IO) {
            localModels.delete(m.path)
            if (settings.localModel == m.path) withContext(Dispatchers.Main) { updateSettings(settings.copy(localModel = "")) }
            refreshAll()
        }
    }

    // ---------------------------------------------------------------- usage

    fun weekUsage(): List<UsageRecord> {
        val since = minOf(UsagePeriods.startOfWeek(), System.currentTimeMillis() - 7L * 86_400_000L)
        return store.usageSince(since)
    }

    // ---------------------------------------------------------------- settings

    fun updateSettings(s: CompanionSettings) {
        val old = settings
        settings = s
        repo.save(s)
        if (old.companionName != s.companionName || old.userName != s.userName || old.replyLength != s.replyLength) {
            viewModelScope.launch(Dispatchers.IO) { saveProfile(s) }
        }
        if (old.localModel != s.localModel || old.localContext != s.localContext || (old.brain == Brains.LOCAL && s.brain != Brains.LOCAL)) {
            viewModelScope.launch(Dispatchers.IO) { localModels.unload() }
        }
        refresh()
    }

    fun updateAppPrefs(a: AppPrefs) {
        appPrefs = a
        repo.saveApp(a)
    }

    fun selectAvatar(type: String, path: String) = updateAppPrefs(appPrefs.copy(avatarType = type, avatarPath = path))

    fun importAvatar(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val a = avatars.import(uri)
                withContext(Dispatchers.Main) {
                    if (a.type == "core") notice = "Live2D runtime imported." else {
                        selectAvatar(a.type, a.path)
                        notice = "Imported ${a.name}."
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { error = "Import failed: ${e.message}" }
            }
            refreshAll()
        }
    }

    fun deleteAvatar(a: InstalledAvatar) {
        viewModelScope.launch(Dispatchers.IO) {
            avatars.delete(a)
            withContext(Dispatchers.Main) { if (appPrefs.avatarPath == a.path) selectAvatar("builtin", "") }
            refreshAll()
        }
    }

    fun onAvatarEvent(type: String, message: String?) {
        when (type) {
            "error" -> error = "Avatar couldn't load: $message. Showing the built-in girl."
            "poke" -> if (!sending && !speaking) showExpression(listOf("happy", "surprised", "shy", "excited").random())
            "loaded" -> showExpression(if (sending) "thinking" else expression)
        }
    }

    // ---------------------------------------------------------------- updates

    fun checkForUpdate() {
        update = UpdateState(checking = true)
        viewModelScope.launch(Dispatchers.IO) {
            val next = try {
                val r = updater.latest()
                UpdateState(release = r, status = if (r.isNewer) "Update available" else "You're on the latest version")
            } catch (e: Exception) {
                UpdateState(error = e.message ?: "Couldn't check for updates.")
            }
            withContext(Dispatchers.Main) { update = next }
        }
    }

    fun installUpdate() {
        val release = update.release ?: return
        if (!updater.canInstall()) {
            update = update.copy(status = "Allow \"Install unknown apps\" for AI Companion, then tap Update again.")
            updater.openInstallPermission()
            return
        }
        update = update.copy(progress = 0f, error = null, status = "Downloading…")
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = updater.download(release) { p -> viewModelScope.launch(Dispatchers.Main) { update = update.copy(progress = p) } }
                withContext(Dispatchers.Main) { update = update.copy(progress = 1f, status = "Installing… confirm on the next screen.") }
                updater.install(file)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { update = update.copy(progress = null, error = "Update failed: ${e.message}") }
            }
        }
    }

    override fun onCleared() {
        voice.shutdown()
        localModels.unload()
        store.close()
    }
}
