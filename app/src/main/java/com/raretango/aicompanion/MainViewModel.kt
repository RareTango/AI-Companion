package com.raretango.aicompanion

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.OverloadedException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.errors.RateLimitException
import com.raretango.aicompanion.avatar.AvatarController
import com.raretango.aicompanion.avatar.AvatarLibrary
import com.raretango.aicompanion.avatar.InstalledAvatar
import com.raretango.aicompanion.core.Backup
import com.raretango.aicompanion.core.BudgetExceededException
import com.raretango.aicompanion.core.BudgetStatus
import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.ClaudeService
import com.raretango.aicompanion.core.CompanionEngine
import com.raretango.aicompanion.core.CompanionSettings
import com.raretango.aicompanion.core.ImageInput
import com.raretango.aicompanion.core.Memory
import com.raretango.aicompanion.core.UsagePeriods
import com.raretango.aicompanion.core.UsageRecord
import com.raretango.aicompanion.data.AppPrefs
import com.raretango.aicompanion.data.Images
import com.raretango.aicompanion.data.SettingsRepo
import com.raretango.aicompanion.data.SqlStore
import com.raretango.aicompanion.update.ReleaseInfo
import com.raretango.aicompanion.update.Updater
import com.raretango.aicompanion.voice.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

enum class Screen { CHAT, SETTINGS, USAGE, MEMORIES }

data class UpdateState(
    val checking: Boolean = false,
    val release: ReleaseInfo? = null,
    val error: String? = null,
    val progress: Float? = null,
    val status: String? = null,
)

private const val KEY_LAST_BACKUP = "last_backup_at"

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SqlStore(app)
    private val repo = SettingsRepo(app)
    private val service = ClaudeService()
    val avatars = AvatarLibrary(app)
    private val updater = Updater(app)
    val avatar = AvatarController()

    var settings by mutableStateOf(repo.load()); private set
    var appPrefs by mutableStateOf(repo.loadApp()); private set

    private val engine = CompanionEngine(store, service, { settings })
    private val maintenanceLock = Mutex()

    var screen by mutableStateOf(Screen.CHAT)
    val messages = mutableStateListOf<ChatMessage>()
    var pending by mutableStateOf<ChatMessage?>(null); private set
    var sending by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var expression by mutableStateOf("neutral"); private set
    var speaking by mutableStateOf(false); private set
    var budget by mutableStateOf<BudgetStatus?>(null); private set
    val memories = mutableStateListOf<Memory>()
    var summary by mutableStateOf(""); private set
    var installedAvatars by mutableStateOf<List<InstalledAvatar>>(emptyList()); private set
    var update by mutableStateOf(UpdateState())
    var learning by mutableStateOf(false); private set
    var backupBusy by mutableStateOf(false); private set
    var lastBackup by mutableStateOf<Long?>(null); private set

    private val voice = Voice(app) { on ->
        speaking = on
        avatar.setSpeaking(on)
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val recent = store.recentMessages(200)
            withContext(Dispatchers.Main) {
                messages.addAll(recent)
                recent.lastOrNull { it.role == "assistant" }?.expression?.let { showExpression(it) }
            }
            refreshAll()
        }
    }

    private suspend fun refreshAll() {
        val b = engine.budget()
        val mem = store.allMemories()
        val sum = store.getValue(CompanionEngine.KEY_SUMMARY).orEmpty()
        val installed = avatars.installed()
        val backupTime = store.getValue(KEY_LAST_BACKUP)?.toLongOrNull()
        withContext(Dispatchers.Main) {
            budget = b
            memories.clear(); memories.addAll(mem)
            summary = sum
            installedAvatars = installed
            lastBackup = backupTime
        }
    }

    fun refresh() = viewModelScope.launch(Dispatchers.IO) { refreshAll() }

    private fun showExpression(name: String) {
        expression = name
        avatar.setExpression(name)
    }

    // ---------------------------------------------------------------- chat

    fun send(text: String, imageUri: Uri? = null) {
        if (sending) return
        if (text.isBlank() && imageUri == null) return
        error = null
        notice = null
        sending = true
        voice.stop()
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
                    engine.chat(text, image, file?.path)
                }
                messages.add(result.userMessage)
                messages.add(result.reply)
                notice = result.notice
                showExpression(result.reply.expression ?: "neutral")
                if (appPrefs.voiceEnabled) voice.speak(result.reply.displayText, appPrefs.speechRate, appPrefs.speechPitch)
                viewModelScope.launch(Dispatchers.IO) { maintain() }
            } catch (e: Exception) {
                error = friendly(e)
                showExpression("sad")
            } finally {
                pending = null
                sending = false
                refresh()
            }
        }
    }

    private suspend fun maintain() {
        maintenanceLock.withLock {
            try {
                engine.maintain()
            } catch (e: Exception) {
                // Learning is best-effort; it retries after the next message.
            }
            refreshAll()
        }
    }

    fun learnNow() {
        if (learning) return
        learning = true
        viewModelScope.launch(Dispatchers.IO) {
            val msg = maintenanceLock.withLock {
                try {
                    val n = engine.learn(force = true)
                    if (n == 0) "Nothing new to learn yet." else "Learned $n new thing(s)."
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
        is IllegalArgumentException -> e.message ?: "Invalid input."
        is IOException, is AnthropicIoException -> "No connection. Check your internet and try again."
        else -> e.message ?: e.javaClass.simpleName
    }

    fun stopSpeaking() = voice.stop()

    fun startFreshConversation() {
        viewModelScope.launch(Dispatchers.IO) {
            maintenanceLock.withLock {
                try { engine.learn(force = true) } catch (e: Exception) { /* keep going */ }
                store.clearConversation()
                store.setValue(CompanionEngine.KEY_SUMMARY, "")
            }
            refreshAll()
            withContext(Dispatchers.Main) { notice = "Started a fresh conversation. She still remembers you." }
        }
    }

    fun deleteChatHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            store.deleteChatHistory()
            store.setValue(CompanionEngine.KEY_SUMMARY, "")
            store.setValue(CompanionEngine.KEY_LAST_LEARNED, "0")
            File(getApplication<Application>().filesDir, "photos").deleteRecursively()
            withContext(Dispatchers.Main) { messages.clear() }
            refreshAll()
        }
    }

    // ---------------------------------------------------------------- memories

    fun addMemory(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            store.addMemory(text.trim(), "fact", 4)
            refreshAll()
        }
    }

    fun deleteMemory(id: Long) = viewModelScope.launch(Dispatchers.IO) { store.deleteMemory(id); refreshAll() }

    // ---------------------------------------------------------------- backup

    /** Suggested file name for a new backup. */
    fun backupFileName(): String = "ai-companion-backup-${java.time.LocalDate.now()}.json"

    fun exportBackup(uri: Uri) {
        backupBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                val (json, counts) = maintenanceLock.withLock { Backup.export(store, BuildConfig.VERSION_NAME) }
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use { it.write(json.toByteArray()) }
                store.setValue(KEY_LAST_BACKUP, System.currentTimeMillis().toString())
                counts.describe("Backed up")
            } catch (e: Exception) {
                "Backup failed: ${e.message}"
            }
            withContext(Dispatchers.Main) { notice = msg; backupBusy = false; lastBackup = store.getValue(KEY_LAST_BACKUP)?.toLongOrNull() }
        }
    }

    fun importBackup(uri: Uri) {
        backupBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                val json = getApplication<Application>().contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) }
                val counts = maintenanceLock.withLock { Backup.import(store, json) }
                val recent = store.recentMessages(200)
                withContext(Dispatchers.Main) { messages.clear(); messages.addAll(recent) }
                counts.describe("Restored")
            } catch (e: Exception) {
                "Restore failed: ${e.message}"
            }
            refreshAll()
            withContext(Dispatchers.Main) { notice = msg; backupBusy = false }
        }
    }

    fun forgetEverything() = viewModelScope.launch(Dispatchers.IO) {
        store.deleteAllMemories()
        store.setValue(CompanionEngine.KEY_SUMMARY, "")
        refreshAll()
    }

    // ---------------------------------------------------------------- usage

    fun weekUsage(): List<UsageRecord> {
        val since = minOf(UsagePeriods.startOfWeek(), System.currentTimeMillis() - 7L * 86_400_000L)
        return store.usageSince(since)
    }

    // ---------------------------------------------------------------- settings

    fun updateSettings(s: CompanionSettings) {
        settings = s
        repo.save(s)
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
        store.close()
    }
}
