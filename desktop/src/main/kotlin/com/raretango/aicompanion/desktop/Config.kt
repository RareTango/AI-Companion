package com.raretango.aicompanion.desktop

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.raretango.aicompanion.core.Brains
import com.raretango.aicompanion.core.CompanionSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/** Settings that only the PC client has. */
data class PcPrefs(
    val port: Int = 8765,
    /** Phones must send this to sync or borrow the brain. */
    val pairingCode: String = newPairingCode(),
    /** Let phones on your Wi-Fi connect. Off = only this computer can use the client. */
    val allowPhones: Boolean = true,
    val voiceEnabled: Boolean = true,
    val speechRate: Double = 1.0,
    val speechPitch: Double = 1.25,
    /** system = the computer's built-in voices; custom = her own cloned voice (see VoiceStudio). */
    val voiceEngine: String = "system",
    /** File name of the voice sample in voice/samples; blank = the voice model's own default voice. */
    val customVoice: String = "",
    /** How much her feelings show in her custom voice, 0..1. */
    val voiceExpressiveness: Double = 0.5,
    /** builtin | live2d | vrm */
    val avatarType: String = "builtin",
    val avatarPath: String = "",
    /** Python with the training packages; blank = the client's own environment (see Trainer). */
    val pythonPath: String = "",
    val trainBaseModel: String = "unsloth/Qwen3-4B-Instruct-2507",
    val trainEpochs: Int = 2,
    val trainQuant: String = "q4_k_m",
    /** The GGUF made by the last successful training run. */
    val tunedModelPath: String = "",
    /** Its name in Ollama, if it was added there. */
    val tunedOllamaName: String = "",
)

fun newPairingCode(): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // no look-alikes (0/O, 1/I)
    val r = SecureRandom()
    return (1..8).map { alphabet[r.nextInt(alphabet.length)] }.joinToString("")
}

/** Reads and writes settings.json in the data folder. The file is readable only by you. */
class Config(private val file: File) {
    private val mapper = ObjectMapper()

    @Volatile var settings: CompanionSettings = CompanionSettings(brain = Brains.LOCAL, localModel = "")
        private set
    @Volatile var prefs: PcPrefs = PcPrefs()
        private set

    init {
        load()
        if (!file.exists()) save()
    }

    private fun load() {
        if (!file.exists()) return
        val o = runCatching { mapper.readTree(file) }.getOrNull() ?: return
        val d = CompanionSettings(brain = Brains.LOCAL)
        val s = o.path("settings")
        settings = CompanionSettings(
            brain = s.str("brain", d.brain),
            apiKey = s.str("api_key", d.apiKey),
            companionName = s.str("companion_name", d.companionName),
            userName = s.str("user_name", d.userName),
            chatModel = s.str("chat_model", d.chatModel),
            memoryModel = s.str("memory_model", d.memoryModel),
            effort = s.str("effort", d.effort),
            replyLength = s.str("reply_length", d.replyLength),
            maxReplyTokens = s.path("max_reply_tokens").asLong(d.maxReplyTokens),
            historyLimit = s.path("history_limit").asInt(d.historyLimit),
            keepRecent = s.path("keep_recent").asInt(d.keepRecent),
            learnEvery = s.path("learn_every").asInt(d.learnEvery),
            memoriesPerMessage = s.path("memories_per_message").asInt(d.memoriesPerMessage),
            imageMaxSide = s.path("image_max_side").asInt(d.imageMaxSide),
            dailyTokenLimit = s.path("daily_token_limit").asLong(d.dailyTokenLimit),
            weeklyTokenLimit = s.path("weekly_token_limit").asLong(d.weeklyTokenLimit),
            dailyCostLimit = s.path("daily_cost_limit").asDouble(d.dailyCostLimit),
            weeklyCostLimit = s.path("weekly_cost_limit").asDouble(d.weeklyCostLimit),
            hardStop = s.path("hard_stop").asBoolean(d.hardStop),
            useFallback = s.path("use_fallback").asBoolean(d.useFallback),
            localModel = s.str("local_model", d.localModel),
            localServerUrl = s.str("local_server_url", d.localServerUrl),
            temperature = s.path("temperature").asDouble(d.temperature),
        )
        val p = o.path("pc")
        val dp = PcPrefs()
        prefs = PcPrefs(
            port = p.path("port").asInt(dp.port),
            pairingCode = p.str("pairing_code", dp.pairingCode),
            allowPhones = p.path("allow_phones").asBoolean(dp.allowPhones),
            voiceEnabled = p.path("voice_enabled").asBoolean(dp.voiceEnabled),
            speechRate = p.path("speech_rate").asDouble(dp.speechRate),
            speechPitch = p.path("speech_pitch").asDouble(dp.speechPitch),
            voiceEngine = p.str("voice_engine", dp.voiceEngine),
            customVoice = p.str("custom_voice", dp.customVoice),
            voiceExpressiveness = p.path("voice_expressiveness").asDouble(dp.voiceExpressiveness),
            avatarType = p.str("avatar_type", dp.avatarType),
            avatarPath = p.str("avatar_path", dp.avatarPath),
            pythonPath = p.str("python_path", dp.pythonPath),
            trainBaseModel = p.str("train_base_model", dp.trainBaseModel),
            trainEpochs = p.path("train_epochs").asInt(dp.trainEpochs),
            trainQuant = p.str("train_quant", dp.trainQuant),
            tunedModelPath = p.str("tuned_model_path", dp.tunedModelPath),
            tunedOllamaName = p.str("tuned_ollama_name", dp.tunedOllamaName),
        )
    }

    private fun JsonNode.str(key: String, default: String): String = path(key).let { if (it.isTextual) it.asText() else default }

    @Synchronized
    fun update(s: CompanionSettings = settings, p: PcPrefs = prefs) {
        settings = s
        prefs = p
        save()
    }

    @Synchronized
    private fun save() {
        val root = mapper.createObjectNode()
        val s = root.putObject("settings")
        settingsToJson(settings, s, includeSecrets = true)
        val p = root.putObject("pc")
        p.put("port", prefs.port).put("pairing_code", prefs.pairingCode).put("allow_phones", prefs.allowPhones)
            .put("voice_enabled", prefs.voiceEnabled).put("speech_rate", prefs.speechRate).put("speech_pitch", prefs.speechPitch)
            .put("voice_engine", prefs.voiceEngine).put("custom_voice", prefs.customVoice).put("voice_expressiveness", prefs.voiceExpressiveness)
            .put("avatar_type", prefs.avatarType).put("avatar_path", prefs.avatarPath).put("python_path", prefs.pythonPath)
            .put("train_base_model", prefs.trainBaseModel).put("train_epochs", prefs.trainEpochs).put("train_quant", prefs.trainQuant)
            .put("tuned_model_path", prefs.tunedModelPath).put("tuned_ollama_name", prefs.tunedOllamaName)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp, root)
        restrict(tmp)
        Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        fun settingsToJson(s: CompanionSettings, o: ObjectNode, includeSecrets: Boolean) {
            if (includeSecrets) o.put("api_key", s.apiKey) else o.put("has_api_key", s.apiKey.isNotBlank())
            o.put("brain", s.brain).put("companion_name", s.companionName).put("user_name", s.userName)
                .put("chat_model", s.chatModel).put("memory_model", s.memoryModel).put("effort", s.effort)
                .put("reply_length", s.replyLength).put("max_reply_tokens", s.maxReplyTokens).put("history_limit", s.historyLimit)
                .put("keep_recent", s.keepRecent).put("learn_every", s.learnEvery).put("memories_per_message", s.memoriesPerMessage)
                .put("image_max_side", s.imageMaxSide).put("daily_token_limit", s.dailyTokenLimit).put("weekly_token_limit", s.weeklyTokenLimit)
                .put("daily_cost_limit", s.dailyCostLimit).put("weekly_cost_limit", s.weeklyCostLimit).put("hard_stop", s.hardStop)
                .put("use_fallback", s.useFallback).put("local_model", s.localModel).put("local_server_url", s.localServerUrl)
                .put("temperature", s.temperature)
        }

        /** Keeps the settings (with your API key) private to your user account where the OS allows it. */
        fun restrict(f: File) {
            try {
                Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"))
            } catch (e: Exception) {
                // Windows: files in your user profile are already private to you.
                f.setReadable(false, false); f.setReadable(true, true)
                f.setWritable(false, false); f.setWritable(true, true)
            }
        }
    }
}
