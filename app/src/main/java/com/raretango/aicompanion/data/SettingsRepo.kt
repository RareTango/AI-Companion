package com.raretango.aicompanion.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.raretango.aicompanion.core.CompanionSettings
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Look-and-feel settings that only the Android side cares about. */
data class AppPrefs(
    val voiceEnabled: Boolean = true,
    val speechRate: Float = 1.0f,
    val speechPitch: Float = 1.25f,
    /** Use her custom (cloned) voice from the PC client when the phone can reach it. */
    val pcVoice: Boolean = true,
    /** builtin | live2d | vrm */
    val avatarType: String = "builtin",
    /** Path under the app's models folder, e.g. "live2d/hiyori/hiyori.model3.json". */
    val avatarPath: String = "",
)

/** Settings in SharedPreferences; the API key is encrypted with a key held in the Android Keystore. */
class SettingsRepo(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(): CompanionSettings {
        val d = CompanionSettings()
        return CompanionSettings(
            brain = prefs.getString("brain", d.brain)!!,
            apiKey = decrypt(prefs.getString("api_key_enc", null)).orEmpty(),
            companionName = prefs.getString("companion_name", d.companionName)!!,
            userName = prefs.getString("user_name", d.userName)!!,
            chatModel = prefs.getString("chat_model", d.chatModel)!!,
            memoryModel = prefs.getString("memory_model", d.memoryModel)!!,
            effort = prefs.getString("effort", d.effort)!!,
            replyLength = prefs.getString("reply_length", d.replyLength)!!,
            maxReplyTokens = prefs.getLong("max_reply_tokens", d.maxReplyTokens),
            historyLimit = prefs.getInt("history_limit", d.historyLimit),
            keepRecent = prefs.getInt("keep_recent", d.keepRecent),
            learnEvery = prefs.getInt("learn_every", d.learnEvery),
            memoriesPerMessage = prefs.getInt("memories_per_message", d.memoriesPerMessage),
            imageMaxSide = prefs.getInt("image_max_side", d.imageMaxSide),
            dailyTokenLimit = prefs.getLong("daily_token_limit", d.dailyTokenLimit),
            weeklyTokenLimit = prefs.getLong("weekly_token_limit", d.weeklyTokenLimit),
            dailyCostLimit = prefs.getFloat("daily_cost_limit", d.dailyCostLimit.toFloat()).toDouble(),
            weeklyCostLimit = prefs.getFloat("weekly_cost_limit", d.weeklyCostLimit.toFloat()).toDouble(),
            hardStop = prefs.getBoolean("hard_stop", d.hardStop),
            useFallback = prefs.getBoolean("use_fallback", d.useFallback),
            localModel = prefs.getString("local_model", d.localModel)!!,
            localContext = prefs.getInt("local_context", d.localContext),
            temperature = prefs.getFloat("temperature", d.temperature.toFloat()).toDouble(),
            pcAddress = prefs.getString("pc_address", d.pcAddress)!!,
            pcToken = decrypt(prefs.getString("pc_token_enc", null)).orEmpty(),
            autoSync = prefs.getBoolean("auto_sync", d.autoSync),
        )
    }

    fun save(s: CompanionSettings) {
        prefs.edit()
            .putString("brain", s.brain)
            .putString("api_key_enc", if (s.apiKey.isBlank()) null else encrypt(s.apiKey.trim()))
            .putString("companion_name", s.companionName.ifBlank { "Aiko" })
            .putString("user_name", s.userName)
            .putString("chat_model", s.chatModel)
            .putString("memory_model", s.memoryModel)
            .putString("effort", s.effort)
            .putString("reply_length", s.replyLength)
            .putLong("max_reply_tokens", s.maxReplyTokens)
            .putInt("history_limit", s.historyLimit)
            .putInt("keep_recent", s.keepRecent)
            .putInt("learn_every", s.learnEvery)
            .putInt("memories_per_message", s.memoriesPerMessage)
            .putInt("image_max_side", s.imageMaxSide)
            .putLong("daily_token_limit", s.dailyTokenLimit)
            .putLong("weekly_token_limit", s.weeklyTokenLimit)
            .putFloat("daily_cost_limit", s.dailyCostLimit.toFloat())
            .putFloat("weekly_cost_limit", s.weeklyCostLimit.toFloat())
            .putBoolean("hard_stop", s.hardStop)
            .putBoolean("use_fallback", s.useFallback)
            .putString("local_model", s.localModel)
            .putInt("local_context", s.localContext)
            .putFloat("temperature", s.temperature.toFloat())
            .putString("pc_address", s.pcAddress)
            .putString("pc_token_enc", if (s.pcToken.isBlank()) null else encrypt(s.pcToken.trim()))
            .putBoolean("auto_sync", s.autoSync)
            .apply()
    }

    fun loadApp(): AppPrefs {
        val d = AppPrefs()
        return AppPrefs(
            voiceEnabled = prefs.getBoolean("voice_enabled", d.voiceEnabled),
            speechRate = prefs.getFloat("speech_rate", d.speechRate),
            speechPitch = prefs.getFloat("speech_pitch", d.speechPitch),
            pcVoice = prefs.getBoolean("pc_voice", d.pcVoice),
            avatarType = prefs.getString("avatar_type", d.avatarType)!!,
            avatarPath = prefs.getString("avatar_path", d.avatarPath)!!,
        )
    }

    fun saveApp(a: AppPrefs) {
        prefs.edit()
            .putBoolean("voice_enabled", a.voiceEnabled)
            .putFloat("speech_rate", a.speechRate)
            .putFloat("speech_pitch", a.speechPitch)
            .putBoolean("pc_voice", a.pcVoice)
            .putString("avatar_type", a.avatarType)
            .putString("avatar_path", a.avatarPath)
            .apply()
    }

    // --- API key encryption -------------------------------------------------------------

    private val alias = "companion_api_key"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val data = Base64.encodeToString(cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
        return "$iv:$data"
    }

    private fun decrypt(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        return try {
            val (iv, data) = stored.split(':', limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)))
        } catch (e: Exception) {
            null
        }
    }
}
